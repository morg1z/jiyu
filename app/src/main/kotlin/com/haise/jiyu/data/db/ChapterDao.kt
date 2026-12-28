package com.haise.jiyu.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.PendingDownloadCleanup
import kotlinx.coroutines.flow.Flow

data class MangaTotalCount(val mangaId: String, val count: Int)

/** Atomicky par poctu pro titul - total i unread vzniknou z JEDNOHO scanu tabulky
 *  chapter, takže na rozdíl od dřívějších dvou nezávislých dotazů (každý s vlastní
 *  invalidací/debounce) nemůže UI nikdy vidět total čerstvější než unread - transient
 *  "total - 0 = plně přečteno" (JIYU-21). */
data class MangaChapterCount(val mangaId: String, val total: Int, val unread: Int)
data class MangaDownloadedCount(val mangaId: String, val count: Int)

/** Parcialni update jen sloupce `language` - backfill pro existujici radky, ktere
 * `insertNewOnly` pri refreshi ignoruje (viz MangaRepository.refreshChapters). */
data class ChapterLanguageUpdate(val id: String, val language: String?)

/** Lehká projekce kapitoly pro přírůstkový push do cloudu (audit DATA-04) — bez `SELECT *` nad celou knihovnou. */
data class ChapterSyncPushProjection(
    val id: String,
    val mangaId: String,
    val read: Boolean,
    val lastPageRead: Int,
    val progressUpdatedAt: Long,
    val progressWriterId: String,
)

data class UpdateItem(
    val chapterId: String,
    val chapterName: String,
    val chapterNumber: Float,
    val dateUpload: Long,
    val mangaId: String,
    val mangaTitle: String,
    val coverUrl: String?,
    val sourceId: String,
    val read: Boolean,
    /** JIYU-35: kanonicka grupa edice ("" = bez grupy) - feed dedupuje logickou
     * kapitolu napric edicemi tehoz titulu, viz dedupeCanonicalUpdates. */
    val canonicalId: String = "",
    val downloadStatus: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
)

@Dao
interface ChapterDao {

    @Upsert
    suspend fun journalCleanups(entries: List<PendingDownloadCleanup>)

    @Query("SELECT * FROM pending_download_cleanup")
    suspend fun pendingCleanups(): List<PendingDownloadCleanup>

    @Query("SELECT * FROM pending_download_cleanup WHERE chapterId = :id")
    suspend fun pendingCleanup(id: String): PendingDownloadCleanup?

    @Query("DELETE FROM pending_download_cleanup WHERE chapterId = :id")
    suspend fun cancelCleanup(id: String)

    @Query("SELECT EXISTS(SELECT 1 FROM chapter WHERE downloadStatus = 'DOWNLOADED' AND localPath = :path AND id != :id)")
    suspend fun hasOtherDownloadOwner(id: String, path: String): Boolean


    /** Full upsert — používej POUZE pro import zálohy kde chceme obnovit i read/download stav. */
    @Upsert
    suspend fun upsertAll(chapters: List<ChapterEntity>)

    /** Vloží jen nové kapitoly; existující nechá beze změny (zachová read/download stav). Vrací row IDs (-1L = conflict/ignored). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertNewOnly(chapters: List<ChapterEntity>): List<Long>

    /** Backfill `language` pro existujici radky - viz [ChapterLanguageUpdate]. */
    @Update(entity = ChapterEntity::class)
    suspend fun updateLanguages(updates: List<ChapterLanguageUpdate>)

    @Query("SELECT id, language FROM chapter WHERE mangaId = :mangaId")
    suspend fun getLanguagesForManga(mangaId: String): List<ChapterLanguageUpdate>

    @Query("SELECT * FROM chapter WHERE mangaId = :mangaId ORDER BY chapterNumber DESC")
    fun observeForManga(mangaId: String): Flow<List<ChapterEntity>>

    @Query("SELECT * FROM chapter WHERE id = :id")
    suspend fun getById(id: String): ChapterEntity?

    @Query("UPDATE chapter SET downloadStatus = :status WHERE id = :id")
    suspend fun setDownloadStatus(id: String, status: DownloadStatus)

    @Query("UPDATE chapter SET downloadStatus = :status, localPath = :localPath, pageCount = :pageCount WHERE id = :id")
    suspend fun markDownloaded(id: String, status: DownloadStatus, localPath: String, pageCount: Int)

