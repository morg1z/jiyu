package com.haise.jiyu.ui.adulthome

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

@OptIn(ExperimentalCoroutinesApi::class)
class AdultHomeSearchRaceTest {

    private val adultSource = mockk<MangaSource>(relaxed = true) {
        every { id } returns "toongod"
        every { contentType } returns "MANHWA"
        every { language } returns "en"
        every { isAdult } returns true
        every { isBroken } returns false
    }
    private val sourceManager = mockk<SourceManager>(relaxed = true) {
        coEvery { getAllForCrossSourceSearch() } returns listOf(adultSource)
    }
    private val repository = mockk<MangaRepository>(relaxed = true) {
        coEvery { fetchDetails(any()) } returns null
    }

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun manga(title: String) = SManga(
        sourceId = "toongod",
        url = "/$title",
        title = title,
        coverUrl = "https://example.com/c.jpg",
        contentType = "MANHWA",
    )

    @Test
    fun `late popular feed does not replace search results`() {
        val feed = CompletableDeferred<List<SManga>>()
        coEvery { repository.getPopular(any(), any(), any(), any()) } coAnswers { feed.await() }
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Secret Class"))
        val viewModel = AdultHomeViewModel(sourceManager, repository)

        viewModel.search("Secret Class")
        feed.complete(listOf(manga("Popular title")))

        assertEquals(listOf("Secret Class"), viewModel.items.value.map { it.representative.title })
    }

    @Test
    fun `clearSearch restores cached popular feed with zero extra network calls`() {
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns listOf(manga("Popular title"))
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Secret Class"))
        val viewModel = AdultHomeViewModel(sourceManager, repository)

        viewModel.search("Secret Class")
        assertEquals(listOf("Secret Class"), viewModel.items.value.map { it.representative.title })

        viewModel.clearSearch()

        assertEquals(listOf("Popular title"), viewModel.items.value.map { it.representative.title })
        coVerify(exactly = 1) { repository.getPopular("toongod", 1, any(), false) }
    }

    @Test
    fun `repeat search hits 2-minute cache until TTL expires`() {
        var now = 1_000_000L
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns listOf(manga("Popular title"))
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Secret Class"))
        val viewModel = AdultHomeViewModel(sourceManager, repository).apply { nowMs = { now } }

        viewModel.search("Secret Class")
        viewModel.clearSearch()
        viewModel.search("secret class")
        coVerify(exactly = 1) { repository.search("toongod", any(), 1, any()) }

        now += 2L * 60 * 1000L + 1
        viewModel.search("Secret Class")
        coVerify(exactly = 2) { repository.search("toongod", any(), 1, any()) }
    }

    @Test
    fun `excludes SFW, broken, and non-English sources from 18+ aggregated mode`() {
        val sfw = mockk<MangaSource>(relaxed = true) {
            every { id } returns "mangadex"
            every { language } returns "en"
            every { isAdult } returns false
            every { isBroken } returns false
        }
        val broken = mockk<MangaSource>(relaxed = true) {
            every { id } returns "broken-adult"
            every { language } returns "en"
            every { isAdult } returns true
            every { isBroken } returns true
        }
        val nonEn = mockk<MangaSource>(relaxed = true) {
            every { id } returns "id-adult"
            every { language } returns "id"
            every { isAdult } returns true
            every { isBroken } returns false
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(sfw, broken, nonEn, adultSource)
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns listOf(manga("Popular title"))
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(manga("Secret Class"))

        val viewModel = AdultHomeViewModel(sourceManager, repository)
        viewModel.search("Secret Class")

        coVerify(exactly = 0) { repository.getPopular("mangadex", any(), any(), any()) }
        coVerify(exactly = 0) { repository.getPopular("broken-adult", any(), any(), any()) }
        coVerify(exactly = 0) { repository.getPopular("id-adult", any(), any(), any()) }
        coVerify(exactly = 0) { repository.search("mangadex", any(), any(), any()) }
        coVerify(exactly = 0) { repository.search("broken-adult", any(), any(), any()) }
        coVerify(exactly = 0) { repository.search("id-adult", any(), any(), any()) }
    }

    @Test
    fun `search ranks titles starting with query ahead of mid-title matches`() {
        coEvery { repository.getPopular(any(), any(), any(), any()) } returns emptyList()
        coEvery { repository.search(any(), any(), any(), any()) } returns listOf(
            manga("My Secret Class"),
            manga("Secret Class"),
        )
        val viewModel = AdultHomeViewModel(sourceManager, repository)

        viewModel.search("secret")

        assertEquals(listOf("Secret Class", "My Secret Class"), viewModel.items.value.map { it.representative.title })
    }
}
