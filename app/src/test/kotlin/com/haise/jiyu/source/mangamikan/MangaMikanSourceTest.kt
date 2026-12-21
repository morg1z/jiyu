package com.haise.jiyu.source.mangamikan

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
 * Fixtury podle živého HTML na `mangamikan.com` (ověřeno 2026-12-15):
 * karty `article.card` (`a.card__cover`, `h3.card__title a`), detail (`h1`,
 * `.book__alt`, `.book__credit`, `nav[aria-label=Genres] a.chip`, `.clamp`),
 * kapitoly `li[data-chapter-row]` s `time[datetime]`, stránky `img[data-page]`.
 */
class MangaMikanSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: MangaMikanSource

    private val browseHtml = """
        <html><body>
        <select name="genre">
          <option value="">Every genre</option>
          <option value="comedy">Comedy</option>
          <option value="romance">Romance</option>
        </select>
        <div class="grid" data-view-target>
          <article class="card">
            <a class="card__cover" href="https://mangamikan.com/title/test-series">
              <img src="/uploads/covers/1.jpg" alt="Test Series">
            </a>
            <div class="card__body">
              <h3 class="card__title"><a href="https://mangamikan.com/title/test-series">Test Series</a></h3>
            </div>
          </article>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <h1>Test Series</h1>
        <p class="book__alt">Alt Title JP</p>
        <p class="book__credit">Ongoing · By Mikami Saka · 2021</p>
        <nav class="chips" aria-label="Genres">
          <a class="chip" href="https://mangamikan.com/genre/comedy">Comedy</a>
          <a class="chip" href="https://mangamikan.com/genre/romance">Romance</a>
        </nav>
        <div class="clamp" data-clamp><p>Two neighboring high schools.</p></div>
        <ul>
          <li data-chapter-row data-chapter-id="205">
            <a href="https://mangamikan.com/read/205">
              <span class="chapterlist__name">Chapter 205</span>
              <time datetime="2026-10-22T13:42:37+00:00">1 month ago</time>
            </a>
          </li>
          <li data-chapter-row data-chapter-id="1">
            <a href="https://mangamikan.com/read/1">
              <span class="chapterlist__name">Chapter 1</span>
              <time datetime="2025-01-01T00:00:00+00:00">1 year ago</time>
            </a>
          </li>
        </ul>
        </body></html>
    """.trimIndent()

    private val pagesHtml = """
        <html><body>
        <img src="/mangas/1/p0001.webp" alt="Page 1" data-page="1">
        <img src="/mangas/1/p0002.webp" alt="Page 2" data-page="2">
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/browse") -> MockResponse().setBody(browseHtml)
                    path == "/title/test-series" -> MockResponse().setBody(detailHtml)
                    path == "/read/1" -> MockResponse().setBody(pagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = MangaMikanSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular and search parse redesigned article card listing`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Test Series", result[0].title)
        assertEquals("https://mangamikan.com/title/test-series", result[0].url)
        assertEquals("https://mangamikan.com/uploads/covers/1.jpg", result[0].coverUrl)

        val searchRes = source.search("test")
        assertEquals(1, searchRes.size)
    }

    @Test
    fun `getAvailableTags parses select genre options`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("comedy", "romance"), tags.map { it.id })
    }

    @Test
    fun `getMangaDetails parses credit line, alt title, synopsis and genre chips`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("Mikami Saka", details.author)
        assertEquals("ongoing", details.status)
        assertEquals(2021, details.year)
        assertEquals("Two neighboring high schools.", details.description)
        assertEquals(listOf("Comedy", "Romance"), details.genres)
        assertEquals(listOf("Alt Title JP"), details.alternateTitles)
    }

    @Test
    fun `getChapterList parses li data-chapter-row with ISO datetime`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(205f, chapters[0].chapterNumber)
        assertTrue(chapters[0].dateUpload > 0L)
        assertEquals(1f, chapters[1].chapterNumber)
    }

    @Test
    fun `getPageList reads data-page image URLs`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://mangamikan.com/mangas/1/p0001.webp", pages[0].url)
        assertEquals("https://mangamikan.com/mangas/1/p0002.webp", pages[1].url)
    }

    @Test
    fun `broken HTML throws SourceParseException and HTTP 500 throws IOException`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("not html")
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