    /** Ruční označení přečtené/nepřečtené (detail mangy) předává `lastReadAt = 0` a `lastPageRead = 0` -
     * tehdy se maže i uložený webtoon offset, aby "nepřečteno" nenechalo starou pozici. Čtečka
     * vždy posílá skutečný čas, takže čtení první stránky offset nesmaže.
     * `pageCount > 0` (čtečka zná skutečný počet vykreslených stránek) se zapíše do
     * `verifiedPageCount` - reálná verze "online ověření" počtu stránek, potřebná pro
     * % průběhu kapitoly na kartách "Pokračovat ve čtení".
     * `progressChangedAt` = čas SÉMANTICKÉ změny stavu pro synchronizaci (JIYU-02) - u čtečky
     * shodný s `lastReadAt`, u "označit nepřečteno" (lastReadAt=0) je to právě teď, aby unread
     * v LWW neprohrál jen kvůli nulovému času. `progressWriterId` se resetuje na '' = změna
     * z tohoto zařízení (viz ChapterEntity.progressWriterId). */
    @Query(
        "UPDATE chapter SET read = :read, lastPageRead = :lastPageRead, lastReadAt = :lastReadAt, " +
            "verifiedPageCount = CASE WHEN :pageCount > 0 THEN :pageCount ELSE verifiedPageCount END, " +
            "lastScrollOffset = CASE WHEN :lastPageRead = 0 AND :lastReadAt = 0 THEN 0 ELSE lastScrollOffset END, " +
            "progressUpdatedAt = CASE WHEN progressUpdatedAt > :progressChangedAt + 300000 THEN :progressChangedAt ELSE MAX(:progressChangedAt, progressUpdatedAt + 1) END, " +
            "progressWriterId = '' " +
            "WHERE id = :id"
    )
    suspend fun updateProgress(id: String, read: Boolean, lastPageRead: Int, lastReadAt: Long, pageCount: Int = 0, progressChangedAt: Long = if (lastReadAt > 0) lastReadAt else System.currentTimeMillis())

    /** Propagace postupu čtení na kapitoly, které na [resolvedChapterId] přesměrovávají přes
     * `fallbackChapterId` - typicky metadatová ComicK kapitola, kterou appka při výběru zdroje
     * přilinkovala na reálnou kapitolu jiného zdroje (viz SourceResolverViewModel.selectCandidate).
     * `read` se nikdy nesníží (dočtená zůstane dočtená - stejné pravidlo jako u hlavního zápisu
     * v ReaderViewModel.processPageProgress); `lastPageRead`/`verifiedPageCount` se drží v synchu,
     * aby % na kartách fungovalo i pro ComicK tituly. */
    @Query(
        "UPDATE chapter SET read = MAX(read, :read), lastPageRead = :lastPageRead, lastReadAt = :lastReadAt, " +
            "verifiedPageCount = CASE WHEN :pageCount > 0 THEN :pageCount ELSE verifiedPageCount END, " +
            "progressUpdatedAt = CASE WHEN progressUpdatedAt > :lastReadAt + 300000 THEN :lastReadAt ELSE MAX(:lastReadAt, progressUpdatedAt + 1) END, " +
            "progressWriterId = '' " +
            "WHERE fallbackChapterId = :resolvedChapterId AND sourceId = 'comick'"
    )
    suspend fun propagateProgressToFallbackParents(
        resolvedChapterId: String,
        read: Boolean,
        lastPageRead: Int,
        lastReadAt: Long,
        pageCount: Int,
    )

    /** Přilinkuje kapitolu na "reálnou" kapitolu, kterou appka skutečně čte (ComicK metadatová
     * kapitola → resolved kapitola zdroje). Při pozdějším výběru jiného zdroje se prostě přepíše. */
    @Query("UPDATE chapter SET fallbackChapterId = :targetChapterId WHERE id = :id")
    suspend fun setFallbackTarget(id: String, targetChapterId: String?)

    /** ComicK metadatove kapitoly odkazujici fallbackem na [resolvedChapterId] - pro
     *  Comick progress push (jejich url nese chapter HID) a pro zpetny lookup rodicu. */
    @Query("SELECT * FROM chapter WHERE fallbackChapterId = :resolvedChapterId AND sourceId = 'comick'")
    suspend fun findComickParentsOf(resolvedChapterId: String): List<ChapterEntity>

    /** ID ComicK mang, ktere maji NEJAKOU kapitolu nalinkovanou fallbackem na
     *  jakoukoli kapitolu resolved mangy [resolvedMangaId] - doplneni k
     *  MangaDao.findByResolvedSource pro tituly, kde resolvedMangaId nebylo
     *  zapsano nebo ukazuje na jiny resolved zdroj (cteni dopredu v resolved
     *  zdroji na kapitolu, ktera se sama nikdy explicitne neresolvovala). */
    @Query(
        "SELECT DISTINCT c.mangaId FROM chapter c " +
            "JOIN chapter r ON c.fallbackChapterId = r.id " +
            "WHERE r.mangaId = :resolvedMangaId AND c.sourceId = 'comick'"
    )
    suspend fun findComickMangasLinkedToResolved(resolvedMangaId: String): List<String>

    /** Všechny kapitoly mangy se zadaným číslem (tolerance jako u resolveru - ComicK může
     *  mít "12" a zdroj "12.0"). ComicK eviduje jednu logickou kapitolu vícekrát (po jedné
     *  za překladatelskou skupinu), proto List - všechny varianty se linkují na stejný cíl. */
    @Query("SELECT * FROM chapter WHERE mangaId = :mangaId AND ABS(chapterNumber - :number) < 0.01")
    suspend fun findByMangaAndNumber(mangaId: String, number: Float): List<ChapterEntity>

    @Query("UPDATE chapter SET lastScrollOffset = :offset, lastReadAt = :lastReadAt WHERE id = :id")
    suspend fun updateScrollOffset(id: String, offset: Int, lastReadAt: Long)

