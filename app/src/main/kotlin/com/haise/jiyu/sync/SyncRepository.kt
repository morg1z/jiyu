package com.haise.jiyu.sync

import com.haise.jiyu.auth.AuthRepository
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.effectiveLibraryStateChangedAt
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.exceptions.NotFoundRestException
import io.github.jan.supabase.postgrest.from
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.query.Order
import io.github.jan.supabase.postgrest.rpc
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Last-write-wins porovnání klíčů (čas změny, writer id) - lexikograficky. Writer id je
 * deterministická "losovací mince" pro případ, že dvě zařízení zapíšou ve stejné milisekundě:
 * bez ní by obě strany viděly shodný čas a každá by si nechala svůj stav (trvalá divergence).
 * Prázdný writer = nepřiřazený (staré řádky) - prohrává proti jakémukoli skutečnému id.
 */
internal fun lwwRemoteWins(remoteTime: Long, remoteWriter: String, localTime: Long, localWriter: String): Boolean =
    remoteTime > localTime || (remoteTime == localTime && remoteWriter > localWriter)

/**
 * Last-write-wins sloučení: kdo měnil progres naposled, ten vyhrává. Porovnává se
 * `progressUpdatedAt` (čas SÉMANTICKÉ změny stavu čtení - JIYU-02), NE `lastReadAt`:
 * "označit nepřečteno" `lastReadAt` nuluje/nenechává, ale pořád je to plnohodnotná změna,
 * která nesmí v LWW prohrát jen kvůli nulovému času čtení. `null` = lokální stav je novější
 * nebo stejný, nic se nemění. Čistá funkce kvůli testům bez Postgrest/síťové vrstvy.
 *
 * `localWriterId` = stabilní id TOHOTO zařízení - lokální řádky mají `progressWriterId=''`
 * ("vlastní změna") a teprve tady se resolvují na skutečné id pro tie-break.
 */
internal fun ChapterEntity.mergeWithRemote(remote: ChapterSyncRow, localWriterId: String): ChapterEntity? {
    val localWriter = progressWriterId.ifEmpty { localWriterId }
    return if (lwwRemoteWins(remote.updatedAt, remote.writerId, progressUpdatedAt, localWriter)) {
        copy(
            read = remote.read,
            lastPageRead = remote.lastPageRead,
            // lastReadAt = čas posledního ČTENÍ - při aplikaci "nepřečteno" ho nepřepisujeme
            // časem té změny (nešlo o čtení), jen u skutečného postupu.
            lastReadAt = if (remote.read) remote.updatedAt else lastReadAt,
            progressUpdatedAt = remote.updatedAt,
            progressWriterId = remote.writerId,
        )
    } else null
}

/**
 * Velikost stránky při stahování z cloudu. Supabase (PostgREST) vrací na jeden dotaz nejvýš 1000 řádků, takže dotaz
 * bez stránkování by u větší knihovny tiše vrátil jen prvních 1000 (např. kapitoly).
 */
internal const val SYNC_PAGE_SIZE = 1000

/** Kolik řádků se posílá v jednom `upsert` - velké dávky by byly pomalé a mohly by narazit na limit požadavku. */
internal const val SYNC_PUSH_CHUNK = 500

/** Kolik chapter řádků nese jedno RPC volání `sync_push` - větší než legacy upsert chunk
 * (RPC overhead je na volání, ne na řádek), ale pořád rozumě velký request (~600 KB json).
 * První plný push velké knihovny jinak složí desítky MB do jednoho dotazu, který by
 * neprošel. Atomicita mezi dávkami není potřeba: každý řádek je CAS nezávisle a při
 * chybě se `syncLastChapterPushAt` neposune, takže příští push chybějící zbylek dožene. */
internal const val SYNC_RPC_CHAPTER_CHUNK = 2000

/**
 * Stáhne všechny řádky po stránkách. [fetch] dostane rozsah `from..to` (včetně) a vrátí řádky té stránky; končí se, až
 * stránka není plná. Čistá funkce mimo [SyncRepository], aby šla otestovat bez síťové vrstvy.
 */
