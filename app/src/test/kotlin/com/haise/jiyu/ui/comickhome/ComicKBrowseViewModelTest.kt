package com.haise.jiyu.ui.comickhome

import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.FakeDataStore
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comick.ComicKGenreOption
import com.haise.jiyu.source.comick.ComicKSearchFilters
import com.haise.jiyu.source.comick.ComicKSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ComicKBrowseViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var comicKSource: ComicKSource
    private lateinit var repository: MangaRepository
    private lateinit var settings: SettingsRepository

    private fun manga(slug: String) = SManga(
        sourceId = "comick",
        url = "https://api.comick.dev/comic/$slug",
        title = slug,
        coverUrl = null,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        comicKSource = mockk()
        repository = mockk(relaxed = true)
        settings = SettingsRepository(FakeDataStore())
        coEvery { comicKSource.getGenreList() } returns listOf(ComicKGenreOption("Action", "action", "Genre"))
        coEvery { comicKSource.searchAdvanced(any(), any(), any()) } returns listOf(manga("solo-leveling"))
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun createVm(savedStateHandle: SavedStateHandle = SavedStateHandle()) = ComicKBrowseViewModel(
        savedStateHandle = savedStateHandle,
        comicKSource = comicKSource,
        repository = repository,
        settings = settings,
    )

    @Test
    fun `init does not trigger network calls until ensureCatalogLoaded or user query`() = runTest(testDispatcher) {
        createVm()
        advanceUntilIdle()

        coVerify(exactly = 0) { comicKSource.searchAdvanced(any(), any(), any()) }
        coVerify(exactly = 0) { comicKSource.getGenreList() }
    }

    @Test
    fun `ensureCatalogLoaded fetches page 1 and genres once idempotently`() = runTest(testDispatcher) {
        val vm = createVm()
        vm.ensureCatalogLoaded()
        vm.ensureCatalogLoaded()
        advanceUntilIdle()

        coVerify(exactly = 1) { comicKSource.searchAdvanced(1, any(), false) }
        coVerify(exactly = 1) { comicKSource.getGenreList() }
        assertEquals(1, vm.results.value.size)
        assertEquals(1, vm.genreOptions.value.size)
    }

    @Test
    fun `useHistoryItem saves query in SavedStateHandle and issues only ONE search after debounce`() = runTest(testDispatcher) {
        val handle = SavedStateHandle()
        val vm = createVm(handle)
        vm.ensureCatalogLoaded()
        advanceUntilIdle()

        vm.useHistoryItem("Solo Leveling")
        advanceTimeBy(500)
        advanceUntilIdle()

        assertEquals("Solo Leveling", handle.get<String>("browseQuery"))
        coVerify(exactly = 1) {
            comicKSource.searchAdvanced(1, match { it.query == "Solo Leveling" }, any())
        }
    }

    @Test
    fun `setQuery followed by immediate search submit does not double-fetch after debounce`() = runTest(testDispatcher) {
        val vm = createVm()
        runCurrent() // init collector subscribes and consumes initial "" via drop(1)

        vm.setQuery("solo")
        vm.search()
        advanceTimeBy(500)
        advanceUntilIdle()

        coVerify(exactly = 1) {
            comicKSource.searchAdvanced(1, match { it.query == "solo" }, any())
        }
    }

    @Test
    fun `clearInlineSearch wipes results without firing a catalog search`() = runTest(testDispatcher) {
        val vm = createVm()
        runCurrent() // init collector subscribes and consumes initial "" via drop(1)

        vm.setQuery("solo")
        advanceTimeBy(300)
        advanceUntilIdle()
        assertEquals(1, vm.results.value.size)

        vm.clearInlineSearch()
        advanceTimeBy(500)
        advanceUntilIdle()

        assertEquals("", vm.query.value)
        assertTrue(vm.results.value.isEmpty())
        assertFalse(vm.loading.value)
        coVerify(exactly = 0) {
            comicKSource.searchAdvanced(1, match { it.query.isBlank() }, any())
        }
    }

    @Test
    fun `prioritizes titles starting with typed query while preserving API order within prefix tier`() = runTest(testDispatcher) {
        coEvery { comicKSource.searchAdvanced(1, match { it.query == "solo" }, any()) } returns listOf(
            SManga("comick", "https://api.comick.dev/comic/a", "The World After Solo", null),
            SManga("comick", "https://api.comick.dev/comic/b", "Solo Leveling", null),
            SManga("comick", "https://api.comick.dev/comic/c", "Solo Max-Level Newbie", null),
        )
        val vm = createVm()
        runCurrent()

        vm.setQuery("solo")
        advanceTimeBy(300)
        advanceUntilIdle()

        assertEquals(
            listOf("Solo Leveling", "Solo Max-Level Newbie", "The World After Solo"),
            vm.results.value.map { it.title },
        )
    }

    @Test
    fun `loadMore appends page 2 without reshuffling already displayed page 1 items`() = runTest(testDispatcher) {
        coEvery { comicKSource.searchAdvanced(1, match { it.query == "solo" }, any()) } returns listOf(
            SManga("comick", "https://api.comick.dev/comic/a", "The World After Solo", null),
            SManga("comick", "https://api.comick.dev/comic/b", "Solo Leveling", null),
        )
        coEvery { comicKSource.searchAdvanced(2, match { it.query == "solo" }, any()) } returns listOf(
            SManga("comick", "https://api.comick.dev/comic/c", "Another Solo", null),
            SManga("comick", "https://api.comick.dev/comic/d", "Solo Bug Player", null),
        )
        val vm = createVm()
        runCurrent()

        vm.setQuery("solo")
        advanceTimeBy(300)
        advanceUntilIdle()
        vm.loadMore()
        advanceUntilIdle()

        assertEquals(
            listOf("Solo Leveling", "The World After Solo", "Solo Bug Player", "Another Solo"),
            vm.results.value.map { it.title },
        )
    }
}