    /** Přemapuje kapitolu na novou URL/id (+ zdroj při cross-source relinku, viz
     * MangaRepository.recoverMangaLink/relinkMangaToSource) - záměrně NEMĚNÍ read/lastPageRead/
     * lastReadAt/lastScrollOffset/downloadStatus/localPath/pageCount/discoveredAt, aby uživatel
     * o postup čtení/stažené soubory nepřišel. */
    // OR REPLACE: kdyz kapitola s newId uz existuje (canonical kapitola se mezitim
    // objevila samostatne), plain UPDATE vyhodi SQLITE_CONSTRAINT_PRIMARYKEY a shodi
    // celou relink transakci v MangaRepository (audit DB-2). REPLACE kolizni radek
    // smaze a prejmenuje stary - postup/stazeni stareho radku se zachovava, coz je
    // presne semantika, kterou docstring slibuje.
    @Query("""
        UPDATE OR REPLACE chapter SET id = :newId, sourceId = :newSourceId, url = :newUrl, name = :newName,
               dateUpload = :dateUpload, scanlationGroup = :scanlationGroup, volume = :volume,
               language = :language, groupsJson = :groupsJson
        WHERE id = :oldId
    """)
    suspend fun relink(
        oldId: String,
        newId: String,
        newSourceId: String,
        newUrl: String,
        newName: String,
        dateUpload: Long,
        scanlationGroup: String?,
        volume: String?,
        language: String?,
        groupsJson: String?,
    )

    @Query("""
        UPDATE chapter SET verifiedPageCount = :count, isFallbackSource = :isFallback,
               fallbackChapterId = :fallbackChapterId WHERE id = :id
    """)
    suspend fun setVerifiedPageCount(id: String, count: Int, isFallback: Boolean, fallbackChapterId: String? = null)

    /** Protějšek [com.haise.jiyu.data.db.ManualTranslationDao.relinkChapter] pro jiné kapitoly,
     * které na relinkovanou kapitolu ukazují jako na svůj fallback (viz [setVerifiedPageCount]) -
     * bez tohohle by po relinku ukazovaly na neexistující staré id a fallback přestal fungovat. */
    @Query("UPDATE chapter SET fallbackChapterId = :newChapterId WHERE fallbackChapterId = :oldChapterId")
    suspend fun relinkFallbackChapterId(oldChapterId: String, newChapterId: String)

    // Manga/kapitola id se generuje deterministicky ze zdroje+URL (viz MangaRepository.mangaId/
    // chapterId) a odebrání z knihovny mangu ani kapitoly nemaže (jen inLibrary = false, viz
    // MangaDao.setInLibrary) - bez tohohle resetu by opetovne pridani te same mangy tise
    // "zdedilo" stary stav cteni (read/lastPageRead) z doby pred odebranim, takže by cerstve
    // pridany titul vypadal jako uz kompletne precteny.
    @Query(
        "UPDATE chapter SET read = 0, lastPageRead = 0, lastScrollOffset = 0, lastReadAt = 0, " +
            "progressUpdatedAt = CASE WHEN progressUpdatedAt > :nowAt + 300000 THEN :nowAt ELSE MAX(:nowAt, progressUpdatedAt + 1) END, " +
            "progressWriterId = '' WHERE mangaId = :mangaId"
    )
    suspend fun resetProgressForManga(mangaId: String, nowAt: Long = System.currentTimeMillis())

    @Query("UPDATE chapter SET downloadStatus = 'NOT_DOWNLOADED', localPath = NULL, pageCount = 0 WHERE mangaId = :mangaId AND downloadStatus = 'DOWNLOADED'")
    suspend fun resetDownloadsForManga(mangaId: String)

    @Query("SELECT COUNT(*) FROM chapter WHERE mangaId = :mangaId")
    suspend fun countForManga(mangaId: String): Int

    /** Nejvyšší zatím známé číslo kapitoly - baseline pro "nové kapitoly" (refreshChapters
     * hlásí jako nové jen inserty nad tímhle maximem; NULL = kapitoly se ještě nikdy
     * nenačetly, takže vkládaná dávka je zakladní naplnění, ne novinka). Fallback řádky
     * (kapitolu dotáhl resolver z JINÉHO zdroje - `isFallbackSource`) se vynechávají:
     * jejich číslování nemusí odpovídat hostitelskému zdroji a nafouknuté maximum by
     * umlčelo skutečně nové kapitoly titulu. */
    @Query("SELECT MAX(chapterNumber) FROM chapter WHERE mangaId = :mangaId AND isFallbackSource = 0")
    suspend fun getMaxChapterNumber(mangaId: String): Float?

    /** Vsechny zname dvojice (cislo, jazyk) hostitelskych kapitol titulu - JIYU-112:
     * detekce novinek podle mnoziny znamych cisel, ne jen maxima. Mezera doplnena
     * pozdeji (143 az po 144) nebo nove jazykova varianta znameho cisla je skutecna
     * novinka; reupload stejne dvojice nikoli. Fallback radky se opet vynechavaji. */
    @Query("SELECT chapterNumber, language FROM chapter WHERE mangaId = :mangaId AND isFallbackSource = 0")
    suspend fun getChapterKeys(mangaId: String): List<ChapterKeyProjection>

