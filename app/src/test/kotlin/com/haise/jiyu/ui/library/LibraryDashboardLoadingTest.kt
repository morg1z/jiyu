package com.haise.jiyu.ui.library

import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.local.LocalMangaImporter
import com.haise.jiyu.settings.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * JIYU-101: nacitaci stav dashboardu knihovny musi byt rozlisitelny od prazdne knihovny.
 *
 * Hlaseny bug: uzivatel s 1 115 tituly videl po startu "Tva knihovna ceka" - vsechny
 * karusely i county startovaly jako emptyList/0, takze nez Room emitoval, padla
 * rozhodovaci vetev na falesny prazdny stav. Testy drmizi invariant, na kterem oprava
 * stoji: pred prvni emisi jsou hodnoty null (= nacita se), nikdy prazdne (= nic tu neni).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryDashboardLoadingTest {

    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(repository: MangaRepository, savedState: SavedStateHandle = SavedStateHandle()) = LibraryViewModel(
        context = mockk(relaxed = true),
        repository = repository,
        refresher = com.haise.jiyu.data.repository.LibraryRefresher(mockk(relaxed = true), mockk(relaxed = true)),
        downloadQueue = mockk(relaxed = true),
        localMangaImporter = mockk(relaxed = true),
        settings = mockk<SettingsRepository>(relaxed = true) { every { todayReadingTimeMs } returns flowOf(120_000L) },
        savedState = savedState,
    )

    @Test
    fun `dashboard flows start as null loading, never as false empty`() {
        // Relaxed mock - zadny tok nic nevydava. Initial hodnoty StateFlow musi byt null,
        // aby UI mohlo loading rozlisit od skutecne prazdne knihovny.
        val vm = viewModel(mockk(relaxed = true))
        assertNull(vm.continueReading.value)
        assertNull(vm.recentlyAdded.value)
        assertNull(vm.completed.value)
        assertNull(vm.libraryCount.value)
        assertNull(vm.favoriteCount.value)
        assertNull(vm.dashboard.value)
    }

    @Test
    fun `shelves switch together without replacing the last read book or totals`() = kotlinx.coroutines.test.runTest {
        val current = MangaEntity("m", "s", "u", "Manga", null, null, null)
        val novel = current.copy(id = "n", title = "Novel", contentType = "NOVEL")
        val reading = ContinueReadingItem(current, "Ch 1", 1f, false, 4, 10)
        val pending = MutableSharedFlow<List<MangaEntity>>(replay = 1)
        val repository = mockk<MangaRepository>(relaxed = true) {
            every { observeLibraryCount() } returns flowOf(2)
            every { observeFavoriteCount() } returns flowOf(1)
            every { observeContinueReading() } returns flowOf(listOf(reading))
            every { observeRecentlyAdded() } returns flowOf(listOf(current, novel))
            every { observeCompleted() } returns flowOf(emptyList())
            every { observeContinueReading("NOVEL") } returns flowOf(emptyList())
            every { observeRecentlyAdded("NOVEL") } returns flowOf(listOf(novel))
            every { observeCompleted("NOVEL") } returns pending
        }
        val vm = viewModel(repository)
        val job = launch { vm.dashboard.collect {} }
        advanceUntilIdle()
        val initial = requireNotNull(vm.dashboard.value)
        assertEquals(2, initial.libraryCount)
        assertEquals(reading, initial.current)
        vm.setContentTypeFilter("NOVEL")
        advanceUntilIdle()
        assertEquals(initial, vm.dashboard.value)
        pending.emit(emptyList())
        advanceUntilIdle()
        assertEquals(initial.copy(shelves = LibraryShelves("NOVEL", emptyList(), listOf(novel), emptyList())), vm.dashboard.value)
        job.cancel()
    }

    @Test
    fun `restored search matches author within the selected type only`() = kotlinx.coroutines.test.runTest {
        val manga = MangaEntity("m", "s", "u", "Title", null, null, null, author = "Author")
        val novel = manga.copy(id = "n", contentType = "NOVEL")
        val repository = mockk<MangaRepository>(relaxed = true) {
            every { observeLibrary() } returns flowOf(listOf(manga, novel, novel.copy(id = "other", author = "Someone")))
            every { observeChapterCounts() } returns flowOf(emptyList())
        }
        val savedState = SavedStateHandle()
        viewModel(repository, savedState).apply {
            setSearchQuery("auTH")
            setContentTypeFilter("NOVEL")
        }
        val restored = viewModel(repository, savedState)
        assertEquals(listOf(novel), restored.libraryResults.first())
    }

    @Test
    fun `emitted empty library is distinguishable from loading`() = kotlinx.coroutines.test.runTest {
        // Kdyz Room emituje prazdnou knihovnu, count je 0 (ne null) - teprve ted se smi
        // ukazat prazdny stav. Prazdny karusel list je emptyList (ne null).
        val repository = mockk<MangaRepository>(relaxed = true)
        every { repository.observeLibraryCount() } returns flowOf(0)
        every { repository.observeContinueReading() } returns flowOf(emptyList())
        val vm = viewModel(repository)

        // WhileSubscribed zacne sbirat az se subscriberem - kolekce v unconfined
        // dispatcheru probehne eagerne, takze po launch uz hodnota sedi.
        val job = launch { vm.libraryCount.collect { } }
        val job2 = launch { vm.continueReading.collect { } }
        // WhileSubscribed aktivaci ridi korutiny ve viewModelScope - dopumpovat scheduler.
        advanceUntilIdle()
        assertEquals(0, vm.libraryCount.value)
        assertEquals(emptyList<com.haise.jiyu.data.db.ContinueReadingItem>(), vm.continueReading.value)
        job.cancel()
        job2.cancel()
    }

    @Test
    fun `a full library count propagates instead of flashing zero`() = kotlinx.coroutines.test.runTest {
        // Regresni scenar z hlasky: 1 115 titulu. Count nesmi nikdy projit hodnotou 0
        // jako "nactena" - pred emisi je null, po emisi 1115.
        val repository = mockk<MangaRepository>(relaxed = true)
        every { repository.observeLibraryCount() } returns flowOf(1115)
        val vm = viewModel(repository)
        assertNull(vm.libraryCount.value)
        val job = launch { vm.libraryCount.collect { } }
        advanceUntilIdle()
        assertEquals(1115, vm.libraryCount.value)
        job.cancel()
    }

    @Test
    fun `library layout mode updates live from settings without restart`() = kotlinx.coroutines.test.runTest {
        val modeFlow = kotlinx.coroutines.flow.MutableStateFlow(com.haise.jiyu.settings.LibraryLayoutMode.MODERN)
        val settings = mockk<SettingsRepository>(relaxed = true) {
            every { libraryLayoutMode } returns modeFlow
            every { todayReadingTimeMs } returns flowOf(0L)
        }
        val vm = LibraryViewModel(
            context = mockk(relaxed = true),
            repository = mockk(relaxed = true),
            refresher = com.haise.jiyu.data.repository.LibraryRefresher(mockk(relaxed = true), mockk(relaxed = true)),
            downloadQueue = mockk(relaxed = true),
            localMangaImporter = mockk(relaxed = true),
            settings = settings,
            savedState = SavedStateHandle(),
        )
        advanceUntilIdle()
        assertEquals(com.haise.jiyu.settings.LibraryLayoutMode.MODERN, vm.libraryLayoutMode.value)

        modeFlow.value = com.haise.jiyu.settings.LibraryLayoutMode.CLASSIC
        advanceUntilIdle()
        assertEquals(com.haise.jiyu.settings.LibraryLayoutMode.CLASSIC, vm.libraryLayoutMode.value)
    }

    @Test
    fun `classic search deduplicates canonical editions and ignores stale modern type filter`() = kotlinx.coroutines.test.runTest {
        val mangaEd1 = MangaEntity("m1", "s1", "u1", "Berserk", null, null, null, contentType = "MANGA", canonicalId = "canon-1", lastReadAt = 200L)
        val mangaEd2 = MangaEntity("m2", "s2", "u2", "Berserk Deluxe", null, null, null, contentType = "MANGA", canonicalId = "canon-1", lastReadAt = 0L)
        val novel = MangaEntity("n1", "s3", "u3", "Solo Novel", null, null, null, contentType = "NOVEL")
        val repository = mockk<MangaRepository>(relaxed = true) {
            every { observeLibrary() } returns flowOf(listOf(mangaEd1, mangaEd2, novel))
            every { observeChapterCounts() } returns flowOf(emptyList())
        }
        val vm = viewModel(repository)
        // Uživatel měl v novém layoutu vybraný typ NOVEL a pak přepnul na klasický layout:
        // klasické hledání musí přesto najít mangu a sloučit kanonické edice do reprezentanta.
        vm.setContentTypeFilter("NOVEL")
        vm.setSearchQuery("berserk")
        assertEquals(listOf(mangaEd1), vm.classicSearchResults.first())
    }
}
