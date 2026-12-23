package com.haise.jiyu.source.ranobescom

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RanobesComSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: RanobesComSource

    private val listHtml = """
        <html><body>
        <article class="block story shortstory">
            <div class="short-cont"><h2 class="title"><a href="https://x.test/ranobe/659867-test.html">Тест</a></h2>
            <a href="https://x.test/ranobe/659867-test.html" class="poster">
                <figure class="cover" style="background-image: url(https://x.test/cover.jpg);"></figure></a></div>
        </article>
        </body></html>
    """.trimIndent()

    private val genresHtml = """
        <html><body>
        <a href="/tags/genre/%D0%91%D0%BE%D0%B5%D0%B2%D1%8B%D0%B5%20%D0%B8%D1%81%D0%BA%D1%83%D1%81%D1%81%D1%82%D0%B2%D0%B0/">Боевые искусства</a>
        <a href="/tags/genre/%D0%94%D1%80%D0%B0%D0%BC%D0%B0/">Драма</a>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body><div class="r-fullstory">
            <h1 class="title">Тест</h1>
            <div class="moreless">Описание ранобэ.</div>
            <a href="/tags/status-trs/Completed/">Completed</a>
            <a href="/chapters/659867/">Оглавление</a>
        </div></body></html>
    """.trimIndent()

    private val chaptersPage1Html = """
        <html><body>
        <script>window.__DATA__ = {"book_id":659867,"pages_count":2,"chapters":[
            {"id":"665802","title":"Глава 74.2","date":"2026-12-11 21:23:53","link":"https://x.test/test-659867/665802.html"},
            {"id":"665800","title":"Глава 74.1","date":"2026-12-10 18:00:00","link":"https://x.test/test-659867/665800.html"}
        ]};</script>
        </body></html>
    """.trimIndent()

    private val chaptersPage2Html = """
        <html><body>
        <script>window.__DATA__ = {"book_id":659867,"pages_count":2,"chapters":[
            {"id":"659133","title":"Том 1. Глава 1","date":"2026-12-01 12:00:00","link":"https://x.test/test-659867/659133.html"}
        ]};</script>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body><div id="arrticle"><p>Текст главы здесь.</p></div></body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/ranobe/" -> MockResponse().setBody(listHtml)
                    path == "/tags/genre/" -> MockResponse().setBody(genresHtml)
                    path.startsWith("/tags/genre/") -> MockResponse().setBody(listHtml)
                    path == "/index.php?do=search" || path == "/index.php" -> MockResponse().setBody(listHtml)
                    path == "/ranobe/659867-test.html" -> MockResponse().setBody(detailHtml)
                    path == "/chapters/659867/" -> MockResponse().setBody(chaptersPage1Html)
                    path == "/chapters/659867/page/2/" -> MockResponse().setBody(chaptersPage2Html)
                    path.startsWith("/test-659867/") -> MockResponse().setBody(chapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = RanobesComSource(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient(),
        )
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `archive parses story cards with background-image cover`() = runTest {
        val r = source.getPopular(1)
        assertEquals(1, r.size)
        assertEquals("Тест", r[0].title)
        assertEquals("https://x.test/ranobe/659867-test.html", r[0].url)
        assertEquals("https://x.test/cover.jpg", r[0].coverUrl)
    }

    @Test
    fun `genres discovered from tags catalog and filtered via tags path`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(2, tags.size)
        assertTrue(tags.any { it.id == "Драма" })
        val r = source.getPopular(1, MangaFilter(genres = listOf("Драма")))
        assertEquals(1, r.size)
        val paths = listOf(server.takeRequest().path.orEmpty(), server.takeRequest().path.orEmpty())
        assertTrue(paths.any { it.startsWith("/tags/genre/") && it != "/tags/genre/" })
    }

    @Test
    fun `chapters parsed from paginated window __DATA__ by numeric book id`() = runTest {
        val chapters = source.getChapterList(SManga("ext:ranobescom", "/ranobe/659867-test.html", "T", null))
        assertEquals(3, chapters.size)
        assertEquals("Глава 74.2", chapters[0].name)
        assertEquals(74.2f, chapters[0].chapterNumber)
        assertEquals("https://x.test/test-659867/665802.html", chapters[0].url)
        assertEquals("Том 1. Глава 1", chapters[2].name)
        assertEquals(1f, chapters[2].chapterNumber)
    }

    @Test
    fun `mid-pagination failure keeps already collected chapters`() = runTest {
        // Burst anti-bot brana (429/5xx) uprostred strankovani nesmi zahodit
        // kapitoly z uspesnych stranek - drive cely titul vypadal jako bez kapitol.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/chapters/659867/" -> MockResponse().setBody(chaptersPage1Html)
                    path == "/chapters/659867/page/2/" -> MockResponse().setResponseCode(429)
                    path == "/ranobe/659867-test.html" -> MockResponse().setBody(detailHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val chapters = source.getChapterList(SManga("ext:ranobescom", "/ranobe/659867-test.html", "T", null))
        assertEquals(2, chapters.size)
        assertEquals("Глава 74.2", chapters[0].name)
    }

    @Test
    fun `page text from arrticle`() = runTest {
        val pages = source.getPageList(
            SChapter("ext:ranobescom", "/ranobe/659867-test.html", "/test-659867/659133.html", "Г1", 1f, 0L)
        )
        assertEquals("novel://text", pages[0].imageUrl)
        assertTrue(pages[0].url.contains("Текст главы здесь."))
    }
}