    /** Lehká projekce hostitelských kapitol (url + číslo + jazyk) pro inkrementální fetch
     * (JIYU-109/116) i JIYU-112 detekci novinek jedním dotazem místo dvou. */
    @Query("SELECT url, chapterNumber, language FROM chapter WHERE mangaId = :mangaId AND isFallbackSource = 0")
    suspend fun getHostChapterMeta(mangaId: String): List<HostChapterMetaProjection>

    // ---- JIYU-109/116: per-manga watermark pro bezpečný inkrementální fetch kapitol ----

    @Query("SELECT * FROM chapter_feed_state WHERE mangaId = :mangaId")
    suspend fun getChapterFeedState(mangaId: String): com.haise.jiyu.data.db.entity.ChapterFeedStateEntity?

    @Upsert
    suspend fun upsertChapterFeedState(state: com.haise.jiyu.data.db.entity.ChapterFeedStateEntity)

    @Query("DELETE FROM chapter_feed_state WHERE mangaId = :mangaId")
    suspend fun deleteChapterFeedState(mangaId: String)

    /** Batched varianta [countForManga] - pro seznam manga id vrátí počty jedním dotazem
     * místo N+1 (viz [com.haise.jiyu.data.repository.MangaRepository.findLibraryMatchesByTitle]). */
    @Query("SELECT mangaId, COUNT(*) as count FROM chapter WHERE mangaId IN (:mangaIds) GROUP BY mangaId")
    suspend fun countForMangas(mangaIds: List<String>): List<MangaTotalCount>

    @Query("SELECT * FROM chapter WHERE mangaId = :mangaId ORDER BY chapterNumber DESC")
    suspend fun getAllForManga(mangaId: String): List<ChapterEntity>

    @Query("SELECT id FROM chapter WHERE mangaId = :mangaId")
    suspend fun getIdsForManga(mangaId: String): List<String>

    /** Flow varianta [countReadDistinctInLibrary] pro StatsDialog - driv to byl prosty
     * COUNT(read=1): nafukoval se skupinovymi duplicitami ComicK (jedna kapitola = N radek
     * za N prekladatelskych skupin) a pocital i prectene kapitoly mimo knihovnu, takze
     * dialog v Seznamu ukazoval jine cislo nez rozsirene Statistiky. */
    // JIYU-35: klicem je (kanonicka grupa, logicke cislo) - kapitola 23 prectena
    // v edici A i edici B tehoz titulu se pocita jednou. BezcanonicalId fallback
    // na mangaId jako u ostatnich canonical-aware dotazu. Bezciselne kapitoly
    // (chapterNumber = 0) se per-edici neslucuji - klic id je edicni, coz je spravne
    // (nejde logicky sparovat).
    @Query(
        """
        SELECT COUNT(*) FROM (
            SELECT DISTINCT canonKey, chapterKey FROM (
                SELECT (CASE WHEN m.canonicalId != '' THEN m.canonicalId ELSE c.mangaId END) AS canonKey,
                       (CASE WHEN c.chapterNumber > 0 THEN CAST(c.chapterNumber AS TEXT) ELSE c.id END) AS chapterKey
                FROM chapter c JOIN manga m ON m.id = c.mangaId
                WHERE c.read = 1 AND m.inLibrary = 1
            )
        )
        """
    )
    fun observeReadCount(): Flow<Int>

    /** Jednorázové deduplikované počty pro obrazovku Statistik - stejná logika slučování
     * skupinových duplicit jako [observeChapterCounts] (agregátorské zdroje
     * typu ComicK mají řádek na skupinu, ne na kapitolu), jen sjednocené do jednoho čísla
     * napříč knihovnou. */
    @Query(
        """
        SELECT COUNT(*) FROM (
            SELECT DISTINCT canonKey, chapterKey FROM (
                SELECT (CASE WHEN m.canonicalId != '' THEN m.canonicalId ELSE c.mangaId END) AS canonKey,
                       (CASE WHEN c.chapterNumber > 0 THEN CAST(c.chapterNumber AS TEXT) ELSE c.id END) AS chapterKey
                FROM chapter c JOIN manga m ON m.id = c.mangaId
                WHERE m.inLibrary = 1
            )
        )
        """
    )
    suspend fun countDistinctInLibrary(): Int

    /** Dedupovaný počet PŘEČTENÝCH kapitol - kapitola se počítá, když je přečtená aspoň v jedné
     * skupinové verzi (WHERE read = 1 před DISTINCT). Obyčejný COUNT(read=1) u ComicK titulů
     * nafukuje počet násobkem skupin. */
    @Query(
        """
        SELECT COUNT(*) FROM (
            SELECT DISTINCT canonKey, chapterKey FROM (
                SELECT (CASE WHEN m.canonicalId != '' THEN m.canonicalId ELSE c.mangaId END) AS canonKey,
                       (CASE WHEN c.chapterNumber > 0 THEN CAST(c.chapterNumber AS TEXT) ELSE c.id END) AS chapterKey
                FROM chapter c JOIN manga m ON m.id = c.mangaId
                WHERE c.read = 1 AND m.inLibrary = 1
            )
        )
        """
    )
    suspend fun countReadDistinctInLibrary(): Int

