package com.haise.jiyu.ui.comichome

import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Hledání spuštěné během načítání feedu dřív přepsal zdroj, který odpověděl až po něm (audit UI-10). */
@OptIn(ExperimentalCoroutinesApi::class)
class ComicHomeSearchRaceTest {

    private val source = mockk<MangaSource>(relaxed = true) {
        every { id } returns "slow"
        every { contentType } returns "COMIC"
        every { language } returns "en"
        every { isAdult } returns false
    }
    private val sourceManager = mockk<SourceManager>(relaxed = true) { coEvery { getAll() } returns listOf(source) }
    private val repository = mockk<MangaRepository>(relaxed = true) { coEvery { fetchDetails(any()) } returns null }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun manga(title: String) = SManga(sourceId = "slow", url = "/$title", title = title, coverUrl = "https://example.com/c.jpg")

    @Test
    fun `late popular feed does not replace search results`() {
        val feed = CompletableDeferred<List<SManga>>()
        coEvery { repository.getPopular(any(), any(), any(), any()) } coAnswers { feed.await() }
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Batman"))
        val viewModel = ComicHomeViewModel(sourceManager, repository)

        viewModel.search("Batman")
        feed.complete(listOf(manga("Popular title")))

        assertEquals(listOf("Batman"), viewModel.items.value.map { it.representative.title })
    }

    @Test
    fun `late search result does not replace the feed after search is closed`() {
        val found = CompletableDeferred<List<SManga>>()
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns listOf(manga("Popular title"))
        coEvery { repository.search(any(), any(), any(), any()) } coAnswers { found.await() }
        val viewModel = ComicHomeViewModel(sourceManager, repository)

        viewModel.search("Batman")
        viewModel.clearSearch()
        found.complete(listOf(manga("Batman")))

        assertEquals(listOf("Popular title"), viewModel.items.value.map { it.representative.title })
    }

    @Test
    fun `clearSearch restores cached popular feed with zero extra network calls`() {
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns listOf(manga("Popular title"))
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Batman"))
        val viewModel = ComicHomeViewModel(sourceManager, repository)

        viewModel.search("Batman")
        assertEquals(listOf("Batman"), viewModel.items.value.map { it.representative.title })

        viewModel.clearSearch()

        assertEquals(listOf("Popular title"), viewModel.items.value.map { it.representative.title })
        coVerify(exactly = 1) { repository.getPopular("slow", 1, any(), false) }
    }

    @Test
    fun `repeat search hits 2-minute cache until TTL expires`() {
        var now = 1_000_000L
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns listOf(manga("Popular title"))
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Batman"))
        val viewModel = ComicHomeViewModel(sourceManager, repository).apply { nowMs = { now } }

        viewModel.search("Batman")
        viewModel.clearSearch()
        viewModel.search("batman")
        coVerify(exactly = 1) { repository.search("slow", any(), 1, any()) }

        now += 2L * 60 * 1000L + 1
        viewModel.search("Batman")
        coVerify(exactly = 2) { repository.search("slow", any(), 1, any()) }
    }

    @Test
    fun `broken comic sources are skipped in feed and search`() {
        val broken = mockk<MangaSource>(relaxed = true) {
            every { id } returns "broken-comic"
            every { contentType } returns "COMIC"
            every { language } returns "en"
            every { isAdult } returns false
            every { isBroken } returns true
        }
        coEvery { sourceManager.getAll() } returns listOf(broken, source)
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns listOf(manga("Popular title"))
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Batman"))

        val viewModel = ComicHomeViewModel(sourceManager, repository)
        viewModel.search("Batman")

        coVerify(exactly = 0) { repository.getPopular("broken-comic", any(), any(), any()) }
        coVerify(exactly = 0) { repository.search("broken-comic", any(), any(), any()) }
    }

    @Test
    fun `search ranks titles starting with query ahead of mid-title matches`() {
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns emptyList()
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(
            manga("Absolute Batman Returns"),
            manga("Batman: Year One"),
        )
        val viewModel = ComicHomeViewModel(sourceManager, repository)

        viewModel.search("batman")

        assertEquals(listOf("Batman: Year One", "Absolute Batman Returns"), viewModel.items.value.map { it.representative.title })
    }
}
