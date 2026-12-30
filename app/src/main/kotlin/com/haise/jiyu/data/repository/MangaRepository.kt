package com.haise.jiyu.data.repository

import com.haise.jiyu.util.runCatchingCancellable

import androidx.room.withTransaction
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.CategoryDao
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.ChapterLanguageUpdate
import com.haise.jiyu.data.db.CustomSourceDao
import com.haise.jiyu.data.db.MangaCategoryMapping
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.MangaDownloadedCount
import com.haise.jiyu.data.db.ManualTranslationDao
import com.haise.jiyu.data.db.ReadHistoryDao
import com.haise.jiyu.data.db.TranslatedNovelDao
import com.haise.jiyu.data.db.TranslatedPageDao
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.PendingDownloadCleanup
import com.haise.jiyu.util.ChapterStorage
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import com.haise.jiyu.data.db.entity.MangaCategoryEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.data.tracking.MuManga
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SGroup
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.mangadex.MangaDexSource
import com.haise.jiyu.source.unlessJsonNull
import com.haise.jiyu.source.withoutJsonNulls
import com.haise.jiyu.util.contentTypeFromTitle
import com.haise.jiyu.util.normalizeMangaTitle
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

private const val PAGES_TTL_MS = 10L * 60 * 1000
private const val PAGES_MAX = 8
// Lazy resolve (resolvePageImageUrl): kratka TTL - podepsane CDN URL u nekterych
// zdroju po case expiruji, takze nesmime drzet odpoved dlouho; zaroven dost dlouha
// na to, aby sdilela vysledek mezi prefetch/display/retry v ramci jednoho cteni.
private const val RESOLVE_TTL_MS = 15L * 60 * 1000
private const val RESOLVE_MAX = 64
private const val DETAILS_TTL_MS = 5L * 60 * 1000
private const val LISTING_TTL_MS = 3L * 60 * 1000
private const val LISTING_MAX = 48
private const val DETAILS_MAX = 16
// Audit DB-3 - viz observeUpdates().
private const val AGGREGATE_DEBOUNCE_MS = 300L

/**
 * Propustí první emisi okamžitě (0 ms zpoždění při otevření obrazovky) a teprve
 * navazující burst změny v Roomu slučuje s oknem [timeoutMillis].
 */
@OptIn(FlowPreview::class)
internal fun <T> Flow<T>.debounceAfterFirst(timeoutMillis: Long): Flow<T> = flow {
    var first = true
    debounce {
        if (first) {
            first = false
            0L
        } else {
            timeoutMillis
        }
    }.collect { emit(it) }
}

/** Typy, kde má katalogová verifikace smysl - NOVEL/COMIC zdroje jsou téměř vždy
 *  uniformní (celý web je jeden typ) a oraculům chybí signál pro western comics. */
private val CONTENT_TYPES_WORTH_VERIFYING = setOf("MANGA", "MANHWA", "MANHUA")

/** Manga entita v knihovně, o které appka usoudila, že je stejná jako nově přidávaná (podle názvu). */
data class DuplicateMatch(val manga: MangaEntity, val sourceName: String, val chapterCount: Int)

/** Cil pro Comick progress push: hid katalogoveho (ComicK) titulu + chapter HID z url
 *  comick kapitoly (nejpresnejsi zaznam), pripadne jen cislo jako fallback. */
data class ComickProgressTarget(
    val mangaHid: String,
    val chapterNumber: Float,
    val chapterHid: String?,
)

data class MangaMigrationResult(
    val newMangaId: String,
    val matchedChapters: Int,
    val migratedBookmarks: Int,
    val migratedCategories: Int,
    val migratedGlossaryCount: Int,
)