    @Query("SELECT * FROM chapter WHERE mangaId IN (SELECT id FROM manga WHERE inLibrary = 1)")
    suspend fun getAllForLibrary(): List<ChapterEntity>

    /**
     * SQL-filtrovaná lehká projekce kapitol knihovny pro cloud push (audit DATA-04):
     * místo `SELECT *` nad celou knihovnou čte jen 6 potřebných sloupců a filtruje změněné
     * řádky přímo v SQLite.
     */
    @Query(
        """
        SELECT c.id, c.mangaId, c.read, c.lastPageRead, c.progressUpdatedAt, c.progressWriterId
        FROM chapter c
        INNER JOIN manga m ON m.id = c.mangaId
        WHERE m.inLibrary = 1
          AND (:minProgressUpdatedAt <= 0 OR c.progressUpdatedAt >= :minProgressUpdatedAt)
        """
    )
    suspend fun getLibraryChaptersForSyncPush(minProgressUpdatedAt: Long): List<ChapterSyncPushProjection>

    @Query(
        """
        SELECT id, mangaId, read, lastPageRead, progressUpdatedAt, progressWriterId
        FROM chapter
        WHERE mangaId IN (:mangaIds)
          AND (:minProgressUpdatedAt <= 0 OR progressUpdatedAt >= :minProgressUpdatedAt)
        """
    )
    suspend fun getChaptersForSyncPushByMangaIds(
        mangaIds: List<String>,
        minProgressUpdatedAt: Long,
    ): List<ChapterSyncPushProjection>

    /** Keyset-stránkované čtení kapitol knihovny seřazené podle `id` pro streamovaný export zálohy (DATA-05). */
    @Query(
        """
        SELECT c.* FROM chapter c
        INNER JOIN manga m ON m.id = c.mangaId
        WHERE m.inLibrary = 1 AND c.id > :afterId
        ORDER BY c.id ASC
        LIMIT :limit
        """
    )
    suspend fun getForLibraryAfter(afterId: String, limit: Int): List<ChapterEntity>

    // ── Counts per manga ──────────────────────────────────────────────────────

    // Agregátorské zdroje (ComicK) ukládají zvlášť řádek za KAŽDOU skupinu, co danou
    // kapitolu přeložila - stejné chapterNumber tak může mít v tabulce víc řádků.
    // COUNT(*) by proto sčítal kapitoly přes všechny skupiny místo unikátních čísel
    // (např. "434" místo skutečných ~156) - group by mangaId+chapterNumber napřed
    // sjednotí duplicity, teprve pak se počítá. Nemá vliv na zdroje s 1:1 kapitolami
    // (tam je group by no-op). Kapitoly s číslem 0 (parser číslo nenašel) se NESLUČUJÍ -
    // každá je samostatná (klíč = id), jinak by se všechny "bezčíselné" kapitoly titulu
    // počítaly jako jedna.
    // Atomická náhrada dřívějších observeUnreadCounts/observeTotalCounts (JIYU-21) s plochým
    // COUNT(DISTINCT) bez vnořeného GROUP BY poddotazu (audit DATA-07: na 300k řádcích ~1,95×
    // rychlejší při shodném výsledku). Stejná dedup sémantika: chapterNumber>0 -> exact číslo,
    // jinak id; bezčíselné kapitoly se neslučují. unread = všechny klíče minus klíče s alespoň
    // jednou přečtenou verzí.
    @Query(
        """
        SELECT mangaId,
               COUNT(DISTINCT (CASE WHEN chapterNumber > 0 THEN CAST(chapterNumber AS TEXT) ELSE id END)) AS total,
               COUNT(DISTINCT (CASE WHEN chapterNumber > 0 THEN CAST(chapterNumber AS TEXT) ELSE id END))
                 - COUNT(DISTINCT CASE WHEN read = 1 THEN (CASE WHEN chapterNumber > 0 THEN CAST(chapterNumber AS TEXT) ELSE id END) END) AS unread
        FROM chapter
        GROUP BY mangaId
        """
    )
    fun observeChapterCounts(): Flow<List<MangaChapterCount>>

    /**
     * Stejná sémantika jako [observeChapterCounts], ale omezená jen na tituly v knihovně
     * (`inLibrary = 1`) — knihovna nepotřebuje agregovat ani držet v RAM tisíce kapitol
     * z jen prohlédnutých preview/resolver mang mimo knihovnu.
     */
    @Query(
        """
        SELECT c.mangaId,
               COUNT(DISTINCT (CASE WHEN c.chapterNumber > 0 THEN CAST(c.chapterNumber AS TEXT) ELSE c.id END)) AS total,
               COUNT(DISTINCT (CASE WHEN c.chapterNumber > 0 THEN CAST(c.chapterNumber AS TEXT) ELSE c.id END))
                 - COUNT(DISTINCT CASE WHEN c.read = 1 THEN (CASE WHEN c.chapterNumber > 0 THEN CAST(c.chapterNumber AS TEXT) ELSE c.id END) END) AS unread
        FROM chapter c
        INNER JOIN manga m ON m.id = c.mangaId
        WHERE m.inLibrary = 1
        GROUP BY c.mangaId
        """
    )
    fun observeLibraryChapterCounts(): Flow<List<MangaChapterCount>>

