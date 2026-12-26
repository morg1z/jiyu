package com.haise.jiyu.ui.comickhome

import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.FakeDataStore
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comick.ChapterUpdate
import com.haise.jiyu.source.comick.ChapterUpdatesPage
import com.haise.jiyu.source.comick.ComicKSource
import com.haise.jiyu.source.comick.TopFeed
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ComicKHomeViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var comicKSource: ComicKSource
    private lateinit var repository: MangaRepository
    private lateinit var settings: SettingsRepository

    private val emptyTop = TopFeed(
        recentlyAdded = emptyList(),
        completed = emptyList(),
        popularNew = emptyMap(),
        mostRecentPopular = emptyMap(),
        recentReviews = emptyList(),
    )

    private fun update(slug: String, ch: Float) = ChapterUpdate(
        chapter = SChapter("comick", "https://api.comick.dev/comic/$slug", "https://api.comick.dev/chapter/$slug-$ch", "Ch.$ch", ch, 0L),
        comic = SManga("comick", "https://api.comick.dev/comic/$slug", slug, null),
        upCount = 1,
        commentCount = 0,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        comicKSource = mockk()
        repository = mockk(relaxed = true)
        settings = SettingsRepository(FakeDataStore())
        coEvery { comicKSource.getTop(any()) } returns emptyTop
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `loadMoreUpdates skips client-side filtered empty pages when hasMoreRaw is true`() = runTest(testDispatcher) {
        coEvery { comicKSource.getUpdatesPage("hot", 1) } returns ChapterUpdatesPage(emptyList(), hasMoreRaw = true)
        coEvery { comicKSource.getUpdatesPage("hot", 2) } returns ChapterUpdatesPage(listOf(update("found", 10f)), hasMoreRaw = true)

        val vm = ComicKHomeViewModel(comicKSource, repository, settings)
        advanceUntilIdle()

        assertEquals(1, vm.updates.value.size)
        assertEquals("found", vm.updates.value[0].comic.title)
        assertTrue(vm.updatesHasMore.value)
    }

    @Test
    fun `retry requests forceRefresh on getTop`() = runTest(testDispatcher) {
        coEvery { comicKSource.getUpdatesPage(any(), any()) } returns ChapterUpdatesPage(listOf(update("a", 1f)), hasMoreRaw = false)

        val vm = ComicKHomeViewModel(comicKSource, repository, settings)
        advanceUntilIdle()
        vm.retry()
        advanceUntilIdle()

        coVerify(exactly = 1) { comicKSource.getTop(false) }
        coVerify(exactly = 1) { comicKSource.getTop(true) }
    }

    @Test
    fun `selecting already-active updates order does not redundantly reload`() = runTest(testDispatcher) {
        coEvery { comicKSource.getUpdatesPage("hot", 1) } returns ChapterUpdatesPage(listOf(update("a", 1f)), hasMoreRaw = true)

        val vm = ComicKHomeViewModel(comicKSource, repository, settings)
        advanceUntilIdle()
        vm.setUpdatesOrder("hot")
        advanceUntilIdle()

        coVerify(exactly = 1) { comicKSource.getUpdatesPage("hot", 1) }
    }
}
