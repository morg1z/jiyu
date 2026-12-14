package com.haise.jiyu.perf

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteStatement
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.util.Log
import com.haise.jiyu.data.db.AppDatabase
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random

/**
 * Seed synteticke knihovny v meritku realneho uzivatele (JIYU-46):
 * 1115 titulu / ~160 tisic kapitol, deterministicke (fixni seed => opakovatelne
 * benchmarky mezi buildy). Distribuce napodobuje agregatorova data:
 *  - vetsina titulu 20-120 kapitol, ~20% long-runneru 150-400, ~5% mega 400-600
 *  - 30% titulu ma paralelni varianty (en+es radky se stejnym chapterNumber)
 *  - baseline kapitoly pri addedAt (NEnovinky) + novinky rozprostrene po 60 dnech
 *  - cca polovina starsich kapitol prectena
 *
 * Insert SQL se stavi dynamicky z PRAGMA table_info - preseed pokryva vsechny
 * sloupce (NOT NULL bez defaultu by insert shodil) a prezije zmeny schematu.
 * Bezi idempotentne - naseedovanou knihovnu preskoci.
 */
@RunWith(AndroidJUnit4::class)
class PerfDatasetSeeder {

    companion object {
        const val TAG = "PerfSeed"
        const val MANGA_COUNT = 1115
    }

    /** Sloupec tabulky: jmeno, sqltyp, notnull flag. */
    private data class Col(val name: String, val type: String, val notNull: Boolean)

    private fun tableCols(sqdb: SupportSQLiteDatabase, table: String): List<Col> {
        val cols = mutableListOf<Col>()
        sqdb.query("PRAGMA table_info($table)").use { c ->
            while (c.moveToNext()) cols.add(Col(c.getString(1), c.getString(2).uppercase(), c.getInt(3) == 1))
        }
        return cols
    }

    /** Insert statement s binding indexy per sloupec; nevyplnene sloupce defaultne. */
    private class Inserter(sqdb: SupportSQLiteDatabase, table: String, cols: List<Col>) {
        private val idx: Map<String, Int> = cols.mapIndexed { i, c -> c.name to i + 1 }.toMap()
        private val types: Map<String, String> = cols.associate { it.name to it.type }
        private val nonNull: Set<String> = cols.filter { it.notNull }.map { it.name }.toSet()
        val stmt: SupportSQLiteStatement = sqdb.compileStatement(
            "INSERT OR REPLACE INTO $table (${cols.joinToString(",") { it.name }}) VALUES (${cols.joinToString(",") { "?" }})"
        )

        fun reset() {
            stmt.clearBindings()
            for ((name, i) in idx) {
                when {
                    name !in nonNull -> stmt.bindNull(i)
                    types[name]?.contains("INT") == true -> stmt.bindLong(i, 0)
                    types[name]?.contains("REAL") == true || types[name]?.contains("FLOA") == true -> stmt.bindDouble(i, 0.0)
                    else -> stmt.bindString(i, "")
                }
            }
        }

        fun bind(col: String, v: String?) {
            val i = idx[col] ?: return
            if (v == null) stmt.bindNull(i) else stmt.bindString(i, v)
        }

        fun bind(col: String, v: Long) = idx[col]?.let { stmt.bindLong(it, v) }
        fun bind(col: String, v: Double) = idx[col]?.let { stmt.bindDouble(it, v) }
    }

