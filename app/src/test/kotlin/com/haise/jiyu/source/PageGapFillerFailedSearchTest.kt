package com.haise.jiyu.source

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.source.mangaplus.MangaPlusSource
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** Hledání chybějících stránek zdržuje otevření kapitoly až 30 s - nesmí se opakovat zbytečně. */
@RunWith(RobolectricTestRunner::class)
class PageGapFillerFailedSearchTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val search = mockk<CrossSourceSearch> { every { seeds(any(), any(), any()) } returns emptyFlow() }
    private val manga = mockk<MangaEntity>(relaxed = true) { every { id } returns "m" }
    private val filler = PageGapFiller(
        crossSourceSearch = search,
        mangaDao = mockk<MangaDao> { coEvery { getMangaBySourceAndUrl(any(), any()) } returns manga },
        chapterDao = mockk<ChapterDao> { coEvery { getAllForManga(any()) } returns emptyList() },
        translatedPageDao = mockk(relaxed = true),
        context = context,
        httpClient = OkHttpClient(),
    )
    private val source = mockk<MangaSource> {
        every { id } returns "aggregator"
        every { pageNumberGapsMeanMissingPages } returns true
    }

    private fun pages(vararg numbers: Int) =
        numbers.mapIndexed { i, n -> Page(index = i, url = "https://example.org/c/$n.webp") }

    private fun searches(count: Int) = verify(exactly = count) { search.seeds(any(), any(), any()) }

    @After
    fun tearDown() { File(context.filesDir, "gapfill").deleteRecursively() }

    @Test
    fun `failed search is not repeated on the next opening`() = runTest {
        val gapped = pages(1, 2, 4, 5)
        assertEquals(gapped, filler.fillIfGapped(source, "https://example.org/chapter-7", "m", gapped))
        searches(1)
        assertEquals(gapped, filler.fillIfGapped(source, "https://example.org/chapter-7", "m", gapped))
        searches(1)
    }

    @Test
    fun `changed page list and an explicit retry search again`() = runTest {
        val chapter = "https://example.org/chapter-8"
        filler.fillIfGapped(source, chapter, "m", pages(1, 2, 4, 5))
        filler.fillIfGapped(source, chapter, "m", pages(1, 2, 4, 5, 6))
        searches(2)
        filler.fillIfGapped(source, chapter, "m", pages(1, 2, 4, 5), retryFailed = true)
        searches(3)
    }

    @Test
    fun `failed search is tried again after it expires`() = runTest {
        val chapter = "https://example.org/chapter-9"
        filler.fillIfGapped(source, chapter, "m", pages(1, 2, 4, 5))
        File(context.filesDir, "gapfill").walk().filter { it.isFile }
            .forEach { it.setLastModified(System.currentTimeMillis() - 4 * 24 * 60 * 60 * 1000L) }
        filler.fillIfGapped(source, chapter, "m", pages(1, 2, 4, 5))
        searches(2)
    }

    @Test
    fun `MANGA Plus skips numbers on purpose and is never searched elsewhere`() = runTest {
        val gapped = pages(1, 4, 5, 6)
        assertEquals(gapped, filler.fillIfGapped(MangaPlusSource(OkHttpClient()), "chapter-1", "m", gapped))
        searches(0)
    }
}
