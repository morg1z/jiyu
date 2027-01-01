package com.haise.jiyu.source.mangafire

import com.haise.jiyu.source.redirectingClient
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

/**
 * Základní smoke testy parsování API v2 (`/api/v2/`) v [MangaFireSource].
 * Detailní testy v2 podepisování, AES-GCM/deflate-raw dešifrování a `token_expired`
 * obnovy jsou v [MangaFireV2Test].
 */
class MangaFireSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: MangaFireSource

    private val listJson = """
        {
          "data": [
            {
              "id": "abc",
              "title": "Black Clover",
              "url": "/title/abc-black-clover",
              "type": "manga",
              "status": "releasing",
              "poster": {"large": "https://s.mfcdn.nl/images/poster/bc.webp"}
            }
          ],
          "meta": {"page": 1, "limit": 30, "has_more": false}
        }
    """.trimIndent()

    private val detailJson = """
        {
          "data": {
            "id": "abc",
            "title": "Black Clover",
            "poster": {"large": "https://s.mfcdn.nl/images/poster/bc.webp"},
            "synopsis_html": "A <b>farm boy</b> dreams big.",
            "genres": [{"id": 1, "name": "Action"}],
            "authors": [{"id": 2, "name": "Tabata Yuki"}]
          }
        }
    """.trimIndent()

    private val chaptersJson = """
        {
          "data": [
            {
              "id": "9k9abc",
              "number": 1,
              "name": "",
              "language": "en",
              "type": "official",
              "created_at": 1750000000
            }
          ],
          "meta": {"page": 1, "limit": 200, "has_more": false, "last_page": 1}
        }
    """.trimIndent()

    private val pagesJson = """
        {
          "data": {
            "pages": {
              "items": [
                {"url": "https://k99.mfcdn1.xyz/mf/bc/1/01.jpg", "width": 800, "height": 1200}
              ]
            }
          }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v2/titles/abc/chapters") -> MockResponse().setBody(chaptersJson)
                    path.startsWith("/api/v2/titles/abc") -> MockResponse().setBody(detailJson)
                    path.startsWith("/api/v2/titles") -> MockResponse().setBody(listJson)
                    path.startsWith("/api/v2/chapters/9k9abc") -> MockResponse().setBody(pagesJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = MangaFireSource(redirectingClient(server), MangaFireKeyHarvester.UNAVAILABLE)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses title and cover`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Black Clover", result[0].title)
        assertEquals("https://s.mfcdn.nl/images/poster/bc.webp", result[0].coverUrl)
        assertEquals("/title/abc-black-clover", result[0].url)
    }

    @Test
    fun `getMangaDetails parses genres, author and plain-text synopsis`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals(listOf("Action"), details.genres)
        assertEquals("Tabata Yuki", details.author)
        assertEquals("A farm boy dreams big.", details.description)
    }

    @Test
    fun `getChapterList parses chapter number and string id`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals(1f, chapters[0].chapterNumber)
        assertEquals("9k9abc", chapters[0].url)
    }

    @Test
    fun `getPageList parses page urls from chapters API`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters[0])
        assertEquals(1, pages.size)
        assertEquals("https://k99.mfcdn1.xyz/mf/bc/1/01.jpg", pages[0].url)
    }

    @Test
    fun `malformed response throws instead of silently returning empty`() {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        server.start()
        val emptySource = MangaFireSource(redirectingClient(server), MangaFireKeyHarvester.UNAVAILABLE)
        assertThrows(org.json.JSONException::class.java) {
            runBlocking { emptySource.getPopular(1) }
        }
    }
}
