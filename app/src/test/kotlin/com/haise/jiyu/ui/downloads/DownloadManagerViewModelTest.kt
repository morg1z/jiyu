package com.haise.jiyu.ui.downloads

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.settings.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Křížek u titulu dřív zrušil stahování všech titulů a zapomněl i jeho stažené kapitoly (audit DATA-18). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class DownloadManagerViewModelTest {

    private val repository = mockk<MangaRepository>(relaxed = true)
    private val queue = mockk<DownloadQueue>(relaxed = true)
    private val settings = mockk<SettingsRepository>(relaxed = true) { every { downloadsPaused } returns flowOf(false) }
    private lateinit var viewModel: DownloadManagerViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        viewModel = DownloadManagerViewModel(context, repository, queue, settings)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun chapter(id: String, status: DownloadStatus) = ChapterEntity(
        id = id, mangaId = "m", sourceId = "s", url = "/$id", name = id,
        chapterNumber = 1f, dateUpload = 0L, downloadStatus = status,
    )

    @Test
    fun `cancelling a title keeps its finished chapters`() {
        val queued = chapter("queued", DownloadStatus.QUEUED)
        val done = chapter("done", DownloadStatus.DOWNLOADED)
        coEvery { repository.getChapter("queued") } returns queued

        viewModel.cancelManga(listOf(queued, done))

        coVerify(exactly = 1) { queue.cancelAndAwait(listOf("queued"), any()) }
        coVerify(exactly = 1) { repository.resetDownloadForChapter("queued") }
        coVerify(exactly = 0) { repository.resetDownloadForChapter("done") }
    }

    @Test
    fun `chapter that finished while being cancelled stays downloaded`() {
        val running = chapter("running", DownloadStatus.DOWNLOADING)
        coEvery { repository.getChapter("running") } returns running.copy(downloadStatus = DownloadStatus.DOWNLOADED)

        viewModel.cancelChapter(running)

        coVerify(exactly = 0) { repository.resetDownloadForChapter(any()) }
    }

    @Test
    fun `cancelling the last waiting chapter ends the pause`() {
        coEvery { repository.hasActiveDownloads() } returns false

        viewModel.cancelChapter(chapter("queued", DownloadStatus.QUEUED))

        coVerify(exactly = 1) { queue.clearPaused() }
    }

    @Test
    fun `pausing keeps an unfinished chapter in the queue`() {
        val running = chapter("running", DownloadStatus.DOWNLOADING)
        every { repository.observeNonEmptyDownloads() } returns flowOf(listOf(running))
        every { repository.observeLibrary() } returns flowOf(emptyList())
        coEvery { repository.getManga("m") } returns MangaEntity(
            id = "m", sourceId = "s", url = "/m", title = "M", coverUrl = null, description = null, status = null,
        )
        coEvery { repository.getChapter("running") } returns running
        val vm = DownloadManagerViewModel(ApplicationProvider.getApplicationContext(), repository, queue, settings)

        runBlocking { vm.downloadGroups.first { it.isNotEmpty() } }
        vm.pauseAll()

        coVerify(exactly = 1) { queue.pauseAll() }
        coVerify(exactly = 1) { repository.setDownloadStatus("running", DownloadStatus.QUEUED) }
    }

    @Test
    fun `deleteChapter preserves db row and cleanup journal when file deletion fails`() {
        val ch = chapter("ch-fail", DownloadStatus.DOWNLOADED).copy(localPath = "/data/user/0/pkg/files/downloads/ch-fail")
        viewModel.deleteFiles = { _, _ -> false }

        viewModel.deleteChapter(ch)

        coVerify(exactly = 1) { settings.addPendingDownloadCleanups(mapOf("ch-fail" to ch.localPath!!)) }
        coVerify(exactly = 0) { repository.resetDownloadForChapter("ch-fail") }
        coVerify(exactly = 0) { settings.removePendingDownloadCleanups(any()) }
    }

    @Test
    fun `deleteChapter resets db row and clears journal when file deletion succeeds`() {
        val ch = chapter("ch-ok", DownloadStatus.DOWNLOADED).copy(localPath = "/data/user/0/pkg/files/downloads/ch-ok")
        viewModel.deleteFiles = { _, _ -> true }

        viewModel.deleteChapter(ch)

        coVerify(exactly = 1) { settings.addPendingDownloadCleanups(mapOf("ch-ok" to ch.localPath!!)) }
        coVerify(exactly = 1) { repository.resetDownloadForChapter("ch-ok") }
        coVerify(exactly = 1) { settings.removePendingDownloadCleanups(listOf("ch-ok")) }
    }
}
