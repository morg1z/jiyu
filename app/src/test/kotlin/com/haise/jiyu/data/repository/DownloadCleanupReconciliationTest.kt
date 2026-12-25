package com.haise.jiyu.data.repository

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.CategoryDao
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.CustomSourceDao
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.ManualTranslationDao
import com.haise.jiyu.data.db.ReadHistoryDao
import com.haise.jiyu.data.db.TranslatedNovelDao
import com.haise.jiyu.data.db.TranslatedPageDao
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.settings.parsePendingCleanupMap
import com.haise.jiyu.settings.serializePendingCleanupMap
import com.haise.jiyu.source.PageGapFiller
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.mangadex.MangaDexSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

/**
 * Regresní testy trvalého úklidového žurnálu stažených kapitol (audit DATA-19):
 * selhání mazání neztratí `localPath`, simulovaný pád mezi mazáním a DB zápisem se
 * dočistí při restartu, aktivní opětovné stahování se nepřemaže a `.cbz` zůstane zachováno.
 */
@RunWith(RobolectricTestRunner::class)
class DownloadCleanupReconciliationTest {

    private lateinit var context: Context
    private lateinit var storeFile: File
    private lateinit var settings: SettingsRepository
    private lateinit var chapterDao: ChapterDao
    private lateinit var repository: MangaRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        storeFile = File(context.cacheDir, "cleanup-journal-${UUID.randomUUID()}.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create { storeFile }
        settings = SettingsRepository(dataStore)
        chapterDao = mockk(relaxed = true)
        repository = MangaRepository(
            sourceManager = mockk<SourceManager>(relaxed = true),
            mangaDao = mockk<MangaDao>(relaxed = true),
            chapterDao = chapterDao,
            categoryDao = mockk<CategoryDao>(relaxed = true),
            customSourceDao = mockk<CustomSourceDao>(relaxed = true),
            mangaDexSource = mockk<MangaDexSource>(relaxed = true),
            mangaUpdatesRepository = mockk<MangaUpdatesRepository>(relaxed = true),
            manualTranslationDao = mockk<ManualTranslationDao>(relaxed = true),
            readHistoryDao = mockk<ReadHistoryDao>(relaxed = true),
            translatedPageDao = mockk<TranslatedPageDao>(relaxed = true),
            translatedNovelDao = mockk<TranslatedNovelDao>(relaxed = true),
            settings = settings,
            db = mockk<AppDatabase>(relaxed = true),
            context = context,
            contentCache = SourceContentCache(),
            pageGapFiller = mockk<PageGapFiller>(relaxed = true),
        )
    }

    @After
    fun tearDown() {
        storeFile.delete()
        File(context.filesDir, "downloads/reconcile-test").deleteRecursively()
    }

    private fun chapter(id: String, path: String, status: DownloadStatus = DownloadStatus.DOWNLOADED) =
        ChapterEntity(
            id = id,
            mangaId = "m1",
            sourceId = "src",
            url = "/$id",
            name = "Ch $id",
            chapterNumber = 1f,
            dateUpload = 0L,
            downloadStatus = status,
            localPath = path,
            pageCount = 2,
        )

    @Test
    fun `failed delete keeps db row and persists journal until reconciliation succeeds`() = runBlocking {
        val dir = File(context.filesDir, "downloads/reconcile-test/Manga/Ch1").apply {
            mkdirs()
            File(this, "001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        }
        val ch = chapter("ch-1", dir.absolutePath)
        coEvery { chapterDao.getById("ch-1") } returns ch

        // 1) Initial deletion fails (e.g., transient SAF/storage error)
        val outcome = repository.deleteDownloadedChapters(listOf(ch)) { _, _ -> false }
        assertFalse(outcome.allDeleted)
        assertEquals(setOf("ch-1"), outcome.failedIds)
        coVerify(exactly = 0) { chapterDao.resetDownloadForChapter("ch-1") }
        assertEquals(mapOf("ch-1" to dir.absolutePath), settings.pendingDownloadCleanups.first())

        // 2) On restart reconciliation succeeds -> files deleted, DB reset, journal emptied
        val cleaned = repository.reconcilePendingDownloadCleanups()
        assertEquals(1, cleaned)
        assertFalse(dir.exists())
        coVerify(exactly = 1) { chapterDao.resetDownloadForChapter("ch-1") }
        assertTrue(settings.pendingDownloadCleanups.first().isEmpty())
    }

    @Test
    fun `crash between partial file delete and db reset reconciles cleanly while preserving cbz`() = runBlocking {
        val dir = File(context.filesDir, "downloads/reconcile-test/Manga/Ch2").apply {
            mkdirs()
            File(this, "001.jpg").writeBytes(byteArrayOf(1))
            File(this, "Ch2.cbz").writeBytes(byteArrayOf(9, 9))
        }
        val ch = chapter("ch-2", dir.absolutePath)
        coEvery { chapterDao.getById("ch-2") } returns ch

        // Simulate crash: intent was journaled and one page deleted, but DB reset never ran
        settings.addPendingDownloadCleanups(mapOf("ch-2" to dir.absolutePath))

        val cleaned = repository.reconcilePendingDownloadCleanups()
        assertEquals(1, cleaned)
        assertFalse("page image must be deleted", File(dir, "001.jpg").exists())
        assertTrue("user-requested .cbz archive must be preserved", File(dir, "Ch2.cbz").isFile)
        coVerify(exactly = 1) { chapterDao.resetDownloadForChapter("ch-2") }
        assertTrue(settings.pendingDownloadCleanups.first().isEmpty())
    }

    @Test
    fun `active redownload cancels stale cleanup journal entry without touching files`() = runBlocking {
        val dir = File(context.filesDir, "downloads/reconcile-test/Manga/Ch3").apply {
            mkdirs()
            File(this, "001.jpg").writeBytes(byteArrayOf(4, 5))
        }
        settings.addPendingDownloadCleanups(mapOf("ch-3" to dir.absolutePath))
        coEvery { chapterDao.getById("ch-3") } returns chapter("ch-3", dir.absolutePath, DownloadStatus.DOWNLOADING)

        val cleaned = repository.reconcilePendingDownloadCleanups()
        assertEquals(0, cleaned)
        assertTrue("re-downloading files must stay untouched", File(dir, "001.jpg").isFile)
        assertTrue("stale journal entry must be cleared", settings.pendingDownloadCleanups.first().isEmpty())
    }

    @Test
    fun `markDownloaded clears any pending cleanup entry for that chapter`() = runBlocking {
        settings.addPendingDownloadCleanups(mapOf("ch-4" to "/old/path"))
        repository.markDownloaded("ch-4", "/new/path", 10)
        assertTrue(settings.pendingDownloadCleanups.first().isEmpty())
    }

    @Test
    fun `cleanup map json codec round-trips and ignores malformed payloads`() {
        val sample = mapOf("c1" to "/a/b", "c2" to "content://tree/doc")
        assertEquals(sample, parsePendingCleanupMap(serializePendingCleanupMap(sample)))
        assertEquals(emptyMap<String, String>(), parsePendingCleanupMap(null))
        assertEquals(emptyMap<String, String>(), parsePendingCleanupMap("{broken"))
    }
}