@Singleton
class MangaRepository @Inject constructor(
    private val sourceManager: SourceManager,
    private val mangaDao: MangaDao,
    private val chapterDao: ChapterDao,
    private val categoryDao: CategoryDao,
    private val customSourceDao: CustomSourceDao,
    private val mangaDexSource: MangaDexSource,
    private val mangaUpdatesRepository: MangaUpdatesRepository,
    private val manualTranslationDao: ManualTranslationDao,
    private val readHistoryDao: ReadHistoryDao,
    private val translatedPageDao: TranslatedPageDao,
    private val translatedNovelDao: TranslatedNovelDao,
    private val settings: SettingsRepository,
    private val db: AppDatabase,
    @param:ApplicationContext private val context: Context,
    // Sdílená paměťová cache výsledků ze zdrojů (seznam stránek, detail) - viz [SourceContentCache].
    // MUSI být injektovaný singleton: JiyuApp.onTrimMemory trimuje/clears právě tuto instanci;
    // dřív si repo vyrábělo vlastní `SourceContentCache()`, takže tlak na paměť čistil
    // nepoužívanou cache a ta skutečná rostla dál.
    private val contentCache: SourceContentCache,
    // Doplnění chybějících stránek z jiného zdroje (viz PageGapFiller). Na KONCI
    // konstruktoru - testy repo skládají pozičně a nový parametr uprostřed by
    // všechny rozbil.
    private val pageGapFiller: com.haise.jiyu.source.PageGapFiller,
) {
    // ── Library ──────────────────────────────────────────────────────────────

    fun observeLibrary(): Flow<List<MangaEntity>> = mangaDao.observeLibrary()
    fun observeLibraryInCategory(categoryId: String) = categoryDao.observeMangaInCategory(categoryId)
    fun observeMangaById(mangaId: String): Flow<MangaEntity?> = mangaDao.observeById(mangaId)
    suspend fun getAllLibraryManga(): List<MangaEntity> = mangaDao.getAllLibrary()
    suspend fun getAllLibraryGenres(): List<String> = mangaDao.getAllLibraryGenres()
    suspend fun getAllLibraryAuthors(): List<String> = mangaDao.getAllLibraryAuthors()
    // Audit DB-3: Room invaliduje tyto flow pri KAZDEM zapisu do chapter tabulky -
    // reader na kazde otočeni stranky zapisuje lastPageRead/lastScrollOffset, takze se
    // agregatni dotazy (GROUP BY pres cely chapter, korelovane subdotazy v observeUpdates)
    // prepocitavaly i behem cteni, kdyz je Updates/knihovna videt. Debounce sbali burst
    // zapisu do jednoho prepoctu; obsahove se nic nemeni (obsah se cte az po ustaleni).
    @OptIn(FlowPreview::class)
    fun observeUpdates(): Flow<List<com.haise.jiyu.data.db.UpdateItem>> =
        chapterDao.observeUpdates().debounceAfterFirst(AGGREGATE_DEBOUNCE_MS)
    suspend fun markEverythingRead() = chapterDao.markAllRead()
    fun observeRecentlyRead(): Flow<List<MangaEntity>> = mangaDao.observeRecentlyRead()
    // Apply the type before limiting the shelf; the full section uses SQLite's LIMIT -1.
    fun observeContinueReading(type: String = "ALL", limit: Int = 20) =
        mangaDao.observeContinueReading(type, limit).debounceAfterFirst(AGGREGATE_DEBOUNCE_MS)
    fun observeRecentlyAdded(type: String = "ALL", limit: Int = 20) = mangaDao.observeRecentlyAdded(type, limit)
    fun observeCompleted(type: String = "ALL", limit: Int = 20) = mangaDao.observeCompleted(type, limit)

    // ── Chapters ─────────────────────────────────────────────────────────────

    fun observeChapters(mangaId: String): Flow<List<ChapterEntity>> = chapterDao.observeForManga(mangaId)
    suspend fun getAllChapters(mangaId: String): List<ChapterEntity> = chapterDao.getAllForManga(mangaId)
    suspend fun markAllChaptersRead(mangaIds: List<String>) = chapterDao.markAllReadForMangas(mangaIds)
    /** Vrátí na "nestaženo" kapitoly, které tvrdí, že se stahují, ale žádná práce za nimi není ([liveIds] ji mají). */
    suspend fun resetOrphanedDownloads(liveIds: Set<String>) {
        chapterDao.getActiveDownloadIds().filterNot { it in liveIds }
            .chunked(500).forEach { chapterDao.resetActiveDownloads(it) }
    }
    suspend fun hasActiveDownloads(): Boolean = chapterDao.getActiveDownloadIds().isNotEmpty()
    fun observeReadChaptersCount(): Flow<Int> = chapterDao.observeReadCount()
    suspend fun getAllLibraryChapters(): List<ChapterEntity> = chapterDao.getAllForLibrary()

    /** SQL-filtrovaná projekce kapitol knihovny pro cloud sync push (DATA-04). */
    suspend fun getLibraryChaptersForSyncPush(minProgressUpdatedAt: Long): List<com.haise.jiyu.data.db.ChapterSyncPushProjection> =
        chapterDao.getLibraryChaptersForSyncPush(minProgressUpdatedAt)

    /** SQL-filtrovaná projekce kapitol odebraných titulů pro cloud sync push (DATA-04). */
    suspend fun getChaptersForSyncPushByMangaIds(
        mangaIds: List<String>,
        minProgressUpdatedAt: Long,
    ): List<com.haise.jiyu.data.db.ChapterSyncPushProjection> =
        if (mangaIds.isEmpty()) emptyList()
        else mangaIds.chunked(400).flatMap { chapterDao.getChaptersForSyncPushByMangaIds(it, minProgressUpdatedAt) }

    /** Počty lokálních kapitol pro vybrané mangy jedním dávkovým dotazem (DATA-04 deferred backfill). */
    suspend fun countChaptersForMangas(mangaIds: List<String>): Map<String, Int> =
        if (mangaIds.isEmpty()) emptyMap()
        else mangaIds.chunked(400).flatMap { chapterDao.countForMangas(it) }.associate { it.mangaId to it.count }

    /** Keyset-stránkovaný průchod kapitolami knihovny po dávkách pro streamovaný export zálohy (DATA-05). */
    suspend fun forEachLibraryChapterBatch(
        batchSize: Int = 2_000,
        onBatch: suspend (List<ChapterEntity>) -> Unit,
    ) {
        var afterId = ""
        while (true) {
            val batch = chapterDao.getForLibraryAfter(afterId, batchSize)
            if (batch.isEmpty()) break
            onBatch(batch)
            if (batch.size < batchSize) break
            afterId = batch.last().id
        }
    }

    /** Jednorázové čítače pro Statistiky - deduplikované přes skupinové verze kapitol
     * (viz ChapterDao.countDistinctInLibrary). */
    suspend fun countLibraryChaptersDistinct(): Int = chapterDao.countDistinctInLibrary()
    suspend fun countLibraryRated(): Int = mangaDao.countRatedInLibrary()
    suspend fun earliestLibraryAddedAt(): Long? = mangaDao.earliestLibraryAddedAt()
    suspend fun latestLibraryReadAt(): Long? = mangaDao.latestLibraryReadAt()

    /** Dávkuje po 400, aby nenarazila na SQLite strop na počet parametrů (999). */
    suspend fun getChaptersByIds(ids: List<String>): List<ChapterEntity> =
        ids.chunked(400).flatMap { chapterDao.getByIds(it) }
    /** Atomické počty kapitol (total+unread z jednoho scanu) - viz ChapterDao.
     *  Nahrazuje dřívější oddělené observeUnreadCounts/observeTotalCounts, jejichž
     *  nezávislá invalidace+debounce uměla transienně vydat nekompatibilní pár
     *  (JIYU-21). */
    @OptIn(FlowPreview::class)
    fun observeChapterCounts(): Flow<List<com.haise.jiyu.data.db.MangaChapterCount>> =
        chapterDao.observeLibraryChapterCounts().debounceAfterFirst(AGGREGATE_DEBOUNCE_MS)
    fun observeDownloadedCountPerManga(): Flow<List<MangaDownloadedCount>> = chapterDao.observeDownloadedCountPerManga()
    fun observeNonEmptyDownloads(): Flow<List<ChapterEntity>> = chapterDao.observeNonEmptyDownloads()
    fun observeDownloadedCount(): Flow<Int> = chapterDao.observeDownloadedCount()
    suspend fun clearAllDownloaded() = chapterDao.clearAllDownloaded()
    suspend fun resetDownloadForChapter(chapterId: String) = chapterDao.resetDownloadForChapter(chapterId)
    suspend fun upsertAllManga(manga: List<com.haise.jiyu.data.db.entity.MangaEntity>) = mangaDao.upsertAll(manga)
    suspend fun setFavorite(mangaId: String, favorite: Boolean) = mangaDao.setFavorite(mangaId, favorite)
    suspend fun setTranslationContextNote(mangaId: String, note: String?) = mangaDao.setTranslationContextNote(mangaId, note?.trim()?.ifBlank { null })
    fun observeFavoriteCount(): Flow<Int> = mangaDao.observeFavoriteCount()
    fun observeLibraryCount(): Flow<Int> = mangaDao.observeLibraryCount()
    suspend fun upsertAllChapters(chapters: List<ChapterEntity>) = chapterDao.upsertAll(chapters)
    suspend fun getAllCategories(): List<com.haise.jiyu.data.db.entity.CategoryEntity> = categoryDao.getAllOnce()
    suspend fun seedDefaultCategoriesIfEmpty(defaults: List<com.haise.jiyu.data.db.entity.CategoryEntity>) = categoryDao.seedDefaultsIfEmpty(defaults)
    suspend fun getCategoryIdsForManga(mangaId: String): List<String> = categoryDao.getCategoryIdsForManga(mangaId)
    suspend fun getAllCategoryMappings(): List<MangaCategoryMapping> = categoryDao.getAllMappings()
    suspend fun upsertAllCategories(categories: List<com.haise.jiyu.data.db.entity.CategoryEntity>) = categoryDao.upsertAll(categories)

    // ── Browse / Search ──────────────────────────────────────────────────────

    suspend fun search(sourceId: String, query: String, page: Int = 1, filter: MangaFilter = MangaFilter()): List<SManga> {
        val source = sourceManager.getById(sourceId) ?: return emptyList()
        return source.search(query, page, filter)
    }

    /**
     * Výpis titulů zdroje (popular/latest). Krátce se drží v paměti ([LISTING_TTL_MS]) a souběžná volání se sdílejí,
     * takže návrat na zdroj (např. zpět z detailu titulu) nezačíná novým scrapováním webu. [force] = uživatelské
     * "zkusit znovu" načte čerstvá data. Vyhledávání se záměrně nekešuje: volá se i z hromadného hledání, které běží s
     * vlastními pravidly pro Cloudflare (ta by se v kešovacím scope ztratila).
     */
    suspend fun getPopular(sourceId: String, page: Int = 1, filter: MangaFilter = MangaFilter(), force: Boolean = false): List<SManga> {
        val source = sourceManager.getById(sourceId) ?: return emptyList()
        return contentCache.getOrLoad("listing", "$sourceId|$page|$filter", LISTING_TTL_MS, LISTING_MAX, force) {
            source.getPopular(page, filter)
        }
    }

    // ── Manga CRUD ───────────────────────────────────────────────────────────

    suspend fun addToLibrary(manga: SManga) {
        val id = upsertMangaMetadata(manga.withoutJsonNulls(), forceInLibrary = true)
        // Ověření typu (až 2 síťové dotazy na katalogy) běží SOUBĚŽNĚ s fetchi
        // kapitol - jinak by přidání titulu zbytečně čekalo sériově na oboje.
        // Pred refreshChapters - kdyby fetch kapitol selhal, tag se stejne opravi.
        coroutineScope {
            val verify = async { runCatchingCancellable { verifyContentType(id) } }
            refreshChapters(id, manga)
            verify.await()
        }
    }

    /**
     * Vytvoří/aktualizuje mangu a její kapitoly v DB, ale NEPŘIDÁ ji do knihovny
     * (inLibrary zůstává false u nové entity) - pro prohlížení/čtení detailu
     * zdrojové manga bez závazku ji sledovat. Uživatel ji pak může přidat do
     * knihovny samostatně tlačítkem v detailu.
     */
    suspend fun openPreview(manga: SManga): String {
        val id = upsertMangaMetadata(manga.withoutJsonNulls(), forceInLibrary = false)
        coroutineScope {
            val verify = async { runCatchingCancellable { verifyContentType(id) } }
            refreshChapters(id, manga)
            verify.await()
        }
        return id
    }

    /**
     * Lehká varianta [openPreview] pro tap-to-detail cesty (Procházet, feedy, doporučení):
     * jen zapíše metadata a vrátí id HNED - navigace na detail tak proběhne okamžitě
     * místo čekání na síťový fetch kapitol (u ComicK detail-json + stránkovaný chapter
     * list = vteřiny čekání na spinneru). Seznam kapitol si detail dotáhne sám na
     * pozadí - viz auto-refresh při prázdném seznamu v MangaDetailViewModel.init.
     *
     * Volající, kteří potřebují kapitoly hned po návratu (SourceResolverViewModel
     * getAllChapters), musí použít plný [openPreview].
     */
    suspend fun registerPreview(manga: SManga): String =
        upsertMangaMetadata(manga.withoutJsonNulls(), forceInLibrary = false)

    /**
     * Rychlá varianta [openPreview] pro ComicK resolver / přepínač zdrojů: když už
     * [com.haise.jiyu.source.comick.ComicKChapterResolver] seznam kapitol stáhl během
     * sweepu, zapíše metadata a tyto kapitoly přímo do DB bez opakovaného síťového
     * `getChapterList` a bez blokujícího `verifyContentType`.
     */
    suspend fun seedPreview(manga: SManga, chapters: List<SChapter>): String {
        val id = upsertMangaMetadata(manga.withoutJsonNulls(), forceInLibrary = false)
        if (chapters.isNotEmpty()) {
            val existing = mangaDao.getById(id)
            val knownKeys = chapterDao.getChapterKeys(id)
                .mapTo(HashSet()) { it.chapterNumber to it.language?.lowercase() }
            persistFetchedChapters(
                mangaId = id,
                manga = manga,
                chapters = chapters,
                knownKeys = knownKeys,
                baselineTs = existing?.addedAt ?: 0L,
                incrementalResult = null,
                nowMs = System.currentTimeMillis(),
            )
        }
        return id
    }

    /** Přepne již existující (např. dříve jen prohlíženou) mangu do knihovny.
     *  `stateChangedAt`/`writerId` předává jen sync pull s hodnotami vzdálené změny -
     *  lokální přidání nechává výchozí "teď a z tohoto zařízení". */
    suspend fun addExistingToLibrary(mangaId: String, stateChangedAt: Long = System.currentTimeMillis(), writerId: String = "") {
        val existing = mangaDao.getById(mangaId) ?: return
        mangaDao.upsert(
            existing.copy(
                inLibrary = true,
                addedAt = if (existing.addedAt == 0L) System.currentTimeMillis() else existing.addedAt,
                libraryStateChangedAt = stateChangedAt,
                libraryStateWriterId = writerId,
            )
        )
        runCatchingCancellable { com.haise.jiyu.widget.refreshAllWidgets(context) }
    }

    private suspend fun upsertMangaMetadata(manga: SManga, forceInLibrary: Boolean): String {
        val id = mangaId(manga.sourceId, manga.url)
        val existing = mangaDao.getById(id)
        if (existing != null) {
            // Preserve all user-set fields: malId, userRating, readerDirectionOverride,
            // autoDownload, excludeFromUpdates, readingStatus, addedAt, etc.
            mangaDao.upsert(
                existing.copy(
                    inLibrary = existing.inLibrary || forceInLibrary,
                    // Data z listingu bývají chudší než ta z detailu (chybí popis, autor, žánry...) -
                    // prázdná hodnota nesmí přepsat to, co už detail jednou dodal (viz refreshMangaDetails).
                    title = manga.title.ifBlank { existing.title },
                    coverUrl = manga.coverUrl ?: existing.coverUrl,
                    description = manga.description ?: existing.description.unlessJsonNull(),
                    status = manga.status ?: existing.status.unlessJsonNull(),
                    author = manga.author ?: existing.author.unlessJsonNull(),
                    artist = manga.artist ?: existing.artist.unlessJsonNull(),
                    genres = manga.genres.joinToString(",").ifBlank { existing.genres },
                    year = manga.year ?: existing.year,
                    // "MANGA" je jen výchozí hodnota SManga - nesmí zpětně přepsat konkrétnější typ (MANHWA...).
                    // contentTypeVerified = katalogově ověřená hodnota (verifyContentType) - tu nechce
                    // přepsat ani zdrojový per-title parse, oracle je autoritativnější.
                    contentType = if (existing.contentTypeVerified || manga.contentType.isBlank() || (manga.contentType == "MANGA" && existing.contentType != "MANGA")) existing.contentType else manga.contentType,
                    addedAt = if (forceInLibrary && existing.addedAt == 0L) System.currentTimeMillis() else existing.addedAt,
                    // Prechod do knihovny je zmena stavu - razitkuje se pro sync LWW.
                    // Uz v knihovne / dal mimo knihovnu = beze zmeny.
                    libraryStateChangedAt = if (!existing.inLibrary && forceInLibrary) System.currentTimeMillis() else existing.libraryStateChangedAt,
                    libraryStateWriterId = if (!existing.inLibrary && forceInLibrary) "" else existing.libraryStateWriterId,
                )
            )
        } else {
            mangaDao.upsert(
                MangaEntity(
                    id = id,
                    canonicalId = "ct-$id",
                    sourceId = manga.sourceId,
                    url = manga.url,
                    title = manga.title,
                    coverUrl = manga.coverUrl,
                    description = manga.description,
                    status = manga.status,
                    inLibrary = forceInLibrary,
                    author = manga.author,
                    artist = manga.artist,
                    genres = manga.genres.joinToString(","),
                    year = manga.year,
                    contentType = manga.contentType,
                    addedAt = if (forceInLibrary) System.currentTimeMillis() else 0L,
                    libraryStateChangedAt = if (forceInLibrary) System.currentTimeMillis() else 0L,
                )
            )
            db.canonicalTitleDao().insertIgnore(
                com.haise.jiyu.data.db.entity.CanonicalTitleEntity(
                    id = "ct-$id",
                    displayTitle = manga.title,
                    createdAt = System.currentTimeMillis(),
                )
            )
        }
        return id
    }

    /**
     * Hledá manga v knihovně se stejným (normalizovaným) názvem, ale JINÝM zdrojem -
     * uživatel na tohle přechodně narazí, když stejnou sérii najde na dvou webech.
     * Různé zdroje mívají odlišný počet přeložených kapitol / kvalitu překladu,
     * takže vracíme i countChapters pro každou shodu, aby šlo porovnat.
     */
    suspend fun findLibraryMatchesByTitle(title: String, excludeSourceId: String): List<DuplicateMatch> {
        val normalized = normalizeMangaTitle(title)
        if (normalized.isBlank()) return emptyList()
        val matches = getAllLibraryManga()
            .filter { it.sourceId != excludeSourceId && normalizeMangaTitle(it.title) == normalized }
        if (matches.isEmpty()) return emptyList()
        // Jeden batched count misto N+1 (countForManga volaneho zvlast pro kazdou shodu -
        // audit nalez), stejny GROUP BY vzor jako ChapterDao.observeChapterCounts().
        val counts = chapterDao.countForMangas(matches.map { it.id }).associateBy({ it.mangaId }, { it.count })
        return matches.map { entity ->
            DuplicateMatch(
                manga = entity,
                sourceName = sourceManager.getById(entity.sourceId)?.name ?: entity.sourceId,
                chapterCount = counts[entity.id] ?: 0,
            )
        }
    }

    /** Načte počet kapitol pro mangu, která JEŠTĚ NENÍ v knihovně (bez zápisu do DB) - pro porovnání při možné duplicitě. */
    suspend fun previewChapterCount(manga: SManga): Int {
        val source = sourceManager.getById(manga.sourceId) ?: return 0
        return try { source.getChapterList(manga).size } catch (_: Exception) { 0 }
    }

    // ── Kanonické tituly (JIYU-32/34) ────────────────────────────────────────

    /**
     * Všechny edice kanonické grupy titulu VČETNĚ jeho samotného. Titul bez
     * grupy (osobní canonical ct-<id> z backfillu, nebo prázdné) = jednoedicní.
     * Read-only pohled pro detail (JIYU-30/35) - sam o sobě nic nemění.
     */
    suspend fun getCanonicalEditions(mangaId: String): List<MangaEntity> {
        val manga = mangaDao.getById(mangaId) ?: return emptyList()
        if (manga.canonicalId.isBlank()) return listOf(manga)
        return mangaDao.getByCanonicalId(manga.canonicalId).ifEmpty { listOf(manga) }
    }

    /**
     * Sdruží zdrojové záznamy pod jeden kanonický titul. Nedestruktivní - záznamy
     * zůstávají se svými kapitolami/soubory/trackery, jen sdílejí canonicalId.
     * Atomické (jedna transakce); zvolený canonicalId je ten prvního člena, pokud
     * už grupu má (jinak se založí nový). Recovery = [ungroupFromCanonical].
     *
     * NIKDY nevolat automaticky - JIYU-34 zakazuje auto-merge; jen z potvrzeného
     * dry-run dialogu uživatele.
     */
    suspend fun groupIntoCanonical(mangaIds: List<String>, displayTitle: String): String {
        require(mangaIds.size >= 2) { "grupovat je potřeba aspoň 2 záznamy" }
        val canonicalDao = db.canonicalTitleDao()
        return db.withTransaction {
            val members = mangaDao.getByIds(mangaIds)
            require(members.size == mangaIds.size) { "některý záznam mezitím zmizel" }
            // Vzdy cerstvy grupovy canonical - jednoznacne oddeluje "osobni" canonicaly
            // (ct-<mangaId>) od grupovych, cimz je recovery v [ungroupFromCanonical] ciste.
            // Existujici grupa se rozsiri jen tehdy, kdyz nektery clen uz v ni je -
            // bez toho by opakovane grupovani podskupin vytvarelo vnorene zbytecne id.
            val memberCanonicals = members.map { it.canonicalId }.distinct()
            val target = memberCanonicals.firstOrNull { it.startsWith("ct-group-") }
                ?: "ct-group-${java.util.UUID.randomUUID()}"
            if (canonicalDao.getById(target) == null) {
                canonicalDao.insertIgnore(
                    com.haise.jiyu.data.db.entity.CanonicalTitleEntity(
                        id = target,
                        displayTitle = displayTitle,
                        createdAt = System.currentTimeMillis(),
                    )
                )
            } else {
                canonicalDao.rename(target, displayTitle)
            }
            canonicalDao.assignMangas(mangaIds, target)
            // uklidit osobni canonicaly, co po prerazeni zbyly bez clenu
            for (prev in memberCanonicals) {
                if (prev != target) canonicalDao.deleteIfUnused(prev)
            }
            target
        }
    }

    /**
     * Vyčlení záznam z kanonické grupy zpět k vlastnímu kanonickému titulu
     * `ct-<mangaId>` (recovery z JIYU-34 - grupování je plně vratné, protože nic
     * nemigruje mimo canonicalId). Nepoužitý grupový canonical se uklidí.
     */
    suspend fun ungroupFromCanonical(mangaId: String) {
        val canonicalDao = db.canonicalTitleDao()
        db.withTransaction {
            val manga = mangaDao.getById(mangaId) ?: return@withTransaction
            val previous = manga.canonicalId
            val own = "ct-$mangaId"
            if (canonicalDao.getById(own) == null) {
                canonicalDao.insertIgnore(
                    com.haise.jiyu.data.db.entity.CanonicalTitleEntity(
                        id = own,
                        displayTitle = manga.title,
                        createdAt = System.currentTimeMillis(),
                    )
                )
            }
            canonicalDao.assignManga(mangaId, own)
            if (previous.isNotBlank() && previous != own) canonicalDao.deleteIfUnused(previous)
        }
    }

    /**
     * Udržovací invariant: každý záznam mangy musí mít canonicalId a jemu odpovídající
     * řádek v canonical_title. Importní/legacy cesty, co canonicalId nevyplní, se tím
     * opraví - voláno při startu appky (levný no-op, když je vše konzistentní).
     */
    suspend fun repairCanonicalIntegrity() {
        db.withTransaction {
            db.openHelper.writableDatabase.execSQL("UPDATE manga SET canonicalId = 'ct-' || id WHERE canonicalId = ''")
            // osobni canonicaly ct-<mangaId>
            db.openHelper.writableDatabase.execSQL(
                "INSERT OR IGNORE INTO canonical_title (id, displayTitle, createdAt) " +
                    "SELECT 'ct-' || id, title, COALESCE(addedAt, 0) FROM manga " +
                    "WHERE NOT EXISTS (SELECT 1 FROM canonical_title WHERE canonical_title.id = 'ct-' || manga.id)"
            )
            // grupove canonicaly odkazene z manga, ktere v tabulce chybi - scenar restore
            // ze zalohy na cistem zarizeni (backup nese canonicalId, ale samotnou tabulku
            // ne; nazev grupy vezmeme od nejlepsiho clena).
            db.openHelper.writableDatabase.execSQL(
                "INSERT OR IGNORE INTO canonical_title (id, displayTitle, createdAt) " +
                    "SELECT canonicalId, MIN(title), MAX(COALESCE(addedAt, 0)) FROM manga " +
                    "WHERE canonicalId != '' AND canonicalId != 'ct-' || id " +
                    "AND NOT EXISTS (SELECT 1 FROM canonical_title WHERE canonical_title.id = manga.canonicalId) " +
                    "GROUP BY canonicalId"
            )
        }
    }

    suspend fun setMangaReaderDirection(mangaId: String, direction: String?) =
        mangaDao.setReaderDirection(mangaId, direction)

    suspend fun setAutoDownload(mangaId: String, enabled: Boolean) =
        mangaDao.setAutoDownload(mangaId, enabled)

    suspend fun setRating(mangaId: String, rating: Int?) =
        mangaDao.setRating(mangaId, rating)

    suspend fun setExcludeFromUpdates(mangaId: String, exclude: Boolean) =
        mangaDao.setExcludeFromUpdates(mangaId, exclude)

    suspend fun getMangaBySourceAndUrl(sourceId: String, url: String): MangaEntity? = mangaDao.getMangaBySourceAndUrl(sourceId, url)
    suspend fun upsertManga(manga: MangaEntity) = mangaDao.upsert(manga)

    suspend fun setMalId(mangaId: String, malId: Int?) = mangaDao.setMalId(mangaId, malId)
    suspend fun setMalScore(mangaId: String, score: Float?) = mangaDao.setMalScore(mangaId, score)
    suspend fun setMalStatus(mangaId: String, status: String?) = mangaDao.setMalStatus(mangaId, status)
    suspend fun setKitsuId(mangaId: String, kitsuId: String?) = mangaDao.setKitsuId(mangaId, kitsuId)
    suspend fun setKitsuScore(mangaId: String, score: Float?) = mangaDao.setKitsuScore(mangaId, score)
    suspend fun setMangaUpdatesId(mangaId: String, seriesId: Long?) = mangaDao.setMangaUpdatesId(mangaId, seriesId)
    suspend fun setComickHid(mangaId: String, hid: String?) = mangaDao.setComickHid(mangaId, hid)
    suspend fun findByComickHid(hid: String): MangaEntity? = mangaDao.findByComickHid(hid)
    suspend fun addMangaReadingTime(mangaId: String, deltaMs: Long) = mangaDao.addReadingTime(mangaId, deltaMs)
    /** Lokalni (UI/ostatni trackery) zapis statusu razitkuje "now" - Comick pull pak
     *  remote status aplikuje jen kdyz je entry.updatedAt novejsi (conflict resolution). */
    suspend fun setReadingStatus(mangaId: String, status: String?) =
        mangaDao.setReadingStatusAt(mangaId, status, System.currentTimeMillis())
    fun observeByReadingStatus(status: String): Flow<List<MangaEntity>> = mangaDao.observeByReadingStatus(status)
    /**
     * Odebrani z knihovny mangu ani kapitoly nemaze (jen inLibrary = false) - zaroven ale
     * resetuje stav cteni (precteno/pozice/cas), aby pripadne pozdejsi znovu-pridani te
     * same mangy (mangaId/chapterId jsou deterministicke ze zdroje+URL, viz mangaId()/
     * chapterId() nize) nezdedilo stary stav z doby pred odebranim - viz nahlaseny bug,
     * kdy cerstve pridany titul vypadal jako uz kompletne precteny.
     *
     * [announceToCloud] = false, kdyz odebrani neni rozhodnuti tohoto zarizeni (prislo z cloudu, nebo se jen
     * vyprazdnuje lokalni knihovna). Prevzate odebrani se jinak poslalo zpet s casem "ted" a prebilo novejsi
     * znovu-pridani z jineho zarizeni (audit DATA-03).
     */
    // db.withTransaction - 3 nezavisle zapisy bez ni mohly pri pádu appky uprostred nechat
    // nekonzistentni stav (napr. inLibrary=false, ale stary read progress nesmazany -
    // nahlaseno v auditu).
    suspend fun removeFromLibrary(
        mangaId: String,
        stateChangedAt: Long = System.currentTimeMillis(),
        writerId: String = "",
        announceToCloud: Boolean = true,
    ) {
        // Pro sync: cloud o odebrani zatim nevi, pri pristim pushi se z toho stane "nahrobek"
        // (in_library=false) - jinak by pull odebrany titul zase vratil (audit nalez JIYU-SEC-1).
        // Zapisuje se PRED databazi: kdyz appka spadne mezi tim, push titul, ktery je porad v knihovne,
        // z cekajicich jen vyradi. Opacne poradi by odebrani navzdy zatajilo.
        if (announceToCloud) settings.addPendingRemovedMangaId(mangaId)
        // Záměr mazání i odpojení cesty patří do JEDNÉ transakce. Po rollbacku
        // tak restart nemá co mazat. Samotné soubory se řeší až po commitu.
        val pending = db.withTransaction {
            val downloads = chapterDao.getAllForManga(mangaId).filter {
                it.downloadStatus == DownloadStatus.DOWNLOADED &&
                    !ChapterStorage.isProtectedLocalImport(context, it.sourceId, it.localPath)
            }
            val entries = downloads.mapNotNull { chapter ->
                chapter.localPath?.takeIf { it.isNotBlank() }?.let {
                    PendingDownloadCleanup(chapter.id, it, detached = true)
                }
            }
            if (entries.isNotEmpty()) chapterDao.journalCleanups(entries)
            mangaDao.setInLibrary(mangaId, false, stateChangedAt, writerId)
            mangaDao.resetReadProgress(mangaId)
            chapterDao.resetProgressForManga(mangaId)
            downloads.forEach { chapterDao.resetDownloadForChapter(it.id) }
            entries
        }
        pending.forEach { finishCleanup(it) }
        runCatchingCancellable { com.haise.jiyu.widget.refreshAllWidgets(context) }
    }

    /**
     * Znovu dotáhne kompletní detail mangy ze zdroje (popis, stav, autor, žánry,
     * typ obsahu, a u ComicK i demographic/translationCompleted/hasAnime/finalChapter)
     * a uloží ho - viz [MadaraSource.getMangaDetails], kde weby jako mangaread.org
     * hostí smíchaný obsah a uvádí přesný typ u každého titulu zvlášť.
     *
     * Dřív se jmenovala refreshContentType a ukládala jen contentType - zbytek dat
     * ze source.getMangaDetails() se tiše zahazoval, takže např. ComicK tituly
     * nikdy nezobrazily popis/stav/žánry ani po ručním refreshi.
     *
     * Volá se jen z ručního refreshe (Knihovna pull-to-refresh, refresh na detailu)
     * a jednorázově při prvním otevření detailu titulu, dokud nemá obohacená
     * metadata - viz MangaDetailViewModel.init), NE z [com.haise.jiyu.work.ChapterUpdateWorker] -
     * ten běží tiše na pozadí nad celou knihovnou a stahovat kvůli kosmetickým
     * detailům navíc denně by nebylo úměrné.
     */
    suspend fun refreshMangaDetails(mangaId: String, manga: SManga): Boolean {
        val source = sourceManager.getById(manga.sourceId) ?: return false
        val detail = try {
            // force = true: tohle je ruční obnovení (pull-to-refresh, refresh na detailu) - má ukázat čerstvá data.
            contentCache.getOrLoad("details", "${manga.sourceId}|${manga.url}", DETAILS_TTL_MS, DETAILS_MAX, force = true) {
                source.getMangaDetails(manga)
            }.withoutJsonNulls()
        } catch (_: Exception) { return false }
        // Razitko i kdyz se data nezmenila - backfill tak odlisi "nikdy zkouseno" od
        // "zkuseno a nic" a nepokousi se o neexistujici detail donekonecna.
        mangaDao.setDetailFetchedAt(mangaId, System.currentTimeMillis())
        val existing = mangaDao.getById(mangaId) ?: return false
        val updated = existing.copy(
            // Detail ma autoritativni nazev (ComicK z nej preferuje EN md_title - viz
            // ComicKSource.getMangaDetails) - timhle se do knihovny propasle i oprava
            // drive ulozenych titulu s japonskym nazvem.
            title = detail.title.ifBlank { existing.title },
            // unlessJsonNull i u uložené hodnoty: starší verze text "null" do databáze zapsaly.
            description = detail.description ?: existing.description.unlessJsonNull(),
            status = detail.status ?: existing.status.unlessJsonNull(),
            author = detail.author ?: existing.author.unlessJsonNull(),
            artist = detail.artist ?: existing.artist.unlessJsonNull(),
            genres = detail.genres.takeIf { it.isNotEmpty() }?.joinToString(",") ?: existing.genres,
            year = detail.year ?: existing.year,
            // Stejna pravidla jako v upsertMangaMetadata: source-default "MANGA" ani
            // per-title parse nesmi regresovat katalogove overeny typ (drive se tu
            // psal detail.contentType bez podminky - tak se napr. opravene MANHWA
            // vracelo na MANGA pri kazdem refresi detailu).
            contentType = if (existing.contentTypeVerified || detail.contentType.isBlank() || (detail.contentType == "MANGA" && existing.contentType != "MANGA")) existing.contentType else detail.contentType,
            demographic = detail.demographic ?: existing.demographic,
            translationCompleted = detail.translationCompleted ?: existing.translationCompleted,
            hasAnime = detail.hasAnime ?: existing.hasAnime,
            finalChapter = detail.finalChapter ?: existing.finalChapter,
            rating = detail.rating ?: existing.rating,
            followCount = detail.followCount ?: existing.followCount,
            rank = detail.rank ?: existing.rank,
            alternateTitles = detail.alternateTitles.takeIf { it.isNotEmpty() }?.let { serializeAltTitles(it) } ?: existing.alternateTitles,
        )
        // LibraryViewModel vola tohle pro kazdy titul v knihovne pri kazdem pull-to-refresh -
        // bez tehle podminky by to byl plny row-write (+ Room invalidace/Flow re-emit) pro
        // kazdy titul pri kazdem refreshi, i kdyz se ze zdroje nic nezmenilo.
        if (updated != existing) mangaDao.upsert(updated)
        verifyContentType(mangaId)
        return true
    }

    // ── Verifikace typu titulu ───────────────────────────────────────────────

    /**
     * Ověří `contentType` titulu proti autoritativním katalogům - zdrojová metadata
     * totiž systematicky lžou: většina parserů `SManga.contentType` neplní (spadne na
     * default "MANGA", takže novela/komiks se ukáže jako manga) a per-title pole "Type"
     * na webu kopíruje SEO kategorii webu, ne zemi původu díla (Vagabond hostovaný na
     * manhwa webu = "Type: Manhwa"; hlášený bug).
     *
     * Pořadí oraculů: ComicK (`country` = jp/kr/cn, široké pokrytí) → MangaUpdates
     * (`type` per série - jako jediný umí i "Novel"). ComicK "others"/neznámá země se
     * NIKDY nepoužívá jako důkaz pro MANGA - může to být cokoli (western comic, OEL).
     *
     * Volá se z [addToLibrary]/[openPreview] a z [refreshMangaDetails] (pull-to-refresh
     * postupně opraví celou knihovnu). Výsledek je lepit se na
     * [MangaEntity.contentTypeVerified]: katalogy odpověděly (i "nenašel") = flag, ať se
     * to při každém refreshi nezkouší znovu; selhaly-li oba dotazy sítí, flag NEZAPÍŠEME
     * a příští refresh to zkusí.
     */
    suspend fun verifyContentType(mangaId: String) {
        val manga = mangaDao.getById(mangaId) ?: return
        // Před kontrolou příznaku: dřívější záměna s jiným dílem stejného jména se tím opraví.
        val declared = contentTypeFromTitle(manga.title)
        if (declared != null && manga.contentType in CONTENT_TYPES_WORTH_VERIFYING) {
            if (!manga.contentTypeVerified || manga.contentType != declared) {
                mangaDao.markContentTypeResolved(mangaId, declared)
            }
            return
        }
        if (manga.contentTypeVerified) return
        // ComicK tituly uz maji typ per-titul z `country`; uniformni zdroje (novel /
        // western comic weby) jsou pro svuj typ autoritativni - oracle jim nema co rict.
        if (manga.sourceId == "comick" || manga.contentType !in CONTENT_TYPES_WORTH_VERIFYING) {
            mangaDao.markContentTypeResolved(mangaId, null)
            return
        }
        val comickResults = try {
            sourceManager.getById("comick")?.search(manga.title)
        } catch (_: Exception) { null }
        var answered = comickResults != null
        var resolved = comickResults?.let { resolveTypeFromComicK(manga, it) }
        if (resolved == null) {
            val muResults = try { mangaUpdatesRepository.searchManga(manga.title) } catch (_: Exception) { null }
            // MU pri chybe vraci tiche emptyList - "odpovedel" pozname jen z neprazdneho vysledku.
            if (!muResults.isNullOrEmpty()) answered = true
            for (tier in 0..2) {
                resolved = muResults.orEmpty().firstNotNullOfOrNull { it.toContentTypeIfMatches(manga, tier) }
                if (resolved != null) break
            }
        }
        if (!answered) return
        mangaDao.markContentTypeResolved(mangaId, resolved)
    }

    /**
     * Shoda nazvu s kandydatem z katalogu ve dvou tazich - presna normalizovana shoda
     * prednostne, pak token-subset. Katalog i zdroj casto pouzivaji jinou variantu
     * nazvu ("+99 Reinforced Wooden Stick" na zdroji vs ComicK "99 Reinforced Wood
     * Stick" + alt "+99 Wooden Stick" - podmnozina tokenu chyti pridanou/vyrazenou
     * pridomku). Falesna shoda (spin-off ma navic slovo, ale stejnou zemi puvodu) je
     * u TAGU neprujemna levne - proto subset jen zde, ne v relinku, kde by zamenil
     * serie.
     */
    private fun resolveTypeFromComicK(manga: MangaEntity, results: List<SManga>): String? {
        val targets = titleCandidates(manga)
        for (tier in 0..2) {
            for (r in results) {
                val names = (listOf(r.title) + r.alternateTitles).map(::normalizeMangaTitle)
                if (!anyNameMatches(names, targets, tier)) continue
                // "others"/neznama zeme = zadny nazor - zkusime dalsi vysledek z hledani.
                contentTypeFromOrigin(r.countryOfOrigin)?.let { return it }
            }
        }
        return null
    }

    /**
     * Tři úrovně shody názvu, od nejpřísnější: 0 = přesná normalizovaná shoda,
     * 1 = token-subset ("+99 wooden stick" ⊆ "99 reinforced wooden stick"),
     * 2 = squash (shoda po odstranění všech mezer - chytí zdroje se slepeným
     * pravopisem, comick.art má "+99 ReinforcedWooden Stick" vs ComicK
     * "... Wooden Stick"). Falešná shoda vyžaduje tituly lišící se JEN mezerami,
     * což je prakticky stejný titul - bezpečná poslední úroveň. Minimální délka
     * chrání před šumem krátkých názvů.
     */
    private fun anyNameMatches(names: List<String>, targets: Set<String>, tier: Int): Boolean =
        names.any { n ->
            n.isNotBlank() && when (tier) {
                0 -> n in targets
                1 -> targets.any { tokenSubsetMatch(n, it) }
                else -> targets.any { squashMatch(n, it) }
            }
        }

    private fun squashMatch(a: String, b: String): Boolean {
        val sa = a.replace(" ", "")
        return sa.length >= 5 && sa == b.replace(" ", "")
    }

    /** Podmnozina tokenu: "+99 wooden stick" ⊆ "99 reinforced wooden stick". Mensi strana
     *  musi mit >=2 tokeny - jednoslovny nazev by jinak "sedel" do pulky katalogu. */
    private fun tokenSubsetMatch(a: String, b: String): Boolean {
        val ta = a.split(' ').filterTo(LinkedHashSet()) { it.isNotBlank() }
        val tb = b.split(' ').filterTo(LinkedHashSet()) { it.isNotBlank() }
        val (smaller, bigger) = if (ta.size <= tb.size) ta to tb else tb to ta
        return smaller.size >= 2 && bigger.containsAll(smaller)
    }

    /** Kód země/jazyka původu z API katalogu → náš tag; vše mimo jp/kr/cn ekvivalentů
     *  = null (žádný názor, NE "MANGA" jako u ComicKSource.contentTypeFromCountry). */
    private fun contentTypeFromOrigin(origin: String?): String? = when (origin?.lowercase()) {
        "jp", "ja" -> "MANGA"
        "kr", "ko" -> "MANHWA"
        "cn", "zh", "zh-hk", "zh-tw" -> "MANHUA"
        else -> null
    }

    /** MangaUpdates `type` per serie ("Manga"/"Manhwa"/"Manhua"/"Novel") - ostatni
     * (OEL, Doujinshi, Artbook...) zamerne nemapujeme, nemaji jisty protijek. */
    private fun MuManga.toContentTypeIfMatches(manga: MangaEntity, tier: Int): String? {
        val names = (listOf(title) + alternateTitles).map(::normalizeMangaTitle)
        if (!anyNameMatches(names, titleCandidates(manga), tier)) return null
        return when (type) {
            "Manga"  -> "MANGA"
            "Manhwa" -> "MANHWA"
            "Manhua" -> "MANHUA"
            "Novel"  -> "NOVEL"
            else -> null
        }
    }

    /** Normalizovane nazvy entity (hlavni + alt titles) pro cross-katalog parovani. */
    private fun titleCandidates(manga: MangaEntity): Set<String> =
        (listOf(manga.title) + deserializeAltTitles(manga.alternateTitles))
            .mapTo(linkedSetOf()) { normalizeMangaTitle(it) }
            .apply { remove("") }

    /**
     * Dotáhne obálku z detailu mangy - pro zdroje, které ji nemají v rychlém výpisu
     * (Novelhall, Comics Kingdom, Dynasty Scans - viz komentáře u jejich `getPopular`/
     * `parseFeatures`), jen na detailní stránce jednoho titulu. Volá [SourceBrowseViewModel]
     * líně, jen pro karty, které se skutečně dostanou do viewportu Procházet (viz
     * `LaunchedEffect` v `BrowseMangaCard`) - ne pro celou stránku výsledků najednou.
     */
    suspend fun fetchCover(manga: SManga): String? {
        val source = sourceManager.getById(manga.sourceId) ?: return null
        return try {
            contentCache.getOrLoad("details", "${manga.sourceId}|${manga.url}", DETAILS_TTL_MS, DETAILS_MAX) {
                source.getMangaDetails(manga)
            }.coverUrl
        } catch (_: Exception) { null }
    }

    /**
     * Dotáhne celý detail titulu přes sdílenou "details" cache - bez DB zápisu.
     * Používají agregované Domů obrazovky (Novela/Komiks) k obohacení top položek
     * o žánry/status, které listingy zdrojů často nenesou.
     */
    suspend fun fetchDetails(manga: SManga): SManga? {
        val source = sourceManager.getById(manga.sourceId) ?: return null
        return try {
            contentCache.getOrLoad("details", "${manga.sourceId}|${manga.url}", DETAILS_TTL_MS, DETAILS_MAX) {
                source.getMangaDetails(manga)
            }
        } catch (_: Exception) { null }
    }

    /**
     * Vrací kapitoly, které jsou SKUTEČNĚ nové - tj. číslo kapitoly přesahující maximum
     * uložené před touto obnovou. Kapitoly vložené při zakladním naplnění (manga zatím
     * žádné nemá) nebo backfill/reupload čísel pod starým maximem se za nové nepočítají -
     * jinak by po přidání titulu s 20 kapitolami nebo po obnově baseline (selhaný první
     * fetch, obnovená záloha, změněná URL schéma) notifikace hlásila staré kapitoly jako
     * novinky (uživatelský požadavek: oznámení až od kapitoly 21).
     *
     * Nad číselné maximum se navíc klade druhá brána: `dateUpload` musí být PO přidání
     * titulu do knihovny (`addedAt`, grace 1 den kvůli denní přesnosti dat na zdrojích).
     * Kapitola vydaná v roce 2023 tak nemůže být "nová" pro titul přidaný dnes, i když
     * číselně maximum přesáhne - nekompletní prvotní seznam (stránkovaný/přerušený fetch),
     * přečíslování kapitol na zdroji nebo relink na archivnější zdroj by jinak hlásily
     * desítky starých kapitol jako novinky (nahlášeno uživatelem). `dateUpload == 0`
     * (zdroj datum neudává) a `addedAt == 0` (staré řádky) nechají jen číselné pravidlo -
     * kromě hromadného doplnění archivu, viz [isArchiveBackfill].
     *
     * Stejnou logiku zapisujeme i do `discoveredAt`: řádky nad maximem = teď, baseline/
     * backfill = addedAt mangy, takže záložka Novinky (`c.discoveredAt > m.addedAt`)
     * je taky neukazuje jako nové.
     */
    suspend fun refreshChapters(mangaId: String, manga: SManga): List<ChapterEntity> =
        refreshChaptersInternal(mangaId, manga, nowMs = System.currentTimeMillis(), forceFullScan = false)

    internal suspend fun refreshChaptersInternal(
        mangaId: String,
        manga: SManga,
        nowMs: Long = System.currentTimeMillis(),
        forceFullScan: Boolean = false,
    ): List<ChapterEntity> {
        val source = sourceManager.getById(manga.sourceId) ?: return emptyList()
        val mangaEntity = mangaDao.getById(mangaId)
        val baselineTs = mangaEntity?.addedAt ?: 0L

        // JIYU-109/116: zdroje implementující IncrementalChapterSource (ComicK) dostanou
        // známé lokální kapitoly + uložený watermark + případný comickHid, aby nemusely
        // při každém refreshi stránkovat celý archiv. JIYU-112 detekce novinek (množina
        // dvojic číslo+jazyk) zůstává beze změny napříč oběma cestami.
        val knownKeys: HashSet<Pair<Float, String?>>
        val chapters: List<SChapter>
        val incrementalResult: com.haise.jiyu.source.IncrementalChapterResult?
        if (source is com.haise.jiyu.source.IncrementalChapterSource) {
            val hostMeta = chapterDao.getHostChapterMeta(mangaId)
            knownKeys = hostMeta.mapTo(HashSet()) { it.chapterNumber to it.language?.lowercase() }
            val knownByUrl = HashMap<String, Float>(hostMeta.size)
            for (row in hostMeta) {
                knownByUrl[row.url] = row.chapterNumber
            }
            val savedState = chapterDao.getChapterFeedState(mangaId)
            val watermark = savedState?.let {
                com.haise.jiyu.source.ChapterFeedWatermark(
                    lastFullScanAt = it.lastFullScanAt,
                    lastRemoteTotal = it.lastRemoteTotal,
                    lastRemoteTopChapter = it.lastRemoteTopChapter,
                    lastRemotePage1Fingerprint = it.lastRemotePage1Fingerprint,
                )
            }
            val result = source.getChapterListIncremental(
                manga = manga,
                context = com.haise.jiyu.source.IncrementalChapterContext(
                    knownChaptersByUrl = knownByUrl,
                    watermark = watermark,
                    knownRemoteId = if (manga.sourceId == "comick") mangaEntity?.comickHid else null,
                    nowMs = nowMs,
                    forceFullScan = forceFullScan,
                ),
            )
            incrementalResult = result
            chapters = result.chapters
        } else {
            // JIYU-112: detekce novinek podle mnoziny znamych dvojic (cislo, jazyk), ne jen
            // maximalniho cisla. Scanlatori obcas doplni mezeru (143 az po 144) nebo vydaji
            // novou jazykovou variantu znameho cisla - oboji je pro uzivatele skutecne novy
            // obsah, zatimco reupload stejne dvojice novinka neni. Maximum samo o sobe by
            // mezery pod nim navzdy umlcelo.
            knownKeys = chapterDao.getChapterKeys(mangaId)
                .mapTo(HashSet()) { it.chapterNumber to it.language?.lowercase() }
            incrementalResult = null
            chapters = source.getChapterList(manga)
        }
        return persistFetchedChapters(
            mangaId = mangaId,
            manga = manga,
            chapters = chapters,
            knownKeys = knownKeys,
            baselineTs = baselineTs,
            incrementalResult = incrementalResult,
            nowMs = nowMs,
        )
    }

    private suspend fun persistFetchedChapters(
        mangaId: String,
        manga: SManga,
        chapters: List<SChapter>,
        knownKeys: HashSet<Pair<Float, String?>>,
        baselineTs: Long,
        incrementalResult: com.haise.jiyu.source.IncrementalChapterResult?,
        nowMs: Long,
    ): List<ChapterEntity> {
        val hadRows = knownKeys.isNotEmpty()
        // discoveredAt se pouziva jen pri SKUTECNEM prvnim vlozeni radku (insertNewOnly nize
        // duplicity ignoruje) - proto staci jedno "ted" pro celou davku, ne per-kapitola cas.
        val now = nowMs
        val undatedUnknown = chapters.count {
            it.dateUpload == 0L && (it.chapterNumber to it.language?.lowercase()) !in knownKeys
        }
        val archiveBackfill = hadRows && isArchiveBackfill(undatedUnknown, knownKeys.size)
        val entities = chapters.map { chapter ->
            val key = chapter.chapterNumber to chapter.language?.lowercase()
            val isNew = hadRows && key !in knownKeys && !(archiveBackfill && chapter.dateUpload == 0L)
            ChapterEntity(
                id = chapterId(chapter),
                mangaId = mangaId,
                sourceId = chapter.sourceId,
                url = chapter.url,
                name = chapter.name,
                chapterNumber = chapter.chapterNumber,
                dateUpload = chapter.dateUpload,
                scanlationGroup = chapter.scanlationGroup,
                volume = chapter.volume,
                language = chapter.language,
                groupsJson = serializeChapterGroups(chapter.groups),
                discoveredAt = if (isNew) now else baselineTs,
            )
        }
        // Zdroj změnil schéma URL kapitol (nebo je uložené kapitoly z importu zálohy měly jinou
        // podobu URL): všechny by se vložily jako nové a staré řádky by zůstaly i se stavem čtení.
        // Přemapují se podle čísla kapitoly. Agregátory (víc skupin/jazyků na jedno číslo)
        // i částečný inkrementální výsledek (early-exit / nedokončený scan) se přeskakují -
        // u částečného seznamu by starší kapitoly vypadaly falešně jako osiřelé.
        val isPartialIncremental = incrementalResult != null &&
            (incrementalResult.mode == com.haise.jiyu.source.ChapterFetchMode.INCREMENTAL_EARLY_EXIT || !incrementalResult.isComplete)
        val migratedIds = if (manga.sourceId in AGGREGATOR_SOURCE_IDS || isPartialIncremental) emptySet() else migrateOrphanedChapters(mangaId, chapters)
        val toInsert = entities.filter { it.id !in migratedIds }
        val rowIds = chapterDao.insertNewOnly(toInsert)
        // insertNewOnly existujici radky ignoruje, takze se jazyk musi doplnit zvlast -
        // bez backfillu by stare agregatorske radky mely language NULL naveky a
        // preferEnglishChapters by je nikdy nechytl.
        if (chapters.any { it.language != null }) {
            val existingLangs = chapterDao.getLanguagesForManga(mangaId).associate { it.id to it.language }
            val langUpdates = entities
                .filter { it.id in existingLangs && existingLangs[it.id] != it.language }
                .map { ChapterLanguageUpdate(it.id, it.language) }
            if (langUpdates.isNotEmpty()) chapterDao.updateLanguages(langUpdates)
        }
        // Razitko uspesneho refresh i watermark az PO dokonceni vsech DB zapisu - driv se
        // psalo rovnou po fetchi, takze crash/selhani insertu zanechalo falesnou cerstvost.
        // I prazdny vysledek je platna odpoved (titul bez kapitol se nesmi backfillovat
        // donekonecna), ale watermark se u podezrele prazdne odpovedi/timeoutu neaktualizuje.
        incrementalResult?.updatedWatermark?.let { wm ->
            chapterDao.upsertChapterFeedState(
                com.haise.jiyu.data.db.entity.ChapterFeedStateEntity(
                    mangaId = mangaId,
                    lastFullScanAt = wm.lastFullScanAt,
                    lastRemoteTotal = wm.lastRemoteTotal,
                    lastRemoteTopChapter = wm.lastRemoteTopChapter,
                    lastRemotePage1Fingerprint = wm.lastRemotePage1Fingerprint,
                )
            )
        }
        mangaDao.setChapterRefreshAt(mangaId, nowMs)
        // Zadne zname dvojice = zakladni naplneni (zadne kapitoly ulozene nebyly) - nic
        // se nehlasi jako nove ani pri vlozeni 200 kapitol; jinak jen dosud nezname
        // dvojice (cislo, jazyk), ktere navic vydal zdroj AZ PO pridani titulu
        // (viz doc - 2023 archiv neni novinka). Dvojicova detekce pokryva i mezery
        // doplnene pod maximalnim cislem a nove jazykove varianty (JIYU-112).
        if (!hadRows) return emptyList()
        return toInsert.filterIndexed { index, _ -> rowIds[index] != -1L }
            .filter { (it.chapterNumber to it.language?.lowercase()) !in knownKeys }
            .filter { if (it.dateUpload == 0L) !archiveBackfill else it.dateUpload >= baselineTs - NEW_CHAPTER_UPLOAD_GRACE_MS }
    }

    /**
     * Vrací id kapitol (nová id), které se přemapovaly ze starých řádků. Migruje se jen při silné shodě -
     * aspoň [MIN_ORPHAN_MIGRATION] kapitol a polovina osiřelých - jinak jde o běžný rozdíl (jedna kapitola
     * smazaná a jiná přidaná) a nic se nepřepojuje.
     */
    private suspend fun migrateOrphanedChapters(mangaId: String, chapters: List<SChapter>): Set<String> {
        val existing = chapterDao.getAllForManga(mangaId)
        if (existing.isEmpty()) return emptySet()
        val fetchedIds = chapters.mapTo(HashSet()) { chapterId(it) }
        val existingIds = existing.mapTo(HashSet()) { it.id }
        val orphans = existing.filter { it.id !in fetchedIds && !it.isFallbackSource }
        val fresh = chapters.filter { chapterId(it) !in existingIds }
        if (orphans.isEmpty() || fresh.isEmpty()) return emptySet()
        val plan = planChapterMigration(orphans, fresh)
        if (plan.relink.size < maxOf(MIN_ORPHAN_MIGRATION, orphans.size / 2)) return emptySet()
        db.withTransaction { applyChapterRelink(plan.relink) }
        return plan.relink.mapTo(HashSet()) { (_, new) -> chapterId(new) }
    }

    /**
     * Zkusí najít titul znovu NA STEJNÉM zdroji podle názvu, když jeho uložená URL přestala
     * fungovat (web se přestavěl, titul samotný pořád existuje) - viz [findBestTitleMatch]/
     * [planChapterMigration]. Nikdy nemění [MangaEntity.id] (stabilní identita napříč appkou -
     * skutečný SQL ForeignKey z MangaCategoryEntity na ni nemá ON UPDATE CASCADE), jen
     * url/detaily. Volá se jen jako fallback z MangaDetailViewModel.refreshChapters() po
     * selhání běžného obnovení, nikdy pro zdroj ComicK (metadatový katalog, nemá vlastní
     * "web" k opravě).
     *
     * Vrací true, pokud se povedlo najít a přemapovat.
     */
    suspend fun recoverMangaLink(mangaId: String): Boolean {
        val existing = mangaDao.getById(mangaId) ?: return false
        if (existing.sourceId == "comick") return false
        val source = sourceManager.getById(existing.sourceId) ?: return false

        val candidates = try {
            source.search(existing.title)
        } catch (_: Exception) {
            return false
        }
        val match = findBestTitleMatch(candidates, existing.title) ?: return false
        if (match.url == existing.url) return false

        val newChapters = try {
            source.getChapterList(match)
        } catch (_: Exception) {
            emptyList()
        }
        if (newChapters.isEmpty()) return false

        val oldChapters = chapterDao.getAllForManga(mangaId)
        val plan = planChapterMigration(oldChapters, newChapters)
        if (plan.relink.isEmpty() && plan.newOnly.isEmpty()) return false

        // Cela prestavba (relink + vlozeni novych kapitol + aktualizace mangy) v JEDNE
        // transakci - drive bezelo jako rada nezavislych zapisu, takze pad/preruseni uprostred
        // (napr. appka zabita na pozadi) nechal mangu napul premigrovanou (nektere kapitoly
        // uz relinknute na nove id, jine porad na starem).
        db.withTransaction {
            applyChapterRelink(plan.relink)
            if (plan.newOnly.isNotEmpty()) {
                val now = System.currentTimeMillis()
                // Stejna baseline pravidla jako refreshChapters: jen dosud nezname dvojice
                // (cislo, jazyk) jsou novinky (JIYU-112 - mezera doplnena pod maximem je
                // novinka taky), zbytek je obsah, ktery uzivatel vlastne "mel" - recovery
                // nesmi zaplavit Novinky celym archivem nove URL. Fallback radky do klicu
                // nepocitat (stejny duvod jako u getMaxChapterNumber).
                val knownKeys = oldChapters.filter { !it.isFallbackSource }
                    .mapTo(HashSet()) { it.chapterNumber to it.language?.lowercase() }
                val entities = plan.newOnly.map { chapter ->
                    ChapterEntity(
                        id = chapterId(chapter),
                        mangaId = mangaId,
                        sourceId = chapter.sourceId,
                        url = chapter.url,
                        name = chapter.name,
                        chapterNumber = chapter.chapterNumber,
                        dateUpload = chapter.dateUpload,
                        scanlationGroup = chapter.scanlationGroup,
                        volume = chapter.volume,
                        language = chapter.language,
                        groupsJson = serializeChapterGroups(chapter.groups),
                        discoveredAt = if (knownKeys.isNotEmpty() && (chapter.chapterNumber to chapter.language?.lowercase()) !in knownKeys) now else existing.addedAt,
                    )
                }
                chapterDao.insertNewOnly(entities)
            }

            // Cilene UPDATE tri sloupcu, ne upsert celeho snapshotu `existing` (cteneho pred sitovymi
            // volanimi): plny upsert vracel stare lastReadChapterId po relinkLastReadChapter
            // nahore a prepisoval i vse, co uzivatel mezitim zmenil (progres, inLibrary,
            // hodnoceni, MAL id) - audit nalez JIYU-DB-1.
            mangaDao.relinkManga(id = mangaId, url = match.url, title = match.title, coverUrl = match.coverUrl)
            chapterDao.deleteChapterFeedState(mangaId)
        }
        return true
    }

    /**
     * Cross-source varianta [recoverMangaLink] pro případ, že ZDROJ samotný umřel (seiznutá
     * doména, zaniklý web - tehdy same-source recovery nemá kde hledat). Volá ji detail UI s
     * uživatelem vybraným kandidátem z [com.haise.jiyu.source.CrossSourceSearch] - nikdy se
     * nespouští automaticky bez potvrzení, protože "stejný název na jiném webu" je slabší
     * důkaz identity než přesměrování na stejném webu.
     *
     * Pravidla:
     * - [MangaEntity.id] se nemění (stejný důvod jako u [recoverMangaLink] - stabilní identita).
     * - Kapitoly se párují podle čísla přes [planChapterMigration] a přemapují včetně sourceId;
     *   čtecí stav, stažené soubory, překlady a historie se zachovají (viz [applyChapterRelink]).
     * - Fallback kapitoly (`isFallbackSource` - naučené náhrady z ComicK resolveru) se do
     *   přemapování NEzařazují: mohly by nést id cílového zdroje a relink by narazil na PK
     *   kolizi. Zůstávají jako samostatné řádky; číselná shoda s novým seznamem se prostě
     *   přeskočí.
     * - Kolize s existující entou: pokud na `newSourceId + target.url` už ukazuje JINÁ manga
     *   (typicky duplicitně přidaný titul), relink se odmítne - sjednocení dvou knihovních
     *   řádků řeší detektor duplicit, ne tahle cesta.
     */
    suspend fun relinkMangaToSource(mangaId: String, target: SManga, newChapters: List<SChapter>): Boolean {
        val existing = mangaDao.getById(mangaId) ?: return false
        if (existing.sourceId == target.sourceId) return false
        if (newChapters.isEmpty()) return false
        val clash = mangaDao.getMangaBySourceAndUrl(target.sourceId, target.url)
        if (clash != null && clash.id != mangaId) return false

        val allChapters = chapterDao.getAllForManga(mangaId)
        val takenIds = allChapters.filter { it.isFallbackSource }.mapTo(HashSet()) { it.id }
        val nonFallback = allChapters.filter { !it.isFallbackSource }
        val plan = planChapterMigration(nonFallback, newChapters)
        if (plan.relink.isEmpty() && plan.newOnly.isEmpty()) return false
        db.withTransaction {
            // Nové id obsazené fallback kapitolou = ta kapitola na cílovém zdroji už existuje;
            // relink by narazil na PK kolizi a shodil celou transakci. Taková dvojice se prostě
            // přeskočí - fallback řádek titul reprezentuje už teď.
            applyChapterRelink(plan.relink.filter { (_, n) -> chapterId(n) !in takenIds })
            if (plan.newOnly.isNotEmpty()) {
                val now = System.currentTimeMillis()
                // Stejna baseline pravidla jako refreshChapters: cilovy archiv je obsah,
                // ktery uzivatel "mel" - jen dosud nezname dvojice (cislo, jazyk) jsou
                // novinky pro Novinky (JIYU-112, discoveredAt > addedAt).
                val knownKeys = nonFallback
                    .mapTo(HashSet()) { it.chapterNumber to it.language?.lowercase() }
                val entities = plan.newOnly.map { chapter ->
                    ChapterEntity(
                        id = chapterId(chapter),
                        mangaId = mangaId,
                        sourceId = chapter.sourceId,
                        url = chapter.url,
                        name = chapter.name,
                        chapterNumber = chapter.chapterNumber,
                        dateUpload = chapter.dateUpload,
                        scanlationGroup = chapter.scanlationGroup,
                        volume = chapter.volume,
                        language = chapter.language,
                        groupsJson = serializeChapterGroups(chapter.groups),
                        discoveredAt = if (knownKeys.isNotEmpty() && (chapter.chapterNumber to chapter.language?.lowercase()) !in knownKeys) now else existing.addedAt,
                    )
                }
                chapterDao.insertNewOnly(entities)
            }
            mangaDao.relinkMangaSource(id = mangaId, sourceId = target.sourceId, url = target.url, title = target.title, coverUrl = target.coverUrl)
            chapterDao.deleteChapterFeedState(mangaId)
        }
        return true
    }

    /**
     * Přemapuje uložené kapitoly na nové id/URL (viz [planChapterMigration]) a přenese všechny
     * tabulky, které na kapitolu ukazují jen řetězcem. Musí běžet v transakci volajícího.
     */
    private suspend fun applyChapterRelink(relink: List<Pair<ChapterEntity, SChapter>>) {
        relink.forEach { (old, new) ->
            val newId = chapterId(new)
            chapterDao.relink(
                oldId = old.id,
                newId = newId,
                newSourceId = new.sourceId,
                newUrl = new.url,
                newName = new.name,
                dateUpload = new.dateUpload,
                scanlationGroup = new.scanlationGroup,
                volume = new.volume,
                language = new.language,
                groupsJson = serializeChapterGroups(new.groups),
            )
            // relink() meni ChapterEntity.id - vsechny dalsi tabulky, ktere na kapitolu
            // ukazuji jen obycejnym string sloupcem/predponou (zadny FK/cascade), by na
            // stare id ukazovaly do prazdna (viz jednotlive relinkChapter/relinkXxx doc
            // komentare - audit nalez "relink sirotí lastReadChapterId/fallbackChapterId/
            // read_history/translated_*").
            manualTranslationDao.relinkChapter(oldChapterId = old.id, newChapterId = newId)
            mangaDao.relinkLastReadChapter(oldChapterId = old.id, newChapterId = newId)
            chapterDao.relinkFallbackChapterId(oldChapterId = old.id, newChapterId = newId)
            readHistoryDao.relinkChapter(oldChapterId = old.id, newChapterId = newId)
            translatedPageDao.relinkChapter(oldChapterId = old.id, newChapterId = newId)
            translatedNovelDao.relinkChapter(oldChapterId = old.id, newChapterId = newId)
        }
    }

    suspend fun getChapterPages(
        sourceId: String,
        chapterUrl: String,
        mangaUrl: String,
        force: Boolean = false,
    ): List<com.haise.jiyu.source.Page> {
        val source = sourceManager.getById(sourceId) ?: return emptyList()
        val chapter = SChapter(sourceId, mangaUrl, chapterUrl, "", 0f, 0L)
        // Souběžná volání (čtečka, předstahování další kapitoly, překladové preloady, stahování) sdílí jedno načtení.
        // Vrací se KOPIE - `Page.imageUrl` je měnitelné a volající ho může doplnit (viz MangaSource.getImageUrl).
        return contentCache.getOrLoad("pages", "$sourceId|$chapterUrl", PAGES_TTL_MS, PAGES_MAX, force) {
            val pages = source.getPageList(chapter)
            // Díry v číslování souborů (upload skupiny stránku nikdy neměl - CDN 404)
            // se zkusí doplnit z jiného zdroje. Nikdy nehází a pod vlastním timeoutem;
            // když nenajde ověřeného donora, vrátí původní seznam beze změny.
            pageGapFiller.fillIfGapped(source, chapterUrl, mangaUrl, pages, retryFailed = force)
        }.map { it.copy() }
    }

    /**
     * Lazy `Page.url` → skutečná URL obrázku přes `MangaSource.getImageUrl`.
     * Zdroje s líným resolvováním (MangaHome chapterfun, FanFox, EHentai...)
     * vracejí v `Page.url` neobrazovou virtuální adresu; pro ostatní zdroje je
     * to no-op (default implementace vrací `page.url`). Volá se vždy až v okamžiku
     * stahování - viz LazyPageFetcher / ChapterDownloadWorker.
     *
     * Výsledek se memoizuje na [RESOLVE_TTL_MS] pod klíčem `sourceId|virtuální URL` -
     * pro lazy zdroje je resolve samostatný HTTP request (chapterfun fetch + unpack),
     * takže souběžný prefetch + display path + retry jinak platily 2-3 resolve requesty
     * za jednu stránku. Resolve obsahuje jen URL (žádný stav se nemění), takže krátká
     * TTL nekazí přesnost a chrání před zastaralými podpisovými tokeny.
     */
    suspend fun resolvePageImageUrl(sourceId: String, page: com.haise.jiyu.source.Page): String {
        // `Page.url` může už nést jiyu_lazy marker - u stránek vložených gap fillem
        // je to sourceId+index DONORA (jiného zdroje). Resolve musí jít přes jeho
        // getImageUrl - zdroj hostitelské kapitoly by cizí virtuální URL nerozklíčoval.
        val marked = com.haise.jiyu.util.LazyPageUrl.decodeFragment(
            runCatching { android.net.Uri.parse(page.url).fragment }.getOrNull(),
        )
        val effectiveSourceId = marked?.first ?: sourceId
        val effectivePage = if (marked != null) {
            com.haise.jiyu.source.Page(index = marked.second, url = page.url.substringBefore('#'), imageUrl = page.imageUrl)
        } else {
            page
        }
        val source = sourceManager.getById(effectiveSourceId) ?: return effectivePage.url
        return contentCache.getOrLoad("resolve", "$effectiveSourceId|${effectivePage.url}", RESOLVE_TTL_MS, RESOLVE_MAX) {
            source.getImageUrl(effectivePage)
        }
    }

    suspend fun getChapterComments(sourceId: String, chapterUrl: String): List<com.haise.jiyu.source.comments.ChapterComment> {
        val source = sourceManager.getById(sourceId) ?: return emptyList()
        return source.getChapterComments(SChapter(sourceId, "", chapterUrl, "", 0f, 0L))
    }

    suspend fun sourceSupportsChapterComments(sourceId: String): Boolean =
        sourceManager.getById(sourceId)?.supportsChapterComments ?: false

    /**
     * Domovska URL zdroje pro dany [sourceId] - pouziva se jako `Referer` hlavicka pri
     * stahovani obrazku stranek (viz ReaderViewModel.pageReferer). Rada webu ma
     * hotlink-protection na obrazkovem CDN (kontroluje, ze Referer sedi na jejich vlastni
     * domenu) - bez tehle hlavicky appka dosud stahovala obrazky stranek uplne bez
     * Refereru, coz se u takovych zdroju projevovalo jako cerne/nenactene stranky.
     */
    // Bez suspend - jen map lookup; ctecka ho potrebuje synchronne pred zapisem
    // _pages, jinak prvni nacteni stranek nove kapitoly leti se STARYM refererem
    // a hotlink CDN vrati 403 (audit #28).
    fun sourceHomepage(sourceId: String): String? = sourceManager.getByIdSync(sourceId)?.homepageUrl

    // Zámek pokrývá i mezeru mezi kontrolou řádku a I/O. Worker před
    // zápisem souborů přechází do DOWNLOADING, takže se s mazáním nepředběhne.
    private val downloadLocks = Array(64) { Mutex() }
    private fun downloadLock(id: String) = downloadLocks[id.hashCode().and(Int.MAX_VALUE) % downloadLocks.size]

    suspend fun setDownloadStatus(chapterEntityId: String, status: DownloadStatus) =
        downloadLock(chapterEntityId).withLock {
            if (status == DownloadStatus.QUEUED || status == DownloadStatus.DOWNLOADING) {
                db.withTransaction {
                    chapterDao.cancelCleanup(chapterEntityId)
                    chapterDao.setDownloadStatus(chapterEntityId, status)
                }
            } else chapterDao.setDownloadStatus(chapterEntityId, status)
        }

    suspend fun markDownloaded(chapterEntityId: String, localPath: String, pageCount: Int) =
        downloadLock(chapterEntityId).withLock {
            db.withTransaction {
                chapterDao.cancelCleanup(chapterEntityId)
                chapterDao.markDownloaded(chapterEntityId, DownloadStatus.DOWNLOADED, localPath, pageCount)
            }
        }

    /** Jediná cesta pro správce, nastavení i automatické mazání. Vrací false při chybě úložiště. */
    suspend fun deleteDownloadedChapters(chapters: List<ChapterEntity>, automatic: Boolean = false): Boolean {
        val requested = chapters.associateBy { it.id }
        val pending = db.withTransaction {
            val entries = mutableListOf<PendingDownloadCleanup>()
            for (chapter in getChaptersByIds(requested.keys.toList())) {
                val snapshot = requested.getValue(chapter.id)
                if (chapter.downloadStatus != snapshot.downloadStatus || chapter.localPath != snapshot.localPath) continue
                if (chapter.downloadStatus != DownloadStatus.DOWNLOADED && chapter.downloadStatus != DownloadStatus.ERROR) continue
                if (automatic && (!chapter.read || chapter.downloadStatus != DownloadStatus.DOWNLOADED)) continue
                if (ChapterStorage.isProtectedLocalImport(context, chapter.sourceId, chapter.localPath)) continue
                val path = chapter.localPath
                if (path.isNullOrBlank()) {
                    chapterDao.resetDownloadForChapter(chapter.id)
                } else {
                    val previous = if (automatic) chapterDao.pendingCleanup(chapter.id) else null
                    // Automatická úloha nesmí oslabit dřívější ruční požadavek.
                    entries += previous ?: PendingDownloadCleanup(chapter.id, path, automatic = automatic)
                }
            }
            if (entries.isNotEmpty()) chapterDao.journalCleanups(entries)
            entries
        }
        var success = true
        for (entry in pending) if (finishCleanup(entry) == CleanupResult.FAILED) success = false
        return success
    }

    private enum class CleanupResult { DELETED, SKIPPED, FAILED }

    /** Po restartu zopakuje jen stále platné žádosti. Chyby SAF zůstanou v žurnálu. */
    suspend fun reconcilePendingDownloadCleanups(): Int =
        chapterDao.pendingCleanups().count { finishCleanup(it) == CleanupResult.DELETED }

    private suspend fun finishCleanup(entry: PendingDownloadCleanup): CleanupResult = withContext(Dispatchers.IO) {
        val id = entry.chapterId
        downloadLock(id).withLock {
            if (chapterDao.pendingCleanup(id) != entry) return@withLock CleanupResult.SKIPPED
            val chapter = chapterDao.getById(id)
            val stillCurrent = if (entry.detached) {
                chapter == null || (chapter.downloadStatus == DownloadStatus.NOT_DOWNLOADED && chapter.localPath == null)
            } else {
                chapter != null && chapter.localPath == entry.path &&
                    (chapter.downloadStatus == DownloadStatus.DOWNLOADED || chapter.downloadStatus == DownloadStatus.ERROR)
            }
            if (!stillCurrent || (entry.automatic && (chapter?.read != true || !settings.autoDeleteRead.first())) ||
                ChapterStorage.isProtectedLocalImport(context, chapter?.sourceId.orEmpty(), entry.path) ||
                chapterDao.hasOtherDownloadOwner(id, entry.path)
            ) {
                db.withTransaction {
                    if (chapterDao.pendingCleanup(id) == entry) chapterDao.cancelCleanup(id)
                }
                return@withLock CleanupResult.SKIPPED
            }
            if (!ChapterStorage.deleteRecursively(context, entry.path)) return@withLock CleanupResult.FAILED
            db.withTransaction {
                if (chapterDao.pendingCleanup(id) != entry) return@withTransaction
                val current = chapterDao.getById(id)
                if (!entry.detached && current?.localPath == entry.path && current.downloadStatus == chapter?.downloadStatus) {
                    chapterDao.resetDownloadForChapter(id)
                }
                chapterDao.cancelCleanup(id)
            }
            CleanupResult.DELETED
        }
    }

    suspend fun setVerifiedPageCount(chapterEntityId: String, count: Int, isFallback: Boolean, fallbackChapterId: String? = null) =
        chapterDao.setVerifiedPageCount(chapterEntityId, count, isFallback, fallbackChapterId)

    suspend fun updateReadProgress(chapterEntityId: String, read: Boolean, lastPageRead: Int, lastReadAt: Long = 0L, pageCount: Int = 0) =
        chapterDao.updateProgress(chapterEntityId, read, lastPageRead, lastReadAt, pageCount)

    /** Přilinkuje "metadatovou" kapitolu na reálnou resolved kapitolu - viz
     *  [ChapterDao.setFallbackTarget] a SourceResolverViewModel.selectCandidate. */
    suspend fun setChapterFallbackTarget(chapterEntityId: String, targetChapterId: String?) =
        chapterDao.setFallbackTarget(chapterEntityId, targetChapterId)

    /** Zapíše/zruší zapamatovaný reálný zdroj ComicK titulu - viz [MangaEntity.resolvedMangaId]. */
    suspend fun setResolvedManga(mangaId: String, resolvedMangaId: String?) =
        mangaDao.setResolvedManga(mangaId, resolvedMangaId)

    // ── Cache resoluce (source_resolution) ──────────────────────────────────
    // Uzivatelsky pozadavek: vyresena volba zdroje se pamatuje par dni a znovu se
    // nehleda, dokud ComicK neeviduje novou kapitolu. Drzi i seznam kandidatu pro
    // prepinac zdroju v ctecce - viz SourceResolutionEntity.

    suspend fun getSourceResolution(comickMangaId: String) =
        db.sourceResolutionDao().get(comickMangaId)

    suspend fun upsertSourceResolution(entity: com.haise.jiyu.data.db.entity.SourceResolutionEntity) =
        db.sourceResolutionDao().upsert(entity)

    /**
     * ComicK (agregovaný) rodič právě čtené kapitoly - pro přepínač zdrojů v čtečce.
     * Cesty vazby: čtená kapitola PATŘÍ ComicK entitě (katalogová kapitola), je cílem
     * fallback linku nějaké ComicK kapitoly (selectCandidate), nebo patří mangovi, na
     * který ComicK titul trvale ukazuje přes resolvedMangaId / který se kdy nalinkoval.
     */
    suspend fun comickParentForResolvedChapter(chapterEntityId: String): MangaEntity? {
        val chapter = chapterDao.getById(chapterEntityId) ?: return null
        if (chapter.sourceId == "comick") return mangaDao.getById(chapter.mangaId)
        chapterDao.findComickParentsOf(chapterEntityId)
            .firstOrNull()?.mangaId
            ?.let { mangaDao.getById(it) }
            ?.let { return it }
        for (manga in mangaDao.findByResolvedSource(chapter.mangaId)) {
            if (manga.inLibrary) return manga
        }
        chapterDao.findComickMangasLinkedToResolved(chapter.mangaId)
            .firstOrNull()
            ?.let { mangaDao.getById(it) }
            ?.let { return it }
        return null
    }

    /** Propaguje postup z reálné čtené kapitoly na kapitoly, které na ni přesměrovávají
     *  (ComicK metadatová kapitola) - viz [ChapterDao.propagateProgressToFallbackParents].
     *  Vraci Comick push cile nalezenych katalogovych rodicu - reader je preda
     *  TrackerSyncCoordinatoru pri dokonceni kapitoly (remote progress push). */
    suspend fun propagateReadProgressToLinkedChapters(
        chapterEntityId: String,
        read: Boolean,
        lastPageRead: Int,
        lastReadAt: Long,
        pageCount: Int,
    ): List<ComickProgressTarget> = db.withTransaction {
        // Link + propagace + updateLastRead jsou jeden logicky zapis - bez transakce
        // mohl kill uprostred otočky zanechat fallback linky zapsane, ale
        // lastReadChapterId stare (audit #16).
        val targets = linkFallbackParentsForResolved(chapterEntityId, lastReadAt)
        chapterDao.propagateProgressToFallbackParents(chapterEntityId, read, lastPageRead, lastReadAt, pageCount)
        targets
    }

    /**
     * Čtená kapitola může patřit reálnému zdroji, na který nějaký ComicK titul trvale
     * odkazuje ([MangaEntity.resolvedMangaId]) - typicky když čteš dál přes "další kapitola"
     * přímo v resolved zdroji a ComicK kapitola pro tohle číslo ještě fallback link nemá
     * (vzniká jen při explicitním resolvování v SourceResolverViewModel.selectCandidate).
     * Bez doplnění linku by [ChapterDao.propagateProgressToFallbackParents] na ni nesáhl,
     * "přečteno" by se na ComicK titulu neprojevilo a "Pokračovat ve čtení" by zůstalo
     * viset na poslední ručně resolvované kapitole, i když uživatel četl o deset kapitol dál.
     */
    private suspend fun linkFallbackParentsForResolved(chapterEntityId: String, lastReadAt: Long): List<ComickProgressTarget> {
        val chapter = chapterDao.getById(chapterEntityId) ?: return emptyList()
        if (chapter.sourceId == "comick") return emptyList() // katalog sám není reálný zdroj
        val targets = LinkedHashMap<String, ComickProgressTarget>()
        val lastReadUpdated = HashSet<String>()
        // Spolecna cast pro vsechny cesty nalezeni ComicK rodice: podle cisla
        // kapitoly najde rodicovske radky, nalinkuje je na resolved kapitolu a
        // prepise lastReadChapterId na EN-oteviratelny radek.
        suspend fun linkParentManga(comickManga: com.haise.jiyu.data.db.entity.MangaEntity) {
            val parents = chapterDao.findByMangaAndNumber(comickManga.id, chapter.chapterNumber)
            if (parents.isEmpty()) return
            // ComicK eviduje jednu logickou kapitolu viceradkové (skupina/jazyk) a dotaz
            // neni razeny - parents.first() muze byt ne-EN radek, ktery EN filtr v
            // continueChapter skryje; "Pokracovat" by pak pres fallback minByOrNull
            // spadlo na kapitolu 1. lastReadChapterId (a remote push hid) proto mirí
            // na radku, ktery se skutecne resolvoval, resp. prvni EN-oteviratelnou.
            val primary = parents.firstOrNull { it.fallbackChapterId == chapterEntityId && it.isEnglishChapter() }
                ?: parents.firstOrNull { it.isEnglishChapter() }
                ?: parents.first()
            for (parent in parents) {
                if (parent.fallbackChapterId != chapterEntityId) {
                    chapterDao.setFallbackTarget(parent.id, chapterEntityId)
                }
            }
            // "Pokračovat" na ComicK titulu má ukazovat na poslední čtenou kapitolu,
            // ne na tu, co byla naposledy ručně resolvována.
            mangaDao.updateLastReadChapterAndTime(comickManga.id, primary.id, lastReadAt)
            lastReadUpdated += comickManga.id
            comickManga.comickHid?.let { hid ->
                targets.putIfAbsent(hid, comickPushTarget(hid, primary))
            }
        }
        for (comickManga in mangaDao.findByResolvedSource(chapter.mangaId)) {
            linkParentManga(comickManga)
        }
        // Rodice nalinkovani na TUTO resolved mangu pres kteroukoli JINOU svoji
        // kapitolu (resolvedMangaId nebylo zapsano nebo ukazuje na jiny zdroj) -
        // cteni dopredu na kapitolu, ktera sama nikdy neprosla resolverem
        // (hlaseno: preskoceni z kap.0 na kap.8 - knihovna pak ukazovala 0).
        for (parentMangaId in chapterDao.findComickMangasLinkedToResolved(chapter.mangaId)) {
            if (parentMangaId in lastReadUpdated) continue
            val parentManga = mangaDao.getById(parentMangaId) ?: continue
            if (!parentManga.inLibrary) continue
            linkParentManga(parentManga)
        }
        // Rodice, co na tuto kapitolu uz fallback link maji (selectCandidate u comick
        // titulu bez resolvedMangaId, nebo manualni zdrojovy sweep) - autoritativni
        // vazba i tam, kde resolvedMangaId lookup vyse nic nenasel. Bez zapisu
        // lastReadChapterId by "Pokracovat" na nich zustalo viset na stare kapitole.
        for ((parentMangaId, parentChapters) in chapterDao.findComickParentsOf(chapterEntityId).groupBy { it.mangaId }) {
            val parentManga = mangaDao.getById(parentMangaId) ?: continue
            if (!parentManga.inLibrary) continue
            val primary = parentChapters.firstOrNull { it.isEnglishChapter() } ?: parentChapters.first()
            if (lastReadUpdated.add(parentMangaId)) {
                mangaDao.updateLastReadChapterAndTime(parentMangaId, primary.id, lastReadAt)
            }
            parentManga.comickHid?.let { hid ->
                targets.putIfAbsent(hid, comickPushTarget(hid, primary))
            }
        }
        return targets.values.toList()
    }

    private fun comickPushTarget(mangaHid: String, comickChapter: ChapterEntity) = ComickProgressTarget(
        mangaHid = mangaHid,
        chapterNumber = comickChapter.chapterNumber,
        chapterHid = comickChapter.url
            .removePrefix(com.haise.jiyu.data.tracking.COMICK_CHAPTER_URL_PREFIX)
            .takeIf { it != comickChapter.url },
    )

    /** Batched varianta [updateReadProgress] pro import historie ze zálohy (viz
     * TachiyomiBackupImporter) - jedno UPDATE místo jednoho volání na kapitolu.
     * Dávkuje po 400, aby nenarazila na SQLite strop na počet parametrů (999). */
    suspend fun markChaptersRead(chapterIds: List<String>) {
        chapterIds.chunked(400).forEach { chunk -> chapterDao.markReadByIds(chunk) }
    }

    /** Opak [markChaptersRead] - vrátí i pozici čtení (stejně jako dřívější `updateReadProgress(read = false)`). */
    suspend fun markChaptersUnread(chapterIds: List<String>) {
        chapterIds.chunked(400).forEach { chunk -> chapterDao.markUnreadByIds(chunk) }
    }

    suspend fun updateScrollOffset(chapterEntityId: String, offset: Int, lastReadAt: Long) =
        chapterDao.updateScrollOffset(chapterEntityId, offset, lastReadAt)

    suspend fun updateLastReadChapter(mangaId: String, chapterId: String) =
        mangaDao.updateLastReadChapterAndTime(mangaId, chapterId, System.currentTimeMillis())

    /**
     * Zapise "naposledy otevrena kapitola" uz pri OTEVRENI ctecky, ne az pri prvnim
     * otoceni stranky (to teprve vyvola PageProgressEvent). Bez toho preskoceni na
     * jinou kapitolu + okamzity odchod nechal "Pokracovat" trvale ukazovat na
     * predchozi kapitolu - snapshotFlow v UI hlasi jen ZMENY stranky, pristavaci
     * stranka event nevyvola (hlaseno: skok z kap.0 na kap.5 a domu stale ukazovalo 0).
     * Meni jen lastReadChapterId (+ propagace na ComicK rodice); lastPageRead ani
     * stav "precteno" se nezapisuje - ty pise az skutecne strankovani.
     */
    suspend fun recordChapterOpened(chapterEntityId: String, mangaId: String) {
        val now = System.currentTimeMillis()
        mangaDao.updateLastReadChapterAndTime(mangaId, chapterEntityId, now)
        linkFallbackParentsForResolved(chapterEntityId, now)
    }

    /**
     * Self-heal starych zapisu: [MangaEntity.lastReadChapterId] ukazuje na radek,
     * ktery EN filtr ted skryva (zapis z doby pred EN preferenci - ne-EN varianta
     * cisla, viz linkFallbackParentsForResolved). Zobrazovaci cesty (detail
     * "Pokracovat", karta knihovny pres JOIN) by ho nenasly/zobrazily spatne cislo.
     * Namapovat na EN-oteviratelny radek TEHOZ cisla; ostatni pripady (radek
     * chybi uplne, cislo 0 - nededuplikovatelne) nechat byt.
     */
    suspend fun healLastReadChapter(mangaId: String) {
        val manga = mangaDao.getById(mangaId) ?: return
        val lastId = manga.lastReadChapterId ?: return
        val stored = chapterDao.getById(lastId) ?: return
        if (stored.isEnglishChapter() || stored.chapterNumber == 0f) return
        val enSibling = chapterDao.findByMangaAndNumber(mangaId, stored.chapterNumber)
            .firstOrNull { it.isEnglishChapter() } ?: return
        mangaDao.updateLastReadChapterAndTime(mangaId, enSibling.id, manga.lastReadAt)
    }

    suspend fun getChapter(chapterEntityId: String) = chapterDao.getById(chapterEntityId)
    suspend fun getManga(mangaId: String) = mangaDao.getById(mangaId)

    suspend fun getMangasByIds(ids: List<String>) = if (ids.isEmpty()) emptyList() else mangaDao.getByIds(ids)

    // ── Categories ───────────────────────────────────────────────────────────

    fun observeCategories(): Flow<List<CategoryEntity>> = categoryDao.observeAll()
    fun observeCategoryIdsForManga(mangaId: String) = categoryDao.observeCategoryIdsForManga(mangaId)
    suspend fun createCategory(category: CategoryEntity) = categoryDao.upsert(category)
    suspend fun deleteCategory(category: CategoryEntity) = categoryDao.delete(category)
    suspend fun addMangaToCategory(mangaId: String, categoryId: String) =
        categoryDao.addMangaToCategory(MangaCategoryEntity(mangaId, categoryId))
    suspend fun upsertAllMangaCategories(pairs: List<Pair<String, String>>) =
        categoryDao.addAllMangaToCategories(pairs.map { (mId, cId) -> MangaCategoryEntity(mId, cId) })
    suspend fun removeMangaFromCategory(mangaId: String, categoryId: String) =
        categoryDao.removeMangaFromCategory(mangaId, categoryId)

    // ── Vlastní zdroje (Madara) ──────────────────────────────────────────────

    fun observeCustomSources(): Flow<List<CustomSourceEntity>> = customSourceDao.observeAll()
    suspend fun addCustomSource(
        name: String,
        baseUrl: String,
        listItemSelector: String? = null,
        titleLinkSelector: String? = null,
        descriptionSelector: String? = null,
        statusSelector: String? = null,
        chapterListSelector: String? = null,
        pageImageSelector: String? = null,
        contentType: String = "MANGA",
        language: String = "en",
        nsfw: Boolean = false,
    ) {
        // Validace uz pri ulozeni - poskozena nebo lokalni/privatni adresa (SRC-14) se
        // odmitne hned misto padu pri pozdejsim scrapingu nebo self-SSRF na LAN/loopback.
        val validUrl = com.haise.jiyu.util.CustomSourceUrlValidator.requireValid(baseUrl)
        // Stejná adresa podruhé = úprava existujícího zdroje (nový nesmí vzniknout jako duplicita
        // se stejným katalogem a jiným id, na které by ukazovaly jen některé tituly).
        val normalized = validUrl.trimEnd('/').lowercase()
        val existing = customSourceDao.getAllOnce()
            .firstOrNull { it.baseUrl.trim().trimEnd('/').lowercase() == normalized }
        customSourceDao.upsert(
            (existing ?: CustomSourceEntity(name = name, baseUrl = validUrl)).copy(
                name = name,
                baseUrl = validUrl,
                listItemSelector = listItemSelector,
                titleLinkSelector = titleLinkSelector,
                descriptionSelector = descriptionSelector,
                statusSelector = statusSelector,
                chapterListSelector = chapterListSelector,
                pageImageSelector = pageImageSelector,
                contentType = contentType,
                language = language.ifBlank { "en" },
                nsfw = nsfw,
            )
        )
    }
    suspend fun deleteCustomSource(source: CustomSourceEntity) = customSourceDao.delete(source)
    suspend fun getAllCustomSourcesOnce(): List<CustomSourceEntity> = customSourceDao.getAllOnce()
    /** Zachová původní id (na rozdíl od addCustomSource) - potřeba pro obnovu zálohy; neplatné/lokální URL filtruje (SRC-14). */
    suspend fun upsertAllCustomSources(sources: List<CustomSourceEntity>) {
        val valid = sources.filter { com.haise.jiyu.util.CustomSourceUrlValidator.isAllowed(it.baseUrl) }
        if (valid.isNotEmpty()) customSourceDao.upsertAll(valid)
    }

    // ── Visual page bookmarks (Room v62) ──────────────────────────────────────

    fun observeBookmarksForManga(mangaId: String): Flow<List<com.haise.jiyu.data.db.entity.PageBookmarkEntity>> =
        db.pageBookmarkDao().observeByManga(mangaId)

    fun observeAllBookmarks(): Flow<List<com.haise.jiyu.data.db.entity.PageBookmarkEntity>> =
        db.pageBookmarkDao().observeAll()

    fun observeBookmarkForPage(chapterId: String, pageIndex: Int): Flow<com.haise.jiyu.data.db.entity.PageBookmarkEntity?> =
        db.pageBookmarkDao().observeForChapterPage(chapterId, pageIndex)

    /** Toggles a bookmark for `(chapterId, pageIndex)`; returns `true` when added, `false` when removed. */
    suspend fun togglePageBookmark(
        mangaId: String,
        chapterId: String,
        chapterName: String,
        pageIndex: Int,
        pageUrl: String,
        note: String = "",
    ): Boolean {
        val dao = db.pageBookmarkDao()
        val existing = dao.getForChapterPage(chapterId, pageIndex)
        return if (existing != null) {
            dao.deleteById(existing.id)
            false
        } else {
            dao.upsert(
                com.haise.jiyu.data.db.entity.PageBookmarkEntity(
                    mangaId = mangaId,
                    chapterId = chapterId,
                    chapterName = chapterName,
                    pageIndex = pageIndex,
                    pageUrl = pageUrl,
                    note = note,
                    createdAt = System.currentTimeMillis(),
                ),
            )
            true
        }
    }

    suspend fun deleteBookmark(id: Long) = db.pageBookmarkDao().deleteById(id)

    // ── Cross-source manga migration ──────────────────────────────────────────

    /**
     * Migrates a manga from [oldMangaId] to [target] on another source while preserving
     * full user state inside a single Room transaction: favorites, status, rating, reading
     * time, trackers, read chapters, `lastPageRead`, `read_history`, categories, Wave 3
     * `page_bookmarks`, private note, user tags, and translation glossary entries.
     */
    suspend fun migrateManga(
        oldMangaId: String,
        target: SManga,
        markBelowMaxRead: Boolean = true,
        removeOldFromLibrary: Boolean = true,
        prefetchedChapters: List<SChapter>? = null,
    ): Result<MangaMigrationResult> = runCatchingCancellable {
        val oldManga = mangaDao.getById(oldMangaId) ?: error("Original manga not found")
        val targetSource = sourceManager.getById(target.sourceId) ?: error("Target source unavailable")
        val detailedTarget = runCatchingCancellable { targetSource.getMangaDetails(target) }.getOrDefault(target)
        val remoteChapters = prefetchedChapters?.takeIf { it.isNotEmpty() }
            ?: targetSource.getChapterList(detailedTarget)
        if (remoteChapters.isEmpty()) error("Target source returned no chapters")

        val newMangaId = mangaId(target.sourceId, detailedTarget.url.ifBlank { target.url })
        if (newMangaId == oldMangaId) error("Target manga is identical to the current entry")
        val now = System.currentTimeMillis()

        db.withTransaction {
            val oldChapters = chapterDao.getAllForManga(oldMangaId)
            val oldHistory = readHistoryDao.getAll().filter { it.mangaId == oldMangaId }
            val oldCategoryIds = categoryDao.getCategoryIdsForManga(oldMangaId)
            val oldBookmarks = db.pageBookmarkDao().observeByManga(oldMangaId).first()
            val oldNote = db.mangaNoteDao().observeForManga(oldMangaId).first()
            val oldTags = db.mangaTagDao().observeForManga(oldMangaId).first()
            val oldGlossary = db.glossaryDao().observeForManga(oldMangaId).first()
            val existingNewManga = mangaDao.getById(newMangaId)
            val existingNewChaptersById = chapterDao.getAllForManga(newMangaId).associateBy { it.id }

            val mergedAddedAt = listOfNotNull(
                oldManga.addedAt.takeIf { it > 0L },
                existingNewManga?.addedAt?.takeIf { it > 0L },
            ).minOrNull() ?: now

            val oldByNumber = oldChapters
                .filter { it.chapterNumber >= 0f }
                .groupBy { chapterMatchKey(it.chapterNumber) }
            val oldByTitle = oldChapters.groupBy { it.name.trim().lowercase() }
            val maxOldReadNumber = oldChapters
                .filter { it.read && it.chapterNumber >= 0f }
                .maxOfOrNull { it.chapterNumber }

            var matchedChapters = 0
            val chapterIdMap = mutableMapOf<String, String>()
            var lastReadChapterId: String? = existingNewManga?.lastReadChapterId
            var lastReadAt = maxOf(oldManga.lastReadAt, existingNewManga?.lastReadAt ?: 0L)

            val newChapterEntities = remoteChapters.map { ch ->
                val chId = chapterId(ch)
                val existing = existingNewChaptersById[chId]
                val matchedOld = (if (ch.chapterNumber >= 0f) {
                    oldByNumber[chapterMatchKey(ch.chapterNumber)]?.maxByOrNull {
                        (if (it.read) 1000L else 0L) + it.lastReadAt
                    }
                } else null) ?: oldByTitle[ch.name.trim().lowercase()]?.maxByOrNull {
                    (if (it.read) 1000L else 0L) + it.lastReadAt
                }

                if (matchedOld != null) {
                    matchedChapters++
                    chapterIdMap[matchedOld.id] = chId
                }

                val markReadByRange = markBelowMaxRead &&
                    maxOldReadNumber != null &&
                    ch.chapterNumber >= 0f &&
                    ch.chapterNumber <= maxOldReadNumber
                val mergedRead = (existing?.read == true) || (matchedOld?.read == true) || markReadByRange
                val mergedLastPage = maxOf(existing?.lastPageRead ?: 0, matchedOld?.lastPageRead ?: 0)
                val mergedLastReadAt = maxOf(existing?.lastReadAt ?: 0L, matchedOld?.lastReadAt ?: 0L)
                val mergedProgressAt = maxOf(
                    existing?.progressUpdatedAt ?: 0L,
                    matchedOld?.progressUpdatedAt ?: 0L,
                    if (markReadByRange) now else 0L,
                )

                if (oldManga.lastReadChapterId != null && matchedOld?.id == oldManga.lastReadChapterId) {
                    lastReadChapterId = chId
                    lastReadAt = maxOf(lastReadAt, matchedOld.lastReadAt)
                }

                existing?.copy(
                    name = ch.name,
                    chapterNumber = ch.chapterNumber,
                    dateUpload = ch.dateUpload,
                    read = mergedRead,
                    lastPageRead = mergedLastPage,
                    lastReadAt = mergedLastReadAt,
                    progressUpdatedAt = mergedProgressAt,
                    scanlationGroup = ch.scanlationGroup ?: existing.scanlationGroup,
                    volume = ch.volume ?: existing.volume,
                    language = ch.language ?: existing.language,
                ) ?: ChapterEntity(
                    id = chId,
                    mangaId = newMangaId,
                    sourceId = ch.sourceId,
                    url = ch.url,
                    name = ch.name,
                    chapterNumber = ch.chapterNumber,
                    dateUpload = ch.dateUpload,
                    read = mergedRead,
                    lastPageRead = mergedLastPage,
                    lastReadAt = mergedLastReadAt,
                    progressUpdatedAt = mergedProgressAt,
                    scanlationGroup = ch.scanlationGroup,
                    volume = ch.volume,
                    language = ch.language,
                    discoveredAt = now,
                )
            }

            val baseNewManga = existingNewManga ?: MangaEntity(
                id = newMangaId,
                sourceId = target.sourceId,
                url = detailedTarget.url.ifBlank { target.url },
                title = detailedTarget.title.ifBlank { oldManga.title },
                coverUrl = detailedTarget.coverUrl ?: oldManga.coverUrl,
                description = detailedTarget.description ?: oldManga.description,
                status = detailedTarget.status ?: oldManga.status,
                contentType = detailedTarget.contentType.ifBlank { oldManga.contentType },
                addedAt = mergedAddedAt,
            )

            mangaDao.upsert(
                baseNewManga.copy(
                    title = detailedTarget.title.ifBlank { baseNewManga.title },
                    coverUrl = detailedTarget.coverUrl ?: baseNewManga.coverUrl ?: oldManga.coverUrl,
                    description = detailedTarget.description ?: baseNewManga.description ?: oldManga.description,
                    status = detailedTarget.status ?: baseNewManga.status ?: oldManga.status,
                    inLibrary = true,
                    libraryStateChangedAt = now,
                    libraryStateWriterId = "",
                    addedAt = mergedAddedAt,
                    isFavorite = oldManga.isFavorite || baseNewManga.isFavorite,
                    readingStatus = oldManga.readingStatus ?: baseNewManga.readingStatus,
                    userRating = oldManga.userRating ?: baseNewManga.userRating,
                    readingTimeMs = oldManga.readingTimeMs + baseNewManga.readingTimeMs,
                    readerDirectionOverride = oldManga.readerDirectionOverride ?: baseNewManga.readerDirectionOverride,
                    malId = oldManga.malId ?: baseNewManga.malId,
                    malScore = oldManga.malScore ?: baseNewManga.malScore,
                    malStatus = oldManga.malStatus ?: baseNewManga.malStatus,
                    kitsuId = oldManga.kitsuId ?: baseNewManga.kitsuId,
                    kitsuScore = oldManga.kitsuScore ?: baseNewManga.kitsuScore,
                    comickHid = oldManga.comickHid ?: baseNewManga.comickHid,
                    mangaUpdatesId = oldManga.mangaUpdatesId ?: baseNewManga.mangaUpdatesId,
                    translationContextNote = oldManga.translationContextNote ?: baseNewManga.translationContextNote,
                    lastReadChapterId = lastReadChapterId,
                    lastReadAt = lastReadAt,
                    lastUpdated = now,
                    lastChapterRefreshAt = now,
                )
            )
            chapterDao.upsertAll(newChapterEntities)

            // Copy categories
            if (oldCategoryIds.isNotEmpty()) {
                categoryDao.addAllMangaToCategories(
                    oldCategoryIds.map { catId ->
                        com.haise.jiyu.data.db.entity.MangaCategoryEntity(
                            mangaId = newMangaId,
                            categoryId = catId,
                        )
                    }
                )
            }

            // Copy read history (remapped to matched target chapter IDs where possible)
            val existingNewHistoryKeys = readHistoryDao.getAll()
                .filter { it.mangaId == newMangaId }
                .mapTo(HashSet()) { "${it.chapterId}|${it.readAt}" }
            oldHistory.forEach { entry ->
                val mappedChapterId = chapterIdMap[entry.chapterId] ?: entry.chapterId
                if (existingNewHistoryKeys.add("$mappedChapterId|${entry.readAt}")) {
                    readHistoryDao.record(
                        entry.copy(
                            id = 0L,
                            mangaId = newMangaId,
                            chapterId = mappedChapterId,
                            mangaTitle = detailedTarget.title.ifBlank { entry.mangaTitle },
                            coverUrl = detailedTarget.coverUrl ?: entry.coverUrl,
                        )
                    )
                }
            }

            // Copy Wave 3 visual page bookmarks
            val bookmarkDao = db.pageBookmarkDao()
            var migratedBookmarks = 0
            oldBookmarks.forEach { bm ->
                val mappedChapterId = chapterIdMap[bm.chapterId] ?: return@forEach
                if (bookmarkDao.getForChapterPage(mappedChapterId, bm.pageIndex) == null) {
                    bookmarkDao.upsert(
                        bm.copy(
                            id = 0L,
                            mangaId = newMangaId,
                            chapterId = mappedChapterId,
                        )
                    )
                    migratedBookmarks++
                }
            }

            // Copy private manga note if target doesn't already have one
            if (oldNote != null && oldNote.content.isNotBlank()) {
                val existingNote = db.mangaNoteDao().observeForManga(newMangaId).first()
                if (existingNote == null || existingNote.content.isBlank()) {
                    db.mangaNoteDao().upsert(oldNote.copy(mangaId = newMangaId))
                }
            }

            // Copy user tags
            if (oldTags.isNotEmpty()) {
                db.mangaTagDao().insertAll(oldTags.map { it.copy(mangaId = newMangaId) })
            }

            // Copy translation glossary entries
            val existingGlossaryTerms = db.glossaryDao().observeForManga(newMangaId).first()
                .mapTo(HashSet()) { "${it.targetLanguage}|${it.sourceTerm.lowercase()}" }
            var migratedGlossaryCount = 0
            val newGlossary = oldGlossary.filter { entry ->
                existingGlossaryTerms.add("${entry.targetLanguage}|${entry.sourceTerm.lowercase()}")
            }.map { entry ->
                migratedGlossaryCount++
                entry.copy(
                    id = "$newMangaId::${entry.targetLanguage}::${entry.sourceTerm.lowercase()}",
                    mangaId = newMangaId,
                )
            }
            if (newGlossary.isNotEmpty()) {
                db.glossaryDao().upsertAll(newGlossary)
            }

            if (removeOldFromLibrary) {
                mangaDao.upsert(
                    oldManga.copy(
                        inLibrary = false,
                        libraryStateChangedAt = now,
                        libraryStateWriterId = "",
                    )
                )
            }

            MangaMigrationResult(
                newMangaId = newMangaId,
                matchedChapters = matchedChapters,
                migratedBookmarks = migratedBookmarks,
                migratedCategories = oldCategoryIds.size,
                migratedGlossaryCount = migratedGlossaryCount,
            )
        }
    }

    /**
     * Resolves an allowlisted `https://` deep link target into a Room `mangaId`,
     * reusing any existing row or creating a minimal stub populated from the source.
     */
    suspend fun ensureMangaFromWebLink(target: com.haise.jiyu.ui.navigation.WebDeepLinkTarget): String? {
        val id = mangaId(target.sourceId, target.canonicalUrl)
        mangaDao.getById(id)?.let { return it.id }
        val source = sourceManager.getById(target.sourceId) ?: return null
        val stub = SManga(
            sourceId = target.sourceId,
            url = target.canonicalUrl,
            title = target.fallbackTitle,
            coverUrl = null,
        )
        val details = runCatchingCancellable { source.getMangaDetails(stub) }.getOrDefault(stub)
        mangaDao.upsert(
            MangaEntity(
                id = id,
                sourceId = target.sourceId,
                url = target.canonicalUrl,
                title = details.title.ifBlank { target.fallbackTitle },
                coverUrl = details.coverUrl,
                description = details.description,
                status = details.status,
                contentType = details.contentType,
                inLibrary = false,
                addedAt = System.currentTimeMillis(),
            )
        )
        return id
    }

    // ── Related manga (MangaDex) ──────────────────────────────────────────────

    suspend fun getRelatedManga(mangaId: String): List<SManga> {
        val mdMangaId = mangaId.substringAfterLast("/")
        return mangaDexSource.getRelatedManga(mdMangaId)
    }

    // ── Utils ─────────────────────────────────────────────────────────────────

    private companion object {
        /** Nejmenší počet spárovaných kapitol, aby se osiřelé řádky přemapovaly - viz [migrateOrphanedChapters]. */
        const val MIN_ORPHAN_MIGRATION = 3
        /** Tolerance brány "vydáno až po přidání" v [refreshChapters] - zdroje udávají
         * `dateUpload` s denní přesností (půlnoc), takže kapitola vydaná tentýž den, kdy
         * uživatel titul přidal, nesmí gatem propadnout. 2023 archiv tohle nikdy neprojde. */
        const val NEW_CHAPTER_UPLOAD_GRACE_MS = 24L * 60 * 60 * 1000

    }

    fun mangaId(sourceId: String, url: String) = "$sourceId::$url"
    fun chapterId(chapter: SChapter) = "${chapter.sourceId}::${chapter.url}"
}

