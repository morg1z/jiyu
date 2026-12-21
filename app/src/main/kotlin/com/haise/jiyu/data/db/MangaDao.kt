package com.haise.jiyu.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import com.haise.jiyu.data.db.entity.MangaEntity
import kotlinx.coroutines.flow.Flow

data class ContinueReadingItem(
    @Embedded val manga: MangaEntity,
    val lastChapterName: String?,
    val lastChapterNumber: Float?,
    /** `read` poslední rozečtené kapitoly - null, když `lastReadChapterId` neexistuje (LEFT JOIN). */
    val lastChapterRead: Boolean?,
    /** 0-based index poslední čtené stránky poslední rozečtené kapitoly. */
    val lastPageRead: Int?,
    /** Reálný počet stranek poslední kapitoly - `verifiedPageCount` (online čtení) před
     * `pageCount` (stažené); null/0 = neznámý (staré záznamy, ještě neotevřená kapitola). */
    val lastPageCount: Int?,
)

@Dao
interface MangaDao {

    @Upsert
    suspend fun upsert(manga: MangaEntity)

    @Query("SELECT * FROM manga WHERE inLibrary = 1 ORDER BY title ASC")
    fun observeLibrary(): Flow<List<MangaEntity>>

    @Query("SELECT * FROM manga WHERE id = :id")
    suspend fun getById(id: String): MangaEntity?

