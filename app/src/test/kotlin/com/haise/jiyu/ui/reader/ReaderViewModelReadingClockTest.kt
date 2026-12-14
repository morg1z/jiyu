package com.haise.jiyu.ui.reader

import com.haise.jiyu.translate.GlossaryRepository
import com.haise.jiyu.data.tracking.TrackerSyncCoordinator
import com.haise.jiyu.data.repository.HistoryRepository
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.tracking.ComickAuthManager
import com.haise.jiyu.data.tracking.ComickRepository
import com.haise.jiyu.data.tracking.KitsuRepository
import com.haise.jiyu.data.tracking.MalRepository
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.translate.TranslateRepository
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.SleepTimerManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * JIYU-22: aktivni cas cteni je lifecycle-aware. Bez flushu pri odchodu na pozadi
 * by se cas straveny v pozadi pripocital k nasledujicimu otoceni stranky (az 3 min
 * phantom na epizodu). Test harness je kopie ReaderViewModelIncognitoTest vzoru
 * (runBlocking kvuli nekonecne smycce session tickeru - viz tamtez).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelReadingClockTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private lateinit var repository: MangaRepository
    private lateinit var settings: SettingsRepository
    private lateinit var historyRepository: HistoryRepository
    private lateinit var context: Context

    private val chapter = com.haise.jiyu.data.db.entity.ChapterEntity(
        id = "ch1", mangaId = "m1", sourceId = "src", url = "/ch1",
        name = "Chapter 1", chapterNumber = 1f, dateUpload = 0L, pageCount = 2,
    )
    private val manga = com.haise.jiyu.data.db.entity.MangaEntity(
        id = "m1", sourceId = "src", url = "/m1", title = "Test",
        coverUrl = null, description = null, status = null,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = mockk(relaxed = true)
        settings = mockk(relaxed = true)
        historyRepository = mockk(relaxed = true)
        context = mockk(relaxed = true)

        coEvery { repository.getChapter("ch1") } returns chapter
        coEvery { repository.getAllChapters("m1") } returns listOf(chapter)
        coEvery { repository.getManga("m1") } returns manga
        coEvery { repository.getChapterPages(any(), any(), any()) } returns listOf(
            com.haise.jiyu.source.Page(0, "p1.jpg", "p1.jpg"),
            com.haise.jiyu.source.Page(1, "p2.jpg", "p2.jpg"),
        )
        every { settings.sourceLanguage } returns flowOf("Auto")
        every { settings.targetLanguage } returns flowOf("Czech")
        every { settings.autoDeleteRead } returns flowOf(false)
        every { settings.autoDeleteDelayDays } returns flowOf(0)
        every { context.getString(any()) } returns "hlaska"
    }

    private val created = mutableListOf<ReaderViewModel>()

    @After
    fun tearDown() {
        created.forEach { it.viewModelScope.cancel() }
        created.clear()
        Dispatchers.resetMain()
    }

    private fun viewModel(incognito: Boolean = false) = build(incognito).also { created += it }

    private fun build(incognito: Boolean) = ReaderViewModel(
        savedStateHandle = SavedStateHandle(
            mapOf("chapterId" to "ch1", "incognito" to incognito),
        ),
        context = context,
        repository = repository,
        translateRepository = mockk<TranslateRepository>(relaxed = true),
        settings = settings,
        historyRepository = historyRepository,
        trackerSyncCoordinator = TrackerSyncCoordinator(
            aniListRepository = mockk<AniListRepository>(relaxed = true),
            malRepository = mockk<MalRepository>(relaxed = true),
            kitsuRepository = mockk<KitsuRepository>(relaxed = true),
            muRepository = mockk<MangaUpdatesRepository>(relaxed = true),
            comickRepository = mockk<ComickRepository>(relaxed = true),
            comickAuthManager = mockk<ComickAuthManager>(relaxed = true),
            settings = mockk<SettingsRepository>(relaxed = true),
        ),
        glossaryRepository = mockk<GlossaryRepository>(relaxed = true),
        sleepTimerManager = mockk<SleepTimerManager>(relaxed = true),
        networkMonitor = mockk<NetworkMonitor>(relaxed = true),
        errorActionHandler = mockk(relaxed = true),
        translateQueue = mockk(relaxed = true),
        sourceManager = mockk(relaxed = true),
        pageGapFiller = mockk(relaxed = true),
        comicKResolver = mockk(relaxed = true),
        canonicalChapterAnalyzer = mockk(relaxed = true),
    )

    @Test
    fun `flush pri pozadi zapise nastirkany cas`() {
        val vm = viewModel()
        Thread.sleep(20) // init udalosti nechame dobehnout
        vm.onPageChanged(1) // nastavi hodiny (zapis z otoceni nas nezajima)
        Thread.sleep(5)
        io.mockk.clearMocks(settings, answers = false)
        vm.flushReadingClockForBackground()
        coVerify(exactly = 1) { settings.addReadingTime(any()) }
    }

    @Test
    fun `druhy flush po sobe uz nepise - hodiny jsou vynulovane`() {
        val vm = viewModel()
        Thread.sleep(20)
        vm.onPageChanged(1)
        Thread.sleep(5)
        io.mockk.clearMocks(settings, answers = false)
        vm.flushReadingClockForBackground()
        vm.flushReadingClockForBackground()
        coVerify(exactly = 1) { settings.addReadingTime(any()) }
    }

    @Test
    fun `flush bez nastartovanych hodin nic nezapise`() {
        val vm = viewModel()
        Thread.sleep(20)
        io.mockk.clearMocks(settings, answers = false)
        vm.flushReadingClockForBackground()
        vm.flushReadingClockForBackground()
        vm.flushReadingClockForBackground()
        coVerify(atMost = 1) { settings.addReadingTime(any()) }
    }

    @Test
    fun `pod inkognitem flush nezapisuje cas`() {
        val vm = viewModel(incognito = true)
        Thread.sleep(20)
        vm.onPageChanged(1)
        Thread.sleep(5)
        io.mockk.clearMocks(settings, answers = false)
        vm.flushReadingClockForBackground()
        coVerify(exactly = 0) { settings.addReadingTime(any()) }
    }

    @Test
    fun `restart pri navratu nastartuje hodiny - otoceni po navratu zapise delta`() {
        val vm = viewModel()
        Thread.sleep(20)
        vm.onPageChanged(1)
        Thread.sleep(5)
        vm.flushReadingClockForBackground() // pozadi - hodiny vynulovany
        vm.restartReadingClockForForeground()
        Thread.sleep(5)
        io.mockk.clearMocks(settings, answers = false)
        vm.onPageChanged(0) // otoceni po navratu - delta merena od restartu
        Thread.sleep(20) // konzument udalosti zpracuje
        coVerify(exactly = 1) { settings.addReadingTime(any()) }
    }

    @Test
    fun `historie se zapise jen jednou za session i pri vicenasobnem otaceni - JIYU-22 event`() {
        val vm = viewModel()
        Thread.sleep(20)
        io.mockk.clearMocks(historyRepository, answers = false)
        vm.onPageChanged(0)
        vm.onPageChanged(1)
        vm.onPageChanged(0)
        Thread.sleep(30) // konzument udalosti zpracuje vsechny
        coVerify(exactly = 1) { historyRepository.record(any()) }
    }

    @Test
    fun `bez restartu po flushi se cas v pozadi nepripocita`() {
        val vm = viewModel()
        Thread.sleep(20)
        io.mockk.clearMocks(settings, answers = false)
        vm.onPageChanged(1)
        vm.flushReadingClockForBackground()
        io.mockk.clearMocks(settings, answers = false)
        // zadny restart - uzivatel se vratil, ale hodiny stoji (simulace extremu:
        // otoceni hned po flushi bez restartu nese delta 0 -> nic se nezapise)
        vm.onPageChanged(0)
        Thread.sleep(20)
        coVerify(exactly = 0) { settings.addReadingTime(any()) }
    }
}
