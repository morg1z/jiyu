package com.haise.jiyu.ui.library

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.ui.detail.MangaDetailViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Regresní testy pro UI-03: ověřují, že filtrování, deduplikace a řazení v
 * [LibraryViewModel] i [MangaDetailViewModel] neběží na hlavním (Main) vlákně,
 * ale na `Dispatchers.Default`, a zachovávají přesné chování řazení.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryAndDetailFlowDispatcherTest {

    private val mainThreadName = "jiyu-test-main-thread"
    private lateinit var mainExecutor: java.util.concurrent.ExecutorService

    @Before
    fun setUp() {
        mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, mainThreadName) }
        Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        mainExecutor.shutdownNow()
    }

    @Test
    fun `libraryResults and classicSearchResults execute filtering and sorting off main thread`() = runBlocking(Dispatchers.Main) {
        val observedLibraryThread = AtomicReference<String?>()
        val observedCountsThread = AtomicReference<String?>()

        val items = listOf(
            MangaEntity("1", "s", "/u1", "zeta", null, null, null),
            MangaEntity("2", "s", "/u2", "Alpha", null, null, null),
            MangaEntity("3", "s", "/u3", "beta", null, null, null),
            MangaEntity("4", "s", "/u4", "Delta", null, null, null),
        )
        val repository = mockk<MangaRepository>(relaxed = true).apply {
            every { observeCategories() } returns flowOf(emptyList())
            every { observeChapterCounts() } returns flow {
                observedCountsThread.set(Thread.currentThread().name)
                emit(emptyList())
            }
            every { observeLibrary() } returns flow {
                observedLibraryThread.set(Thread.currentThread().name)
                emit(items)
            }
            every { observeRecentlyRead() } returns flowOf(emptyList())
            every { observeContinueReading() } returns flowOf(emptyList())
            every { observeRecentlyAdded() } returns flowOf(emptyList())
            every { observeCompleted() } returns flowOf(emptyList())
            every { observeDownloadedCountPerManga() } returns flowOf(emptyList())
            every { observeLibraryCount() } returns flowOf(items.size)
            every { observeFavoriteCount() } returns flowOf(0)
        }
        val settings = mockk<SettingsRepository>(relaxed = true).apply {
            every { todayReadingTimeMs } returns flowOf(0L)
            every { libraryLayoutMode } returns flowOf("GLASS")
        }

        val vm = LibraryViewModel(
            context = mockk<Context>(relaxed = true),
            repository = repository,
            refresher = mockk(relaxed = true),
            downloadQueue = mockk(relaxed = true),
            localMangaImporter = mockk(relaxed = true),
            settings = settings,
            savedState = SavedStateHandle(),
        )

        val sorted = withTimeout(5_000) {
            vm.libraryResults.first { it.isNotEmpty() }
        }
        assertEquals(listOf("Alpha", "beta", "Delta", "zeta"), sorted.map { it.title })
        assertNotNull(observedLibraryThread.get())
        assertNotEquals(
            "libraryResults upstream transform must not run on Main thread",
            mainThreadName,
            observedLibraryThread.get(),
        )
        assertNotEquals(
            "chapterCounts map must not run on Main thread",
            mainThreadName,
            observedCountsThread.get(),
        )

        observedLibraryThread.set(null)
        val classicSorted = withTimeout(5_000) {
            vm.classicSearchResults.first { it.isNotEmpty() }
        }
        assertEquals(listOf("Alpha", "beta", "Delta", "zeta"), classicSorted.map { it.title })
        assertNotEquals(
            "classicSearchResults upstream transform must not run on Main thread",
            mainThreadName,
            observedLibraryThread.get(),
        )
    }

    @Test
    fun `MangaDetailViewModel chapters and availableScanlators execute off main thread`() = runBlocking(Dispatchers.Main) {
        val observedChapterThread = AtomicReference<String?>()
        val chapters = (1..200).map { n ->
            ChapterEntity(
                id = "ch-$n",
                mangaId = "manga-1",
                sourceId = "s",
                url = "/ch/$n",
                name = "Chapter $n",
                chapterNumber = n.toFloat(),
                dateUpload = 0L,
                scanlationGroup = if (n % 2 == 0) "Group B" else "Group A",
            )
        }
        val repository = mockk<MangaRepository>(relaxed = true).apply {
            every { observeMangaById("manga-1") } returns flowOf(
                MangaEntity("manga-1", "s", "/m1", "Long Series", null, null, null),
            )
            every { observeChapters("manga-1") } returns flow {
                observedChapterThread.set(Thread.currentThread().name)
                emit(chapters)
            }
            every { observeCategories() } returns flowOf(emptyList())
            every { observeCategoryIdsForManga("manga-1") } returns flowOf(emptyList())
        }
        val settings = mockk<SettingsRepository>(relaxed = true).apply {
            every { mangadexChapterLanguage } returns flowOf("English")
        }

        val vm = MangaDetailViewModel(
            savedStateHandle = SavedStateHandle(mapOf("mangaId" to "manga-1")),
            appContext = mockk<Context>(relaxed = true),
            repository = repository,
            refresher = mockk(relaxed = true),
            downloadQueue = mockk(relaxed = true),
            translateQueue = mockk(relaxed = true),
            networkMonitor = mockk(relaxed = true),
            notesRepository = mockk(relaxed = true),
            glossaryRepository = mockk(relaxed = true),
            glossarySuggestionRepository = null,
            settings = settings,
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
            duplicateVerifier = mockk(relaxed = true) {
                every { cachedResults } returns kotlinx.coroutines.flow.MutableStateFlow(emptyMap())
            },
        )

        val result = withTimeout(5_000) {
            vm.chapters.first { it.size == 200 }
        }
        assertEquals(200f, result.first().chapterNumber)
        assertEquals(1f, result.last().chapterNumber)
        assertNotNull(observedChapterThread.get())
        assertNotEquals(
            "MangaDetailViewModel.chapters transform must not run on Main thread",
            mainThreadName,
            observedChapterThread.get(),
        )

        observedChapterThread.set(null)
        val groups = withTimeout(5_000) {
            vm.availableScanlators.first { it.isNotEmpty() }
        }
        assertEquals(listOf("Group A", "Group B"), groups)
        assertNotEquals(
            "MangaDetailViewModel.availableScanlators transform must not run on Main thread",
            mainThreadName,
            observedChapterThread.get(),
        )
    }
}