    @Query("SELECT mangaId, COUNT(*) as count FROM chapter WHERE downloadStatus = 'DOWNLOADED' GROUP BY mangaId")
    fun observeDownloadedCountPerManga(): Flow<List<MangaDownloadedCount>>

    // ── Download management ───────────────────────────────────────────────────

    // Výčtem uzavřené IN místo `!= 'NOT_DOWNLOADED'` umožňuje využít index nad downloadStatus
    // (audit DATA-07); úplnost výčtu hlídá test v ChapterDaoTest.
    @Query("SELECT * FROM chapter WHERE downloadStatus IN ('QUEUED', 'DOWNLOADING', 'DOWNLOADED', 'ERROR') ORDER BY mangaId ASC, chapterNumber DESC")
    fun observeNonEmptyDownloads(): Flow<List<ChapterEntity>>

    @Query("SELECT COUNT(*) FROM chapter WHERE downloadStatus = 'DOWNLOADED'")
    fun observeDownloadedCount(): Flow<Int>

    @Query("UPDATE chapter SET downloadStatus = 'NOT_DOWNLOADED', localPath = NULL, pageCount = 0 WHERE downloadStatus = 'DOWNLOADED'")
    suspend fun clearAllDownloaded()

    @Query("UPDATE chapter SET downloadStatus = 'NOT_DOWNLOADED', localPath = NULL, pageCount = 0 WHERE id = :id")
    suspend fun resetDownloadForChapter(id: String)

