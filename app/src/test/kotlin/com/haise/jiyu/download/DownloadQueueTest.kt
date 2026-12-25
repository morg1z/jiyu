package com.haise.jiyu.download

import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.settings.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Hlídá, že dvojité zavolání enqueue() pro TUTÉŽ kapitolu nespustí dva souběžné
 * ChapterDownloadWorker nad stejnými soubory stránek.
 *
 * Proč tenhle test vznikl: enqueue() dřív volal obyčejné WorkManager.enqueue(), bez
 * unikátního jména práce. Dvojtap na "Stáhnout", souběžný auto-download z
 * ChapterUpdateWorker a ruční stažení stejné kapitoly z detailu, nebo znovu-zavolání po
 * restartu procesu tak mohly rozjet DVA workery nad stejnou kapitolou zároveň - oba by
 * zapisovaly do stejných "%03d.jpg" souborů najednou. Oprava přešla na
 * enqueueUniqueWork(..., ExistingWorkPolicy.KEEP, ...); tenhle test hlídá, že se to
 * znovu nerozjede.
 */
@RunWith(RobolectricTestRunner::class)
class DownloadQueueTest {

    private lateinit var workManager: WorkManager

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
        workManager = WorkManager.getInstance(context)
    }

    private fun chapter(id: String) = ChapterEntity(
        id = id,
        mangaId = "manga-1",
        sourceId = "test-source",
        url = "https://example.com/$id",
        name = "Chapter $id",
        chapterNumber = 1f,
        dateUpload = 0L,
    )

    @Test
    fun `enqueueing the same chapter twice keeps only one work item`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = mockk<SettingsRepository>()
        every { settings.downloadOnlyWifi } returns flowOf(false)
        val queue = DownloadQueue(context, settings)
        val ch = chapter("ch-1")

        runBlocking {
            queue.enqueue(ch, "https://example.com/manga")
            queue.enqueue(ch, "https://example.com/manga")
        }

        val infos = workManager.getWorkInfosForUniqueWork("download_ch-1").get()
        val active = infos.filter { it.state != WorkInfo.State.CANCELLED }
        assertEquals("dvoji enqueue stejne kapitoly nesmi vytvorit dve aktivni prace", 1, active.size)
    }

    @Test
    fun `enqueueing two different chapters keeps both`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = mockk<SettingsRepository>()
        every { settings.downloadOnlyWifi } returns flowOf(false)
        val queue = DownloadQueue(context, settings)

        runBlocking {
            queue.enqueue(chapter("ch-1"), "https://example.com/manga")
            queue.enqueue(chapter("ch-2"), "https://example.com/manga")
        }

        assertEquals(1, workManager.getWorkInfosForUniqueWork("download_ch-1").get().size)
        assertEquals(1, workManager.getWorkInfosForUniqueWork("download_ch-2").get().size)
    }

    @Test
    fun `live chapters are the ones WorkManager still holds`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = mockk<SettingsRepository>()
        every { settings.downloadOnlyWifi } returns flowOf(false)
        val queue = DownloadQueue(context, settings)

        runBlocking {
            queue.enqueue(chapter("src::ch-1"), "https://example.com/manga")
            queue.enqueue(chapter("src::ch-2"), "https://example.com/manga")
            queue.cancelAndAwait(listOf("src::ch-1"))

            assertEquals(setOf("src::ch-2"), queue.liveChapterIds())
        }
    }

    @Test
    fun `cancelling one title leaves the other downloads queued`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = mockk<SettingsRepository>()
        every { settings.downloadOnlyWifi } returns flowOf(false)
        val queue = DownloadQueue(context, settings)

        runBlocking {
            listOf("a-1", "a-2", "b-1").forEach { queue.enqueue(chapter(it), "https://example.com/manga") }
            queue.cancelAndAwait(listOf("a-1", "a-2"))
        }

        fun state(id: String) = workManager.getWorkInfosForUniqueWork("download_$id").get().single().state
        assertEquals(WorkInfo.State.CANCELLED, state("a-1"))
        assertEquals(WorkInfo.State.CANCELLED, state("a-2"))
        assertEquals(WorkInfo.State.ENQUEUED, state("b-1"))
    }

    /** Pauza dřív žila jen v paměti obrazovky - po restartu appky fronta zmizela (audit DATA-15). */
    @Test
    fun `pause outlives the screen and lets the same chapters be queued again`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val paused = kotlinx.coroutines.flow.MutableStateFlow(false)
        val settings = mockk<SettingsRepository>()
        every { settings.downloadOnlyWifi } returns flowOf(false)
        every { settings.downloadsPaused } returns paused
        io.mockk.coEvery { settings.setDownloadsPaused(any()) } answers {
            paused.value = firstArg()
            androidx.datastore.preferences.core.emptyPreferences()
        }

        runBlocking {
            val queue = DownloadQueue(context, settings)
            listOf("ch-1", "ch-2").forEach { queue.enqueue(chapter(it), "https://example.com/manga") }
            queue.pauseAll()

            val afterRestart = DownloadQueue(context, settings)
            assertEquals(true, afterRestart.isPaused())
            assertEquals(emptySet<String>(), afterRestart.liveChapterIds())

            afterRestart.clearPaused()
            listOf("ch-1", "ch-2").forEach { afterRestart.enqueue(chapter(it), "https://example.com/manga") }
            assertEquals(false, afterRestart.isPaused())
            assertEquals(setOf("ch-1", "ch-2"), afterRestart.liveChapterIds())
        }
    }
}