internal suspend fun <T> fetchAllPages(pageSize: Int = SYNC_PAGE_SIZE, fetch: suspend (from: Long, to: Long) -> List<T>): List<T> {
    val all = ArrayList<T>()
    var from = 0L
    while (true) {
        val page = fetch(from, from + pageSize - 1)
        all += page
        if (page.size < pageSize) return all
        from += pageSize
    }
}

/**
 * Které kapitoly poslat do cloudu: ty, jejichž SÉMANTICKÁ změna progresu ([ChapterEntity.progressUpdatedAt])
 * je od posledního úspěšného odeslání ([lastPushAt]). Malá rezerva kryje nepřesnost hodin; nadbytečné
 * odeslání je neškodné (upsert stejné hodnoty). `lastPushAt == 0` = první odeslání, posílá se všechno.
 * Dřív se filtrovalo podle `lastReadAt` - jenže "označit nepřečteno" ho nuluje, takže se unread
 * změny do cloudu vůbec nedostaly a pull je mohl přepsat zpět (JIYU-02).
 */
internal fun chaptersToPush(chapters: List<ChapterEntity>, lastPushAt: Long): List<ChapterEntity> =
    if (lastPushAt <= 0L) chapters else chapters.filter { it.progressUpdatedAt >= lastPushAt - PUSH_CLOCK_SLACK_MS }

private const val PUSH_CLOCK_SLACK_MS = 60_000L

/** Odebrání z knihovny na JINÉM zařízení - viz komentář u volajícího místa v [SyncRepository.pullFromCloud]. */
internal fun MangaSyncRow?.removedFromLibraryRemotely(): Boolean = this?.inLibrary == false

/** Výsledek [decideOwnership]. */
internal enum class OwnershipDecision { PROCEED, ADOPT, CONFLICT }

/** Výsledek [SyncRepository.sync] - `OWNER_CONFLICT` = nic se neodeslalo ani nestáhlo, čeká se na rozhodnutí uživatele. */
enum class SyncOutcome { SYNCED, OWNER_CONFLICT }

/**
 * Komu patří lokální knihovna? Odhlášení knihovnu nemaže, takže po přihlášení JINÉHO účtu by ji push
 * nahrál pod ten účet (cizí data v cizím cloudu). Vlastník se proto pamatuje:
 * - vlastník sedí s přihlášeným účtem -> `PROCEED`;
 * - vlastník neznámý (starší verze appky) nebo lokální knihovna je prázdná -> `ADOPT` (zapíše se
 *   aktuální účet; u neznámého vlastníka je nejpravděpodobnější, že data patří účtu, který je přihlášený);
 * - jiný vlastník a neprázdná knihovna -> `CONFLICT`, uživatel musí rozhodnout.
 */
internal fun decideOwnership(ownerId: String?, currentUserId: String, libraryEmpty: Boolean): OwnershipDecision = when {
    ownerId == currentUserId -> OwnershipDecision.PROCEED
    ownerId == null || libraryEmpty -> OwnershipDecision.ADOPT
    else -> OwnershipDecision.CONFLICT
}

/**
 * Má se titul, který je lokálně v knihovně, kvůli vzdálenému "náhrobku" lokálně odebrat? Jen když
 * vzdálené odebrání LWW-vyhrává nad lokálním stavem knihovny - porovnává se čas změny stavu
 * (`effectiveLibraryStateChangedAt` = poslední přidání/odebrání, fallback `addedAt`) s writer
 * tie-breakem, ne holé `addedAt` (re-add po odebrání má stejné addedAt jako původní přidání,
 * takže holé porovnání by legitimní re-add nechránilo). Titul mezi lokálně čekajícími na odeslání
 * se nemaže - tam jde o starý stav, který dnešní push stejně přepíše.
 */
internal fun shouldRemoveLocally(local: MangaEntity, remote: MangaSyncRow?, pendingRemovedIds: Set<String>, localWriterId: String): Boolean =
    remote != null && remote.removedFromLibraryRemotely() && local.id !in pendingRemovedIds &&
        lwwRemoteWins(remote.updatedAt, remote.writerId, local.effectiveLibraryStateChangedAt(), local.libraryStateWriterId.ifEmpty { localWriterId })