    // "Novinky" - dve zamerne odlisnosti od naivniho "vsechny kapitoly serazene podle data":
    // 1) `c.discoveredAt > m.addedAt` - `dateUpload` je datum VYDANI na zdroji (muze byt roky
    //    stare), `discoveredAt` je kdy appka radek poprve ulozila. Bez tehle podminky by prvni
    //    synchronizace ciziho titulu (napr. 8 jiz existujicich kapitol pri pridani do
    //    knihovny) zaplavila Novinky celym archivem, jako by slo o 8 novych vydani
    //    (nahlaseno uzivatelem). Porovnanim s `addedAt` (kdy uzivatel mangu pridal) zustanou
    //    ve feedu jen kapitoly objevene AZ POTOM - tedy skutecne nove.
    // 2) dedup na jednoho reprezentanta cisla kapitoly - u agregovanych zdroju
    //    (ComicK) muze stejne cislo kapitoly vydat vic prekladatelskych skupin zvlast, kazda
    //    jako samostatny radek - bez tehle podminky by kazda skupina znamenala vlastni
    //    polozku ve feedu (uzivatel hlasil 3 upozorneni na stejnou kapitolu). Reprezentant
    //    se vybira jazykove aware (EN > neznamy > ne-EN, viz window ORDER BY), ne slepe
    //    nejdriv objeveny - jinak feed ukazoval cizojazycne titulky (JIYU-111).
    // 3) `c.discoveredAt > MIN(discoveredAt)` - prvni objevena davka je vzdy zakladni
    //    naplneni titulu (kapitoly vlozene jednim refresem sdili stejny timestamp), tudiz
    //    nikdy "novinka". Bez tehle podminky by ve feedu visely stare kapitoly z manga,
    //    jejichz baseline se naplnil AZ PO pridani (selhany prvni fetch, obnovena zaloha,
    //    smazane a znovu nactene kapitoly) - tj. presne nahlasene "stare oznameni z 2024",
    //    protoze baseline radky meli discoveredAt par ms PO addedAt.
    // Prepis na window funkce (JIYU-107): puvodni korelovane subdotazy bezely PER-ROW pres
    // celou tabulku - na knihovne s ~160k kapitolami ~10 s na hostovskem SQLite, ~5x zrychleni
    // na ~2 s bit-identickym vysledkem. Logika v CTE:
    //  - first_rows/chapterRowNumber = reprezentant cisla kapitoly (nejdriv objeveny radek;
    //    tie-break id ASC je deterministicky - originalni ORDER BY discoveredAt ASC LIMIT 1
    //    zadny nemel). Original seskupoval duplicity epsilon-toleranci ABS(cn2-cn1)<0.001,
    //    tady presna shoda chapterNumber - v praxi sdili skupinove duplicity presne stejny
    //    float z jednoho API parse, takze rozdil je meritelny jen u teoretickeho
    //    epsilon-clusteru, jehoz puvodni chovani bylo samo o sobe sporne definovane.
    //  - minDiscoveredAt = baseline titulu (podminka 3).
    //  - newer_counts = pocet NOVEJSICH cisel kapitol nad danou radkou v ramci titulu
    //    (podminka "< 20 nejnovejsich"); eligible uz je dedupovane - pocet radku na
    //    novejsich timestampoch = pocet DISTINCT chapterNumber, a baseline radky do nej
    //    nikdy nepatri (nejstarsi mozny timestamp), takze vysledek je ekvivalentni
    //    originalnimu COUNT(DISTINCT ...).
    //
    // JIYU-41 prepis na exaktne ekvivalentni pipeline s pushdownem (V4): puvodni window-CTE
    // scanovalo CELOU tabulku kapitol (570 ms pri 290k radcich na SM-S948B). Ted baselines
    // = MIN per manga (covering index v55), candidates = partitions s post-baseline radky,
    // relevant = vsechny radky tech partitions - reprezentant se musi vybrat mezi VSEMI
    // variantami vcetne baseline (baseline varianta rep ukradne a reupload existujici
    // kapitoly zustane skryty - zamerna konzistence s necitlivosti na reuploady z JIYU-114).
    // On-device zmereno bitove identicky vystup, median 114 ms (5x zrychleni).
    // Merici infrastruktura: androidTest perf/FeedQueryVariantsTest.
    @Query("""
        WITH baselines AS (
            SELECT c.mangaId, MIN(c.discoveredAt) as minDisc
            FROM chapter c
            INNER JOIN manga m0 ON c.mangaId = m0.id AND m0.inLibrary = 1
            GROUP BY c.mangaId
        ), candidates AS (
            SELECT DISTINCT c.mangaId, c.chapterNumber
            FROM chapter c
            INNER JOIN manga m0 ON c.mangaId = m0.id AND m0.inLibrary = 1
            INNER JOIN baselines b ON b.mangaId = c.mangaId
            WHERE c.discoveredAt > b.minDisc AND c.discoveredAt > m0.addedAt
        ), relevant AS (
            SELECT c.id, c.name, c.chapterNumber, c.dateUpload, c.mangaId, c.sourceId, c.read, c.discoveredAt, c.language, c.downloadStatus
            FROM chapter c
            INNER JOIN candidates ca ON ca.mangaId = c.mangaId AND ca.chapterNumber = c.chapterNumber
        ), ranked AS (
            SELECT r.*,
                   ROW_NUMBER() OVER (
                       PARTITION BY r.mangaId, r.chapterNumber
                       ORDER BY
                           CASE
                               WHEN LOWER(CASE WHEN INSTR(r.language, '-') > 0
                                               THEN SUBSTR(r.language, 1, INSTR(r.language, '-') - 1)
                                               ELSE IFNULL(r.language, '') END) = 'en' THEN 0
                               WHEN r.language IS NULL OR TRIM(r.language) = '' THEN 1
                               ELSE 2
                           END ASC,
                           r.discoveredAt ASC, r.id ASC
                   ) AS chapterRowNumber
            FROM relevant r
        ), eligible AS (
            SELECT rk.id as chapterId, rk.name as chapterName, rk.chapterNumber, rk.dateUpload,
                   rk.mangaId, rk.sourceId, rk.read, rk.discoveredAt, rk.downloadStatus,
                   m.title as mangaTitle, m.coverUrl, m.canonicalId
            FROM ranked rk
            INNER JOIN manga m ON rk.mangaId = m.id
            INNER JOIN baselines b2 ON b2.mangaId = rk.mangaId
            WHERE rk.chapterRowNumber = 1
              AND rk.discoveredAt > m.addedAt
              AND rk.discoveredAt > b2.minDisc
        ), newer_counts AS (
            SELECT mangaId, discoveredAt,
                   SUM(rowsAtTimestamp) OVER (
                       PARTITION BY mangaId
                       ORDER BY discoveredAt DESC
                       ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING
                   ) as newerCount
            FROM (SELECT mangaId, discoveredAt, COUNT(*) as rowsAtTimestamp FROM eligible GROUP BY mangaId, discoveredAt)
        )
        SELECT e.chapterId, e.chapterName, e.chapterNumber, e.dateUpload,
               e.mangaId, e.mangaTitle, e.coverUrl, e.sourceId, e.read, e.canonicalId, e.downloadStatus
        FROM eligible e
        LEFT JOIN newer_counts n ON n.mangaId = e.mangaId AND n.discoveredAt = e.discoveredAt
        WHERE COALESCE(n.newerCount, 0) < 20
        ORDER BY e.discoveredAt DESC
        LIMIT 500
    """)
    fun observeUpdates(): Flow<List<UpdateItem>>

    // lastReadAt = :nowAt u vsech "oznacit prectene" UPDATE - SyncRepository.chaptersToPush
    // filtruje push podle lastReadAt >= lastPushAt, takze bez zapisu casu by se hromadne
    // oznaceni nikdy neodeslalo do cloudu a pull by je mohl prepsat zpet (audit).
    @Query(
        "UPDATE chapter SET read = 1, lastReadAt = :nowAt, " +
            "progressUpdatedAt = CASE WHEN progressUpdatedAt > :nowAt + 300000 THEN :nowAt ELSE MAX(:nowAt, progressUpdatedAt + 1) END, " +
            "progressWriterId = '' WHERE mangaId IN (SELECT id FROM manga WHERE inLibrary = 1)"
    )
    suspend fun markAllRead(nowAt: Long = System.currentTimeMillis())

    @Query(
        "UPDATE chapter SET read = 1, lastPageRead = 0, lastReadAt = :nowAt, " +
            "progressUpdatedAt = CASE WHEN progressUpdatedAt > :nowAt + 300000 THEN :nowAt ELSE MAX(:nowAt, progressUpdatedAt + 1) END, " +
            "progressWriterId = '' WHERE mangaId IN (:mangaIds)"
    )
    suspend fun markAllReadForMangas(mangaIds: List<String>, nowAt: Long = System.currentTimeMillis())