    @Query("SELECT * FROM manga WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<MangaEntity>

    // JIYU-30: vsechny edice kanonicke grupy - logical-chapter analyza potrebuje
    // sjednoceni kapitol napric edicemi (edice A ma 23,25; edice B ma 24).
    @Query("SELECT * FROM manga WHERE canonicalId = :canonicalId AND canonicalId != ''")
    suspend fun getByCanonicalId(canonicalId: String): List<MangaEntity>

    // stateChangedAt/writerId: razitko zmeny stavu pro sync LWW (JIYU-02/05). Lokalni akce
    // nechavaji vychozi "ted a z tohoto zarizeni"; sync pull predava cas/writer vzdalene zmeny
    // explicitne, aby se pri pristim pushi cas neinfloval a LWW zustal korektni.
    @Query("UPDATE manga SET inLibrary = :inLibrary, libraryStateChangedAt = :stateChangedAt, libraryStateWriterId = :writerId WHERE id = :id")
    suspend fun setInLibrary(id: String, inLibrary: Boolean, stateChangedAt: Long = System.currentTimeMillis(), writerId: String = "")

    @Query("SELECT * FROM manga WHERE id = :id")
    fun observeById(id: String): Flow<MangaEntity?>

    @Query("SELECT * FROM manga WHERE inLibrary = 1 ORDER BY title ASC")
    suspend fun getAllLibrary(): List<MangaEntity>

    @Upsert
    suspend fun upsertAll(manga: List<MangaEntity>)

    // JIYU-35: cte se vzdy jedna edice najednou - stejny titul (kanonicka grupa) se
    // v "nedavno ctem" nesmi objevit dvakrat; reprezentant = naposledy ctena edice
    // (prvni v serazeni). rn sloupec Room ignoruje.
    @Query("""
        SELECT * FROM (
            SELECT *, ROW_NUMBER() OVER (
                PARTITION BY CASE WHEN canonicalId = '' THEN id ELSE canonicalId END
                ORDER BY lastReadAt DESC, id
            ) AS rn
            FROM manga WHERE inLibrary = 1 AND lastReadAt > 0
        ) WHERE rn = 1 ORDER BY lastReadAt DESC LIMIT 20
    """)
    fun observeRecentlyRead(): Flow<List<MangaEntity>>

    // JIYU-35: pokracovani v cteni ukazuje kanonicky titul jednou - reprezentant
    // je edice, kterou uzivatel naposledy cetl (jeji progress se zobrazi; cte se
    // vzdy jen jedna edice najednou). rn sloupec Room ignoruje.
    @Query("""
        SELECT * FROM (
            SELECT m.*, c.name as lastChapterName, c.chapterNumber as lastChapterNumber,
                   c.read as lastChapterRead, c.lastPageRead as lastPageRead,
                   COALESCE(c.verifiedPageCount, NULLIF(c.pageCount, 0)) as lastPageCount,
                   ROW_NUMBER() OVER (
                       PARTITION BY CASE WHEN m.canonicalId = '' THEN m.id ELSE m.canonicalId END
                       ORDER BY m.lastReadAt DESC, m.id
                   ) AS rn
            FROM manga m
            LEFT JOIN chapter c ON c.id = m.lastReadChapterId
            WHERE m.inLibrary = 1 AND m.lastReadAt > 0 AND (:type = 'ALL' OR m.contentType = :type)
        ) WHERE rn = 1
        ORDER BY lastReadAt DESC, id LIMIT :limit
    """)
    fun observeContinueReading(type: String, limit: Int): Flow<List<ContinueReadingItem>>

    /** Jednorázová varianta [observeContinueReading] pro home-screen widgety - widget
     * rekomponuje mimo appkové Flow kolekce a potřebuje jeden snapshot. */
    @Query("""
        SELECT * FROM (
            SELECT m.*, c.name as lastChapterName, c.chapterNumber as lastChapterNumber,
                   c.read as lastChapterRead, c.lastPageRead as lastPageRead,
                   COALESCE(c.verifiedPageCount, NULLIF(c.pageCount, 0)) as lastPageCount,
                   ROW_NUMBER() OVER (
                       PARTITION BY CASE WHEN m.canonicalId = '' THEN m.id ELSE m.canonicalId END
                       ORDER BY m.lastReadAt DESC, m.id
                   ) AS rn
            FROM manga m
            LEFT JOIN chapter c ON c.id = m.lastReadChapterId
            WHERE m.inLibrary = 1 AND m.lastReadAt > 0
        ) WHERE rn = 1
        ORDER BY lastReadAt DESC, id LIMIT :limit
    """)
    suspend fun getContinueReadingSnapshot(limit: Int): List<ContinueReadingItem>

    /** Jednorázový dotaz na jeden titul se stejným tvarem jako [observeContinueReading] -
     * pro widget s obálkou (CoverWidget), kde je titul předem vybraný v konfiguraci. */
    @Query("""
        SELECT m.*, c.name as lastChapterName, c.chapterNumber as lastChapterNumber,
               c.read as lastChapterRead, c.lastPageRead as lastPageRead,
               COALESCE(c.verifiedPageCount, NULLIF(c.pageCount, 0)) as lastPageCount
        FROM manga m
        LEFT JOIN chapter c ON c.id = m.lastReadChapterId
        WHERE m.id = :mangaId
    """)
    suspend fun getContinueReadingForManga(mangaId: String): ContinueReadingItem?

    // JIYU-35: kanonicky titul v "nedavno pridanych" jednou - reprezentantem skupiny
    // je naposledy pridana edice (uzivatel ji prave pridal, tu ceka). Pristup k ostatnim
    // edicim zustava pres detail (agregace edici), grid knihovny se nemeni.
    // rn sloupec vysledku Room ignoruje (mapuje jen zname sloupce entity).
    @Query("""
        SELECT * FROM (
            SELECT *, ROW_NUMBER() OVER (
                PARTITION BY CASE WHEN canonicalId = '' THEN id ELSE canonicalId END
                ORDER BY addedAt DESC, id
            ) AS rn
            FROM manga WHERE inLibrary = 1 AND (:type = 'ALL' OR contentType = :type)
        ) WHERE rn = 1 ORDER BY addedAt DESC, id LIMIT :limit
    """)
    fun observeRecentlyAdded(type: String, limit: Int): Flow<List<MangaEntity>>

    @Query("""
        SELECT * FROM manga
        WHERE inLibrary = 1 AND readingStatus = 'COMPLETED' AND (:type = 'ALL' OR contentType = :type)
        ORDER BY lastUpdated DESC, id LIMIT :limit
    """)
    fun observeCompleted(type: String, limit: Int): Flow<List<MangaEntity>>

    @Query("UPDATE manga SET readerDirectionOverride = :direction WHERE id = :mangaId")
    suspend fun setReaderDirection(mangaId: String, direction: String?)

    @Query("SELECT genres FROM manga WHERE inLibrary = 1 AND genres != ''")
    suspend fun getAllLibraryGenres(): List<String>

    @Query("SELECT author FROM manga WHERE inLibrary = 1 AND author IS NOT NULL AND author != ''")
    // Ne List<String?> - dotaz sám filtruje `author IS NOT NULL`, takže Room do výsledku null
    // nikdy nedá a nullable typ jen nutil volajícího psát větev, která nemůže nastat.
    suspend fun getAllLibraryAuthors(): List<String>

    @Query("UPDATE manga SET autoDownload = :enabled WHERE id = :id")
    suspend fun setAutoDownload(id: String, enabled: Boolean)

    @Query("UPDATE manga SET userRating = :rating WHERE id = :id")
    suspend fun setRating(id: String, rating: Int?)

    @Query("UPDATE manga SET excludeFromUpdates = :exclude WHERE id = :id")
    suspend fun setExcludeFromUpdates(id: String, exclude: Boolean)

    /** `url` samo o sobě není napříč zdroji unikátní (relativní cesty typu "/manga/1" se
     * opakují), proto se vždy hledá spolu se `sourceId` (viz TachiyomiBackupImporter). */
    @Query("SELECT * FROM manga WHERE sourceId = :sourceId AND url = :url LIMIT 1")
    suspend fun getMangaBySourceAndUrl(sourceId: String, url: String): MangaEntity?

    @Query("UPDATE manga SET malId = :malId WHERE id = :id")
    suspend fun setMalId(id: String, malId: Int?)

    @Query("UPDATE manga SET malScore = :score WHERE id = :id")
    suspend fun setMalScore(id: String, score: Float?)

    @Query("UPDATE manga SET malStatus = :status WHERE id = :id")
    suspend fun setMalStatus(id: String, status: String?)

    @Query("UPDATE manga SET kitsuId = :kitsuId WHERE id = :id")
    suspend fun setKitsuId(id: String, kitsuId: String?)

    /** Volitelný kontext pro AI překladač (viz [com.haise.jiyu.data.db.entity.MangaEntity.translationContextNote]) - NULL/prázdné = žádný. */
    @Query("UPDATE manga SET translationContextNote = :note WHERE id = :id")
    suspend fun setTranslationContextNote(id: String, note: String?)

    @Query("UPDATE manga SET kitsuScore = :score WHERE id = :id")
    suspend fun setKitsuScore(id: String, score: Float?)

    @Query("UPDATE manga SET mangaUpdatesId = :seriesId WHERE id = :id")
    suspend fun setMangaUpdatesId(id: String, seriesId: Long?)

    /** Vazani na Comick Library API entry (opaque HID) - viz ComickImportManager. */
    @Query("UPDATE manga SET comickHid = :hid WHERE id = :id")
    suspend fun setComickHid(id: String, hid: String?)

    @Query("SELECT * FROM manga WHERE comickHid = :hid LIMIT 1")
    suspend fun findByComickHid(hid: String): MangaEntity?

    /** Jako [findByComickHid], ale jen pro tituly v knihovně - pro pasivni sync
     * (pullLibrarySync), ktery nesmi "ozivit" uzivatelem odebrany titul: bez filtru
     * by applyProgress na takovem radku znovu nastavil lastReadAt > 0 a browsed
     * cleanup (ktery vyzaduje lastReadAt = 0) by ho uz nikdy nesmazal. Import
     * tombstone schvalne matchuje pres nefiltrovany findByComickHid/getMangaBySourceAndUrl
     * a applyEntry ho vrati do knihovny (import = vedomy akt). */
    @Query("SELECT * FROM manga WHERE comickHid = :hid AND inLibrary = 1 LIMIT 1")
    suspend fun findByComickHidInLibrary(hid: String): MangaEntity?

    /** Importovane Comick tituly bez stazeneho seznamu kapitol - pro start-up backfill
     * (viz ComickImportManager.backfillMissingChapterLists). */
    @Query("""
        SELECT * FROM manga WHERE sourceId = 'comick' AND comickHid IS NOT NULL
        AND inLibrary = 1 AND lastChapterRefreshAt = 0
        AND NOT EXISTS (SELECT 1 FROM chapter c WHERE c.mangaId = manga.id)
    """)
    suspend fun comickMangaMissingChapters(): List<MangaEntity>

    /** Importovane Comick tituly bez zanru - import vytvari radek s genres="",
     *  detail-refresh (ktery je persistuje) se normalne stane az pri otevreni detailu,
     *  takze statistika "Oblibene zanry" je u ciste importovane knihovny prazdna.
     *  Pro start-up backfill (viz ComickImportManager.backfillMissingChapterLists). */
    @Query("""
        SELECT * FROM manga WHERE sourceId = 'comick' AND comickHid IS NOT NULL
        AND inLibrary = 1 AND genres = '' AND detailFetchedAt = 0
    """)
    suspend fun comickMangaMissingGenres(): List<MangaEntity>

    /** Zapamatovany realny zdroj ComicK titulu - viz MangaEntity.resolvedMangaId. */
    @Query("UPDATE manga SET resolvedMangaId = :resolvedMangaId WHERE id = :id")
    suspend fun setResolvedManga(id: String, resolvedMangaId: String?)

    /** ComicK tituly, jejichz zapamatovany realny zdroj je [resolvedMangaId] - pouziva
     *  propagateReadProgressToLinkedChapters k doplneni fallback linku a posunu
     *  "Pokracovat" pri cteni dal na realnem zdroji. Index na resolvedMangaId. */
    @Query("SELECT * FROM manga WHERE resolvedMangaId = :resolvedMangaId AND inLibrary = 1")
    suspend fun findByResolvedSource(resolvedMangaId: String): List<MangaEntity>

    @Query("UPDATE manga SET readingTimeMs = readingTimeMs + :deltaMs WHERE id = :id")
    suspend fun addReadingTime(id: String, deltaMs: Long)

    @Query("UPDATE manga SET lastReadChapterId = :chapterId, lastReadAt = :time WHERE id = :mangaId")
    suspend fun updateLastReadChapterAndTime(mangaId: String, chapterId: String, time: Long)

    /** Protějšek [ManualTranslationDao.relinkChapter] pro `manga.lastReadChapterId` - bez tohohle by
     * po [ChapterDao.relink] ukazoval na neexistující (staré) id kapitoly a "Pokračovat čtení" by
     * na widgetu/domovské obrazovce přestalo fungovat pro relinkovanou kapitolu. */
    @Query("UPDATE manga SET lastReadChapterId = :newChapterId WHERE lastReadChapterId = :oldChapterId")
    suspend fun relinkLastReadChapter(oldChapterId: String, newChapterId: String)

    /** Cílený zápis po opravě odkazu (viz MangaRepository.recoverMangaLink) - mění jen url/title/cover, nic dalšího. */
    @Query("UPDATE manga SET url = :url, title = :title, coverUrl = COALESCE(:coverUrl, coverUrl) WHERE id = :id")
    suspend fun relinkManga(id: String, url: String, title: String, coverUrl: String?)

    /** Protějšek [relinkManga] pro přesun titulu na JINÝ zdroj (viz MangaRepository.relinkMangaToSource) -
     * mění navíc sourceId; `id` se NIKDY nemění (stabilní identita - manga_category na ni má FK
     * bez ON UPDATE CASCADE). */
    @Query("UPDATE manga SET sourceId = :sourceId, url = :url, title = :title, coverUrl = COALESCE(:coverUrl, coverUrl) WHERE id = :id")
    suspend fun relinkMangaSource(id: String, sourceId: String, url: String, title: String, coverUrl: String?)

    /** Zápis výsledku katalogové verifikace typu (viz MangaRepository.verifyContentType) -
     * `resolvedType == null` = oracle nic nenašel, jen se označí jako ověřené (ať se to
     * nezkouší při každém refreshi). Jinak zapíše ověřený typ + flag najednou. */
    @Query("UPDATE manga SET contentType = COALESCE(:resolvedType, contentType), contentTypeVerified = 1 WHERE id = :mangaId")
    suspend fun markContentTypeResolved(mangaId: String, resolvedType: String?)

    // Doplnek ChapterDao.resetProgressForManga - manga radek se pri odebrani z knihovny
    // take nemaze, takze "Pokracovat X" a cas cteni by jinak po znovu-pridani ukazovaly
    // stary stav z doby pred odebranim.
    @Query("UPDATE manga SET lastReadChapterId = NULL, lastReadAt = 0, readingTimeMs = 0 WHERE id = :id")
    suspend fun resetReadProgress(id: String)

    @Query("UPDATE manga SET readingStatus = :status WHERE id = :id")
    suspend fun setReadingStatus(id: String, status: String?)

    /** Varianta s razitkem: lokalni zapis = "now", Comick remote aplikace = `updated_at`
     *  z entry (conflict resolution pull syncu - viz MangaEntity.statusUpdatedAt). */
    @Query("UPDATE manga SET readingStatus = :status, statusUpdatedAt = :statusUpdatedAt WHERE id = :id")
    suspend fun setReadingStatusAt(id: String, status: String?, statusUpdatedAt: Long)

    /** Razitko uspesneho detail fetchu (backfill konvergence - viz MangaEntity). */
    @Query("UPDATE manga SET detailFetchedAt = :at WHERE id = :id")
    suspend fun setDetailFetchedAt(id: String, at: Long)

    /** Razitko uspesneho refreshChapters (backfill konvergence + update throttling). */
    @Query("UPDATE manga SET lastChapterRefreshAt = :at WHERE id = :id")
    suspend fun setChapterRefreshAt(id: String, at: Long)

    @Query("SELECT * FROM manga WHERE inLibrary = 1 AND readingStatus = :status ORDER BY title ASC")
    fun observeByReadingStatus(status: String): Flow<List<MangaEntity>>

    @Query("UPDATE manga SET isFavorite = :favorite WHERE id = :id")
    suspend fun setFavorite(id: String, favorite: Boolean)

    // JIYU-35: kanonicka dila jako observeLibraryCount - oblibeni titulu je vlastnost
    // dila, ne edice; dve oblibene edice tehoz titulu pocitaji jednou.
    @Query("SELECT COUNT(DISTINCT CASE WHEN canonicalId = '' THEN id ELSE canonicalId END) FROM manga WHERE inLibrary = 1 AND isFavorite = 1")
    fun observeFavoriteCount(): Flow<Int>

    // JIYU-35: pocita kanonicka dila, ne zdrojove zaznamy - duplicitni edice tehoz
    // titulu (uzivatelem potvrzene grupovani) se pocitaji jednou. Defenzivne: radek
    // bez canonicalId (jeste neopraveny import) se pocita jako samostatne dilo,
    // aby se prazdna skupina neslipla do jedne.
    @Query("SELECT COUNT(DISTINCT CASE WHEN canonicalId = '' THEN id ELSE canonicalId END) FROM manga WHERE inLibrary = 1")
    fun observeLibraryCount(): Flow<Int>

    // ── Statistiky (obrazovka ExtendedStatsScreen) ────────────────────────────

    // JIYU-35: hodnoceni se vaze na dilo - ohodnocena edice zpusobi, ze se kanonicky
    // titul pocita jako ohodnoceny jednou (at ma hodnoceni jedna nebo vsechny edice).
    @Query("SELECT COUNT(DISTINCT CASE WHEN canonicalId = '' THEN id ELSE canonicalId END) FROM manga WHERE inLibrary = 1 AND userRating IS NOT NULL AND userRating > 0")
    suspend fun countRatedInLibrary(): Int

    /** Nejstarší přidání titulu do knihovny - obdoba "member since" ze souhrnu účtu
     * (addedAt = 0 u starých záznamů z doby před zavedením sloupce, proto filtr). */
    @Query("SELECT MIN(addedAt) FROM manga WHERE inLibrary = 1 AND addedAt > 0")
    suspend fun earliestLibraryAddedAt(): Long?

    @Query("SELECT MAX(lastReadAt) FROM manga WHERE inLibrary = 1")
    suspend fun latestLibraryReadAt(): Long?

    // ── Úklid jen prohlížené mangy - viz [deleteBrowsedManga] ──────────────────────────
    /**
     * ID mangy, kterou lze bezpečně smazat: není v knihovně, není oblíbená, nikdy se nečetla,
     * není v žádné kategorii, nemá staženou ani právě stahovanou (QUEUED/DOWNLOADING) kapitolu
     * a nevlastní kapitolu, na kterou aktuálně
     * ukazuje nějaký fallbackChapterId (viz SourceResolverViewModel.resolveCompleteChapter -
     * preview-manga vytvořená přes openPreview při kontrole alternativních zdrojů má přesně
     * profil "jen prohlížené", ale je to naučená, trvale zapsaná náhrada za kapitolu s málo
     * stránkami - smazáním by se nenávratně ztratila, i když dangling redirect zpět na
     * originál appku nerozbije, jen naučenou kontrolu tiše zahodí).
     *
     * Každá podmínka brání jiné ztrátě; nejádnou z nich nevyhazuj bez náhrady. Stažená kapitola
     * je z nich nejzákeřnější - smazáním záznamu by soubory zůstaly ležet na disku a už by na
     * ně nic neukazovalo.
     */
    @Query(
        """
        SELECT id FROM manga
        WHERE inLibrary = 0
          AND isFavorite = 0
          AND lastReadAt = 0
          AND id NOT IN (SELECT DISTINCT mangaId FROM read_history)
          AND id NOT IN (SELECT DISTINCT mangaId FROM manga_category)
          -- User-authored data: poznamka/tag/glosar/manualni preklad jsou jedina cast
          -- databaze, kterou stroj sam nevyrobi - browsed cleanup je musi chranit stejne
          -- jako knihovnu/historii, jinak preview->poznamka->restart = navzdy smazano
          -- (audit DB-1).
          AND id NOT IN (SELECT DISTINCT mangaId FROM manga_note)
          AND id NOT IN (SELECT DISTINCT mangaId FROM manga_tag)
          AND id NOT IN (SELECT DISTINCT mangaId FROM glossary_entry)
          AND id NOT IN (
              SELECT DISTINCT mangaId FROM chapter
              WHERE id IN (SELECT DISTINCT chapterId FROM manual_translation)
          )
          AND id NOT IN (
              SELECT DISTINCT mangaId FROM chapter
              WHERE localPath IS NOT NULL OR downloadStatus IN ('QUEUED', 'DOWNLOADING')
          )
          AND id NOT IN (
              SELECT DISTINCT mangaId FROM chapter
              WHERE id IN (SELECT fallbackChapterId FROM chapter WHERE fallbackChapterId IS NOT NULL)
          )
          -- Zapamatovany realny zdroj ComicK titulu (manga.resolvedMangaId) - smazanim
          -- by se ztratila "fast path" SourceResolverViewModelu a pristi otevreni
          -- kapitoly by znovu spustilo sweep vsech zdroju.
          AND id NOT IN (SELECT resolvedMangaId FROM manga WHERE resolvedMangaId IS NOT NULL)
          -- Totéž pro source_resolution tabulku (multikandidatska resoluce) - drive se
          -- hlidal jen manga.resolvedMangaId, takze resolved cil z source_resolution
          -- radek mohl byt smazan a pointer zustal viset (audit #11).
          AND id NOT IN (SELECT resolvedMangaId FROM source_resolution)
        """
    )
    suspend fun browsedMangaIds(): List<String>

    @Transaction
    suspend fun deleteChildrenOfManga(ids: List<String>) {
        // manual_translation/translated_page/translated_novel nemaji vlastni mangaId sloupec,
        // jen chapterId (translated_* dokonce jen jako predponu composite id) - VSECHNY MUSI
        // bezet PRED deleteChaptersOfManga, jinak uz poddotaz/JOIN proti tabulce chapter nic
        // nenajde (viz audit nalez "read_history/translated_* nikdy nemazane, sirotci po
        // smazani mangy" - puvodne to platilo uz jen pro manual_translation/glossary_entry).
        deleteManualTranslationsOfManga(ids)
        deleteTranslatedPagesOfManga(ids)
        deleteTranslatedNovelsOfManga(ids)
        deleteGlossaryOfManga(ids)
        deleteGlossarySuggestionsOfManga(ids)
        deleteReadHistoryOfManga(ids)
        deleteChaptersOfManga(ids)
        deleteNotesOfManga(ids)
        deleteTagsOfManga(ids)
        // source_resolution radky mazanych ComicK rodicu + ukazatele na mazane resolved
        // cile - tabulka nema FK, takze bez tohohle po kazdem cisteni pribyvali sirotci
        // (audit #11). Ukazatel jen vynulujeme (resolvedMangaId neni nullable v entite,
        // ale "" = "nevyreseno" - resolver ho pak ignoruje a pri dalsim otevreni
        // dosweepuje), radek s candidatesJson muzeme smazat jen kdyz zmizi i rodic.
        deleteSourceResolutionsOfManga(ids)
        clearSourceResolutionTargetsOfManga(ids)
        deleteChapterFeedStatesOfManga(ids)
    }

    @Query("""
        DELETE FROM manual_translation
        WHERE chapterId IN (SELECT id FROM chapter WHERE mangaId IN (:ids))
    """)
    suspend fun deleteManualTranslationsOfManga(ids: List<String>)

    // translated_page/translated_novel nemaji chapterId sloupec, jen "$chapterId::..." jako
    // predponu primarniho klice id (viz TranslatedPageEntity/TranslatedNovelEntity) - proto
    // join pres chapter.id misto primeho IN poddotazu. Porovnani pres substr(...) = ..., ne
    // LIKE - chapterId je "$sourceId::$url" a URL bezne obsahuje '%'/'_', coz by LIKE vzalo
    // jako wildcard misto doslovneho znaku (viz TranslatedPageDao.relinkChapter).
    @Query("""
        DELETE FROM translated_page
        WHERE id IN (
            SELECT tp.id FROM translated_page tp
            INNER JOIN chapter c ON substr(tp.id, 1, length(c.id) + 2) = c.id || '::'
            WHERE c.mangaId IN (:ids)
        )
    """)
    suspend fun deleteTranslatedPagesOfManga(ids: List<String>)

    @Query("""
        DELETE FROM translated_novel
        WHERE id IN (
            SELECT tn.id FROM translated_novel tn
            INNER JOIN chapter c ON substr(tn.id, 1, length(c.id) + 2) = c.id || '::'
            WHERE c.mangaId IN (:ids)
        )
    """)
    suspend fun deleteTranslatedNovelsOfManga(ids: List<String>)

    @Query("DELETE FROM read_history WHERE mangaId IN (:ids)")
    suspend fun deleteReadHistoryOfManga(ids: List<String>)

    @Query("DELETE FROM glossary_entry WHERE mangaId IN (:ids)")
    suspend fun deleteGlossaryOfManga(ids: List<String>)

    // glossary_suggestion je strojove regenerovatelna (nechrani mangu v browsed cleanup jako
    // user-authored glossary_entry vyse), ale mazat se s mangou musi - jinak po cisteni zbyvaji
    // sirotci bez FK ochrany (tabulku zavedla migrace 57->58).
    @Query("DELETE FROM glossary_suggestion WHERE mangaId IN (:ids)")
    suspend fun deleteGlossarySuggestionsOfManga(ids: List<String>)

    @Query("DELETE FROM chapter WHERE mangaId IN (:ids)")
    suspend fun deleteChaptersOfManga(ids: List<String>)

    @Query("DELETE FROM manga_note WHERE mangaId IN (:ids)")
    suspend fun deleteNotesOfManga(ids: List<String>)

    @Query("DELETE FROM manga_tag WHERE mangaId IN (:ids)")
    suspend fun deleteTagsOfManga(ids: List<String>)

    @Query("DELETE FROM manga WHERE id IN (:ids)")
    suspend fun deleteMangaByIds(ids: List<String>)

    @Query("DELETE FROM source_resolution WHERE comickMangaId IN (:ids)")
    suspend fun deleteSourceResolutionsOfManga(ids: List<String>)

    @Query("""
        UPDATE source_resolution SET resolvedMangaId = '', resolvedAt = 0
        WHERE resolvedMangaId IN (:ids)
    """)
    suspend fun clearSourceResolutionTargetsOfManga(ids: List<String>)

    @Query("DELETE FROM chapter_feed_state WHERE mangaId IN (:ids)")
    suspend fun deleteChapterFeedStatesOfManga(ids: List<String>)
}
