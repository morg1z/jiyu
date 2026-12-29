package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.data.db.entity.ManualTranslationEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Simuluje realneho uzivatele s existujici v4 databazi (pred zavedenim kategorii)
 * a otevre ji pres Room s ostrymi migracemi - presne to, co udela appka po
 * aktualizaci z Google Play. Pokud migrace nevytvori vsechny tabulky ocekavane
 * aktualni verzi entit, Room pri otevirani sam vyhodi IllegalStateException
 * (identity hash mismatch) - test to overi bez nutnosti rucne parsovat schema.
 */
@RunWith(RobolectricTestRunner::class)
class AppDatabaseMigrationTest {

    private val dbName = "migration-test.db"
    private fun context() = ApplicationProvider.getApplicationContext<Context>()

    private fun createV4Database(context: Context) {
        context.deleteDatabase(dbName)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            """CREATE TABLE `manga` (`id` TEXT NOT NULL, `sourceId` TEXT NOT NULL,
                                `url` TEXT NOT NULL, `title` TEXT NOT NULL, `coverUrl` TEXT,
                                `description` TEXT, `status` TEXT, `inLibrary` INTEGER NOT NULL,
                                `lastUpdated` INTEGER NOT NULL, `lastReadChapterId` TEXT,
                                `lastReadAt` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))"""
                        )
                        db.execSQL(
                            """CREATE TABLE `chapter` (`id` TEXT NOT NULL, `mangaId` TEXT NOT NULL,
                                `sourceId` TEXT NOT NULL, `url` TEXT NOT NULL, `name` TEXT NOT NULL,
                                `chapterNumber` REAL NOT NULL, `dateUpload` INTEGER NOT NULL,
                                `read` INTEGER NOT NULL, `lastPageRead` INTEGER NOT NULL,
                                `downloadStatus` TEXT NOT NULL, `localPath` TEXT,
                                `pageCount` INTEGER NOT NULL, PRIMARY KEY(`id`))"""
                        )
                        db.execSQL(
                            """CREATE TABLE `translated_page` (`id` TEXT NOT NULL,
                                `blocksJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL,
                                PRIMARY KEY(`id`))"""
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase // vytvori soubor na disku s user_version = 4
        helper.close()
    }