    @Test
    fun seedLargeLibrary() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbFile = context.getDatabasePath("jiyu.db")
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .fallbackToDestructiveMigration()
            .build()
        try {
            val sqdb = db.openHelper.writableDatabase
            val existing = sqdb.query("SELECT COUNT(*) FROM manga").use { c -> c.moveToFirst(); c.getLong(0) }
            if (existing >= MANGA_COUNT + 2500) {
                Log.i(TAG, "uz naseedovano ($existing titulu), preskakuji")
                return
            }
            Log.i(TAG, "seeduji $MANGA_COUNT titulu, existujicich=$existing ...")
            val startAll = System.nanoTime()
            val rnd = Random(42L)
            val now = System.currentTimeMillis()
            val dayMs = 86_400_000L

            val manga = Inserter(sqdb, "manga", tableCols(sqdb, "manga"))
            val chapter = Inserter(sqdb, "chapter", tableCols(sqdb, "chapter"))

            var totalChapters = 0
            var batchRows = 0

            fun flushIfNeeded(force: Boolean = false) {
                if (batchRows >= 4000 || (force && batchRows > 0)) {
                    sqdb.setTransactionSuccessful()
                    sqdb.endTransaction()
                    sqdb.beginTransaction()
                    batchRows = 0
                }
            }

            sqdb.beginTransaction()
            for (m in 0 until MANGA_COUNT) {
                val mangaId = "seed-manga-%05d".format(m)
                val src = when (m % 4) { 0 -> "comick"; 1 -> "mangadex"; 2 -> "asura"; else -> "elftoon" }
                // tituly pridavane postupne za poslednich ~400 dni
                val addedAt = now - rnd.nextInt(400) * dayMs - rnd.nextInt(dayMs.toInt()).toLong()
                manga.reset()
                manga.bind("id", mangaId)
                manga.bind("sourceId", src)
                manga.bind("url", "https://example.org/manga/$mangaId")
                manga.bind("title", "Seed Titul %05d Dlouhy Nazev Pro Fulltext".format(m))
                manga.bind("coverUrl", "https://example.org/covers/$mangaId.jpg")
                manga.bind("description", "Popis titulu $mangaId pro fulltextove vyhledavani.")
                manga.bind("status", "ONGOING")
                manga.bind("inLibrary", 1L)
                manga.bind("lastUpdated", now)
                manga.bind("author", "Autor $mangaId")
                manga.bind("artist", "Kreslir $mangaId")
                manga.bind("genres", "Action,Fantasy")
                manga.bind("year", 2015 + rnd.nextInt(10).toLong())
                manga.bind("contentType", "MANGA")
                manga.bind("contentTypeVerified", 1L)
                if (rnd.nextInt(10) < 4) manga.bind("userRating", (6 + rnd.nextInt(5)).toLong())
                manga.bind("addedAt", addedAt)
                manga.bind("libraryStateChangedAt", addedAt)
                manga.bind("libraryStateWriterId", "seed")
                manga.bind("readingStatus", if (rnd.nextInt(10) < 7) "READING" else "PLAN_TO_READ")
                manga.bind("readingTimeMs", rnd.nextInt(5_000_000).toLong())
                manga.stmt.executeInsert()
                batchRows++

                // kapitoly: distribuce delek serii
                val roll = rnd.nextInt(100)
                val baseCount = when {
                    roll < 5 -> 400 + rnd.nextInt(200)   // mega serialy
                    roll < 25 -> 150 + rnd.nextInt(250)  // long-runnery
                    else -> 20 + rnd.nextInt(100)        // bezne
                }
                val dualVariant = rnd.nextInt(10) < 3  // 30% agregatorovych duplikatu
                // nove kapitoly: poslednich par kapitol serii prichazelo jako novinky za 60 dni
                val freshCount = 3 + rnd.nextInt(6)

                for (ch in 1..baseCount) {
                    val isFresh = ch > baseCount - freshCount
                    val discovered = if (isFresh) now - rnd.nextInt(60) * dayMs - rnd.nextInt(dayMs.toInt()).toLong()
                                     else addedAt
                    val variants = if (dualVariant) listOf("en" to "", "es" to "-es") else listOf("en" to "")
                    for ((lang, suffix) in variants) {
                        chapter.reset()
                        chapter.bind("id", "$mangaId-ch-$ch$suffix")
                        chapter.bind("mangaId", mangaId)
                        chapter.bind("sourceId", src)
                        chapter.bind("url", "https://example.org/manga/$mangaId/chapter-$ch$suffix")
                        chapter.bind("name", "Chapter $ch")
                        chapter.bind("chapterNumber", ch.toDouble())
                        chapter.bind("dateUpload", discovered - 1000)
                        // prectene jsou starsi kapitoly u ~poloviny titulu
                        val isRead = !isFresh && ch < baseCount * 0.6f && rnd.nextInt(10) < 6
                        chapter.bind("read", if (isRead) 1L else 0L)
                        chapter.bind("lastReadAt", if (isRead) discovered + dayMs else 0L)
                        chapter.bind("downloadStatus", "NOT_DOWNLOADED")
                        chapter.bind("pageCount", 20L)
                        chapter.bind("scanlationGroup", "scangrp")
                        chapter.bind("language", lang)
                        chapter.bind("discoveredAt", discovered)
                        // seenAt u starsich novinek (uzivatel feed uz videl)
                        if (isFresh && discovered < now - 7 * dayMs) chapter.bind("seenAt", discovered + dayMs)
                        chapter.stmt.executeInsert()
                        totalChapters++
                        batchRows++
                        flushIfNeeded()
                    }
                }
                flushIfNeeded()
                if (m % 200 == 199) {
                    Log.i(TAG, "prubezne: ${m + 1}/$MANGA_COUNT titulu, kapitol zatim $totalChapters")
                }
            }
            // faze 2: browsed tituly MIMO knihovnu (realna DB jich je plna z browse) -
            // feed/dotazy je musi odmitnout, takze ocilnuji selectivitu planu.
            for (b in 0 until 2500) {
                val mangaId = "seed-browsed-%05d".format(b)
                val addedAt = now - rnd.nextInt(300) * dayMs
                manga.reset()
                manga.bind("id", mangaId)
                manga.bind("sourceId", "comick")
                manga.bind("url", "https://example.org/manga/$mangaId")
                manga.bind("title", "Browsed Titul %05d".format(b))
                manga.bind("status", "ONGOING")
                manga.bind("inLibrary", 0L)
                manga.bind("lastUpdated", now)
                manga.bind("contentType", "MANGA")
                manga.bind("contentTypeVerified", 1L)
                manga.bind("addedAt", addedAt)
                manga.bind("libraryStateChangedAt", addedAt)
                manga.stmt.executeInsert()
                batchRows++
                val cnt = 20 + rnd.nextInt(40)
                for (ch in 1..cnt) {
                    chapter.reset()
                    chapter.bind("id", "$mangaId-ch-$ch")
                    chapter.bind("mangaId", mangaId)
                    chapter.bind("sourceId", "comick")
                    chapter.bind("url", "https://example.org/manga/$mangaId/chapter-$ch")
                    chapter.bind("name", "Chapter $ch")
                    chapter.bind("chapterNumber", ch.toDouble())
                    chapter.bind("dateUpload", addedAt - 1000)
                    chapter.bind("read", 0L)
                    chapter.bind("downloadStatus", "NOT_DOWNLOADED")
                    chapter.bind("pageCount", 20L)
                    chapter.bind("discoveredAt", addedAt)
                    chapter.stmt.executeInsert()
                    totalChapters++
                    batchRows++
                    flushIfNeeded()
                }
                flushIfNeeded()
            }
            flushIfNeeded(force = true)
            // uzavrit posledni (mozna prazdnou) transakci
            try { sqdb.setTransactionSuccessful(); sqdb.endTransaction() } catch (_: Exception) {}

            val elapsed = (System.nanoTime() - startAll) / 1_000_000_000
            Log.i(TAG, "SEED HOTOVO: $MANGA_COUNT titulu, $totalChapters kapitol za ${elapsed}s, db=${dbFile.length() / 1_048_576} MB")
        } finally {
            db.close()
        }
    }
}