/**
 * Má se vzdálený titul `in_library=true` lokálně obnovit, když tu zároveň čeká lokální
 * "náhrobek" odebrání? LWW nad časy: vzdálený re-add NOVĚJŠÍ než lokální odebrání vyhrává
 * (jinak by se legitimní re-add z jiného zařízení nikdy nepropsal). Starý formát čekajících
 * položek bez času (`pendingRemovalAt <= 0`) obnovu nepovoluje - nevíme, kdy k odebrání došlo,
 * a push odebrání rozšíří (konzervativní stejně jako dřív).
 */
internal fun shouldRestoreRemote(remote: MangaSyncRow, pendingRemovalAt: Long?, localWriterId: String): Boolean = when {
    pendingRemovalAt == null -> true
    pendingRemovalAt <= 0L -> false
    else -> lwwRemoteWins(remote.updatedAt, remote.writerId, pendingRemovalAt, localWriterId)
}

/** Interní řádek manga pushe - data pro atomický RPC i legacy upsert cestu. */
internal data class MangaPushRow(
    val id: String,
    val sourceId: String,
    val url: String,
    val title: String,
    val coverUrl: String?,
    val inLibrary: Boolean,
    val updatedAt: Long,
    val writerId: String,
)

/**
 * Řádky pro `manga_sync`: tituly v knihovně s `in_library=true` a lokálně odebrané tituly (jejichž
 * odebrání cloud ještě nezná) s `in_library=false` - "náhrobky". Bez nich cloud neví o odebrání a pull
 * odebraný titul při dalším syncu vrátí (audit nalez JIYU-SEC-1). Vytaženo jako čistá funkce kvůli testům.
 *
 * Tituly v knihovně nesou čas SKUTEČNÉ změny stavu (`effectiveLibraryStateChangedAt`), ne čas
 * pushe - jinak by každý push infloval updatedAt a LWW by vyhrávalo zařízení, které zrovna
 * pushovalo, ne to, kde se stav doopravdy změnil naposled (JIYU-05).
 */
internal fun buildMangaPushRows(
    libraryManga: List<MangaEntity>,
    removedManga: List<MangaEntity>,
    now: Long,
    removedAtById: Map<String, Long> = emptyMap(),
    localWriterId: String = "",
): List<MangaPushRow> {
    val libraryIds = libraryManga.map { it.id }.toSet()
    val library = libraryManga.map {
        MangaPushRow(
            id = it.id,
            sourceId = it.sourceId,
            url = it.url,
            title = it.title,
            coverUrl = it.coverUrl,
            inLibrary = true,
            updatedAt = it.effectiveLibraryStateChangedAt(),
            writerId = it.libraryStateWriterId.ifEmpty { localWriterId },
        )
    }
    // Nahrobky nesou cas ODEBRANI (removedAtById), ne cas pushe - jinak by nahrobek
    // odeslany pozde prepsal i legitimni NOVEJSI re-add na jinem zarizeni (LWW na
    // updatedAt, audit). Polozky stareho formatu (ts=0/neznamy) padnou na `now` jako driv.
    val tombstones = removedManga.filter { it.id !in libraryIds }
        .map {
            MangaPushRow(
                id = it.id,
                sourceId = it.sourceId,
                url = it.url,
                title = it.title,
                coverUrl = it.coverUrl,
                inLibrary = false,
                updatedAt = removedAtById[it.id]?.takeIf { ts -> ts > 0 } ?: now,
                writerId = localWriterId,
            )
        }
    return library + tombstones
}

/**
 * Legacy upsert DTO pro `manga_sync` - záměrně BEZ writer_id: legacy cesta existuje pro server,
 * kde ještě není nasazená synchronizační migrace (sloupec neexistuje a upsert by spadl na 400).
 * Atomická cesta posílá writer_id v JSON payloadu RPC volání.
 */
