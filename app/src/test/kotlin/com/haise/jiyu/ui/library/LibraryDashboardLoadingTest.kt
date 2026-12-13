package com.haise.jiyu.ui.library

import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.local.LocalMangaImporter
import com.haise.jiyu.settings.SettingsRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

    private fun viewModel(repository: MangaRepository): LibraryViewModel = LibraryViewModel(
        context = mockk(relaxed = true),
        repository = repository,
        refresher = com.haise.jiyu.data.repository.LibraryRefresher(mockk(relaxed = true), mockk(relaxed = true)),
        downloadQueue = mockk(relaxed = true),
        localMangaImporter = mockk(relaxed = true),
        settings = mockk(relaxed = true),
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
}
