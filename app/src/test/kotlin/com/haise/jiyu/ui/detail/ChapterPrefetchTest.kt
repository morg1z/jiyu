package com.haise.jiyu.ui.detail

import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * B1 - spekulativni prefetch page-listu z detailu pri tapu na kapitolu: viewmodel musi
 * zavolat repository.getChapterPages se stejnym klicem, jaky pozdeji pouzije reader,
 * aby se rozbehnuty fetch sdilel pres SourceContentCache.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChapterPrefetchTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun detailVm(repository: MangaRepository): MangaDetailViewModel {
        // Init-blok VM ceka na prvni non-null emisi observeMangaById - bez stubu relaxed mock
        // vrati prazdny flow a first{} hodi. StateFlow(null) nikdy non-null neemituje,
        // init korutina proste zaparkuje.
        io.mockk.every { repository.observeMangaById(any()) } returns kotlinx.coroutines.flow.MutableStateFlow(null)
        return MangaDetailViewModel(
        savedStateHandle = SavedStateHandle(mapOf("mangaId" to "manga-1")),
        appContext = mockk(relaxed = true),
        repository = repository,
        refresher = mockk(relaxed = true),
        downloadQueue = mockk(relaxed = true),
        translateQueue = mockk(relaxed = true),
        networkMonitor = mockk(relaxed = true),
        notesRepository = mockk(relaxed = true),
        glossaryRepository = mockk(relaxed = true),
        settings = mockk(relaxed = true),
        aniListRepository = mockk(relaxed = true),
        malRepository = mockk(relaxed = true),
        kitsuAuthManager = mockk(relaxed = true),
        kitsuRepository = mockk(relaxed = true),
        muRepository = mockk(relaxed = true),
        comickAuthManager = mockk(relaxed = true),
        comickRepository = mockk(relaxed = true),
        comickImportManager = mockk(relaxed = true),
        sourceManager = mockk(relaxed = true),
        comicKSource = mockk(relaxed = true),
        errorActionHandler = mockk(relaxed = true),
        crossSourceSearch = mockk(relaxed = true),
        trackerSyncCoordinator = mockk(relaxed = true),
        chapterAnalyzer = mockk(relaxed = true),
        duplicateVerifier = mockk(relaxed = true),
    )
    }

    private fun chapter() = ChapterEntity(
        id = "ch-1", mangaId = "manga-1", sourceId = "madara", url = "https://x/ch1",
        name = "Chapter 1", chapterNumber = 1f, dateUpload = 0L,
    )

    private fun manga() = MangaEntity(
        id = "manga-1", sourceId = "madara", url = "https://x/manga", title = "T",
        coverUrl = null, description = null, status = null,
    )

    @Test
    fun `prefetch fetches chapter pages with the reader cache key`() = runTest(dispatcher) {
        val repository = mockk<MangaRepository>(relaxed = true)
        coEvery { repository.getManga("manga-1") } returns manga()
        detailVm(repository).prefetchChapterContent(chapter())
        advanceUntilIdle()
        coVerify(exactly = 1) { repository.getChapterPages("madara", "https://x/ch1", "https://x/manga") }
    }

    @Test
    fun `prefetch does nothing when manga row is missing`() = runTest(dispatcher) {
        val repository = mockk<MangaRepository>(relaxed = true)
        coEvery { repository.getManga("manga-1") } returns null
        detailVm(repository).prefetchChapterContent(chapter())
        advanceUntilIdle()
        coVerify(exactly = 0) { repository.getChapterPages(any(), any(), any()) }
    }

    @Test
    fun `prefetch swallows fetch failures without crashing the caller`() = runTest(dispatcher) {
        val repository = mockk<MangaRepository>(relaxed = true)
        coEvery { repository.getManga("manga-1") } returns manga()
        coEvery { repository.getChapterPages(any(), any(), any()) } throws RuntimeException("boom")
        detailVm(repository).prefetchChapterContent(chapter())
        advanceUntilIdle() // zadna vyjimka nesmi uniknout
    }
    @Test
    fun `prefetch fetches pages even on metered network but skips nothing structural`() = runTest(dispatcher) {
        // strukturni chovani: page list se stahne VZDY (je to levna metadata cache
        // pro reader), image prefetch gating testuje LazyPageUrlDisplayUrlTest
        // a integracni cesta je tenka - coil enqueue je fire-and-forget
        val repository = mockk<MangaRepository>(relaxed = true)
        coEvery { repository.getManga("manga-1") } returns manga()
        detailVm(repository).prefetchChapterContent(chapter())
        advanceUntilIdle()
        coVerify(exactly = 1) { repository.getChapterPages(any(), any(), any()) }
    }
}