    @Query("SELECT id FROM chapter WHERE downloadStatus IN ('QUEUED', 'DOWNLOADING')")
    suspend fun getActiveDownloadIds(): List<String>

    @Query("UPDATE chapter SET downloadStatus = 'NOT_DOWNLOADED' WHERE id IN (:ids) AND downloadStatus IN ('QUEUED', 'DOWNLOADING')")
    suspend fun resetActiveDownloads(ids: List<String>)

    /** Batched "označit přečtené" podle konkrétních id (na rozdíl od [markAllReadForMangas],
     * které bere celou mangu) - pro import historie ze zálohy (viz TachiyomiBackupImporter),
     * kde se dřív volalo [updateProgress] po jednom řádku pro každou nalezenou kapitolu. */
    @Query("SELECT * FROM chapter WHERE id IN (:chapterIds)")
    suspend fun getByIds(chapterIds: List<String>): List<ChapterEntity>

    @Query(
        "UPDATE chapter SET read = 0, lastPageRead = 0, lastScrollOffset = 0, lastReadAt = 0, " +
            "progressUpdatedAt = CASE WHEN progressUpdatedAt > :nowAt + 300000 THEN :nowAt ELSE MAX(:nowAt, progressUpdatedAt + 1) END, " +
            "progressWriterId = '' WHERE id IN (:chapterIds)"
    )
    suspend fun markUnreadByIds(chapterIds: List<String>, nowAt: Long = System.currentTimeMillis())

    @Query(
        "UPDATE chapter SET read = 1, lastPageRead = 0, lastReadAt = :nowAt, " +
            "progressUpdatedAt = CASE WHEN progressUpdatedAt > :nowAt + 300000 THEN :nowAt ELSE MAX(:nowAt, progressUpdatedAt + 1) END, " +
            "progressWriterId = '' WHERE id IN (:chapterIds)"
    )
    suspend fun markReadByIds(chapterIds: List<String>, nowAt: Long = System.currentTimeMillis())

    // ---- JIYU-114: evidence doruceni notifikaci + oddeleni seen od read ----

    @Query("SELECT * FROM notification_event WHERE mangaId IN (:mangaIds)")
    suspend fun getNotificationEvents(mangaIds: List<String>): List<com.haise.jiyu.data.db.entity.NotificationEventEntity>

    /** Evidence se vklada az v okamziku zpracovani notifikacni davky. Duplicitni
     * radky jsou neškodne (lookup je EXISTS), ale IGNORE je stejne cistsi. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertNotificationEvents(events: List<com.haise.jiyu.data.db.entity.NotificationEventEntity>)

    /** Recovery sweep (JIYU-114): nedavno objevene kapitoly v knihovne, bez ohledu
     * na evidenci - filtr evidence se aplikuje az v Kotlinu, kde je languageFamily
     * normalizace. Slouzi k dohnani notifikaci ztracenych padnutim workera mezi
     * insertem kapitol a odeslanim notifikace. */
    @Query(
        """SELECT c.* FROM chapter c INNER JOIN manga m ON m.id = c.mangaId
           WHERE m.inLibrary = 1 AND c.isFallbackSource = 0
             AND c.discoveredAt > m.addedAt AND c.discoveredAt >= :since"""
    )
    suspend fun getRecentlyDiscoveredChapters(since: Long): List<ChapterEntity>

    /** Oznaci vsechny dosud nevidene novinky za videne - vola se pri otevreni
     * feedu Novinky (badge se ukldizi skrze seenAt, ne pres pocitadlo). */
    @Query(
        """UPDATE chapter SET seenAt = :nowAt
           WHERE seenAt IS NULL AND isFallbackSource = 0
             AND discoveredAt > (SELECT addedAt FROM manga WHERE manga.id = chapter.mangaId)"""
    )
    suspend fun markAllUpdatesSeen(nowAt: Long = System.currentTimeMillis())

    /** Badge novinek - pocet neviděnych update-eligible kapitol s dedupem per
     * (mangaId, cislo) pro cislovane a per id pro bezciselne, konzistentni
     * se zobrazenim feedu. */
    @Query(
        """SELECT COUNT(DISTINCT CASE WHEN c.chapterNumber > 0
             THEN c.mangaId || '#' || c.chapterNumber
             ELSE c.mangaId || '@' || c.id END)
           FROM chapter c INNER JOIN manga m ON m.id = c.mangaId
           WHERE m.inLibrary = 1 AND c.isFallbackSource = 0 AND c.seenAt IS NULL
             AND c.discoveredAt > m.addedAt AND c.discoveredAt > 0"""
    )
    fun observeUnseenUpdatesCount(): kotlinx.coroutines.flow.Flow<Int>
}

/** Projekce pro [ChapterDao.getChapterKeys] - jen dva sloupce, zadne nacitani celych radku. */
data class ChapterKeyProjection(
    val chapterNumber: Float,
    val language: String?,
)

/** Projekce pro [ChapterDao.getHostChapterMeta] - stačí pro watermark i JIYU-112 klíče bez čtení celých řádků. */
data class HostChapterMetaProjection(
    val url: String,
    val chapterNumber: Float,
    val language: String?,
)
