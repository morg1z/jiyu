package com.haise.jiyu.ui.browse

import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import coil.ImageLoader
import coil.request.Disposable
import coil.request.ImageRequest
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.ui.components.AlphaTrimTransformation
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Regresní testy pro auditní nález UI-07: prefetch faviconů na obrazovce Procházet musí být
 * omezený na okolí viewportu, shodovat se s `AlphaTrimTransformation` z `SourceIcon` a při
 * opuštění obrazovky nebo změně filtrů okamžitě rušit aktivní Coil `Disposable`.
 */
@RunWith(RobolectricTestRunner::class)
class BrowseFaviconPrefetchTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeSource(index: Int) : MangaSource {
        override val id: String = "src-$index"
        override val name: String = "Source $index"
        override val language: String = "en"
        override val homepageUrl: String = "https://site$index.example/"
        override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = emptyList()
        override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = emptyList()
        override suspend fun getMangaDetails(manga: SManga): SManga = manga
        override suspend fun getChapterList(manga: SManga): List<SChapter> = emptyList()
        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
    }

    private class TrackingDisposable : Disposable {
        override val job = CompletableDeferred<coil.request.ImageResult>()
        private var disposed = false
        override val isDisposed: Boolean get() = disposed
        override fun dispose() {
            disposed = true
            job.cancel()
        }
    }

    @Test
    fun `faviconPrefetchRange bounds initial load and skips unvisited items on jump`() {
        assertEquals(0..17, faviconPrefetchRange(emptyList(), totalSources = 262))
        assertEquals(0..4, faviconPrefetchRange(emptyList(), totalSources = 5))
        assertTrue(faviconPrefetchRange(emptyList(), totalSources = 0).isEmpty())
        assertEquals(120..143, faviconPrefetchRange(listOf(120, 121, 122, 123, 124, 125), totalSources = 262))
        assertEquals(255..261, faviconPrefetchRange(listOf(255, 258), totalSources = 262))
    }

    @Test
    fun `composing Browse prefetches only bounded window with AlphaTrim and cancels disposables on leave`() {
        val sources = List(200) { FakeSource(it) }
        val enqueuedRequests = mutableListOf<ImageRequest>()
        val disposables = mutableListOf<TrackingDisposable>()
        val loader = mockk<ImageLoader>()
        every { loader.enqueue(any()) } answers {
            enqueuedRequests += firstArg<ImageRequest>()
            TrackingDisposable().also { disposables += it }
        }

        var mounted by mutableStateOf(true)
        composeRule.setContent {
            if (mounted) {
                val gridState = rememberLazyGridState()
                BrowseFaviconPrefetchEffect(
                    sources = sources,
                    gridState = gridState,
                    imageLoader = loader,
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals(
            "Initial Browse prefetch must stay bounded to lookahead window instead of all 200 sources",
            BROWSE_FAVICON_PREFETCH_LOOKAHEAD,
            enqueuedRequests.size,
        )
        assertTrue(
            "Prefetched requests must include AlphaTrimTransformation to match SourceIcon memory cache keys",
            enqueuedRequests.all { req -> req.transformations.any { it is AlphaTrimTransformation } },
        )
        assertTrue(disposables.none { it.isDisposed })

        // Opuštění obrazovky Procházet musí zrušit všechny rozběhnuté Coil requesty.
        mounted = false
        composeRule.waitForIdle()
        assertTrue("Leaving Browse must dispose every in-flight favicon prefetch", disposables.all { it.isDisposed })
    }

    @Test
    fun `changing filtered sources cancels previous in-flight disposables and prefetches only new window`() {
        val batchA = List(50) { FakeSource(it) }
        val batchB = List(4) { FakeSource(100 + it) }
        val disposablesByCall = mutableListOf<TrackingDisposable>()
        val loader = mockk<ImageLoader>()
        every { loader.enqueue(any()) } answers {
            TrackingDisposable().also { disposablesByCall += it }
        }

        var currentSources by mutableStateOf<List<MangaSource>>(batchA)
        composeRule.setContent {
            val gridState = rememberLazyGridState()
            BrowseFaviconPrefetchEffect(
                sources = currentSources,
                gridState = gridState,
                imageLoader = loader,
            )
        }
        composeRule.waitForIdle()

        val firstWave = disposablesByCall.toList()
        assertEquals(BROWSE_FAVICON_PREFETCH_LOOKAHEAD, firstWave.size)
        assertTrue(firstWave.none { it.isDisposed })

        currentSources = batchB
        composeRule.waitForIdle()

        assertTrue("Filter change must dispose previous wave", firstWave.all { it.isDisposed })
        val secondWave = disposablesByCall.drop(firstWave.size)
        assertEquals(batchB.size, secondWave.size)
        assertTrue(secondWave.none { it.isDisposed })
    }
}
