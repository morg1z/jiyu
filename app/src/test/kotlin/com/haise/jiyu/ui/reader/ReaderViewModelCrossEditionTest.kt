package com.haise.jiyu.ui.reader

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.R
import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.data.repository.CanonicalChapterAnalyzer
import com.haise.jiyu.data.repository.HistoryRepository
import com.haise.jiyu.data.repository.LogicalChapters
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.tracking.ComickAuthManager
import com.haise.jiyu.data.tracking.ComickRepository
import com.haise.jiyu.data.tracking.KitsuRepository
import com.haise.jiyu.data.tracking.MalRepository
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.data.tracking.TrackerSyncCoordinator
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.translate.GlossaryRepository
import com.haise.jiyu.translate.TranslateRepository
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.SleepTimerManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Integrační testy cross-edition navigace v [ReaderViewModel] (JIYU-30):
 * - Pager přechod A:23 -> B:24 -> A:25 s bannerem a jednorázovou cache analýzy,
 * - Webtoon segmentové napojení napříč edicemi (editionId/editionTitle/referer),
 * - Progress sémantika: zápis striktně na entitu skutečně čtené kapitoly a její edici,
 * - Nedostupná mezera v Pageru i Webtoonu (žádný silent-skip, explicitní volba přeskočit/zůstat),
 * - Offline degradace a jednoediční / volume-scoped chování beze změny.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelCrossEditionTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private lateinit var repository: MangaRepository
    private lateinit var historyRepository: HistoryRepository
    private lateinit var analyzer: CanonicalChapterAnalyzer
    private lateinit var settings: SettingsRepository
    private lateinit var networkMonitor: NetworkMonitor
    private lateinit var sourceManager: SourceManager
    private lateinit var context: Context

    private val mangaA = MangaEntity(
        id = "mangaA", sourceId = "srcA", url = "/mangaA", title = "Tower Story",
        coverUrl = null, description = null, status = null, canonicalId = "ct-group-1",
    )
    private val mangaB = MangaEntity(
        id = "mangaB", sourceId = "srcB", url = "/mangaB", title = "Tower Story",
        coverUrl = null, description = null, status = null, canonicalId = "ct-group-1",
    )

    private fun chapter(
        id: String,
        mangaId: String,
        sourceId: String,
        number: Float,
        volume: String? = null,
        downloaded: Boolean = false,
    ) = ChapterEntity(
        id = id,
        mangaId = mangaId,
        sourceId = sourceId,
        url = "/$id",
        name = "Chapter ${number.toInt()}",
        chapterNumber = number,
        dateUpload = 0L,
        pageCount = 2,
        volume = volume,
        downloadStatus = if (downloaded) DownloadStatus.DOWNLOADED else DownloadStatus.NOT_DOWNLOADED,
        localPath = if (downloaded) "/files/downloads/$id" else null,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = mockk(relaxed = true)
        historyRepository = mockk(relaxed = true)
        analyzer = mockk(relaxed = true)
        settings = mockk(relaxed = true)
        networkMonitor = mockk(relaxed = true)
        sourceManager = mockk(relaxed = true)
        context = mockk(relaxed = true)

        every { networkMonitor.isOnline } returns true
        every { settings.sourceLanguage } returns flowOf("Auto")
        every { settings.targetLanguage } returns flowOf("Czech")
        every { settings.infiniteScrollEnabled } returns flowOf(false)
        every { settings.skipReadChapters } returns flowOf(false)
        every { settings.readingMode } returns flowOf("MANGA")
        every { repository.sourceHomepage("srcA") } returns "https://src-a.example/"
        every { repository.sourceHomepage("srcB") } returns "https://src-b.example/"

        val srcA = mockk<MangaSource>(relaxed = true) { every { name } returns "Source A" }
        val srcB = mockk<MangaSource>(relaxed = true) { every { name } returns "Source B" }
        every { sourceManager.getByIdSync("srcA") } returns srcA
        every { sourceManager.getByIdSync("srcB") } returns srcB

        every { context.getString(R.string.reader_cross_edition_continue, any()) } answers {
            "Pokračuje v jiném vydání: ${secondArg<Array<Any>>().first()}"
        }
        coEvery { repository.getChapterPages(any(), any(), any()) } answers {
            val chUrl = secondArg<String>()
            listOf(Page(0, "$chUrl/p0.jpg", "$chUrl/p0.jpg"), Page(1, "$chUrl/p1.jpg", "$chUrl/p1.jpg"))
        }
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun buildVm(startChapterId: String) = ReaderViewModel(
        savedStateHandle = SavedStateHandle(mapOf("chapterId" to startChapterId)),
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
        networkMonitor = networkMonitor,
        errorActionHandler = mockk(relaxed = true),
        translateQueue = mockk(relaxed = true),
        sourceManager = sourceManager,
        pageGapFiller = mockk(relaxed = true),
        comicKResolver = mockk(relaxed = true),
        canonicalChapterAnalyzer = analyzer,
    )

    private fun stubSpecGroup(
        aChapters: List<ChapterEntity>,
        bChapters: List<ChapterEntity>,
    ) {
        coEvery { repository.getManga("mangaA") } returns mangaA
        coEvery { repository.getManga("mangaB") } returns mangaB
        coEvery { repository.getCanonicalEditions("mangaA") } returns listOf(mangaA, mangaB)
        coEvery { repository.getCanonicalEditions("mangaB") } returns listOf(mangaA, mangaB)
        coEvery { repository.getAllChapters("mangaA") } returns aChapters.sortedByDescending { it.chapterNumber }
        coEvery { repository.getAllChapters("mangaB") } returns bChapters.sortedByDescending { it.chapterNumber }
        (aChapters + bChapters).forEach { ch ->
            coEvery { repository.getChapter(ch.id) } returns ch
        }
        val analysis = LogicalChapters.analyze(
            (aChapters + bChapters).map {
                LogicalChapters.ChapterFact(
                    number = it.chapterNumber,
                    volume = it.volume,
                    name = it.name,
                    editionId = it.mangaId,
                )
            },
        )
        coEvery { analyzer.analyze("mangaA") } returns analysis
        coEvery { analyzer.analyze("mangaB") } returns analysis
    }

    private suspend fun awaitLoaded(vm: ReaderViewModel, expectedChapterId: String) {
        withTimeout(5_000) {
            while (vm.loading.value || vm.currentChapterId.value != expectedChapterId) delay(10)
        }
    }

    private suspend fun awaitSegmentCount(vm: ReaderViewModel, count: Int) {
        withTimeout(5_000) {
            while (
                vm.webtoonSegments.value.size < count ||
                vm.webtoonAppendingNext.value ||
                vm.webtoonPrependingPrev.value
            ) {
                delay(10)
            }
        }
    }

    @Test
    fun `pager navigates A 23 to B 24 with notice and returns to A 25 while caching analysis once`() = runBlocking {
        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b24 = chapter("b24", "mangaB", "srcB", 24f)
        stubSpecGroup(listOf(a23, a25), listOf(b24))

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")
        assertTrue(vm.hasNextChapter.value)
        assertFalse(vm.hasPrevChapter.value)

        // A:23 -> B:24
        vm.navigateNext()
        awaitLoaded(vm, "b24")
        assertEquals("b24", vm.currentChapterId.value)
        assertEquals("mangaB", vm.mangaId.value)
        assertEquals("Pokračuje v jiném vydání: Tower Story (Source B)", vm.editionTransitionNotice.value)
        assertTrue("na B:24 je další kapitola A:25", vm.hasNextChapter.value)
        assertTrue("na B:24 je předchozí kapitola A:23", vm.hasPrevChapter.value)

        // B:24 -> A:25
        vm.navigateNext()
        awaitLoaded(vm, "a25")
        assertEquals("a25", vm.currentChapterId.value)
        assertEquals("mangaA", vm.mangaId.value)
        assertEquals("Pokračuje v jiném vydání: Tower Story (Source A)", vm.editionTransitionNotice.value)
        assertFalse(vm.hasNextChapter.value)

        // Analýza grupy se spouští přes cache pouze JEDNOU za celou relaci.
        coVerify(exactly = 1) { analyzer.analyze(any()) }
    }

    @Test
    fun `pager unavailable gap never silent skips and honors stay vs explicit skip`() = runBlocking {
        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b20 = chapter("b20", "mangaB", "srcB", 20f)
        stubSpecGroup(listOf(a23, a25), listOf(b20))

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")

        vm.navigateNext()
        assertEquals("nikdy silent-skip na A:25", "a23", vm.currentChapterId.value)
        val prompt = vm.unavailableGapPrompt.value
        assertNotNull(prompt)
        assertEquals(24, prompt!!.missingFrom)
        assertEquals(24, prompt.missingTo)
        assertEquals("a25", prompt.skipTargetChapterId)
        assertFalse(prompt.unavailableOffline)

        // Volba „Zůstat“
        vm.dismissGapPrompt()
        assertNull(vm.unavailableGapPrompt.value)
        assertEquals("a23", vm.currentChapterId.value)

        // Opětovný pokus + explicitní přeskočení na A:25
        vm.navigateNext()
        assertNotNull(vm.unavailableGapPrompt.value)
        vm.confirmSkipGapPrompt()
        awaitLoaded(vm, "a25")
        assertEquals("a25", vm.currentChapterId.value)
        assertNull(vm.unavailableGapPrompt.value)
    }

    @Test
    fun `webtoon infinite scroll appends B 24 then A 25 with edition metadata and referers`() = runBlocking {
        every { settings.infiniteScrollEnabled } returns flowOf(true)
        every { settings.readingMode } returns flowOf("WEBTOON")

        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b24 = chapter("b24", "mangaB", "srcB", 24f)
        stubSpecGroup(listOf(a23, a25), listOf(b24))

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")

        vm.appendNextWebtoonSegment()
        awaitSegmentCount(vm, 2)
        val segB = vm.webtoonSegments.value[1]
        assertEquals("b24", segB.chapterId)
        assertEquals("mangaB", segB.editionId)
        assertEquals("Tower Story (Source B)", segB.editionTitle)
        assertEquals("https://src-b.example/", segB.referer)

        vm.appendNextWebtoonSegment()
        awaitSegmentCount(vm, 3)
        val segA25 = vm.webtoonSegments.value[2]
        assertEquals("a25", segA25.chapterId)
        assertEquals("mangaA", segA25.editionId)
        assertEquals("Tower Story (Source A)", segA25.editionTitle)
        assertEquals("https://src-a.example/", segA25.referer)
    }

    @Test
    fun `webtoon progress writes strictly to read cross-edition entity without mutating original edition`() = runBlocking {
        every { settings.infiniteScrollEnabled } returns flowOf(true)
        every { settings.readingMode } returns flowOf("WEBTOON")

        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b24 = chapter("b24", "mangaB", "srcB", 24f)
        stubSpecGroup(listOf(a23, a25), listOf(b24))

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")
        vm.appendNextWebtoonSegment()
        awaitSegmentCount(vm, 2)

        // Uživatel doscrolloval na poslední stránku segmentu B:24.
        vm.onWebtoonVisibleChapterChanged("b24", localIndex = 1, localOffset = 0)
        delay(100)

        assertEquals("b24", vm.currentChapterId.value)
        assertEquals("mangaB", vm.mangaId.value)
        coVerify(atLeast = 1) {
            repository.updateReadProgress("b24", read = true, lastPageRead = 1, lastReadAt = any(), pageCount = 2)
        }
        coVerify(atLeast = 1) { repository.updateLastReadChapter("mangaB", "b24") }
        // Žádný zápis read progressu na A:25 ani na neexistující A:24!
        coVerify(exactly = 0) { repository.updateReadProgress("a25", any(), any(), any(), any()) }

        val historySlot = slot<ReadHistoryEntity>()
        coVerify(atLeast = 1) { historyRepository.record(capture(historySlot)) }
        assertEquals("b24", historySlot.captured.chapterId)
        assertEquals("mangaB", historySlot.captured.mangaId)
    }

    @Test
    fun `webtoon unavailable gap shows end interstitial and only appends skip target after explicit confirmation`() = runBlocking {
        every { settings.infiniteScrollEnabled } returns flowOf(true)
        every { settings.readingMode } returns flowOf("WEBTOON")

        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b20 = chapter("b20", "mangaB", "srcB", 20f)
        stubSpecGroup(listOf(a23, a25), listOf(b20))

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")

        vm.appendNextWebtoonSegment()
        delay(100)

        assertEquals("nikdy silent-skip segmentu", listOf("a23"), vm.webtoonSegments.value.map { it.chapterId })
        val gap = vm.webtoonEndGap.value
        assertNotNull(gap)
        assertEquals(24, gap!!.missingFrom)
        assertEquals("a25", gap.skipTargetChapterId)
        assertFalse(gap.stayAcknowledged)

        vm.acknowledgeStayAtWebtoonEndGap()
        assertTrue(vm.webtoonEndGap.value!!.stayAcknowledged)
        // Další scroll trigger neprovede silent-skip ani nezbaví stavu.
        vm.appendNextWebtoonSegment()
        delay(100)
        assertEquals(listOf("a23"), vm.webtoonSegments.value.map { it.chapterId })

        // Explicitní přeskočení přilepí A:25.
        vm.confirmSkipWebtoonEndGap()
        awaitSegmentCount(vm, 2)
        assertEquals(listOf("a23", "a25"), vm.webtoonSegments.value.map { it.chapterId })
        assertNull(vm.webtoonEndGap.value)
    }

    @Test
    fun `offline non-downloaded cross-edition chapter degrades cleanly to unavailable gap`() = runBlocking {
        every { networkMonitor.isOnline } returns false

        val a23 = chapter("a23", "mangaA", "srcA", 23f, downloaded = true)
        val a25 = chapter("a25", "mangaA", "srcA", 25f, downloaded = true)
        val b24 = chapter("b24", "mangaB", "srcB", 24f, downloaded = false)
        stubSpecGroup(listOf(a23, a25), listOf(b24))

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")

        vm.navigateNext()
        assertEquals("a23", vm.currentChapterId.value)
        val prompt = vm.unavailableGapPrompt.value
        assertNotNull(prompt)
        assertEquals(24, prompt!!.missingFrom)
        assertTrue(prompt.unavailableOffline)
        assertEquals("Tower Story (Source B)", prompt.offlineEditionLabel)
        assertEquals("a25", prompt.skipTargetChapterId)
    }

    @Test
    fun `volume-scoped group keeps same-edition navigation without cross-edition jumps`() = runBlocking {
        val aV1C1 = chapter("av1c1", "mangaA", "srcA", 1f, volume = "1")
        val aV1C3 = chapter("av1c3", "mangaA", "srcA", 3f, volume = "1")
        val aV2C1 = chapter("av2c1", "mangaA", "srcA", 1f, volume = "2")
        val bV1C2 = chapter("bv1c2", "mangaB", "srcB", 2f, volume = "1")
        stubSpecGroup(listOf(aV1C1, aV1C3, aV2C1), listOf(bV1C2))

        val vm = buildVm("av1c1")
        awaitLoaded(vm, "av1c1")

        vm.navigateNext()
        awaitLoaded(vm, "av1c3")
        assertEquals("av1c3", vm.currentChapterId.value)
        assertNull(vm.unavailableGapPrompt.value)
        assertNull(vm.editionTransitionNotice.value)
    }

    @Test
    fun `single-edition title without group skips analyzer and keeps original navigation`() = runBlocking {
        val soloManga = MangaEntity(
            id = "solo", sourceId = "srcA", url = "/solo", title = "Solo",
            coverUrl = null, description = null, status = null, canonicalId = "ct-solo",
        )
        val c23 = chapter("s23", "solo", "srcA", 23f)
        val c25 = chapter("s25", "solo", "srcA", 25f)
        coEvery { repository.getManga("solo") } returns soloManga
        coEvery { repository.getCanonicalEditions("solo") } returns listOf(soloManga)
        coEvery { repository.getAllChapters("solo") } returns listOf(c25, c23)
        coEvery { repository.getChapter("s23") } returns c23
        coEvery { repository.getChapter("s25") } returns c25

        val vm = buildVm("s23")
        awaitLoaded(vm, "s23")

        vm.navigateNext()
        awaitLoaded(vm, "s25")
        assertEquals("s25", vm.currentChapterId.value)
        assertNull(vm.unavailableGapPrompt.value)
        coVerify(exactly = 0) { analyzer.analyze(any()) }
    }

    @Test
    fun `preload fetches cross-edition chapter B 24 instead of skipping ahead to A 25`() = runBlocking {
        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b24 = chapter("b24", "mangaB", "srcB", 24f)
        stubSpecGroup(listOf(a23, a25), listOf(b24))

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")
        // Stránka 0 z 2 už splňuje `index >= total - 3`, takže preloadNextChapter se spustil.
        delay(150)

        coVerify(atLeast = 1) { repository.getChapterPages("srcB", "/b24", "/mangaB") }
        coVerify(exactly = 0) { repository.getChapterPages("srcA", "/a25", "/mangaA") }
    }

    @Test
    fun `webtoon prepend bridges backward across editions from A 25 to B 24 to A 23`() = runBlocking {
        every { settings.infiniteScrollEnabled } returns flowOf(true)
        every { settings.readingMode } returns flowOf("WEBTOON")

        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b24 = chapter("b24", "mangaB", "srcB", 24f)
        stubSpecGroup(listOf(a23, a25), listOf(b24))

        val vm = buildVm("a25")
        awaitLoaded(vm, "a25")

        vm.prependPreviousWebtoonSegment()
        awaitSegmentCount(vm, 2)
        assertEquals(listOf("b24", "a25"), vm.webtoonSegments.value.map { it.chapterId })
        assertEquals("mangaB", vm.webtoonSegments.value.first().editionId)

        vm.prependPreviousWebtoonSegment()
        awaitSegmentCount(vm, 3)
        assertEquals(listOf("a23", "b24", "a25"), vm.webtoonSegments.value.map { it.chapterId })
        assertEquals("mangaA", vm.webtoonSegments.value.first().editionId)
    }

    @Test
    fun `webtoon cross-edition fetch failure degrades gracefully to end gap without crash`() = runBlocking {
        every { settings.infiniteScrollEnabled } returns flowOf(true)
        every { settings.readingMode } returns flowOf("WEBTOON")

        val a23 = chapter("a23", "mangaA", "srcA", 23f)
        val a25 = chapter("a25", "mangaA", "srcA", 25f)
        val b24 = chapter("b24", "mangaB", "srcB", 24f)
        stubSpecGroup(listOf(a23, a25), listOf(b24))
        // Zdroj B při stahování stránek B:24 selže (prázdný výsledek).
        coEvery { repository.getChapterPages("srcB", "/b24", "/mangaB") } returns emptyList()

        val vm = buildVm("a23")
        awaitLoaded(vm, "a23")

        vm.appendNextWebtoonSegment()
        withTimeout(10_000) {
            while (vm.webtoonEndGap.value == null) delay(50)
        }

        assertEquals(listOf("a23"), vm.webtoonSegments.value.map { it.chapterId })
        val gap = vm.webtoonEndGap.value!!
        assertEquals(24, gap.missingFrom)
        assertEquals("a25", gap.skipTargetChapterId)
        assertFalse(vm.webtoonAppendingNext.value)
    }
}
