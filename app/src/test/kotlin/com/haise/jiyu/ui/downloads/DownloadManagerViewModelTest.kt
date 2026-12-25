package com.haise.jiyu.ui.downloads

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.DownloadQueue
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    private lateinit var viewModel: DownloadManagerViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        viewModel = DownloadManagerViewModel(context, repository, queue)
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
}
