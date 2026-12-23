package com.haise.jiyu.source.mangak

import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * mangak.io je Next.js aplikace - vsechna data se ctou z __NEXT_DATA__
 * JSON bloku vlozeneho do stranky (viz komentar v MangaKSource.kt),
 * fixture proto simuluje tenhle presny tvar pro kazdou stranku.
 */
class MangaKSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: MangaKSource

    private fun nextDataHtml(pageProps: String) = """
        <html><body><script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":$pageProps}}</script></body></html>
    """.trimIndent()

    private val listHtml = nextDataHtml(
        """{"initialItems":[{"url":"/test-series","name":"Test Series","cover":"https://cdn.example.com/test.jpg"}]}"""
    )

    private val searchHtml = nextDataHtml(
        """{"ssrItems":[{"url":"/test-series","name":"Test Series","cover":"https://cdn.example.com/test.jpg"}]}"""
    )

    private val detailHtml = nextDataHtml(
        """{"initialManga":{"name":"Test Series","cover":"https://cdn.example.com/test.jpg","summary":"A description.","genres":[{"name":"Action"}],"authors":[{"name":"Some Author"}],"chapters":[{"name":"Chapter 1","url":"/test-series/chapter-1"}]}}"""
    )

    // Live 2026-12-23 structure: initialChapter.pages is an array of {url, width, height} objects
    // (migrated from the legacy initialChapter.images string array).
    private val pagesHtml = nextDataHtml(
        """{"initialChapter":{"id":"27eJer3Y","url":"/test-series/chapter-1","name":"Chapter 1","pages":[{"url":"https://tx.tvzkg.org/r/p/d1b301a5/6d87849a/01.webp","width":800,"height":1268},{"url":"https://rx.qvzra.org/r/p/d1b301a5/6d87849a/02.webp","width":800,"height":1200}]}}"""
    )

    private val legacyPagesHtml = nextDataHtml(
        """{"initialChapter":{"images":["https://cdn.example.com/test/1/01.jpg","https://cdn.example.com/test/1/02.jpg"]}}"""
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/ranking?page=") -> MockResponse().setBody(listHtml)
                    path.startsWith("/search?q=") -> MockResponse().setBody(searchHtml)
                    path == "/test-series" -> MockResponse().setBody(detailHtml)
                    path == "/test-series/chapter-1" -> MockResponse().setBody(pagesHtml)
                    path == "/test-series/chapter-legacy" -> MockResponse().setBody(legacyPagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = MangaKSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses initialItems from NEXT_DATA`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Test Series", result[0].title)
        assertEquals("https://cdn.example.com/test.jpg", result[0].coverUrl)
    }

    @Test
    fun `search parses ssrItems from NEXT_DATA`() = runTest {
        val result = source.search("test", 1)
        assertEquals(1, result.size)
        assertEquals("/test-series", result[0].url)
    }

    @Test
    fun `full flow parses details, chapters and pages`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("A description.", details.description)
        assertEquals(listOf("Action"), details.genres)
        assertEquals("Some Author", details.author)

        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals(1f, chapters[0].chapterNumber)

        val pages = source.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals(0, pages[0].index)
        assertEquals("https://tx.tvzkg.org/r/p/d1b301a5/6d87849a/01.webp", pages[0].url)
        assertEquals("https://tx.tvzkg.org/r/p/d1b301a5/6d87849a/01.webp", pages[0].imageUrl)
        assertEquals(1, pages[1].index)
        assertEquals("https://rx.qvzra.org/r/p/d1b301a5/6d87849a/02.webp", pages[1].url)
    }

    @Test
    fun `getPageList falls back to legacy initialChapter images string array`() = runTest {
        val pages = source.getPageList(
            SChapter("mangak", "/test-series", "/test-series/chapter-legacy", "Legacy", 0f, 0L)
        )
        assertEquals(2, pages.size)
        assertEquals("https://cdn.example.com/test/1/01.jpg", pages[0].url)
        assertEquals("https://cdn.example.com/test/1/02.jpg", pages[1].url)
    }

    @Test
    fun `getPageList skips blank page entries and returns empty when pages and images are absent`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/test-series/chapter-sparse" -> MockResponse().setBody(
                    nextDataHtml("""{"initialChapter":{"pages":[{"url":"","width":800,"height":1200},{"url":"https://tx.tvzkg.org/r/p/ok.webp","width":800,"height":1200}]}}""")
                )
                "/test-series/chapter-empty" -> MockResponse().setBody(
                    nextDataHtml("""{"initialChapter":{"id":"empty","pages":[]}}""")
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val sparse = source.getPageList(
            SChapter("mangak", "/test-series", "/test-series/chapter-sparse", "Sparse", 1f, 0L)
        )
        assertEquals(1, sparse.size)
        assertEquals(0, sparse[0].index)
        assertEquals("https://tx.tvzkg.org/r/p/ok.webp", sparse[0].url)

        val empty = source.getPageList(
            SChapter("mangak", "/test-series", "/test-series/chapter-empty", "Empty", 2f, 0L)
        )
        assertTrue(empty.isEmpty())
    }

    @Test
    fun `malformed response returns empty list, not an exception`() = runTest {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        server.start()
        val emptySource = MangaKSource(redirectingClient(server))
        assertTrue(emptySource.getPopular(1).isEmpty())
    }
}
