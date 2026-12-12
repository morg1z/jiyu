package com.haise.jiyu.perf

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.haise.jiyu.data.db.AppDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import android.util.Log

/**
 * On-device měření dotazu feedu Novinek nad skutečnou databází aplikace (seed dataset).
 * Není to regresní test - je to měřící sonda pro výkonnostní etapu (JIYU-107 přepis
 * observeUpdates na window funkce). Výsledky jdou do logcatu pod tagem `UpdatesFeedPerf`.
 *
 * Předpoklad: debug aplikace byla aspoň jednou spuštěná (databáze `jiyu.db` existuje
 * a je zmigrovaná na aktuální verzi). Samotná appka ideálně zabita, at se nemlátí
 * SQLite zámky - test ale stejně otevírá vlastní Room instanci nad týmž souborem,
 * což SQLite multi-process/file locking vydrží.
 */
@RunWith(AndroidJUnit4::class)
class UpdatesFeedPerfTest {

    @Test
    fun measureObserveUpdatesOnSeededDatabase() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbFile = context.getDatabasePath("jiyu.db")
        Log.i("UpdatesFeedPerf", "db exists=${dbFile.exists()} size=${dbFile.length()}")
        if (!dbFile.exists()) return@runBlocking

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .build()
        try {
            val chapterCount = db.openHelper.writableDatabase
                .query("SELECT COUNT(*) FROM chapter").use { c -> c.moveToFirst(); c.getLong(0) }
            val mangaCount = db.openHelper.writableDatabase
                .query("SELECT COUNT(*) FROM manga WHERE inLibrary = 1").use { c -> c.moveToFirst(); c.getLong(0) }
            Log.i("UpdatesFeedPerf", "chapters=$chapterCount libraryManga=$mangaCount")

            val times = mutableListOf<Long>()
            var rows = 0
            repeat(5) {
                val start = System.nanoTime()
                rows = withTimeout(120_000) { db.chapterDao().observeUpdates().first().size }
                times += (System.nanoTime() - start) / 1_000_000
            }
            Log.i("UpdatesFeedPerf", "observeUpdates rows=$rows times_ms=$times median=${times.sorted()[times.size / 2]}")

            // Kontrolni mereni PUVODNIHO korelovaneho dotazu (raw SQL) na stejne databazi
            // a stejnem zarizeni - fer srovnani pred/po bez nutnosti stareho buildu.
            val originalSql = """SELECT c.id as chapterId, c.name as chapterName, c.chapterNumber, c.dateUpload,
               c.mangaId, m.title as mangaTitle, m.coverUrl, c.sourceId, c.read
        FROM chapter c
        INNER JOIN manga m ON c.mangaId = m.id
        WHERE m.inLibrary = 1
          AND c.discoveredAt > m.addedAt
          AND c.discoveredAt > (
              SELECT MIN(c4.discoveredAt) FROM chapter c4 WHERE c4.mangaId = c.mangaId
          )
          AND c.id = (
              SELECT c2.id FROM chapter c2
              WHERE c2.mangaId = c.mangaId AND ABS(c2.chapterNumber - c.chapterNumber) < 0.001
              ORDER BY c2.discoveredAt ASC LIMIT 1
          )
          AND (SELECT COUNT(DISTINCT c3.chapterNumber) FROM chapter c3
               WHERE c3.mangaId = c.mangaId AND c3.discoveredAt > c.discoveredAt
                 AND c3.discoveredAt > m.addedAt) < 20
        ORDER BY c.discoveredAt DESC
        LIMIT 500"""
            val origTimes = mutableListOf<Long>()
            var origRows = 0
            repeat(3) {
                val start = System.nanoTime()
                db.openHelper.writableDatabase.query(originalSql).use { c ->
                    origRows = 0
                    while (c.moveToNext()) origRows++
                }
                origTimes += (System.nanoTime() - start) / 1_000_000
            }
            Log.i("UpdatesFeedPerf", "ORIGINAL rows=$origRows times_ms=$origTimes median=${origTimes.sorted()[origTimes.size / 2]}")

            // Agregace counts na knihovni obrazovce - kandidati dalsi optimalizace.
            val countsQueries = mapOf(
                // JIYU-21: produkcni counts jsou atomicky kombinovany dotaz (total+unread
                // z jednoho scanu). Puvodni dva zustavaji jako referencni srovnani nakladu.
                "chapterCountsCombined" to """SELECT mangaId, COUNT(*) AS total, SUM(CASE WHEN anyRead = 0 THEN 1 ELSE 0 END) AS unread FROM (
                    SELECT mangaId, (CASE WHEN chapterNumber > 0 THEN CAST(chapterNumber AS TEXT) ELSE id END) AS chapterKey,
                           MAX(CASE WHEN read = 1 THEN 1 ELSE 0 END) AS anyRead
                    FROM chapter GROUP BY mangaId, chapterKey
                ) GROUP BY mangaId""",
                "unreadCountsLegacy" to """SELECT mangaId, COUNT(*) as count FROM (
                    SELECT mangaId, (CASE WHEN chapterNumber > 0 THEN CAST(chapterNumber AS TEXT) ELSE id END) AS chapterKey
                    FROM chapter
                    GROUP BY mangaId, chapterKey
                    HAVING SUM(CASE WHEN read = 1 THEN 1 ELSE 0 END) = 0
                ) GROUP BY mangaId""",
                "totalCountsLegacy" to """SELECT mangaId, COUNT(*) as count FROM (
                    SELECT DISTINCT mangaId, (CASE WHEN chapterNumber > 0 THEN CAST(chapterNumber AS TEXT) ELSE id END) AS chapterKey
                    FROM chapter
                ) GROUP BY mangaId""",
                "observeLibrary" to "SELECT * FROM manga WHERE inLibrary = 1 ORDER BY title ASC",
            )
            countsQueries.forEach { (name, sql) ->
                val ts = mutableListOf<Long>()
                repeat(3) {
                    val start = System.nanoTime()
                    db.openHelper.writableDatabase.query(sql).use { c -> while (c.moveToNext()) { /* materializace */ } }
                    ts += (System.nanoTime() - start) / 1_000_000
                }
                Log.i("UpdatesFeedPerf", "COUNTQ $name times_ms=$ts median=${ts.sorted()[ts.size / 2]}")
            }
        } finally {
            db.close()
        }
    }
}
