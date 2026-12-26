package com.haise.jiyu.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.MangaCategoryMapping
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.MangaNoteEntity
import com.haise.jiyu.data.db.entity.ManualTranslationEntity
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.data.repository.MangaRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * Export se zapisuje streamem (`JsonWriter`), import čte `org.json` - tenhle test hlídá, že obě strany
 * zůstaly shodné: co se vyexportuje, se stejné načte zpátky (včetně uvozovek, Unicode a volitelných polí).
 */
@RunWith(RobolectricTestRunner::class)
class BackupRoundTripTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: MangaRepository
    private lateinit var manager: BackupManager
    private lateinit var file: File

    private val manga = MangaEntity(
        id = "src::/manga/1", sourceId = "src", url = "/manga/1", title = "Název s \"uvozovkami\" a 日本語",
        coverUrl = "https://c/1.jpg", description = "Řádek 1\nŘádek 2", status = "ongoing", inLibrary = true,
        genres = "Action,Drama", year = 2020, malId = 42, malScore = 8.5f, userRating = 9, isFavorite = true,
        translationCompleted = true, rating = 7.25, followCount = 100, rank = 3, alternateTitles = "Alt",
        mangaUpdatesId = 123456789012L, readingTimeMs = 5000L, addedAt = 111L, lastReadAt = 222L,
        comickHid = "hid-abc", resolvedMangaId = "resolved::/m/1", statusUpdatedAt = 9999L,
        contentTypeVerified = true, detailFetchedAt = 888L, lastChapterRefreshAt = 777L,
        libraryStateChangedAt = 555L, libraryStateWriterId = "device-aaa",
    )
    private val chapter = ChapterEntity(
        id = "src::/ch/1", mangaId = manga.id, sourceId = "src", url = "/ch/1", name = "Ch 1 – „test“",
        chapterNumber = 1.5f, dateUpload = 999L, read = true, lastPageRead = 4, lastReadAt = 333L,
        lastScrollOffset = 77, downloadStatus = DownloadStatus.DOWNLOADED, localPath = "/dl/1", pageCount = 12,
        verifiedPageCount = 12, isFallbackSource = false,
        progressUpdatedAt = 444L, progressWriterId = "device-bbb", discoveredAt = 500L, seenAt = 600L,
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = mockk(relaxed = true)
        coEvery { repository.getAllLibraryManga() } returns listOf(manga)
        coEvery { repository.forEachLibraryChapterBatch(any(), any()) } coAnswers {
            secondArg<suspend (List<ChapterEntity>) -> Unit>().invoke(listOf(chapter))
        }
        coEvery { repository.getAllCategories() } returns listOf(CategoryEntity("cat1", "Favorites", "#112233"))
        coEvery { repository.getAllCategoryMappings() } returns listOf(MangaCategoryMapping(manga.id, "cat1"))
        coEvery { repository.getAllCustomSourcesOnce() } returns
            listOf(CustomSourceEntity(id = "cs1", name = "Vlastní", baseUrl = "https://x.test", contentType = "MANHWA", language = "es", nsfw = true))
        manager = BackupManager(
            context = context, repository = repository,
            mangaNoteDao = db.mangaNoteDao(), mangaTagDao = db.mangaTagDao(), readHistoryDao = db.readHistoryDao(),
            glossaryDao = db.glossaryDao(), manualTranslationDao = db.manualTranslationDao(),
            sourceResolutionDao = db.sourceResolutionDao(), db = db,
        )
        file = File.createTempFile("backup", ".json")
    }

    @After
    fun tearDown() {
        db.close()
        file.delete()
    }

    @Test
    fun `everything that is exported is read back unchanged`() = runTest {
        db.mangaNoteDao().upsertAll(listOf(MangaNoteEntity(manga.id, "poznámka", 55L)))
        db.readHistoryDao().upsertAll(listOf(ReadHistoryEntity(chapterId = chapter.id, mangaId = manga.id, mangaTitle = manga.title, coverUrl = null, chapterName = chapter.name, readAt = 444L)))
        db.glossaryDao().upsertAll(listOf(GlossaryEntity("g1", manga.id, "原", "Original", "English", protectExact = true)))
        // JIYU-06: dve opravy stejneho textu "原" na jedne strance - pozicni identita
        // je jedine, co je drzi od sebe. Round-trip je nesmi zkolabovat do jedne.
        val positionedId = com.haise.jiyu.translate.manualEditIdAware(chapter.id, 0, "Czech", "原", 0.5f, 0.3f, null)
        db.manualTranslationDao().upsertAll(
            listOf(
                ManualTranslationEntity("${chapter.id}::0::Czech::原", chapter.id, 0, "Czech", "原", "Fix", 66L, offsetXDp = 1.5f, offsetYDp = null),
                ManualTranslationEntity(positionedId, chapter.id, 0, "Czech", "原", "Fix pozicni", 67L, centerX = 0.5f, centerY = 0.3f),
            ),
        )

        assertTrue(manager.exportToFile(file).isSuccess)
        val parsed = parseBackupJson(file.readText())

        assertEquals(listOf(manga), parsed.manga)
        assertEquals(listOf(chapter), parsed.chapters)
        assertEquals(listOf(manga.id to "cat1"), parsed.categoryAssignments)
        assertEquals(listOf(CategoryEntity("cat1", "Favorites", "#112233")), parsed.categories)
        assertEquals("MANHWA", parsed.customSources.single().contentType)
        assertEquals("es", parsed.customSources.single().language)
        assertEquals(true, parsed.customSources.single().nsfw)
        assertEquals("poznámka", parsed.notes.single().content)
        assertEquals(2, parsed.manualTranslations.size)
        val legacy = parsed.manualTranslations.single { it.centerX == null }
        assertEquals("Fix", legacy.text)
        assertEquals(1.5f, legacy.offsetXDp)
        assertEquals(null, legacy.offsetYDp)
        val positioned = parsed.manualTranslations.single { it.centerX != null }
        assertEquals("Fix pozicni", positioned.text)
        assertEquals(0.5f, positioned.centerX!!, 0.0001f)
        assertEquals(0.3f, positioned.centerY!!, 0.0001f)
        // Restore prepocitava id z poli - pozicni id musi vyjit identicky, jinak by
        // re-edit po obnove zalohy netrefil existujici radek a vytvoril duplicitu.
        assertEquals(positionedId, positioned.id)
        assertEquals(true, parsed.glossary.single().protectExact)
        assertEquals(chapter.id, parsed.readHistory.single().chapterId)
        assertEquals(0, parsed.skippedCount)
    }

    @Test
    fun `source resolutions of exported comick mangas round-trip, others stay home`() = runTest {
        val resolution = com.haise.jiyu.data.db.entity.SourceResolutionEntity(
            comickMangaId = manga.id,
            resolvedMangaId = "resolved::/m/1",
            candidatesJson = "[]",
            comicKLastChapter = 62f,
            resolvedLastChapter = 60f,
            resolvedAt = 12345L,
        )
        val foreign = resolution.copy(comickMangaId = "comick::not-in-library")
        db.sourceResolutionDao().upsertAll(listOf(resolution, foreign))

        assertTrue(manager.exportToFile(file).isSuccess)
        val parsed = parseBackupJson(file.readText())

        assertEquals(listOf(resolution), parsed.sourceResolutions)
        assertEquals("hid-abc", parsed.manga.single().comickHid)
        assertEquals(9999L, parsed.manga.single().statusUpdatedAt)
    }

    @Test
    fun `a failed export leaves an existing backup file untouched and no temp file behind`() = runTest {
        file.writeText("PREVIOUS BACKUP")
        coEvery { repository.forEachLibraryChapterBatch(any(), any()) } throws IllegalStateException("db down")

        assertTrue(manager.exportToFile(file).isFailure)

        assertEquals("PREVIOUS BACKUP", file.readText())
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
    }

    @Test
    fun `unseen chapter stays unseen and an older backup counts as seen`() = runTest {
        coEvery { repository.forEachLibraryChapterBatch(any(), any()) } coAnswers {
            secondArg<suspend (List<ChapterEntity>) -> Unit>().invoke(listOf(chapter.copy(seenAt = null)))
        }
        assertTrue(manager.exportToFile(file).isSuccess)
        val json = file.readText()

        assertEquals(null, parseBackupJson(json).chapters.single().seenAt)

        val old = org.json.JSONObject(json)
        old.getJSONArray("chapters").getJSONObject(0).remove("seenAt")
        assertEquals(500L, parseBackupJson(old.toString()).chapters.single().seenAt)
    }
}
