package com.haise.jiyu.perf

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.util.Log
import com.haise.jiyu.data.db.AppDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Experimentalni varianty feed dotazu (JIYU-41) - meri se vedle produkcni verze
 * nad stejnou databazi, aby slo udelat fer pred/po rozhodnuti. Vysledky v logcatu
 * pod `FeedVariants`. Zaroven kontrola bitove shody vysledku (stejne chapterId sety).
 */
@RunWith(AndroidJUnit4::class)
class FeedQueryVariantsTest {

    private fun runRaw(db: AppDatabase, sql: String): Pair<Int, Long> {
        val start = System.nanoTime()
        var rows = 0
        db.openHelper.writableDatabase.query(sql).use { c ->
            while (c.moveToNext()) rows++
        }
        return rows to (System.nanoTime() - start) / 1_000_000
    }

    private fun ids(db: AppDatabase, sql: String): Set<String> {
        val out = mutableSetOf<String>()
        db.openHelper.writableDatabase.query(sql).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    // V1: pushdown inLibrary filtru PRED window funkce (exaktne ekvivalentni -
    // partition klice jsou per-mangaId a inLibrary je vlastnost mangy).
    private val v1 = """
        WITH first_rows AS (
            SELECT c.id, c.name, c.chapterNumber, c.dateUpload, c.mangaId, c.sourceId, c.read, c.discoveredAt,
                   ROW_NUMBER() OVER (
                       PARTITION BY c.mangaId, c.chapterNumber
                       ORDER BY
                           CASE
                               WHEN LOWER(CASE WHEN INSTR(c.language, '-') > 0
                                               THEN SUBSTR(c.language, 1, INSTR(c.language, '-') - 1)
                                               ELSE IFNULL(c.language, '') END) = 'en' THEN 0
                               WHEN c.language IS NULL OR TRIM(c.language) = '' THEN 1
                               ELSE 2
                           END ASC,
                           c.discoveredAt ASC, c.id ASC
                   ) AS chapterRowNumber,
                   MIN(c.discoveredAt) OVER (PARTITION BY c.mangaId) AS minDiscoveredAt
            FROM chapter c
            INNER JOIN manga m0 ON c.mangaId = m0.id AND m0.inLibrary = 1
        ), eligible AS (
            SELECT f.id as chapterId, f.name as chapterName, f.chapterNumber, f.dateUpload,
                   f.mangaId, f.sourceId, f.read, f.discoveredAt,
                   m.title as mangaTitle, m.coverUrl
            FROM first_rows f
            INNER JOIN manga m ON f.mangaId = m.id
            WHERE m.inLibrary = 1
              AND f.chapterRowNumber = 1
              AND f.discoveredAt > m.addedAt
              AND f.discoveredAt > f.minDiscoveredAt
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
               e.mangaId, e.mangaTitle, e.coverUrl, e.sourceId, e.read
        FROM eligible e
        LEFT JOIN newer_counts n ON n.mangaId = e.mangaId AND n.discoveredAt = e.discoveredAt
        WHERE COALESCE(n.newerCount, 0) < 20
        ORDER BY e.discoveredAt DESC
        LIMIT 500
    """

    // V2: baseline predpocteny jednim agregacnim scanem, window jen nad kandidaty.
    // POZOR: reprezentant se vybira jen mezi post-baseline radky (o drobnost jina
    // semantika ve edge case reuploadu - zmerit potencial, rozhodnout zvlast).
    private val v2 = """
        WITH baselines AS (
            SELECT c.mangaId, MIN(c.discoveredAt) as minDisc
            FROM chapter c
            INNER JOIN manga m0 ON c.mangaId = m0.id AND m0.inLibrary = 1
            GROUP BY c.mangaId
        ), candidates AS (
            SELECT c.id, c.name, c.chapterNumber, c.dateUpload, c.mangaId, c.sourceId, c.read, c.discoveredAt, c.language
            FROM chapter c
            INNER JOIN manga m0 ON c.mangaId = m0.id AND m0.inLibrary = 1
            INNER JOIN baselines b ON b.mangaId = c.mangaId
            WHERE c.discoveredAt > b.minDisc AND c.discoveredAt > m0.addedAt
        ), ranked AS (
            SELECT ca.*,
                   ROW_NUMBER() OVER (
                       PARTITION BY ca.mangaId, ca.chapterNumber
                       ORDER BY
                           CASE
                               WHEN LOWER(CASE WHEN INSTR(ca.language, '-') > 0
                                               THEN SUBSTR(ca.language, 1, INSTR(ca.language, '-') - 1)
                                               ELSE IFNULL(ca.language, '') END) = 'en' THEN 0
                               WHEN ca.language IS NULL OR TRIM(ca.language) = '' THEN 1
                               ELSE 2
                           END ASC,
                           ca.discoveredAt ASC, ca.id ASC
                   ) AS chapterRowNumber
            FROM candidates ca
        ), eligible AS (
            SELECT r.id as chapterId, r.name as chapterName, r.chapterNumber, r.dateUpload,
                   r.mangaId, r.sourceId, r.read, r.discoveredAt,
                   m.title as mangaTitle, m.coverUrl
            FROM ranked r
            INNER JOIN manga m ON r.mangaId = m.id
            WHERE r.chapterRowNumber = 1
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
               e.mangaId, e.mangaTitle, e.coverUrl, e.sourceId, e.read
        FROM eligible e
        LEFT JOIN newer_counts n ON n.mangaId = e.mangaId AND n.discoveredAt = e.discoveredAt
        WHERE COALESCE(n.newerCount, 0) < 20
        ORDER BY e.discoveredAt DESC
        LIMIT 500
    """


    // V4: exaktni semantika V0 - window nad partitions s aspon jednim post-baseline
    // kandidatem, ale reprezentant se vybira mezi VSEMI radky partition (vcetne
    // baseline variant, ktere mohou rep ukradnout a tim kapitolu z feedu vytlacit -
    // zamyslene chovani: reupload existujici kapitoly neni novinka, viz JIYU-114).
    private val v4 = """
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
            SELECT c.id, c.name, c.chapterNumber, c.dateUpload, c.mangaId, c.sourceId, c.read, c.discoveredAt, c.language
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
                   rk.mangaId, rk.sourceId, rk.read, rk.discoveredAt,
                   m.title as mangaTitle, m.coverUrl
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
               e.mangaId, e.mangaTitle, e.coverUrl, e.sourceId, e.read
        FROM eligible e
        LEFT JOIN newer_counts n ON n.mangaId = e.mangaId AND n.discoveredAt = e.discoveredAt
        WHERE COALESCE(n.newerCount, 0) < 20
        ORDER BY e.discoveredAt DESC
        LIMIT 500
    """

    @Test
    fun compareFeedVariants() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbFile = context.getDatabasePath("jiyu.db")
        if (!dbFile.exists()) return@runBlocking
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
        try {
            // produkcni dotaz pres DAO (V0)
            val v0times = mutableListOf<Long>()
            var v0rows = 0
            repeat(3) {
                val start = System.nanoTime()
                v0rows = withTimeout(120_000) { db.chapterDao().observeUpdates().first().size }
                v0times += (System.nanoTime() - start) / 1_000_000
            }
            Log.i("FeedVariants", "V0 produkcni rows=$v0rows median_ms=${v0times.sorted()[1]} all=$v0times")

            for ((label, sql) in listOf("V1_pushdown" to v1, "V2_candidates" to v2)) {
                val times = mutableListOf<Long>()
                var rows = 0
                repeat(3) {
                    val (r, t) = runRaw(db, sql)
                    rows = r; times += t
                }
                Log.i("FeedVariants", "$label rows=$rows median_ms=${times.sorted()[1]} all=$times")
            }

            // V4: exaktni semantika
            db.openHelper.writableDatabase.execSQL(
                "CREATE INDEX IF NOT EXISTS tmp_idx_chapter_manga_disc ON chapter(mangaId, discoveredAt)"
            )
            runCatching {
                val times = mutableListOf<Long>()
                var rows = 0
                repeat(3) {
                    val (r, t) = runRaw(db, v4)
                    rows = r; times += t
                }
                Log.i("FeedVariants", "V4_exact rows=$rows median_ms=${times.sorted()[1]} all=$times")
            }

            // V3: V2 + kompozitni index (mangaId, discoveredAt) - covering pro baselines scan
            db.openHelper.writableDatabase.execSQL(
                "CREATE INDEX IF NOT EXISTS tmp_idx_chapter_manga_disc ON chapter(mangaId, discoveredAt)"
            )
            runCatching {
                val times = mutableListOf<Long>()
                var rows = 0
                repeat(3) {
                    val (r, t) = runRaw(db, v2)
                    rows = r; times += t
                }
                Log.i("FeedVariants", "V3_V2plusIndex rows=$rows median_ms=${times.sorted()[1]} all=$times")
                // plan baseline scanu
                db.openHelper.writableDatabase.query(
                    "EXPLAIN QUERY PLAN SELECT c.mangaId, MIN(c.discoveredAt) FROM chapter c INNER JOIN manga m0 ON c.mangaId = m0.id AND m0.inLibrary = 1 GROUP BY c.mangaId"
                ).use { c ->
                    val sb = StringBuilder()
                    while (c.moveToNext()) sb.append(c.getString(3)).append(" | ")
                    Log.i("FeedVariants", "baselines plan: $sb")
                }
            }
            db.openHelper.writableDatabase.execSQL("DROP INDEX IF EXISTS tmp_idx_chapter_manga_disc")

            // kontrola shody mnozin chapterId
            val v0ids = db.chapterDao().observeUpdates().first().map { it.chapterId }.toSet()
            val v1ids = ids(db, v1)
            val v2ids = ids(db, v2)
            Log.i("FeedVariants", "V1 shoda s V0: ${v0ids == v1ids} (v0=${v0ids.size} v1=${v1ids.size}, navic=${(v1ids - v0ids).size}, chybi=${(v0ids - v1ids).size})")
            Log.i("FeedVariants", "V2 shoda s V0: ${v0ids == v2ids} (v2=${v2ids.size}, navic=${(v2ids - v0ids).size}, chybi=${(v0ids - v2ids).size})")
            val v4ids = ids(db, v4)
            Log.i("FeedVariants", "V4 shoda s V0: ${v0ids == v4ids} (v4=${v4ids.size}, navic=${(v4ids - v0ids).size}, chybi=${(v0ids - v4ids).size})")
        } finally {
            db.close()
        }
    }
}