    @Test
    fun `migrating a real v4 database all the way to current version creates category and custom_source tables`() = runTest {
        val context = context()
        createV4Database(context)

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()

        // Otevreni + Room identity-hash validace probehne tady; pokud migrace
        // nevytvori ocekavane tabulky/sloupce, spadne tu s IllegalStateException.
        db.openHelper.writableDatabase

        db.categoryDao().upsert(CategoryEntity(id = "c1", name = "Test"))
        assertEquals(1, db.categoryDao().getAllOnce().size)

        val chapters = db.chapterDao()
        // scanlationGroup pridany v ramci stejne migrace musi byt citelny (nullable, default null)
        assertEquals(0, chapters.countForManga("neexistujici"))

        // Sloupce pridane v MIGRATION_22_23/23_24/24_25 (Kitsu/MangaUpdates tracking,
        // DB indexy, per-manga cas cteni) - tyto migrace jeste nebyly overeny.
        val manga = com.haise.jiyu.data.db.entity.MangaEntity(
            id = "m1", sourceId = "mangadex", url = "https://example.com/m1", title = "Test",
            coverUrl = null, description = null, status = null, inLibrary = true,
            demographic = "Shounen", translationCompleted = true, hasAnime = true,
            finalChapter = "Svazek 3, kapitola 200",
        )
        db.mangaDao().upsert(manga)
        db.mangaDao().setKitsuId("m1", "kitsu-1")
        db.mangaDao().setMangaUpdatesId("m1", 42L)
        db.mangaDao().addReadingTime("m1", 5000L)

        val result = db.mangaDao().getById("m1")!!
        assertEquals("kitsu-1", result.kitsuId)
        assertEquals(42L, result.mangaUpdatesId)
        assertEquals(5000L, result.readingTimeMs)

        // MIGRATION_30_31: demographic/translationCompleted/hasAnime/finalChapter
        // pridane na manga, musi prezit round-trip pres Room.
        assertEquals("Shounen", result.demographic)
        assertEquals(true, result.translationCompleted)
        assertEquals(true, result.hasAnime)
        assertEquals("Svazek 3, kapitola 200", result.finalChapter)

        // MIGRATION_29_30: groupsJson pridany na chapter, musi byt citelny (nullable, default null)
        // a musi prezit round-trip pres Room.
        val ch = com.haise.jiyu.data.db.entity.ChapterEntity(
            id = "ch1", mangaId = "m1", sourceId = "comick", url = "https://example.com/ch1",
            name = "Ch.1", chapterNumber = 1f, dateUpload = 0L,
            groupsJson = """[{"name":"Asura","slug":"asura"}]""",
        )
        chapters.upsertAll(listOf(ch))
        assertEquals("""[{"name":"Asura","slug":"asura"}]""", chapters.getById("ch1")?.groupsJson)

        // MIGRATION_31_32: lastReadAt/lastScrollOffset pridany na chapter (default 0),
        // musi byt citelne a musi prezit round-trip pres Room.
        chapters.updateProgress("ch1", read = false, lastPageRead = 12, lastReadAt = 999L)
        chapters.updateScrollOffset("ch1", offset = 345, lastReadAt = 1000L)
        val ch1After = chapters.getById("ch1")!!
        assertEquals(12, ch1After.lastPageRead)
        assertEquals(345, ch1After.lastScrollOffset)
        assertEquals(1000L, ch1After.lastReadAt)

        // MIGRATION_32_33: rating/followCount/rank/alternateTitles pridane na manga
        // (nullable/default '', ComicK "vic informaci" pozadavek), musi prezit round-trip.
        db.mangaDao().upsert(
            result.copy(rating = 9.19, followCount = 194953, rank = 5, alternateTitles = """["Solo Leveling","I Alone Level-Up"]"""),
        )
        val ratedResult = db.mangaDao().getById("m1")!!
        assertEquals(9.19, ratedResult.rating!!, 0.001)
        assertEquals(194953, ratedResult.followCount)
        assertEquals(5, ratedResult.rank)
        assertEquals("""["Solo Leveling","I Alone Level-Up"]""", ratedResult.alternateTitles)

        // MIGRATION_33_34: discoveredAt pridany na chapter (NOT NULL default 0 pro existujici
        // radky), musi byt citelny/zapisovatelny a prezit round-trip pres Room.
        assertEquals(0L, ch1After.discoveredAt)
        val ch2 = ch.copy(id = "ch2", discoveredAt = 555L)
        chapters.upsertAll(listOf(ch2))
        assertEquals(555L, chapters.getById("ch2")?.discoveredAt)

        // MIGRATION_34_35: verifiedPageCount/isFallbackSource/fallbackChapterId pridane na
        // chapter (verifiedPageCount/fallbackChapterId nullable, isFallbackSource NOT NULL
        // default 0 pro existujici radky), musi byt citelne/zapisovatelne a prezit round-trip.
        val ch2Before = chapters.getById("ch2")!!
        assertEquals(null, ch2Before.verifiedPageCount)
        assertEquals(false, ch2Before.isFallbackSource)
        assertEquals(null, ch2Before.fallbackChapterId)
        chapters.setVerifiedPageCount("ch2", count = 5, isFallback = false, fallbackChapterId = "ch1")
        val ch2After = chapters.getById("ch2")!!
        assertEquals(5, ch2After.verifiedPageCount)
        assertEquals(false, ch2After.isFallbackSource)
        assertEquals("ch1", ch2After.fallbackChapterId)

        // MIGRATION_35_36: protectExact pridany na glossary_entry (NOT NULL default 0 pro
        // existujici radky), musi byt citelny/zapisovatelny a prezit round-trip pres Room.
        db.glossaryDao().upsert(
            GlossaryEntity(id = "m1::frodo::Czech", mangaId = "m1", sourceTerm = "Frodo", targetTerm = "Frodo", targetLanguage = "Czech", protectExact = true),
        )
        val glossaryEntries = db.glossaryDao().getForMangaAndLanguage("m1", "Czech")
        assertEquals(true, glossaryEntries.single().protectExact)

        // MIGRATION_36_37: offsetXDp/offsetYDp pridany na manual_translation (nullable, zadny
        // DEFAULT netreba - existujici radky proste ctou null), musi byt citelne/zapisovatelne
        // a prezit round-trip pres Room. Sloupec targetLanguage pridal az MIGRATION_43_44.
        db.manualTranslationDao().upsert(
            ManualTranslationEntity(id = "ch1::0::Czech::hello", chapterId = "ch1", pageIndex = 0, targetLanguage = "Czech", originalText = "hello", text = "ahoj", updatedAt = 0L, offsetXDp = 12.5f, offsetYDp = -4f),
        )
        val manualEntry = db.manualTranslationDao().getById("ch1::0::Czech::hello")!!
        assertEquals(12.5f, manualEntry.offsetXDp!!, 0.001f)
        assertEquals(-4f, manualEntry.offsetYDp!!, 0.001f)
        assertEquals("Czech", manualEntry.targetLanguage)

        // MIGRATION_37_38: translationContextNote pridany na manga (nullable), musi byt
        // citelny/zapisovatelny a prezit round-trip pres Room.
        db.mangaDao().setTranslationContextNote("m1", "hlavni hrdina je ve skutecnosti zena v prestrojeni")
        assertEquals("hlavni hrdina je ve skutecnosti zena v prestrojeni", db.mangaDao().getById("m1")!!.translationContextNote)

        // MIGRATION_38_39: nove indexy na manga.url a chapter.discoveredAt - overi se
        // primo v sqlite_master, ze migrace CREATE INDEX opravdu provedla (Room identity-hash
        // check vyse uz zarucuje spravny NAZEV indexu, tohle overuje, ze existuje fyzicky).
        val indexNames = db.openHelper.writableDatabase.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { cursor ->
            generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList()
        }
        assertEquals(true, indexNames.contains("index_manga_url"))
        assertEquals(true, indexNames.contains("index_chapter_discoveredAt"))

        // MIGRATION_57_58: glossary_suggestion tabulka (navrhy kandidatu do glosare) musi
        // existovat i s indexem a prezit round-trip pres Room.
        assertEquals(true, indexNames.contains("index_glossary_suggestion_mangaId"))
        db.glossarySuggestionDao().upsert(
            com.haise.jiyu.data.db.entity.GlossarySuggestionEntity(
                id = "m1::pochita", mangaId = "m1", sourceTerm = "POCHITA",
                occurrenceCount = 12, chapterRunCount = 2, lastSeenAt = 42L,
                status = com.haise.jiyu.data.db.entity.GlossarySuggestionEntity.STATUS_PENDING,
            ),
        )
        val suggestions = db.glossarySuggestionDao().observePendingForManga("m1", 3).first()
        assertEquals(1, suggestions.size)
        assertEquals("POCHITA", suggestions.single().sourceTerm)
        assertEquals(12, suggestions.single().occurrenceCount)
        // Dismissed navrh se v pending query neukaze.
        db.glossarySuggestionDao().dismiss("m1::pochita")
        assertEquals(0, db.glossarySuggestionDao().observePendingForManga("m1", 3).first().size)

        db.close()
        context.deleteDatabase(dbName)
    }