/** Od kolika kapitol bez data najednou jde o doplnění archivu bez ohledu na velikost seznamu. */
private const val ARCHIVE_BACKFILL_ALWAYS = 100

/** Pod tímhle počtem jde vždycky o novinky - čerstvý titul s jednou kapitolou klidně vydá tři další. */
private const val ARCHIVE_BACKFILL_MIN = 10

/**
 * Přibylo najednou tolik kapitol bez data vydání, že to není nové vydání, ale doplněný archiv (zdroj
 * dřív vracel jen první stránku seznamu)? Bez téhle brány by se celý archiv ohlásil jako novinky a
 * tituly s automatickým stahováním by ho začaly stahovat.
 */
internal fun isArchiveBackfill(undatedUnknown: Int, known: Int): Boolean =
    undatedUnknown > ARCHIVE_BACKFILL_ALWAYS || (undatedUnknown >= ARCHIVE_BACKFILL_MIN && undatedUnknown > known)

/** JSON pole [{"name":...,"slug":...}] pro uložení SChapter.groups do ChapterEntity.groupsJson. */
internal fun serializeChapterGroups(groups: List<SGroup>): String? =
    groups.takeIf { it.isNotEmpty() }?.let { list ->
        // put(String, Object) s null hodnotou klic ODEBERE misto zapisu JSON null
        // (org.json.JSONObject chovani) - proto explicitni JSONObject.NULL misto it.slug.
        JSONArray(list.map { JSONObject().apply { put("name", it.name); put("slug", it.slug ?: JSONObject.NULL) } }).toString()
    }