@Serializable
data class MangaSyncDto(
    val id: String,
    @SerialName("user_id") val userId: String,
    @SerialName("source_id") val sourceId: String,
    val url: String,
    val title: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("in_library") val inLibrary: Boolean,
    @SerialName("updated_at") val updatedAt: Long,
)

/** Legacy upsert DTO pro `chapter_sync` - viz [MangaSyncDto] proč bez writer_id. */
@Serializable
data class ChapterSyncDto(
    val id: String,
    @SerialName("user_id") val userId: String,
    @SerialName("manga_id") val mangaId: String,
    val read: Boolean,
    @SerialName("last_page_read") val lastPageRead: Int,
    @SerialName("updated_at") val updatedAt: Long,
)

/** Řádek čtený z cloudu při pullu - writer/revision sloupce mají default, protože na serveru
 * před nasazením sync migrace neexistují (a staré řádky je nemají nikdy). */
@Serializable
internal data class MangaSyncRow(
    val id: String,
    @SerialName("user_id") val userId: String = "",
    @SerialName("source_id") val sourceId: String,
    val url: String,
    val title: String,
    @SerialName("cover_url") val coverUrl: String? = null,
    @SerialName("in_library") val inLibrary: Boolean,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("writer_id") val writerId: String = "",
)

/** Řádek čtený z cloudu při pullu - viz [MangaSyncRow]. */
@Serializable
internal data class ChapterSyncRow(
    val id: String,
    @SerialName("user_id") val userId: String = "",
    @SerialName("manga_id") val mangaId: String = "",
    val read: Boolean,
    @SerialName("last_page_read") val lastPageRead: Int,
    @SerialName("updated_at") val updatedAt: Long,
    @SerialName("writer_id") val writerId: String = "",
)

/** Lehký řádek pro LWW fetch před legacy pushem - jen id + čas, ne celý ChapterSyncDto. */
@Serializable
internal data class ChapterSyncTimestamp(
    val id: String,
    @SerialName("updated_at") val updatedAt: Long,
)