    /**
     * Vytvori DB presne podle exportovaneho schematu dane verze (stejny trik jako
     * [AppDatabaseSchemaMigrationTest.createFromSchema]) - pro cileny test migrace,
     * ktera prepisuje DATA, ne jen schema.
     */
    private fun createFromSchema(context: Context, version: Int, dbName: String) {
        val schemaDir = listOf("schemas", "app/schemas")
            .map { java.io.File(it, "com.haise.jiyu.data.db.AppDatabase") }
            .first { it.isDirectory }
        val root = org.json.JSONObject(java.io.File(schemaDir, "$version.json").readText()).getJSONObject("database")
        val entities = root.getJSONArray("entities")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            entity.optJSONArray("indices")?.let { indices ->
                                for (j in 0 until indices.length()) {
                                    db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                                }
                            }
                        }
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase
        helper.close()
    }

    @Test
    fun `MIGRATION_43_44 adopts legacy manual edits to Czech and rewrites ids with the language segment`() = runTest {
        val context = context()
        val name = "tr5-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 43, name)

        // Legacy radek ve STAREM formatu id "chapterId::pageIndex::orig" (bez jazyka).
        // originalText ma schvalne vicenasobne mezery - id nese normalizovany tvar
        // a migrace ho musi zachovat, jinak by opravu odpojilo od bubliny.
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(43) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO manual_translation (id, chapterId, pageIndex, originalText, text, updatedAt, offsetXDp, offsetYDp) " +
                "VALUES ('ch1::0::HELLO THERE', 'ch1', 0, 'HELLO   THERE', 'Ahoj', 7, NULL, NULL)"
        )
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        db.openHelper.writableDatabase

        val adopted = db.manualTranslationDao().forPage("ch1", 0, "Czech").single()
        assertEquals("Czech", adopted.targetLanguage)
        assertEquals("ch1::0::Czech::HELLO THERE", adopted.id)
        assertEquals("HELLO   THERE", adopted.originalText)
        assertEquals("Ahoj", adopted.text)
        // Jazykova izolace (TR-5): jiny cilovy jazyk stejnou opravu neuvidi.
        assertEquals(0, db.manualTranslationDao().forPage("ch1", 0, "English").size)

        db.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `MIGRATION_49_50 backfills progress and library-state timestamps without losing user data`() = runTest {
        val context = context()
        val name = "v50-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 49, name)

        // Data pred migraci: prectena kapitola (lastReadAt 5000), unread s vynulovanym
        // lastReadAt, manga v knihovne s addedAt a manga mimo knihovnu.
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(49) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        // NOT NULL sloupce bez defaultu ve v49 scheme musi INSERT pokryt vsechny.
        val mangaCols = "id, sourceId, url, title, inLibrary, lastUpdated, lastReadAt, addedAt, genres, contentType, " +
            "contentTypeVerified, autoDownload, excludeFromUpdates, readingTimeMs, detailFetchedAt, lastChapterRefreshAt, statusUpdatedAt, isFavorite, alternateTitles"
        helper.writableDatabase.execSQL(
            "INSERT INTO manga ($mangaCols) " +
                "VALUES ('m-in', 'src', '/m-in', 'In Lib', 1, 0, 0, 7000, '', 'MANGA', 0, 0, 0, 0, 0, 0, 0, 0, '')"
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO manga ($mangaCols) " +
                "VALUES ('m-out', 'src', '/m-out', 'Out Lib', 0, 0, 0, 0, '', 'MANGA', 0, 0, 0, 0, 0, 0, 0, 0, '')"
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO chapter (id, mangaId, sourceId, url, name, chapterNumber, dateUpload, read, lastPageRead, downloadStatus, pageCount, lastReadAt, lastScrollOffset, discoveredAt, isFallbackSource) " +
                "VALUES ('ch-read', 'm-in', 'src', '/c1', 'C1', 1, 0, 1, 3, 'NOT_DOWNLOADED', 10, 5000, 0, 0, 0)"
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO chapter (id, mangaId, sourceId, url, name, chapterNumber, dateUpload, read, lastPageRead, downloadStatus, pageCount, lastReadAt, lastScrollOffset, discoveredAt, isFallbackSource) " +
                "VALUES ('ch-unread', 'm-in', 'src', '/c2', 'C2', 2, 0, 0, 0, 'NOT_DOWNLOADED', 0, 0, 0, 0, 0)"
        )
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        db.openHelper.writableDatabase

        // Backfill: prectena kapitola dedi odhad casu zmeny z lastReadAt; unread s nulovym
        // lastReadAt zustava na 0 = "nevim" (konzervativni pro LWW, ne destruktivni).
        val readCh = db.chapterDao().getById("ch-read")!!
        assertEquals(5000L, readCh.progressUpdatedAt)
        assertEquals("", readCh.progressWriterId)
        // Zadna uzivatelska data se nesmela zmenit:
        assertEquals(true, readCh.read)
        assertEquals(3, readCh.lastPageRead)
        assertEquals(5000L, readCh.lastReadAt)

        val unreadCh = db.chapterDao().getById("ch-unread")!!
        assertEquals(0L, unreadCh.progressUpdatedAt)

        // Manga v knihovne: libraryStateChangedAt z addedAt; mimo knihovnu zustava 0.
        val inLib = db.mangaDao().getById("m-in")!!
        assertEquals(7000L, inLib.libraryStateChangedAt)
        assertEquals("", inLib.libraryStateWriterId)
        assertEquals(true, inLib.inLibrary)
        val outLib = db.mangaDao().getById("m-out")!!
        assertEquals(0L, outLib.libraryStateChangedAt)

        db.close()
        context.deleteDatabase(name)
    }
    @Test
    fun `MIGRATION_52_53 adds sourceHash to translated_novel preserving legacy rows`() = runTest {
        val context = context()
        val name = "v52-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 52, name)
        // Legacy radek z v52 - bez sourceHash sloupce. Migrace ho musi zachovat s prazdnym
        // hashem (politika duvery s backfill - viz getCachedNovel), ne ho zahodit.
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(52) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO translated_novel (id, translatedText, createdAt) " +
                "VALUES ('ch1::Auto::Czech::v44', 'prelozeny text', 123456)"
        )
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        db.openHelper.writableDatabase
        val row = db.translatedNovelDao().getById("ch1::Auto::Czech::v44")!!
        assertEquals("prelozeny text", row.translatedText)
        assertEquals("", row.sourceHash)
        // Novy sloupec je zapisovatelny - hashovy radek projde round-tripem.
        db.translatedNovelDao().upsert(row.copy(sourceHash = "abcdef0123456789"))
        assertEquals("abcdef0123456789", db.translatedNovelDao().getById("ch1::Auto::Czech::v44")!!.sourceHash)
        db.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `MIGRATION_53_54 seeds notification evidence and backfills seenAt for legacy rows`() = runTest {
        val context = context()
        val name = "v54-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 53, name)

        // Legacy v53 stav: manga v knihovne + dve kapitoly objevene po pridani
        // (update-eligible). Po migraci musi mit evidence (jinak by prvni beh
        // po upgradu znovu notifikoval) a seenAt backfill (jinak badge flood).
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(53) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val chCols = "('c1','m1','src','https://x/1','Ch 1',10.0,1,0,0,0,0,'',0,'NONE',null,0,null,null,null,null,1000,null,0,null)"
        helper.writableDatabase.execSQL(
            "INSERT INTO manga (id, sourceId, url, title, inLibrary, lastUpdated, lastReadAt, genres, autoDownload, contentType, contentTypeVerified, excludeFromUpdates, addedAt, libraryStateChangedAt, libraryStateWriterId, readingTimeMs, detailFetchedAt, lastChapterRefreshAt, statusUpdatedAt, isFavorite, alternateTitles) " +
                "VALUES ('m1','src','https://x/m','Manga',1,0,0,'',0,'MANGA',0,0,500,0,'',0,0,0,0,0,'')"
        )
        // dve update-eligible kapitoly - jedna EN, druha bezciselna
        helper.writableDatabase.execSQL(
            "INSERT INTO chapter (id, mangaId, sourceId, url, name, chapterNumber, dateUpload, `read`, lastPageRead, lastReadAt, progressUpdatedAt, progressWriterId, lastScrollOffset, downloadStatus, localPath, pageCount, scanlationGroup, volume, language, groupsJson, discoveredAt, verifiedPageCount, isFallbackSource, fallbackChapterId) VALUES " +
                "('c1','m1','src','https://x/1','Ch 10',10.0,1,0,0,0,0,'',0,'NONE',null,0,null,null,'en',null,1000,null,0,null)," +
                "('c2','m1','src','https://x/special','Special',0.0,1,0,0,0,0,'',0,'NONE',null,0,null,null,null,null,2000,null,0,null)"
        )
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        // evidence pre-seedovana pro obe - kontrola pres recovery sweep dotaz:
        // kapitoly s evidenci by ve sweepu porad figurují (sweep evidenci nefiltruje),
        // ale DAO evidence dotaz je musi najit
        val events = db.chapterDao().getNotificationEvents(listOf("m1"))
        org.junit.Assert.assertEquals(2, events.size)
        // seenAt backfill - obe kapitoly povazovany za videne, badge zustane prazdne
        val unseen = db.chapterDao().observeUnseenUpdatesCount().first()
        org.junit.Assert.assertEquals(0, unseen)
        // nove vlozena kapitola (jako by ji objevil beh po upgradu) evidence nema
        // a je nevidena
        db.chapterDao().upsertAll(listOf(com.haise.jiyu.data.db.entity.ChapterEntity(
            id = "c3", mangaId = "m1", sourceId = "src", url = "https://x/11",
            name = "Ch 11", chapterNumber = 11f, dateUpload = 0L, discoveredAt = 3000,
        )))
        val eventsAfter = db.chapterDao().getNotificationEvents(listOf("m1"))
        org.junit.Assert.assertEquals(2, eventsAfter.size)
        db.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `MIGRATION_50_51 adds identity columns as NULL without touching legacy manual edits`() = runTest {
        val context = context()
        val name = "v51-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 50, name)

        // Legacy radek z v50 - bez pozice i ordinalu. Migrace ho nesmi priradit
        // zadne bubline (null sloupce = legacy parovani jen pri unikatnim textu).
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(50) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO manual_translation (id, chapterId, pageIndex, targetLanguage, originalText, text, updatedAt) " +
                "VALUES ('ch1::0::Czech::HELLO', 'ch1', 0, 'Czech', 'HELLO', 'AHOJ', 123456)"
        )
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        db.openHelper.writableDatabase

        val row = db.manualTranslationDao().forPage("ch1", 0, "Czech").single()
        assertEquals("ch1::0::Czech::HELLO", row.id)
        assertEquals("AHOJ", row.text)
        assertEquals(123456L, row.updatedAt)
        // Klicove pro JIYU-06: migrace NESMI naslepo priradit identitu - null = legacy.
        assertEquals(null, row.centerX)
        assertEquals(null, row.centerY)
        assertEquals(null, row.occurrenceOrdinal)

        // Nove sloupce jsou zapisovatelne.
        db.manualTranslationDao().upsert(row.copy(centerX = 0.5f, centerY = 0.25f, occurrenceOrdinal = 2))
        val updated = db.manualTranslationDao().forPage("ch1", 0, "Czech").single()
        assertEquals(0.5f, updated.centerX!!, 0.0001f)
        assertEquals(0.25f, updated.centerY!!, 0.0001f)
        assertEquals(2, updated.occurrenceOrdinal)
        db.close()
    }

    @Test
    fun `MIGRATION_56_57 creates chapter_feed_state and pre-seeds only refreshed ComicK titles with host chapters`() = runTest {
        val context = context()
        val name = "v57-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 56, name)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(56) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val mangaInsertPrefix =
            "INSERT INTO manga (id, sourceId, url, title, inLibrary, lastUpdated, lastReadAt, genres, autoDownload, contentType, contentTypeVerified, excludeFromUpdates, addedAt, canonicalId, libraryStateChangedAt, libraryStateWriterId, readingTimeMs, detailFetchedAt, lastChapterRefreshAt, statusUpdatedAt, isFavorite, alternateTitles) VALUES "
        helper.writableDatabase.execSQL(
            mangaInsertPrefix +
                "('ck_ready','comick','https://api.comick.dev/comic/a','A',1,0,0,'',0,'MANGA',0,0,500,'ct-a',0,'',0,0,123456,0,0,'')," +
                "('ck_never','comick','https://api.comick.dev/comic/b','B',1,0,0,'',0,'MANGA',0,0,500,'ct-b',0,'',0,0,0,0,0,'')," +
                "('ck_empty','comick','https://api.comick.dev/comic/c','C',1,0,0,'',0,'MANGA',0,0,500,'ct-c',0,'',0,0,123456,0,0,'')," +
                "('md_ready','mangadex','https://mangadex.org/title/d','D',1,0,0,'',0,'MANGA',0,0,500,'ct-d',0,'',0,0,123456,0,0,'')"
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO chapter (id, mangaId, sourceId, url, name, chapterNumber, dateUpload, `read`, lastPageRead, lastReadAt, progressUpdatedAt, progressWriterId, lastScrollOffset, downloadStatus, localPath, pageCount, scanlationGroup, volume, language, groupsJson, discoveredAt, seenAt, verifiedPageCount, isFallbackSource, fallbackChapterId) VALUES " +
                "('ch_ck1','ck_ready','comick','https://api.comick.dev/chapter/1','Ch.1',1.0,1000,1,5,999,999,'',0,'NOT_DOWNLOADED',null,0,null,null,'en',null,1000,1000,null,0,null)," +
                "('ch_ck_never','ck_never','comick','https://api.comick.dev/chapter/2','Ch.1',1.0,1000,0,0,0,0,'',0,'NOT_DOWNLOADED',null,0,null,null,'en',null,1000,1000,null,0,null)," +
                "('ch_md1','md_ready','mangadex','https://mangadex.org/chapter/1','Ch.1',1.0,1000,0,0,0,0,'',0,'NOT_DOWNLOADED',null,0,null,null,'en',null,1000,1000,null,0,null)"
        )
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        db.openHelper.writableDatabase

        // ComicK titul s kapitolami a lastChapterRefreshAt > 0 -> pre-seedován.
        val readyState = db.chapterDao().getChapterFeedState("ck_ready")
        assertEquals(123456L, readyState?.lastFullScanAt)
        assertEquals(null, readyState?.lastRemoteTotal)

        // Nikdy nerefreshovaný ComicK, prázdný ComicK i ne-ComicK -> NEpre-seedovány.
        assertEquals(null, db.chapterDao().getChapterFeedState("ck_never"))
        assertEquals(null, db.chapterDao().getChapterFeedState("ck_empty"))
        assertEquals(null, db.chapterDao().getChapterFeedState("md_ready"))

        // Existující uživatelský pokrok čtení zůstal 100% nedotčen.
        val ch = db.chapterDao().getById("ch_ck1")!!
        assertEquals(true, ch.read)
        assertEquals(5, ch.lastPageRead)

        db.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `MIGRATION_59_60 adds cache hashes to translated_page and language+nsfw to custom_source`() = runTest {
        val context = context()
        val name = "v60-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 59, name)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(59) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO translated_page (id, blocksJson, createdAt) VALUES ('ch1::0::Auto::Czech::v77', '[]', 1000)"
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO custom_source (id, name, baseUrl, contentType) VALUES ('cs1', 'Old Source', 'https://old.example', 'MANGA')"
        )
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        db.openHelper.writableDatabase

        val page = db.translatedPageDao().getById("ch1::0::Auto::Czech::v77")!!
        assertEquals("", page.contentHash)
        assertEquals("", page.glossaryHash)
        db.translatedPageDao().upsert(page.copy(contentHash = "1122334455667788", glossaryHash = "aabbccddeeff0011"))
        val updatedPage = db.translatedPageDao().getById("ch1::0::Auto::Czech::v77")!!
        assertEquals("1122334455667788", updatedPage.contentHash)
        assertEquals("aabbccddeeff0011", updatedPage.glossaryHash)

        val cs = db.customSourceDao().getAllOnce().single()
        assertEquals("en", cs.language)
        assertEquals(false, cs.nsfw)
        db.customSourceDao().upsert(cs.copy(language = "es", nsfw = true))
        val updatedCs = db.customSourceDao().getAllOnce().single()
        assertEquals("es", updatedCs.language)
        assertEquals(true, updatedCs.nsfw)

        db.close()
        context.deleteDatabase(name)
    }

    @Test
    fun `MIGRATION_60_61 replaces redundant chapter indices with covering index and preserves counts`() = runTest {
        val context = context()
        val name = "v61-migration-test.db"
        context.deleteDatabase(name)
        createFromSchema(context, 60, name)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(60) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO manga (id, sourceId, url, title, inLibrary, lastUpdated, lastReadAt, genres, autoDownload, contentType, contentTypeVerified, excludeFromUpdates, addedAt, libraryStateChangedAt, libraryStateWriterId, readingTimeMs, detailFetchedAt, lastChapterRefreshAt, statusUpdatedAt, isFavorite, alternateTitles) " +
                "VALUES ('m1','src','https://x/m','Manga',1,0,0,'',0,'MANGA',0,0,500,0,'',0,0,0,0,0,'')"
        )
        helper.writableDatabase.execSQL(
            "INSERT INTO chapter (id, mangaId, sourceId, url, name, chapterNumber, dateUpload, `read`, lastPageRead, lastReadAt, progressUpdatedAt, progressWriterId, lastScrollOffset, downloadStatus, localPath, pageCount, scanlationGroup, volume, language, groupsJson, discoveredAt, seenAt, verifiedPageCount, isFallbackSource, fallbackChapterId) VALUES " +
                "('c1a','m1','src','https://x/1a','Ch 1',1.0,1,1,0,0,0,'',0,'NOT_DOWNLOADED',null,0,null,null,'en',null,1000,1000,null,0,null)," +
                "('c1b','m1','src','https://x/1b','Ch 1',1.0,1,0,0,0,0,'',0,'NOT_DOWNLOADED',null,0,null,null,'en',null,1000,1000,null,0,null)," +
                "('sp1','m1','src','https://x/sp1','Sp 1',0.0,1,0,0,0,0,'',0,'NOT_DOWNLOADED',null,0,null,null,'en',null,1000,1000,null,0,null)," +
                "('sp2','m1','src','https://x/sp2','Sp 2',0.0,1,1,0,0,0,'',0,'NOT_DOWNLOADED',null,0,null,null,'en',null,1000,1000,null,0,null)"
        )
        helper.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .build()
        val sqlite = db.openHelper.writableDatabase
        val indexNames = mutableSetOf<String>()
        sqlite.query("PRAGMA index_list(`chapter`)").use { c ->
            while (c.moveToNext()) indexNames += c.getString(c.getColumnIndexOrThrow("name"))
        }
        assertEquals(true, "index_chapter_mangaId_chapterNumber_read_id" in indexNames)
        assertEquals(false, "index_chapter_mangaId" in indexNames)
        assertEquals(false, "index_chapter_chapterNumber" in indexNames)
        assertEquals(false, "index_chapter_read" in indexNames)
        assertEquals(false, "index_chapter_mangaId_chapterNumber" in indexNames)

        val count = db.chapterDao().observeLibraryChapterCounts().first().single()
        assertEquals(3, count.total)
        assertEquals(1, count.unread)

        db.close()
        context.deleteDatabase(name)
    }

}
