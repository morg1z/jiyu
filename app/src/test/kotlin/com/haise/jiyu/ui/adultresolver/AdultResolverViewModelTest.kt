package com.haise.jiyu.ui.adultresolver

import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.adult.AdultResolver
import com.haise.jiyu.source.comick.ResolvedCandidate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AdultResolverViewModelTest {

    private lateinit var repository: MangaRepository

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        repository = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun stubSource(id: String, language: String = "en") = mockk<MangaSource>(relaxed = true) {
        every { this@mockk.id } returns id
        every { this@mockk.name } returns id
        every { this@mockk.contentType } returns "MANHWA"
        every { this@mockk.language } returns language
        every { this@mockk.isAdult } returns true
    }

    private fun candidate(
        sourceId: String,
        title: String = "Secret Class",
        chapters: Int = 1,
        favorite: Boolean = false,
        prefetched: List<SChapter>? = List(chapters) { i ->
            SChapter(sourceId = sourceId, mangaUrl = "/$title", url = "/c${i + 1}", name = "Ch. ${i + 1}", chapterNumber = (i + 1).toFloat(), dateUpload = 1L)
        },
    ): ResolvedCandidate {
        val manga = SManga(sourceId = sourceId, url = "/$title", title = title, coverUrl = null, contentType = "MANHWA")
        return ResolvedCandidate(
            source = stubSource(sourceId),
            manga = manga,
            matchedChapterCount = chapters,
            hasRequestedChapter = true,
            isFavorite = favorite,
            nearestChapterDistance = null,
            minChapterNumber = if (chapters > 0) 1f else null,
            maxChapterNumber = if (chapters > 0) chapters.toFloat() else null,
            prefetchedChapters = prefetched,
        )
    }

    @Test
    fun `rankAdultCandidates prefers favorite then chapter count then originSourceId tie-breaker`() {
        val other = candidate("imhentai", chapters = 1)
        val origin = candidate("nhentai", chapters = 1)
        assertEquals("nhentai", rankAdultCandidates(listOf(other, origin), originSourceId = "nhentai").first().source.id)

        val bigger = candidate("toongod", chapters = 200)
        assertEquals("toongod", rankAdultCandidates(listOf(origin, bigger), originSourceId = "nhentai").first().source.id)

        val fav = candidate("hentai20", chapters = 5, favorite = true)
        assertEquals("hentai20", rankAdultCandidates(listOf(bigger, fav), originSourceId = "nhentai").first().source.id)
    }

    @Test
    fun `AdultResolverViewModel forwards origin params and seeds prefetched chapters`() {
        val c = candidate("nhentai", title = "Sample", chapters = 1)
        val resolver = mockk<AdultResolver> {
            every {
                findCandidatesFlow(
                    adultTitle = "Sample",
                    requestedChapterNumber = null,
                    originSourceId = "nhentai",
                    originUrl = "/g/123/",
                    originCoverUrl = "https://img/cover.jpg",
                )
            } returns flowOf(c)
        }
        coEvery { repository.seedPreview(c.manga, c.prefetchedChapters!!) } returns "nhentai|/Sample"

        val vm = AdultResolverViewModel(
            SavedStateHandle(
                mapOf(
                    "title" to "Sample",
                    "sourceId" to "nhentai",
                    "url" to "/g/123/",
                    "coverUrl" to "https://img/cover.jpg",
                ),
            ),
            resolver,
            repository,
        )

        assertEquals("nhentai|/Sample", vm.openedMangaId.value)
        coVerify(exactly = 1) { repository.seedPreview(c.manga, c.prefetchedChapters!!) }
        coVerify(exactly = 0) { repository.registerPreview(any()) }
    }

    @Test
    fun `AdultResolverViewModel falls back to registerPreview when prefetchedChapters is absent`() {
        val c = candidate("toongod", chapters = 10, prefetched = null)
        val resolver = mockk<AdultResolver> {
            every { findCandidatesFlow("Secret Class", null, null, null, null) } returns flowOf(c)
        }
        coEvery { repository.registerPreview(c.manga) } returns "toongod|/Secret Class"

        val vm = AdultResolverViewModel(SavedStateHandle(mapOf("title" to "Secret Class")), resolver, repository)

        assertEquals("toongod|/Secret Class", vm.openedMangaId.value)
        coVerify(exactly = 1) { repository.registerPreview(c.manga) }
        coVerify(exactly = 0) { repository.seedPreview(any(), any()) }
    }

    @Test
    fun `AdultResolverViewModel aborts sweep immediately on eager favorite candidate`() {
        val fav = candidate("toongod", chapters = 5, favorite = true)
        val other = candidate("hentai20", chapters = 20, favorite = false)
        var emittedAfterFavorite = false
        val resolver = mockk<AdultResolver> {
            every { findCandidatesFlow("Secret Class", null, null, null, null) } returns flow {
                emit(fav)
                emittedAfterFavorite = true
                emit(other)
            }
        }
        coEvery { repository.seedPreview(fav.manga, fav.prefetchedChapters!!) } returns "toongod|/Secret Class"

        val vm = AdultResolverViewModel(SavedStateHandle(mapOf("title" to "Secret Class")), resolver, repository)

        assertEquals("toongod|/Secret Class", vm.openedMangaId.value)
        assertFalse(emittedAfterFavorite)
        assertEquals(1, vm.candidates.value.size)
    }
}
