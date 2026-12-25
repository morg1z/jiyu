package com.haise.jiyu.download

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.test.core.app.ApplicationProvider
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.Page
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException

/**
 * Android 12+ appce na pozadí nedovolí spustit službu na popředí. Stahování to nesmí ukončit: kapitola dřív
 * zůstala "ve frontě" bez chyby a při dalším startu appky se tiše vrátila na nestaženou (audit DATA-14).
 */
@RunWith(RobolectricTestRunner::class)
class ChapterDownloadWorkerTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val repository = mockk<MangaRepository>(relaxed = true)
    private val settings = mockk<SettingsRepository> {
        every { parallelDownloads } returns flowOf(1)
        every { downloadFolderUri } returns flowOf(null)
        every { saveAsCbz } returns flowOf(false)
        every { notifyDownloads } returns flowOf(false)
    }

    private fun worker(foregroundAllowed: Boolean): ChapterDownloadWorker =
        TestListenableWorkerBuilder<ChapterDownloadWorker>(context)
            .setInputData(
                workDataOf(
                    ChapterDownloadWorker.KEY_CHAPTER_ENTITY_ID to CHAPTER_ID,
                    ChapterDownloadWorker.KEY_SOURCE_ID to "source",
                    ChapterDownloadWorker.KEY_CHAPTER_URL to "https://example.com/c/1",
                    ChapterDownloadWorker.KEY_MANGA_URL to "https://example.com/m",
                ),
            )
            .setForegroundUpdater(
                ForegroundUpdater { _, _, _ ->
                    CallbackToFutureAdapter.getFuture { completer ->
                        if (foregroundAllowed) {
                            completer.set(null)
                        } else {
                            completer.setException(ForegroundServiceStartNotAllowedException("mAllowStartForeground false"))
                        }
                        "test"
                    }
                },
            )
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(c: Context, name: String, params: WorkerParameters): ListenableWorker =
                    ChapterDownloadWorker(c, params, repository, settings, OkHttpClient())
            })
            .build()

    private fun stubOnePage() {
        val page = File(context.cacheDir, "page.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        coEvery { repository.getChapterPages(any(), any(), any(), any()) } returns
            listOf(Page(index = 0, url = "https://example.com/p/1", imageUrl = page.absolutePath))
        coEvery { repository.getChapter(any()) } returns null
    }

    @Test
    fun `download finishes when the system refuses the foreground service`() = runBlocking {
        stubOnePage()

        assertEquals(ListenableWorker.Result.success(), worker(foregroundAllowed = false).doWork())

        coVerify(exactly = 1) { repository.markDownloaded(CHAPTER_ID, any(), 1) }
    }

    @Test
    fun `download finishes with the foreground service running`() = runBlocking {
        stubOnePage()

        assertEquals(ListenableWorker.Result.success(), worker(foregroundAllowed = true).doWork())

        coVerify(exactly = 1) { repository.markDownloaded(CHAPTER_ID, any(), 1) }
    }

    @Test
    fun `network failure without the foreground service still goes through retry`() = runBlocking {
        coEvery { repository.getChapterPages(any(), any(), any(), any()) } throws IOException("offline")

        assertEquals(ListenableWorker.Result.retry(), worker(foregroundAllowed = false).doWork())

        coVerify { repository.setDownloadStatus(CHAPTER_ID, DownloadStatus.DOWNLOADING) }
    }

    private companion object {
        const val CHAPTER_ID = "source::chapter-1"
        val JPEG = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3)
    }

    private fun stubRemotePage(server: MockWebServer) {
        coEvery { repository.getChapterPages(any(), any(), any(), any()) } returns
            listOf(Page(index = 0, url = "https://example.com/p/1", imageUrl = server.url("/1.jpg").toString()))
        coEvery { repository.getChapter(any()) } returns null
        every { repository.sourceHomepage(any()) } returns null
    }

    @Test
    fun `an error page served instead of an image is not stored as a page`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("\n<!DOCTYPE html><html>Just a moment...</html>"))
            server.enqueue(MockResponse().setBody(Buffer().write(JPEG)))
            stubRemotePage(server)

            assertEquals(ListenableWorker.Result.retry(), worker(foregroundAllowed = true).doWork())
            coVerify(exactly = 0) { repository.markDownloaded(any(), any(), any()) }

            assertEquals(ListenableWorker.Result.success(), worker(foregroundAllowed = true).doWork())
            assertEquals("the retry must download the page again", 2, server.requestCount)
        }
    }

    @Test
    fun `image bytes pass through the check unchanged`() {
        assertArrayEquals(JPEG, requireImage(JPEG.inputStream()).readBytes())
        assertThrows(IOException::class.java) { requireImage(ByteArray(0).inputStream()) }
        assertThrows(IOException::class.java) { requireImage("""{"error":"rate limited"}""".byteInputStream()) }
    }

    @Test
    fun `oversized image response fails permanently without retries`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(JPEG))
                    .setHeader("Content-Length", (com.haise.jiyu.util.ImageDecodeGuards.MAX_COMPRESSED_IMAGE_BYTES + 1).toString()),
            )
            stubRemotePage(server)

            assertEquals(ListenableWorker.Result.failure(), worker(foregroundAllowed = true).doWork())
            coVerify(exactly = 0) { repository.markDownloaded(any(), any(), any()) }
            coVerify { repository.setDownloadStatus(CHAPTER_ID, DownloadStatus.ERROR) }
        }
    }
}