/** JSON pole řetězců pro uložení SManga.alternateTitles do MangaEntity.alternateTitles. */
internal fun serializeAltTitles(titles: List<String>): String =
    JSONArray(titles).toString()

/** Protějšek [serializeAltTitles] - přečte `MangaEntity.alternateTitles` zpátky do seznamu. */
internal fun deserializeAltTitles(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
    } catch (_: Exception) {
        emptyList()
    }
}

/** Protějšek [serializeChapterGroups] - přečte `ChapterEntity.groupsJson` zpátky do [SGroup] seznamu. */
internal fun deserializeChapterGroups(json: String?): List<SGroup> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            SGroup(
                name = obj.optString("name"),
                slug = if (obj.isNull("slug")) null else obj.optString("slug").ifBlank { null },
            )
        }
    } catch (_: Exception) {
        emptyList()
    }
}

/** Agregator s vice radky na jedno cislo kapitoly (scanlacni skupiny/jazyky)?
 *  Sdilena brana pro detail i migrace - driv detail testoval jen `== "comick"`,
 *  takze comickart tituly mely v detailu surove pocty radku a v knihovne dedup
 *  pocty cisel (JIYU-21 nesrovnalost). Mnozina je interni; pripadny novy agregator
 *  se prida na jednom miste. */
/** Agregátory s více řádky na jedno číslo kapitoly (skupiny/jazyky) - u nich
 * číslo není unikátní klíč, takže [MangaRepository.migrateOrphanedChapters] se přeskakuje
 * a detail/knihovna počítají dedup počty. Jediná množina pro celou appku. */
private val AGGREGATOR_SOURCE_IDS = setOf("comick", "comickart")
fun isAggregatorSourceId(sourceId: String): Boolean = sourceId in AGGREGATOR_SOURCE_IDS
