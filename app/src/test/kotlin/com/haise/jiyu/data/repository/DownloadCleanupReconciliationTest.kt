package com.haise.jiyu.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.PendingDownloadCleanup
import com.haise.jiyu.settings.FakeDataStore
import com.haise.jiyu.settings.SettingsRepository
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.UUID

/** Skutečná souborová Room DB a soubory pod dočasným filesDir Robolectricu. */
@RunWith(RobolectricTestRunner::class)
class DownloadCleanupReconciliationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    // Short unique DB name so Robolectric temp paths stay below Windows MAX_PATH (260 chars).
    private val dbName = "c-${UUID.randomUUID().toString().take(8)}.db"
    private val settings = SettingsRepository(FakeDataStore())
    private val root = File(context.filesDir, "downloads/$dbName")
    private lateinit var db: AppDatabase
    private lateinit var repository: MangaRepository
    private val dao get() = db.chapterDao()

    @Before
    fun open() {
        db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        repository = MangaRepository(
            sourceManager = mockk(), mangaDao = db.mangaDao(), chapterDao = dao,
            categoryDao = db.categoryDao(), customSourceDao = db.customSourceDao(),
            mangaDexSource = mockk(), mangaUpdatesRepository = mockk(),
            manualTranslationDao = db.manualTranslationDao(), readHistoryDao = db.readHistoryDao(),
            translatedPageDao = db.translatedPageDao(), translatedNovelDao = db.translatedNovelDao(),
            settings = settings, db = db, context = context, contentCache = SourceContentCache(), pageGapFiller = mockk(),
        )
    }

    private fun reopen() {
        db.close()
        open()
    }

    @After
    fun tearDown() {
        db.close()
        context.deleteDatabase(dbName)
        root.deleteRecursively()
    }

    private fun folder(id: String) = File(root, "Manga/$id")
    private fun page(id: String) = File(folder(id), "001.jpg")
    private suspend fun seed(id: String = "one"): ChapterEntity {
        folder(id).mkdirs()
        page(id).writeText("page")
        val ch = ChapterEntity(
            id, "m1", "src", "/$id", "Chapter $id", 1f, 0L,
            downloadStatus = DownloadStatus.DOWNLOADED, localPath = folder(id).absolutePath, pageCount = 1, read = true,
        )
        dao.upsertAll(listOf(ch))
        return ch
    }

    @Test
    fun `failed removal transaction cannot delete a library download on restart`() = runBlocking {
        db.mangaDao().upsert(MangaEntity("m1", "src", "/m1", "M", null, null, null, inLibrary = true))
        val chapter = seed()
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_removal BEFORE UPDATE OF inLibrary ON manga BEGIN SELECT RAISE(ABORT, 'rollback'); END",
        )
        val failure = runCatching { repository.removeFromLibrary("m1", announceToCloud = false) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("rollback"))
        reopen()
        assertTrue(db.mangaDao().getById("m1")!!.inLibrary)
        assertTrue(dao.pendingCleanups().isEmpty())
        assertEquals(0, repository.reconcilePendingDownloadCleanups())
        assertEquals(chapter, dao.getById("one"))
        assertTrue(page("one").isFile)
    }

    @Test
    fun `failed deletion keeps path and journal until the folder is accessible again`() = runBlocking {
        val ch = seed()
        // Simulace nedostupné složky. Správa úložiště odmítá mazat běžný soubor jako adresář.
        folder(ch.id).deleteRecursively()
        folder(ch.id).writeText("unavailable")
        assertFalse(repository.deleteDownloadedChapters(listOf(ch)))
        reopen()
        assertEquals(ch, dao.getById(ch.id))
        assertEquals(ch.localPath, dao.pendingCleanup(ch.id)?.path)
        assertEquals(0, repository.reconcilePendingDownloadCleanups())
        folder(ch.id).delete()
        folder(ch.id).mkdirs()
        page(ch.id).writeText("page")
        assertEquals(1, repository.reconcilePendingDownloadCleanups())
        assertFalse(folder(ch.id).exists())
        assertNull(dao.getById(ch.id)?.localPath)
        assertTrue(dao.pendingCleanups().isEmpty())
        assertEquals(0, repository.reconcilePendingDownloadCleanups())
    }

    @Test
    fun `committed library removal retains detached cleanup on disk failure`() = runBlocking {
        val ch = seed()
        folder(ch.id).deleteRecursively()
        folder(ch.id).writeText("unavailable")
        repository.removeFromLibrary("m1", announceToCloud = false)
        reopen()
        assertNull(dao.getById(ch.id)!!.localPath)
        assertTrue(dao.pendingCleanup(ch.id)!!.detached)
        folder(ch.id).delete()
        folder(ch.id).mkdirs()
        page(ch.id).writeText("page")
        assertEquals(1, repository.reconcilePendingDownloadCleanups())
        assertFalse(folder(ch.id).exists())
    }

    @Test
    fun `crash after deleting some or all pages is idempotent and keeps cbz`() = runBlocking {
        val chapters = listOf(seed(), seed("two"))
        dao.journalCleanups(chapters.map { PendingDownloadCleanup(it.id, it.localPath!!) })
        val archive = File(folder("one"), "Ch1.cbz").apply { writeText("archive") }
        folder("two").deleteRecursively()
        reopen()
        assertEquals(2, repository.reconcilePendingDownloadCleanups())
        assertEquals("archive", archive.readText())
        assertFalse(page("one").exists())
        assertTrue(dao.pendingCleanups().isEmpty())
        for (ch in chapters) assertEquals(DownloadStatus.NOT_DOWNLOADED, dao.getById(ch.id)!!.downloadStatus)
    }

    @Test
    fun `active replacement changed path and completed redownload survive old requests`() = runBlocking {
        val chapters = listOf(seed(), seed("two"), seed("three"), seed("four"))
        dao.journalCleanups(chapters.map { PendingDownloadCleanup(it.id, it.localPath!!) })
        dao.setDownloadStatus("one", DownloadStatus.DOWNLOADING)
        dao.markDownloaded("two", DownloadStatus.DOWNLOADED, folder("new").absolutePath, 9)
        repository.markDownloaded("three", folder("three").absolutePath, 10)
        repository.setDownloadStatus("four", DownloadStatus.QUEUED)
        reopen()
        assertNull(dao.pendingCleanup("three"))
        assertNull(dao.pendingCleanup("four"))
        assertEquals(0, repository.reconcilePendingDownloadCleanups())
        assertTrue(dao.pendingCleanups().isEmpty())
        assertEquals(9, dao.getById("two")!!.pageCount)
        assertEquals(10, dao.getById("three")!!.pageCount)
        chapters.forEach { assertTrue(page(it.id).isFile) }
    }

    @Test
    fun `automatic cleanup rechecks preferences and read state on restart`() = runBlocking {
        val ch = seed()
        settings.setAutoDeleteRead(false)
        dao.journalCleanups(listOf(PendingDownloadCleanup(ch.id, ch.localPath!!, automatic = true)))
        reopen()
        assertEquals(0, repository.reconcilePendingDownloadCleanups())
        settings.setAutoDeleteRead(true)
        dao.journalCleanups(listOf(PendingDownloadCleanup(ch.id, ch.localPath!!, automatic = true)))
        dao.upsertAll(listOf(ch.copy(read = false)))
        assertEquals(0, repository.reconcilePendingDownloadCleanups())
        assertTrue(page(ch.id).exists())
        assertTrue(dao.pendingCleanups().isEmpty())
        dao.upsertAll(listOf(ch))
        assertTrue(repository.deleteDownloadedChapters(listOf(ch), automatic = true))
        assertFalse(page(ch.id).exists())
        assertNull(dao.getById(ch.id)!!.localPath)
    }

    @Test
    fun `shared or locally imported files are never deleted`() = runBlocking {
        val ch = seed()
        val local = seed("import").copy(sourceId = "local")
        dao.upsertAll(listOf(ch.copy(id = "shared"), local))
        repository.deleteDownloadedChapters(listOf(ch, local))
        assertTrue(page(ch.id).exists())
        assertTrue(page(local.id).exists())
        assertTrue(dao.pendingCleanups().isEmpty())
    }
}
