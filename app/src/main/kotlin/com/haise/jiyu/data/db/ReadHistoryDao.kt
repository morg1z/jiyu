package com.haise.jiyu.data.db

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import kotlinx.coroutines.flow.Flow

data class DayCount(val day: String, val count: Int)

@Dao
interface ReadHistoryDao {
    /** JIYU-22: eventova historie - KAZDA session je novy radek (insert, ne upsert).
     *  Zapisuje se jednou za session ctecky - viz ReaderViewModel. */
    @androidx.room.Insert
    suspend fun record(entry: ReadHistoryEntity)

    /** Pocet RUZNYCH kapitol, ktere kdy mely cteci session - statistika "skutecne
     *  precteno v Jiyu" (na rozdil od read-flagu, ktery umi i import/manual mark). */
    // JIYU-35: kanonicky+logicky dedup - tatoz kapitola prectena ve dvou edicich
    // (jine chapterId per edice) se pocita jednou. LEFT JOIN fallbacky: smazana
    // kapitola/manga (refresh, uklid) se pocita podle historickych id jako driv,
    // at statistika zahodne mazanim radku neubiva.
    @Query("""
        SELECT COUNT(*) FROM (
            SELECT DISTINCT
                COALESCE(NULLIF(m.canonicalId, ''), h.mangaId) AS canonKey,
                (CASE WHEN c.chapterNumber > 0 THEN CAST(c.chapterNumber AS TEXT) ELSE h.chapterId END) AS chapterKey
            FROM read_history h
            LEFT JOIN chapter c ON c.id = h.chapterId
            LEFT JOIN manga m ON m.id = h.mangaId
        )
    """)
    suspend fun countDistinctReadChapters(): Int

    // Obalka se necte primo ze snapshotu, ale zije pres join na manga tabulku:
    // historie si coverUrl zmrazuje v okamziku cteni a resolved ComicK kapitola
    // tehdy casto jeste nema detail (coverUrl null) - snapshot by zustal prazdny
    // navzdy, i kdyz se obalka mezitim do entity dotahla. Druhy fallback je ComicK
    // rodic (resolvedMangaId ukazuje rodic -> tato entita), kde obalka katalogu
    // je skoro vzdy. Teprve kdyz oboji chybi, padne se na ulozeny snapshot.
    @Query("""
        SELECT h.id, h.chapterId, h.mangaId, h.mangaTitle,
               COALESCE(
                   NULLIF(m.coverUrl, ''),
                   (SELECT p.coverUrl FROM manga p
                     WHERE p.resolvedMangaId = h.mangaId
                       AND p.coverUrl IS NOT NULL AND p.coverUrl != '' LIMIT 1),
                   h.coverUrl
               ) AS coverUrl,
               h.chapterName, h.readAt
        FROM read_history h
        LEFT JOIN manga m ON m.id = h.mangaId
        ORDER BY h.readAt DESC LIMIT 200
    """)
    fun observeRecent(): Flow<List<ReadHistoryEntity>>

    @Query("SELECT * FROM read_history WHERE mangaId = :mangaId ORDER BY readAt DESC")
    fun observeForManga(mangaId: String): Flow<List<ReadHistoryEntity>>

    @Query("DELETE FROM read_history WHERE chapterId = :chapterId")
    suspend fun delete(chapterId: String)

    @Query("DELETE FROM read_history WHERE mangaId = :mangaId")
    suspend fun deleteForManga(mangaId: String)

    /** Protějšek [com.haise.jiyu.data.db.ManualTranslationDao.relinkChapter] - `chapterId` je
     * tady navíc primární klíč, ale SQLite dovolí UPDATE i na PK sloupec. Bez tohohle by po
     * relinku (viz MangaRepository.recoverMangaLink) historie čtení ukazovala na neexistující
     * staré id kapitoly. */
    // OR REPLACE - viz ChapterDao.relink (audit DB-2): kolize chapterId PK by jinak
    // shodila celou relink transakci.
    @Query("UPDATE OR REPLACE read_history SET chapterId = :newChapterId WHERE chapterId = :oldChapterId")
    suspend fun relinkChapter(oldChapterId: String, newChapterId: String)

    @Query("DELETE FROM read_history")
    suspend fun deleteAll()

    // 'localtime' modifikator - bez nej strftime pocita hranice dne v UTC, takze pozdne
    // nocni cteni v casove zone pred UTC muze skoncit prirazene k jinemu kalendarnimu dni,
    // nez ve kterem uzivatel doopravdy cetl (nahlaseno v auditu).
    @Query("""
        SELECT strftime('%Y-%m-%d', readAt/1000, 'unixepoch', 'localtime') as day, COUNT(*) as count
        FROM read_history WHERE readAt >= :sinceMs
        GROUP BY day ORDER BY day ASC
    """)
    suspend fun getDailyReadCounts(sinceMs: Long): List<DayCount>

    @Query("SELECT * FROM read_history ORDER BY readAt DESC")
    suspend fun getAll(): List<ReadHistoryEntity>

    @androidx.room.Insert
    suspend fun insertAll(entries: List<ReadHistoryEntity>)

    /** Backup restore: autoincrement PK by pri reimportu teze zalohy zduplikoval eventy,
     *  proto preskoci radky, ktere uz v tabulce jsou (chapterId+readAt je prakticky
     *  unikatni podpis jedne session). */
    @Query("SELECT COUNT(*) FROM read_history WHERE chapterId = :chapterId AND readAt = :readAt")
    suspend fun countEvent(chapterId: String, readAt: Long): Int

    suspend fun upsertAll(entries: List<ReadHistoryEntity>) {
        val fresh = entries.filter { countEvent(it.chapterId, it.readAt) == 0 }
        if (fresh.isNotEmpty()) insertAll(fresh)
    }
}
