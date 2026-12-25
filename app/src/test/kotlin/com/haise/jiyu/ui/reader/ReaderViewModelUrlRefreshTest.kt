package com.haise.jiyu.ui.reader

import com.haise.jiyu.translate.GlossaryRepository
import com.haise.jiyu.data.tracking.TrackerSyncCoordinator
import com.haise.jiyu.data.repository.HistoryRepository
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.tracking.ComickAuthManager
import com.haise.jiyu.data.tracking.ComickRepository
import com.haise.jiyu.data.tracking.KitsuRepository
import com.haise.jiyu.data.tracking.MalRepository
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageGapFiller
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.translate.TranslateRepository
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.SleepTimerManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * JIYU-24: same-source refresh expirovanych URL. Podepsane CDN URL (comix tokeny,
 * signovane obrazky) po case expiruji - retry stejne URL je k nicemu, ale zdroj sam
 * zije a force refresh page listu vrati cerstve signatury. Reader ma pred donor
 * fallbackem zkusit obnovu ze STEJNEHO zdroje (kvalitnejsi shoda scanlace).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelUrlRefreshTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private lateinit var repository: MangaRepository
    private lateinit var context: Context
    private lateinit var sourceManager: SourceManager
    private lateinit var pageGapFiller: PageGapFiller
    private lateinit var hostSource: MangaSource
    private lateinit var donorSource: MangaSource

    private val chapter = ChapterEntity(
        id = "ch1", mangaId = "m1", sourceId = "src", url = "/ch1",
        name = "Chapter 1", chapterNumber = 1f, dateUpload = 0L, pageCount = 3,
    )
    private val manga = MangaEntity(
        id = "m1", sourceId = "src", url = "/m1", title = "Test",
        coverUrl = null, description = null, status = null,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        repository = mockk(relaxed = true)
        context = mockk(relaxed = true)
        sourceManager = mockk()
        pageGapFiller = mockk()
        hostSource = mockk { every { id } returns "src" }
        donorSource = mockk { every { id } returns "donor" }

        coEvery { repository.getChapter("ch1") } returns chapter
        coEvery { repository.getAllChapters("m1") } returns listOf(chapter)
        coEvery { repository.getManga("m1") } returns manga
        // prvni (stale) load - force=false
        coEvery { repository.getChapterPages(any(), any(), any(), false) } returns listOf(
            Page(0, "https://host/p1.jpg?tok=OLD", "https://host/p1.jpg?tok=OLD"),
            Page(1, "https://host/p2.jpg?tok=OLD", "https://host/p2.jpg?tok=OLD"),
            Page(2, "https://host/p3.jpg?tok=OLD", "https://host/p3.jpg?tok=OLD"),
        )
        coEvery { sourceManager.getById("src") } returns hostSource
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(
        chapterId: String = "ch1",
        signedOut: Boolean = false,
        byokUrl: String = "",
    ) = ReaderViewModel(
        savedStateHandle = SavedStateHandle(mapOf("chapterId" to chapterId)),
        context = context,
        repository = repository,
        translateRepository = mockk<TranslateRepository>(relaxed = true) { every { isApiKeyConfigured } returns true },
        settings = mockk<SettingsRepository>(relaxed = true) {
            every { sourceLanguage } returns flowOf("Auto")
            every { targetLanguage } returns flowOf("Czech")
            every { byokEnabled } returns flowOf(byokUrl.isNotEmpty())
            every { byokBaseUrl } returns flowOf(byokUrl)
        },
        historyRepository = mockk<HistoryRepository>(relaxed = true),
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
        sourceManager = sourceManager,
        pageGapFiller = pageGapFiller,
        comicKResolver = mockk(relaxed = true),
        canonicalChapterAnalyzer = mockk(relaxed = true),
        authRepository = mockk { every { this@mockk.signedOut } returns flowOf(signedOut) },
    )

    @Test
    fun `signed out reader is told that only basic translation is available`() = runBlocking {
        withTimeout(5_000) { viewModel(signedOut = true).basicTranslationOnly.first { it } }
        // Přihlášený a uživatel s vlastním AI serverem výzvu vidět nesmí.
        assertNull(withTimeoutOrNull(300) { viewModel(signedOut = false).basicTranslationOnly.first { it } })
        assertNull(withTimeoutOrNull(300) { viewModel(signedOut = true, byokUrl = "http://lan").basicTranslationOnly.first { it } })
    }

    @Test
    fun `chapter that the source only previews tells the reader why it is empty`() = runBlocking {
        coEvery { repository.getChapterPages(any(), any(), any(), false) } throws
            com.haise.jiyu.util.ChapterPreviewOnlyException("https://host/ch1")
        val vm = viewModel()
        withTimeout(5_000) { while (!vm.chapterPreviewOnly.value) delay(10) }
        assertTrue(vm.pages.value.isEmpty())
    }

    private fun stubFreshPages() {
        coEvery { repository.getChapterPages(any(), any(), any(), true) } returns listOf(
            Page(0, "https://host/p1.jpg?tok=FRESH", "https://host/p1.jpg?tok=FRESH"),
            Page(1, "https://host/p2.jpg?tok=FRESH", "https://host/p2.jpg?tok=FRESH"),
            Page(2, "https://host/p3.jpg?tok=FRESH", "https://host/p3.jpg?tok=FRESH"),
        )
    }

    @Test
    fun `expirovana URL se obnovi ze stejneho zdroje - donor se nekonzultuje`() = runBlocking {
        stubFreshPages()

        val vm = viewModel()
        vm.onPagePermanentlyFailed("ch1", 1)

        assertTrue(
            "fresh URL musi byt v _pages, je: ${vm.pages.value[1]}",
            vm.pages.value[1].contains("tok=FRESH"),
        )
        coVerify(exactly = 0) { pageGapFiller.donorPagesFor(any(), any(), any()) }
    }

    @Test
    fun `refresh bez zmeny URL padne zpet na donor fallback`() = runBlocking {
        // force refresh vrati STEJNE urls - expiry neni pricina, stranka je fakt mrtva
        coEvery { repository.getChapterPages(any(), any(), any(), true) } returns listOf(
            Page(0, "https://host/p1.jpg?tok=OLD", "https://host/p1.jpg?tok=OLD"),
            Page(1, "https://host/p2.jpg?tok=OLD", "https://host/p2.jpg?tok=OLD"),
            Page(2, "https://host/p3.jpg?tok=OLD", "https://host/p3.jpg?tok=OLD"),
        )
        coEvery { pageGapFiller.donorPagesFor(hostSource, "/ch1", "/m1") } returns (
            donorSource to listOf(
                Page(0, "https://donor/d1.jpg", "https://donor/d1.jpg"),
                Page(1, "https://donor/d2.jpg", "https://donor/d2.jpg"),
                Page(2, "https://donor/d3.jpg", "https://donor/d3.jpg"),
            )
        )
        // JIYU-26: obsahova verifikace souseda prosla - donor fallback az po ni
        coEvery { pageGapFiller.verifyDonorNeighbor(any(), any(), any(), any()) } returns true

        val vm = viewModel()
        vm.onPagePermanentlyFailed("ch1", 1)

        assertTrue(
            "donor URL musi byt v _pages, je: ${vm.pages.value[1]}",
            vm.pages.value[1].startsWith("https://donor/d2.jpg"),
        )
    }

    @Test
    fun `refresh preventivne splices i ostatni zmenene indexy`() = runBlocking {
        stubFreshPages()

        val vm = viewModel()
        vm.onPagePermanentlyFailed("ch1", 1)

        assertTrue(vm.pages.value[0].contains("tok=FRESH"))
        assertTrue(vm.pages.value[1].contains("tok=FRESH"))
        assertTrue(vm.pages.value[2].contains("tok=FRESH"))
    }

    @Test
    fun `force refresh se v 120s okne spusti jen jednou i pri vice selhanich`() = runBlocking {
        stubFreshPages()

        val vm = viewModel()
        vm.onPagePermanentlyFailed("ch1", 0)
        vm.onPagePermanentlyFailed("ch1", 1)

        coVerify(exactly = 1) { repository.getChapterPages(any(), any(), any(), true) }
    }

    @Test
    fun `comick kapitola refresh nespousti - zachovano stavajici chovani`() = runBlocking {
        val comickChapter = chapter.copy(id = "ck1", sourceId = "comick")
        coEvery { repository.getChapter("ck1") } returns comickChapter
        coEvery { repository.getAllChapters("m1") } returns listOf(comickChapter)

        val vm = viewModel("ck1")
        vm.onPagePermanentlyFailed("ck1", 0)

        coVerify(exactly = 0) { repository.getChapterPages(any(), any(), any(), true) }
    }
}
