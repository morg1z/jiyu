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
 * Benchmark klicovych dotazu knihovny na naseedovanem meritku (JIYU-41/46).
 * Vysledky v logcatu pod tagem `LibraryPerf`; kazdy dotaz 5x, report median.
 * Bezi az PO PerfDatasetSeeder (spoustet class == "com.haise.jiyu.perf" pokryje oba).
 */
@RunWith(AndroidJUnit4::class)
class LibraryPerfTest {

    private fun measure(label: String, repeat: Int = 5, block: () -> Int): Pair<Long, Int> {
        val times = mutableListOf<Long>()
        var rows = 0
        repeat(repeat) {
            val start = System.nanoTime()
            rows = block()
            times += (System.nanoTime() - start) / 1_000_000
        }
        val median = times.sorted()[times.size / 2]
        Log.i("LibraryPerf", "$label rows=$rows median_ms=$median all=$times")
        return median to rows
    }

    @Test
    fun measureLibraryQueries() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        // Abecedni poradi trid v baliku spousti LibraryPerfTest PRED PerfDatasetSeederem
        // (L<P) - v CI tak mereni vzdy skoncilo na "db neexistuje" a cisla se nikdy
        // nevyrobila (dukaz: logcat behu 51023505479). Seed je idempotentni (naseedovanou
        // knihovnu preskoci), takze ho proste zajistime sami pred merenim - tridni poradi
        // uz na vysledek nema vliv. Kontrola poctu pres instanci DB, kterou seed sam
        // udrzuje - mereni pak otevira vlastni az po zajisteni seedu.
        val dbFile = context.getDatabasePath("jiyu.db")
        val seededCount = if (dbFile.exists()) {
            val probe = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
            try {
                probe.openHelper.writableDatabase
                    .query("SELECT COUNT(*) FROM manga WHERE inLibrary = 1").use { c -> c.moveToFirst(); c.getLong(0) }
            } finally {
                probe.close()
            }
        } else 0L
        if (seededCount < 1000) {
            Log.i("LibraryPerf", "knihovna neni naseedovana ($seededCount) - seeduji inline")
            PerfDatasetSeeder().seedLargeLibrary()
        }
        if (!dbFile.exists()) { Log.w("LibraryPerf", "db neexistuje"); return@runBlocking }
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath).build()
        try {

            // najit mega-serial pro detail screen test
            val megaId = db.openHelper.writableDatabase.query(
                "SELECT mangaId FROM chapter GROUP BY mangaId ORDER BY COUNT(*) DESC LIMIT 1"
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            Log.i("LibraryPerf", "mega serial pro detail: $megaId")

            // 1) feed novinek
            measure("observeUpdates") {
                runBlocking { withTimeout(120_000) { db.chapterDao().observeUpdates().first().size } }
            }

            // 2) badge neprectenych novinek
            measure("observeUnseenUpdatesCount") {
                runBlocking { db.chapterDao().observeUnseenUpdatesCount().first() }
            }

            // 3) knihovna - cely SELECT *
            measure("observeLibrary") {
                runBlocking { db.mangaDao().observeLibrary().first().size }
            }

            // 4) detail mega-serialu - seznam kapitol
            if (megaId != null) {
                measure("observeForManga_mega") {
                    runBlocking { db.chapterDao().observeForManga(megaId).first().size }
                }
            }

            // 5) pocty kapitol per manga (batch pro library UI)
            val ids = db.openHelper.writableDatabase.query(
                "SELECT id FROM manga WHERE inLibrary = 1 LIMIT 500"
            ).use { c -> generateSequence { if (c.moveToNext()) c.getString(0) else null }.toList() }
            measure("countForMangas_500ids") {
                runBlocking { db.chapterDao().countForMangas(ids).size }
            }

            // 6) downloaded count per manga - GROUP BY scan
            measure("observeDownloadedCountPerManga") {
                runBlocking { db.chapterDao().observeDownloadedCountPerManga().first().size }
            }

            // 7) EXPLAIN QUERY PLAN pro feed - kontrola indexu
            val feedSql = db.openHelper.writableDatabase.query(
                "SELECT sql FROM sqlite_master WHERE type='table' AND name='chapter'"
            ).use { c -> if (c.moveToFirst()) c.getString(0) else "" }
            Log.i("LibraryPerf", "chapter schema: ${feedSql.take(200)}")

            val planLines = StringBuilder()
            db.openHelper.writableDatabase.query(
                """EXPLAIN QUERY PLAN SELECT c.id FROM chapter c JOIN manga m ON c.mangaId = m.id
                   WHERE m.inLibrary = 1 AND c.discoveredAt > m.addedAt LIMIT 10"""
            ).use { c -> while (c.moveToNext()) planLines.append(c.getString(3)).append(" | ") }
            Log.i("LibraryPerf", "feed join plan: $planLines")

            db.openHelper.writableDatabase.query(
                "EXPLAIN QUERY PLAN SELECT COUNT(*) FROM chapter c JOIN manga m ON c.mangaId = m.id WHERE m.inLibrary = 1 AND c.isFallbackSource = 0 AND c.seenAt IS NULL AND c.discoveredAt > m.addedAt AND c.discoveredAt > 0"
            ).use { c ->
                val sb = StringBuilder()
                while (c.moveToNext()) sb.append(c.getString(3)).append(" | ")
                Log.i("LibraryPerf", "badge plan: $sb")
            }

            val dbSizeMb = dbFile.length() / 1_048_576
            Log.i("LibraryPerf", "db_size_mb=$dbSizeMb")
        } finally {
            db.close()
        }
    }
}