@Singleton
class SyncRepository @Inject constructor(
    private val supabase: SupabaseClient,
    private val authRepository: AuthRepository,
    private val mangaRepository: MangaRepository,
    private val settings: SettingsRepository,
) {

    /**
     * Pořadí pull → push (dřív push → pull): push vždy přepíše cloudový řádek stavem TOHOTO zařízení
     * (`in_library=true` u všeho, co tu je), takže by "náhrobek" z jiného zařízení přepsal dřív, než by
     * ho pull stihl přečíst, a odebrání se nikdy nešířilo. Pull-first ho nejdřív aplikuje lokálně.
     */
    /** Dve soubezne sync() (AccountScreen tlacitko + UI trigger + syncDiscardingLocalData) by
     * si prelily pull/push - pull by mohl zapisovat radky, ktere druhy pull prave smazal.
     * Mutex serializuje vsechny cesty (sync, claim, discard). */
    private val syncMutex = kotlinx.coroutines.sync.Mutex()

    /** Je na serveru nasazená atomická `sync_push` RPC? null = ještě nevím (první push zkusí),
     * false = není (404) a push jedou legacy cestou, true = je. Cache na život procesu -
     * mezi dvěma syncy v jednom běhu appky se nasazení migrace reálně nezmění. */
    private var atomicPushAvailable: Boolean? = null

    suspend fun sync(): SyncOutcome = syncMutex.withLock {
        val userId = authRepository.currentUserId() ?: return@withLock SyncOutcome.SYNCED
        val decision = decideOwnership(
            ownerId = settings.localDataOwnerId.first(),
            currentUserId = userId,
            libraryEmpty = mangaRepository.getAllLibraryManga().isEmpty(),
        )
        if (decision == OwnershipDecision.CONFLICT) return@withLock SyncOutcome.OWNER_CONFLICT
        if (decision == OwnershipDecision.ADOPT) {
            settings.setLocalDataOwnerId(userId)
            settings.setSyncLastChapterPushAt(0L)
        }
        val writerId = settings.getOrCreateSyncWriterId()
        pullFromCloud(writerId)
        pushToCloud(writerId)
        SyncOutcome.SYNCED
    }

    /**
     * Volá se při odhlášení (AccountViewModel.signOut). Čekající "náhrobky" a hranice
     * inkrementálního pushe jsou vázané na ODHLÁŠENÝ účet - kdyby zůstaly a přihlásil se
     * účet jiný, jeho první push by pod svůj cloud odeslal cizí náhrobky (smazal by tam
     * tituly) a zároveň přeskočil kapitoly "už odeslané" pod předchozím účtem.
     * localDataOwnerId se NEMAŽE - drží vlastnictví lokální knihovny pro rozhodnutí
     * při příštím přihlášení jiného účtu (decideOwnership → CONFLICT).
     */
    suspend fun clearSyncStateForSignOut() {
        settings.clearPendingRemovedMangaIds(settings.pendingRemovedMangaIds.first())
        settings.setSyncLastChapterPushAt(0L)
    }

    /** Uživatel potvrdil, že lokální knihovna patří přihlášenému účtu - nahraje se pod něj. */
    suspend fun syncClaimingLocalData(): SyncOutcome {
        val userId = authRepository.currentUserId() ?: return SyncOutcome.SYNCED
        // Ownership se zapise pred sync() - uvnitr mutexu, jinak by paralelni claim/discard
        // mohl prepsat owner id pred tim, nez sync vlastni rozhodnuti udelal.
        syncMutex.withLock {
            settings.setLocalDataOwnerId(userId)
            settings.setSyncLastChapterPushAt(0L)
        }
        return sync()
    }

    /**
     * Uživatel chce cloud přihlášeného účtu místo lokální knihovny: lokální tituly se odeberou
     * (včetně stažených kapitol) a čekající "náhrobky" se zahodí, aby se neodeslaly pod nový účet.
     */
    suspend fun syncDiscardingLocalData(): SyncOutcome {
        val userId = authRepository.currentUserId() ?: return SyncOutcome.SYNCED
        syncMutex.withLock {
            mangaRepository.getAllLibraryManga().forEach { mangaRepository.removeFromLibrary(it.id, announceToCloud = false) }
            settings.clearPendingRemovedMangaIds(settings.pendingRemovedMangaIds.first())
            settings.setLocalDataOwnerId(userId)
            settings.setSyncLastChapterPushAt(0L)
            val writerId = settings.getOrCreateSyncWriterId()
            pullFromCloud(writerId)
            pushToCloud(writerId)
        }
        return SyncOutcome.SYNCED
    }

    suspend fun pushToCloud() = pushToCloud(settings.getOrCreateSyncWriterId())

    private suspend fun pushToCloud(writerId: String) {
        val userId = authRepository.currentUserId() ?: return
        val now = System.currentTimeMillis()

        val libraryManga = mangaRepository.getAllLibraryManga()
        val libraryIds = libraryManga.map { it.id }.toSet()
        // Titul, který byl mezitím znovu přidán, se z čekajících odebrání jen vyhodí (odešle se jako
        // in_library=true); titul, který už v DB není vůbec, nemá co posílat.
        val pending = settings.pendingRemovedMangaIds.first()
        val removedAtById = settings.pendingRemovedMangaTimestamps.first()
        val removedManga = (pending - libraryIds).mapNotNull { mangaRepository.getManga(it) }
        val mangaRows = buildMangaPushRows(libraryManga, removedManga, now, removedAtById, writerId)

        val lastPushAt = settings.syncLastChapterPushAt.first()
        // Odebrání vynulovalo i postup čtení. Kapitoly odebraného titulu už v knihovně nejsou, takže se
        // musí přidat zvlášť - jinak v cloudu zůstanou přečtené a po znovu-přidání se vrátí.
        val removedChapters = removedManga.flatMap { mangaRepository.getAllChapters(it.id) }
        val chapters = chaptersToPush(mangaRepository.getAllLibraryChapters() + removedChapters, lastPushAt)
        // Skutečný čas POSLEDNÍ SÉMANTICKÉ ZMĚNY progresu (progressUpdatedAt - JIYU-02), NE čas
        // tohohle push volání. Kdyby se sem posílalo `now`, periodický push by na serveru "posunul
        // čas" i u kapitol, které se od posledního pushe vůbec nezměnily - a pull (LWW porovnání)
        // by pak mohl novější reálný postup na DRUHÉM zařízení tiše přepsat starší hodnotou jen
        // proto, že tohle zařízení zrovna udělalo prázdný push. Writer je id zařízení, které změnu
        // zapsalo - u řádků přejatých mergem z cloudu zůstává původní writer, takže se echo zpátky
        // na server CAS vyhodnotí jako shodný klíč a nic neznění.
        val chapterRows = chapters.map { c ->
            ChapterPushRow(
                id = c.id,
                mangaId = c.mangaId,
                read = c.read,
                lastPageRead = c.lastPageRead,
                updatedAt = c.progressUpdatedAt,
                writerId = c.progressWriterId.ifEmpty { writerId },
            )
        }

        if (!tryAtomicPush(userId, mangaRows, chapterRows)) {
            legacyPush(userId, mangaRows, chapterRows, now)
        }

        if (pending.isNotEmpty()) settings.clearPendingRemovedMangaIds(pending)
        // Až po úspěšném odeslání všech dávek - při chybě se příště pošle znovu od původního času.
        settings.setSyncLastChapterPushAt(now)
    }

    /** Řádek chapter pushe - společný zdroj pro RPC payload i legacy upsert. */
    internal data class ChapterPushRow(
        val id: String,
        val mangaId: String,
        val read: Boolean,
        val lastPageRead: Int,
        val updatedAt: Long,
        val writerId: String,
    )

    /**
     * Atomický push přes RPC `sync_push` (JIYU-05): celá dávka (manga + kapitoly) se aplikuje
     * v JEDNÉ serverové transakci a každý řádek jako compare-and-set na klíči (updated_at,
     * writer_id) - mezi přečtením a zápisem tak nemůže vzniknout mezera, ve které jiné zařízení
     * přepíše novější data staršími. Vrací true při úspěchu; false když funkce na serveru ještě
     * není nasazená (PostgREST 404 = PGRST202) - tehdy se použije legacy cesta. Jiné chyby
     * (síť, RLS, 5xx) se nechají propagovat - sync selže nahlas a zkusí se znovu později,
     * přesně jako dřív; tichý fallback by je jen maskoval.
     */
    private suspend fun tryAtomicPush(userId: String, mangaRows: List<MangaPushRow>, chapterRows: List<ChapterPushRow>): Boolean {
        if (atomicPushAvailable == false) return false
        if (mangaRows.isEmpty() && chapterRows.isEmpty()) return true
        return try {
            // Manga davky mensi (radky jsou delsi - title/cover/url), kapitoly vetsi.
            // Kombinovane davky manga+kapitoly nejsou potreba: zadny invariant mezi nimi
            // neexistuje a chybejici zbytek dozene pristi push (lastPushAt se posouva az
            // po celkovem uspechu).
            mangaRows.chunked(SYNC_PUSH_CHUNK).forEach { mangaChunk ->
                rpcSyncPush(userId, mangaChunk, emptyList())
            }
            chapterRows.chunked(SYNC_RPC_CHAPTER_CHUNK).forEach { chapterChunk ->
                rpcSyncPush(userId, emptyList(), chapterChunk)
            }
            atomicPushAvailable = true
            true
        } catch (e: NotFoundRestException) {
            atomicPushAvailable = false
            false
        }
    }

    private suspend fun rpcSyncPush(userId: String, mangaRows: List<MangaPushRow>, chapterRows: List<ChapterPushRow>) {
        supabase.postgrest.rpc(
            "sync_push",
            buildJsonObject {
                put("manga_rows", buildJsonArray {
                    mangaRows.forEach { r ->
                        add(buildJsonObject {
                            put("id", r.id)
                            put("user_id", userId)
                            put("source_id", r.sourceId)
                            put("url", r.url)
                            put("title", r.title)
                            r.coverUrl?.let { put("cover_url", it) }
                            put("in_library", r.inLibrary)
                            put("updated_at", r.updatedAt)
                            put("writer_id", r.writerId)
                        })
                    }
                })
                put("chapter_rows", buildJsonArray {
                    chapterRows.forEach { r ->
                        add(buildJsonObject {
                            put("id", r.id)
                            put("user_id", userId)
                            put("manga_id", r.mangaId)
                            put("read", r.read)
                            put("last_page_read", r.lastPageRead)
                            put("updated_at", r.updatedAt)
                            put("writer_id", r.writerId)
                        })
                    }
                })
            },
        )
    }

    /**
     * Legacy neatomický push pro server bez sync migrace - bajtově stejné chování jako před
     * JIYU-05 (plain upsert mang, u kapitol read-compare-upsert LWW ochrana). Zůstává jako
     * fallback, dokud si uživatel nenasadí serverovou migraci; atomická cesta je preferovaná.
     */
    private suspend fun legacyPush(userId: String, mangaRows: List<MangaPushRow>, chapterRows: List<ChapterPushRow>, now: Long) {
        val mangaDtos = mangaRows.map {
            MangaSyncDto(
                id = it.id,
                userId = userId,
                sourceId = it.sourceId,
                url = it.url,
                title = it.title,
                coverUrl = it.coverUrl,
                inLibrary = it.inLibrary,
                updatedAt = it.updatedAt,
            )
        }
        if (mangaDtos.isNotEmpty()) {
            supabase.from("manga_sync").upsert(mangaDtos)
        }

        val chapterDtos = chapterRows.map {
            ChapterSyncDto(
                id = it.id,
                userId = userId,
                mangaId = it.mangaId,
                read = it.read,
                lastPageRead = it.lastPageRead,
                updatedAt = it.updatedAt,
            )
        }
        // LWW ochrana pred slepym upsertem: remote radek NOVEJSI nez lokalni se nesmi
        // prepsat starsi hodnotou. Offline zarizeni po reconnectu by jinak sve zastarale
        // radky nasadilo nad cerstvejsi data z druheho zarizeni - a to uz je pak NIKDY
        // nepushne zpet (chaptersToPush filtr progressUpdatedAt >= lastPushAt), takze regrese
        // by se jen sivila dal (audit #8). Neni atomicka (mezera mezi select a upsert) -
        // proto je preferovana RPC cesta; tady jde jen o to nerozbit server bez migrace.
        if (chapterDtos.isNotEmpty()) {
            val remoteUpdatedAt = buildMap {
                chapterDtos.map { it.id }.chunked(SYNC_PUSH_CHUNK).forEach { ids ->
                    supabase.from("chapter_sync")
                        .select(columns = io.github.jan.supabase.postgrest.query.Columns.list("id", "updated_at")) {
                            filter { eq("user_id", userId); isIn("id", ids) }
                        }
                        .decodeList<ChapterSyncTimestamp>()
                        .forEach { put(it.id, it.updatedAt) }
                }
            }
            chapterDtos
                .filter { dto -> (remoteUpdatedAt[dto.id] ?: 0L) <= dto.updatedAt }
                .chunked(SYNC_PUSH_CHUNK)
                .forEach { chunk -> supabase.from("chapter_sync").upsert(chunk) }
        }
    }

    suspend fun pullFromCloud() = pullFromCloud(settings.getOrCreateSyncWriterId())

    private suspend fun pullFromCloud(writerId: String) {
        val userId = authRepository.currentUserId() ?: return

        // Obnov mangu ze zálohy — bez toho na novém zařízení nikdy nezmizí prázdná knihovna
        val remoteManga = fetchAllPages { from, to ->
            supabase.from("manga_sync")
                .select { filter { eq("user_id", userId) }; order("id", Order.ASCENDING); range(from, to) }
                .decodeList<MangaSyncRow>()
        }

        val libraryManga = mangaRepository.getAllLibraryManga()
        val localIds = libraryManga.map { it.id }.toSet()

        // Odebrání z knihovny na JINÉM zařízení se dřív nikdy nepropagovalo zpátky - pull
        // uměl jen vkládat nové tituly, ne rušit staré. sync() volá tohle PŘED pushem, takže
        // "náhrobek" (in_library=false) z jiného zařízení tu ještě není přepsaný stavem tohohle
        // zařízení; odebere se jen pokud LWW-vyhrává nad lokálním stavem (viz shouldRemoveLocally).
        val pendingRemoved = settings.pendingRemovedMangaIds.first()
        val pendingRemovedAt = settings.pendingRemovedMangaTimestamps.first()
        val remoteMangaById = remoteManga.associateBy { it.id }
        libraryManga.forEach { local ->
            if (shouldRemoveLocally(local, remoteMangaById[local.id], pendingRemoved, writerId)) {
                val remote = remoteMangaById.getValue(local.id)
                // Cloud o odebrání už ví - posílat ho zpátky by ho jen "omladilo" (viz announceToCloud).
                mangaRepository.removeFromLibrary(
                    local.id,
                    stateChangedAt = remote.updatedAt,
                    writerId = remote.writerId,
                    announceToCloud = false,
                )
            }
        }

        // Vzdálený titul v knihovně, který lokálně v knihovně není: pokud tu řádek existuje (dřív
        // prohlížený nebo odebraný), jen se přepne inLibrary a zachová se všechna lokální metadata
        // (dřív full-row @Upsert stripnutou entitou přepsal popis, žánry, malId, hodnocení...);
        // úplně nový řádek se vloží. Titul, jehož lokální odebrání je NOVĚJŠÍ než vzdálený stav,
        // se nevrací - push odebrání rozšíří (viz shouldRestoreRemote).
        // Davkovy dotaz misto per-row getManga - pri prvnim pulu na novem zarizeni jinak
        // kazdy vzdaleny titul stahl jeden SELECT (N+1, audit).
        val restoreCandidates = remoteManga.filter {
            it.inLibrary && it.id !in localIds && shouldRestoreRemote(it, pendingRemovedAt[it.id], writerId)
        }
        val existingById = mangaRepository.getMangasByIds(restoreCandidates.map { it.id }).associateBy { it.id }
        restoreCandidates
            .forEach { dto ->
                if (existingById[dto.id] != null) {
                    mangaRepository.addExistingToLibrary(dto.id, stateChangedAt = dto.updatedAt, writerId = dto.writerId)
                } else {
                    mangaRepository.upsertAllManga(
                        listOf(
                            MangaEntity(
                                id = dto.id,
                                sourceId = dto.sourceId,
                                url = dto.url,
                                title = dto.title,
                                coverUrl = dto.coverUrl,
                                description = null,
                                status = null,
                                inLibrary = true,
                                // Čas přidání nevíme - nejlepší aproximace je čas vzdálené změny
                                // stavu (rozhodně ne "teď" - to by inflovalo LWW klíč a titul by
                                // pak odolával i legitimně NOVĚJŠÍMU vzdálenému odebrání).
                                addedAt = dto.updatedAt,
                                libraryStateChangedAt = dto.updatedAt,
                                libraryStateWriterId = dto.writerId,
                            ),
                        ),
                    )
                }
            }

        val remoteChapters = fetchAllPages { from, to ->
            supabase.from("chapter_sync")
                .select { filter { eq("user_id", userId) }; order("id", Order.ASCENDING); range(from, to) }
                .decodeList<ChapterSyncRow>()
        }

        val localChapters = mangaRepository.getAllLibraryChapters()
        val localMap = localChapters.associateBy { it.id }

        // LWW merge podle progressUpdatedAt s writer tie-breakem - viz mergeWithRemote výše.
        // Díky tomu se synchronizuje i zpětné "označit nepřečteno" (dřív unread prohrál kvůli
        // nulovému lastReadAt) i shodné milisekundové zápisy z dvou zařízení (dřív si každé
        // nechalo svůj stav a kapitola divergovala navždy - JIYU-02).
        val toUpdate = remoteChapters.mapNotNull { remote ->
            val local = localMap[remote.id] ?: return@mapNotNull null
            local.mergeWithRemote(remote, writerId)
        }
        if (toUpdate.isNotEmpty()) {
            mangaRepository.upsertAllChapters(toUpdate)
        }
    }
}
