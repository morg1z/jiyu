package com.haise.jiyu.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Data
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.SerialExecutor
import androidx.work.impl.utils.taskexecutor.TaskExecutor
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AutoDeleteWorkerTest {

    private lateinit var context: Context
    private lateinit var repository: MangaRepository
    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        repository = mockk(relaxed = true)
        settings = mockk(relaxed = true)
        every { settings.autoDeleteRead } returns flowOf(true)
        cleanup()
    }

    @After
    fun tearDown() = cleanup()

    private fun cleanup() {
        File(context.filesDir, "downloads/auto-delete-src").deleteRecursively()
        File(context.filesDir, "local/auto-delete-import").deleteRecursively()
    }

    private fun chapter(id: String, sourceId: String, path: String) = ChapterEntity(
        id = id,
        mangaId = "m1",
        sourceId = sourceId,
        url = "/$id",
        name = "Ch 1",
        chapterNumber = 1f,
        dateUpload = 0L,
        read = true,
        downloadStatus = DownloadStatus.DOWNLOADED,
        localPath = path,
        pageCount = 1,
    )

    private fun worker(
        chapter: ChapterEntity,
        attempt: Int = 0,
        deleteFiles: ((Context, String) -> Boolean)? = null,
    ): AutoDeleteWorker {
        coEvery { repository.getChapter(chapter.id) } returns chapter
        val directSerialExecutor = object : SerialExecutor {
            override fun execute(command: Runnable) = command.run()
            override fun hasPendingTasks() = false
        }
        val directTaskExecutor = object : TaskExecutor {
            override fun getMainThreadExecutor() = java.util.concurrent.Executor { it.run() }
            override fun getSerialTaskExecutor() = directSerialExecutor
        }
        val params = mockk<WorkerParameters> {
            every { inputData } returns Data.Builder()
                .putString(AutoDeleteWorker.KEY_CHAPTER_ID, chapter.id)
                .build()
            every { taskExecutor } returns directTaskExecutor
            every { runAttemptCount } returns attempt
        }
        return AutoDeleteWorker(context, params, repository, settings).apply {
            if (deleteFiles != null) this.deleteFiles = deleteFiles
        }
    }

    @Test
    fun `read ordinary download is auto deleted`() = runTest {
        val dir = File(context.filesDir, "downloads/auto-delete-src/Manga/0001 - Ch 1")
        dir.mkdirs()
        File(dir, "001.jpg").writeBytes(byteArrayOf(1))
        val chapter = chapter("ordinary", "source", dir.absolutePath)

        worker(chapter).doWork()

        assertFalse(dir.exists())
        coVerify { repository.resetDownloadForChapter("ordinary") }
    }

    @Test
    fun `read local original import is not auto deleted or reset`() = runTest {
        val dir = File(context.filesDir, "local/auto-delete-import")
        dir.mkdirs()
        File(dir, "001.png").writeBytes(byteArrayOf(1))
        val chapter = chapter("local-chapter", "local", dir.absolutePath)

        worker(chapter).doWork()

        assertTrue(File(dir, "001.png").isFile)
        coVerify(exactly = 0) { repository.resetDownloadForChapter("local-chapter") }
    }

    @Test
    fun `local source id alone is protected even when stored path points at ordinary download shape`() = runTest {
        val dir = File(context.filesDir, "downloads/auto-delete-src/Manga/0001 - Ch 1")
        dir.mkdirs()
        File(dir, "001.jpg").writeBytes(byteArrayOf(1))
        val chapter = chapter("local-shaped", "local", dir.absolutePath)

        worker(chapter).doWork()

        assertTrue(File(dir, "001.jpg").isFile)
        coVerify(exactly = 0) { repository.resetDownloadForChapter("local-shaped") }
    }

    @Test
    fun `failed file deletion retries without resetting chapter and preserves cleanup journal`() = runTest {
        val dir = File(context.filesDir, "downloads/auto-delete-src/Manga/0001 - Ch 1")
        dir.mkdirs()
        File(dir, "001.jpg").writeBytes(byteArrayOf(1))
        val chapter = chapter("ordinary", "source", dir.absolutePath)

        val retryResult = worker(chapter, attempt = 0, deleteFiles = { _, _ -> false }).doWork()
        org.junit.Assert.assertEquals(ListenableWorker.Result.retry(), retryResult)
        coVerify(exactly = 1) { settings.addPendingDownloadCleanups(mapOf("ordinary" to dir.absolutePath)) }
        coVerify(exactly = 0) { repository.resetDownloadForChapter("ordinary") }
        coVerify(exactly = 0) { settings.removePendingDownloadCleanups(any()) }

        val finalResult = worker(chapter, attempt = 3, deleteFiles = { _, _ -> false }).doWork()
        org.junit.Assert.assertEquals(ListenableWorker.Result.failure(), finalResult)
        coVerify(exactly = 0) { repository.resetDownloadForChapter("ordinary") }
    }
}
