package com.haise.jiyu.source.nextseries

import com.haise.jiyu.source.redirectingClient
import com.haise.jiyu.util.SourceParseException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Fixtury podle živého HTML/RSC na `kaynscans.com` (sdílený engine `NextSeriesSource`
 * pro Kayn Scans, Drake Scans a DivaScans, ověřeno 2026-12-15):
 * - Obálky v `/_next/image?url=%2Fuploads%2Fapi%2F...` místo staré 404 cesty.
 * - Odkazy s `?ref=browse` query parametrem a chapter linky vedle karet.
 */
class NextSeriesSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: NextSeriesSource

    private val seriesHtml = """
        <html><body>
        <div class="card">
          <a href="/series/comic/i-am-the-fated-villain?ref=browse">
            <img alt="I Am the Fated Villain" src="/_next/image?url=%2Fuploads%2Fapi%2F8cd04b5e.webp&amp;w=256&amp;q=75"/>
          </a>
          <a href="/series/comic/i-am-the-fated-villain/chapter/377">Ch 377</a>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head>
        <script type="application/ld+json">{"@type":"ComicSeries","genre":["Action","Fantasy"],"description":"Gu Changge transmigrated."}</script>
        </head><body>
        <h1>I Am the Fated Villain</h1>
        <div><span>Status</span><span>Ongoing</span></div>
        <div><span>Type</span><span>Manhua</span></div>
        <a href="/series/comic/i-am-the-fated-villain/chapter/1">Chapter 1</a>
        <a href="/series/comic/i-am-the-fated-villain/chapter/2">Chapter 2</a>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body>
        <script>self.__next_f.push([1,"{\"pages\":[{\"pageNumber\":2,\"imageUrl\":\"/uploads/series/i-am-the-fated-villain/0001/p-2.webp\"},{\"pageNumber\":1,\"imageUrl\":\"/uploads/series/i-am-the-fated-villain/0001/p-1.webp\"}]}"])</script>
        </body></html>
    """.trimIndent()

    // Zamcena premium early-access kapitola (live tvar z divascans.org 2026-12-23):
    // page objekty s isRedacted=true a prazdnym imageUrl.
    private val redactedChapterHtml = """
        <html><body>
        <script>self.__next_f.push([1,"{\"pages\":[{\"pageNumber\":1,\"kind\":\"CONTENT\",\"isRedacted\":true,\"imageUrl\":\"\",\"width\":800},{\"pageNumber\":2,\"kind\":\"CONTENT\",\"isRedacted\":true,\"imageUrl\":\"\",\"width\":800}]}"])</script>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/series?page=") || path.startsWith("/series?search=") ->
                        MockResponse().setBody(seriesHtml)
                    path == "/series/comic/i-am-the-fated-villain" ->
                        MockResponse().setBody(detailHtml)
                    path == "/series/comic/i-am-the-fated-villain/chapter/1" ->
                        MockResponse().setBody(chapterHtml)
                    path == "/series/comic/i-am-the-fated-villain/chapter/2" ->
                        MockResponse().setBody(redactedChapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = NextSeriesSource(
            id = "kaynscans",
            name = "Kayn Scans",
            baseUrl = "https://kaynscans.com",
            client = redirectingClient(server),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular strips ref query param and decodes next image cover URL`() = runTest {
        val list = source.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("I Am the Fated Villain", list[0].title)
        assertEquals("/series/comic/i-am-the-fated-villain", list[0].url)
        assertEquals("https://kaynscans.com/uploads/api/8cd04b5e.webp", list[0].coverUrl)
    }

    @Test
    fun `search returns matching items and getMangaDetails parses RSC genres and status`() = runTest {
        val found = source.search("villain", 1)
        assertEquals(1, found.size)

        val details = source.getMangaDetails(found[0])
        assertEquals("Gu Changge transmigrated.", details.description)
        assertEquals(listOf("Action", "Fantasy"), details.genres)
        assertEquals("ongoing", details.status)
        assertEquals("MANHUA", details.contentType)
    }

    @Test
    fun `getChapterList sorts descending and getPageList sorts RSC pages by pageNumber`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals("Chapter 2", chapters[0].name)
        assertEquals(1f, chapters[1].chapterNumber)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://kaynscans.com/uploads/series/i-am-the-fated-villain/0001/p-1.webp", pages[0].url)
        assertEquals("https://kaynscans.com/uploads/series/i-am-the-fated-villain/0001/p-2.webp", pages[1].url)
    }

    @Test
    fun `divascans decodes absolute media subdomain URL inside next image wrapper`() = runTest {
        val divaHtml = """
            <html><body>
            <a data-prefetch-policy="intent" href="/series/comic/hashtag?ref=browse">
              <div class="cover-seal">
                <img alt="Hashtag" src="/_next/image?url=https%3A%2F%2Fmedia.divascans.org%2Fapi%2Ff8feecb3b3070ba13f9ca5e0bf1327c0.webp&amp;w=1200&amp;q=75"/>
              </div>
            </a>
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(divaHtml)
        }
        val diva = NextSeriesSource(
            id = "divascans",
            name = "DivaScans",
            baseUrl = "https://divascans.org",
            client = redirectingClient(server),
        )
        val list = diva.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("Hashtag", list[0].title)
        assertEquals("https://media.divascans.org/api/f8feecb3b3070ba13f9ca5e0bf1327c0.webp", list[0].coverUrl)
    }

    @Test
    fun `fully redacted premium chapter reports locked instead of payload drift`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val locked = chapters.first { it.chapterNumber == 2f }
        val ex = assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPageList(locked) }
        }
        assertTrue(ex.message.orEmpty().contains("early-access"))
    }

    @Test
    fun `empty catalog throws SourceParseException and HTTP 500 throws IOException`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPopular(1) }
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500)
        }
        assertThrows(IOException::class.java) {
            runBlocking { source.getPopular(1) }
        }
    }
}
