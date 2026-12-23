package com.haise.jiyu.source.comizy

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

class ComizySourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ComizySource

    private fun nextDataPage(pagePropsJson: String) = """
        <html><body><script id="__NEXT_DATA__" type="application/json">
        {"props":{"pageProps":$pagePropsJson},"page":"/","query":{},"buildId":"x"}
        </script></body></html>
    """.trimIndent()

    private val latestHtml = nextDataPage(
        """{"items":[{"id":"abc123","url":"/test-manga","name":"Test Manga","cover":"https://cdn.example.com/cover.webp"}]}"""
    )

    private val searchHtml = nextDataPage(
        """{"ssrItems":[{"id":"abc123","url":"/test-manga","name":"Test Manga","cover":"https://cdn.example.com/cover.webp"}]}"""
    )

    private val detailHtml = nextDataPage(
        """{"initialManga":{"name":"Test Manga","summary":"A test summary.","status":"Ongoing","cover":"https://cdn.example.com/cover.webp","genres":[{"name":"Action"},{"name":"Romance"}],"chapters":[{"id":"c1","name":"Chapter 1","url":"/test-manga/chapter-1","number":1,"updatedAt":"2026-05-01T00:00:00.000Z"}]}}"""
    )

    // Live 2026-12-23 structure: initialChapter.pages is an array of {url, width, height} objects
    // (migrated from the legacy initialChapter.images string array).
    private val chapterHtml = nextDataPage(
        """{"initialChapter":{"id":"qObR2e1O","url":"/test-manga/chapter-1","name":"Chapter 1","pages":[{"url":"https://dx.cmzcdnb.site/e/page1.webp","width":1280,"height":560},{"url":"https://ex.cmzcdna.site/e/page2.webp","width":1280,"height":2399}]}}"""
    )

    private val legacyChapterHtml = nextDataPage(
        """{"initialChapter":{"images":["https://cdn.example.com/1/01.webp","https://cdn.example.com/1/02.webp"]}}"""
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/latest") -> MockResponse().setBody(latestHtml)
                    path.startsWith("/popular") -> MockResponse().setBody(latestHtml)
                    path.startsWith("/search") -> MockResponse().setBody(searchHtml)
                    path == "/test-manga" -> MockResponse().setBody(detailHtml)
                    path == "/test-manga/chapter-1" -> MockResponse().setBody(chapterHtml)
                    path == "/test-manga/chapter-legacy" -> MockResponse().setBody(legacyChapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = ComizySource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses items from NEXT_DATA JSON`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Test Manga", result[0].title)
        assertEquals("https://cdn.example.com/cover.webp", result[0].coverUrl)
        assertEquals("https://comizy.io/test-manga", result[0].url)
        assertEquals("MANHWA", result[0].contentType)
    }

    @Test
    fun `search parses ssrItems from NEXT_DATA JSON`() = runTest {
        val result = source.search("test", 1)
        assertEquals(1, result.size)
        assertEquals("Test Manga", result[0].title)
    }

    @Test
    fun `getMangaDetails parses summary, status and genres`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("A test summary.", details.description)
        assertEquals("Ongoing", details.status)
        assertEquals(listOf("Action", "Romance"), details.genres)
        assertEquals("MANHWA", details.contentType)
    }

    @Test
    fun `getChapterList and getPageList parse initialManga chapters and initialChapter pages`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals(1f, chapters[0].chapterNumber)
        assertEquals("https://comizy.io/test-manga/chapter-1", chapters[0].url)

        val pages = source.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals(0, pages[0].index)
        assertEquals("https://dx.cmzcdnb.site/e/page1.webp", pages[0].url)
        assertEquals("https://dx.cmzcdnb.site/e/page1.webp", pages[0].imageUrl)
        assertEquals(1, pages[1].index)
        assertEquals("https://ex.cmzcdna.site/e/page2.webp", pages[1].url)
    }

    @Test
    fun `getPageList falls back to legacy initialChapter images string array`() = runTest {
        val chapter = SChapter("comizy", "https://comizy.io/test-manga", "https://comizy.io/test-manga/chapter-legacy", "Chapter 0", 0f, 0L)
        val pages = source.getPageList(chapter)
        assertEquals(2, pages.size)
        assertEquals("https://cdn.example.com/1/01.webp", pages[0].url)
        assertEquals("https://cdn.example.com/1/02.webp", pages[1].url)
    }

    @Test
    fun `getPageList skips blank page entries and returns empty when pages and images are absent`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/test-manga/chapter-sparse" -> MockResponse().setBody(
                    nextDataPage("""{"initialChapter":{"pages":[{"url":"","width":800,"height":1200},{"url":"https://dx.cmzcdnb.site/e/ok.webp","width":800,"height":1200}]}}""")
                )
                "/test-manga/chapter-empty" -> MockResponse().setBody(
                    nextDataPage("""{"initialChapter":{"id":"empty","pages":[]}}""")
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val sparsePages = source.getPageList(
            SChapter("comizy", "https://comizy.io/test-manga", "/test-manga/chapter-sparse", "Sparse", 1f, 0L)
        )
        assertEquals(1, sparsePages.size)
        assertEquals(0, sparsePages[0].index)
        assertEquals("https://dx.cmzcdnb.site/e/ok.webp", sparsePages[0].url)

        val emptyPages = source.getPageList(
            SChapter("comizy", "https://comizy.io/test-manga", "/test-manga/chapter-empty", "Empty", 2f, 0L)
        )
        assertTrue(emptyPages.isEmpty())
    }

    @Test
    fun `malformed HTML returns empty list, not an exception`() = runTest {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        server.start()
        val emptySource = ComizySource(redirectingClient(server))
        assertTrue(emptySource.getPopular(1).isEmpty())
    }
}
