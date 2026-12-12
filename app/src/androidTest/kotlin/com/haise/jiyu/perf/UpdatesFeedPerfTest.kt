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
        } finally {
            db.close()
        }
    }
}
