package com.haise.jiyu.ui.novelresolver

import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comic.ComicResolver
import com.haise.jiyu.source.comick.ResolvedCandidate
import com.haise.jiyu.source.novel.NovelResolver
import com.haise.jiyu.ui.comicresolver.ComicResolverViewModel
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
class NovelAndComicResolverViewModelTest {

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

    private fun stubSource(id: String, contentType: String) = mockk<MangaSource>(relaxed = true) {
        every { this@mockk.id } returns id
        every { this@mockk.name } returns id
        every { this@mockk.contentType } returns contentType
        every { this@mockk.language } returns "en"
    }

    private fun candidate(
        sourceId: String,
        contentType: String,
        title: String,
        favorite: Boolean = false,
        prefetched: List<SChapter>? = listOf(
            SChapter(sourceId = sourceId, mangaUrl = "/$title", url = "/c1", name = "Ch. 1", chapterNumber = 1f, dateUpload = 1L),
        ),
    ): ResolvedCandidate {
        val manga = SManga(sourceId = sourceId, url = "/$title", title = title, coverUrl = null, contentType = contentType)
        return ResolvedCandidate(
            source = stubSource(sourceId, contentType),
            manga = manga,
            matchedChapterCount = prefetched?.size ?: 3,
            hasRequestedChapter = true,
            isFavorite = favorite,
            nearestChapterDistance = null,
            minChapterNumber = 1f,
            maxChapterNumber = 1f,
            prefetchedChapters = prefetched,
        )
    }

    @Test
    fun `NovelResolverViewModel uses seedPreview when prefetchedChapters are present`() {
        val c = candidate("novelfire", "NOVEL", "Shadow Slave")
        val resolver = mockk<NovelResolver> {
            every { findCandidatesFlow("Shadow Slave") } returns flowOf(c)
        }
        coEvery { repository.seedPreview(c.manga, c.prefetchedChapters!!) } returns "novelfire|/Shadow Slave"

        val vm = NovelResolverViewModel(SavedStateHandle(mapOf("title" to "Shadow Slave")), resolver, repository)

        assertEquals("novelfire|/Shadow Slave", vm.openedMangaId.value)
        coVerify(exactly = 1) { repository.seedPreview(c.manga, c.prefetchedChapters!!) }
        coVerify(exactly = 0) { repository.registerPreview(any()) }
    }

    @Test
    fun `NovelResolverViewModel falls back to registerPreview when prefetchedChapters is absent`() {
        val c = candidate("novelfire", "NOVEL", "Shadow Slave", prefetched = null)
        val resolver = mockk<NovelResolver> {
            every { findCandidatesFlow("Shadow Slave") } returns flowOf(c)
        }
        coEvery { repository.registerPreview(c.manga) } returns "novelfire|/Shadow Slave"

        val vm = NovelResolverViewModel(SavedStateHandle(mapOf("title" to "Shadow Slave")), resolver, repository)

        assertEquals("novelfire|/Shadow Slave", vm.openedMangaId.value)
        coVerify(exactly = 1) { repository.registerPreview(c.manga) }
        coVerify(exactly = 0) { repository.seedPreview(any(), any()) }
    }

    @Test
    fun `NovelResolverViewModel cancels sweep immediately on eager favorite candidate`() {
        val fav = candidate("novelfire", "NOVEL", "Shadow Slave", favorite = true)
        val other = candidate("royalroad", "NOVEL", "Shadow Slave", favorite = false)
        var emittedAfterFavorite = false
        val resolver = mockk<NovelResolver> {
            every { findCandidatesFlow("Shadow Slave") } returns flow {
                emit(fav)
                emittedAfterFavorite = true
                emit(other)
            }
        }
        coEvery { repository.seedPreview(fav.manga, fav.prefetchedChapters!!) } returns "novelfire|/Shadow Slave"

        val vm = NovelResolverViewModel(SavedStateHandle(mapOf("title" to "Shadow Slave")), resolver, repository)

        assertEquals("novelfire|/Shadow Slave", vm.openedMangaId.value)
        assertFalse(emittedAfterFavorite)
        assertEquals(1, vm.candidates.value.size)
    }

    @Test
    fun `ComicResolverViewModel seeds prefetched issues and cancels immediately on eager favorite`() {
        val fav = candidate("batcave", "COMIC", "Batman", favorite = true)
        val other = candidate("readfreecomicsonline", "COMIC", "Batman", favorite = false)
        var emittedAfterFavorite = false
        val resolver = mockk<ComicResolver> {
            every { findCandidatesFlow("Batman") } returns flow {
                emit(fav)
                emittedAfterFavorite = true
                emit(other)
            }
        }
        coEvery { repository.seedPreview(fav.manga, fav.prefetchedChapters!!) } returns "batcave|/Batman"

        val vm = ComicResolverViewModel(SavedStateHandle(mapOf("title" to "Batman")), resolver, repository)

        assertEquals("batcave|/Batman", vm.openedMangaId.value)
        assertFalse(emittedAfterFavorite)
        assertEquals(1, vm.candidates.value.size)
        coVerify(exactly = 1) { repository.seedPreview(fav.manga, fav.prefetchedChapters!!) }
        coVerify(exactly = 0) { repository.registerPreview(any()) }
    }
}
