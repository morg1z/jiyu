package com.haise.jiyu.source.asurascans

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
 * Asura Scans bezi pres interni JSON API (api.asurascans.com) - fixtury kopiruji
 * realne tvary overene zive 2026-12-12: listing {"data":[{slug,title,cover,public_url}]},
 * detail {"series":{...}}, kapitoly {"data":[{number,published_at}]},
 * stranky {"data":{"chapter":{"pages":[{url}]}}} (chapter je zanoreny pod data!).
 */
class AsuraScansSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: AsuraScansSource

    private val listJson = """
        {"data":[{"id":1,"slug":"test-series","title":"Test Series","cover":"https://cdn.example.com/test.jpg","public_url":"/comics/test-series-abc123"}],"meta":{"total":1,"per_page":20}}
    """.trimIndent()

    private val detailJson = """
        {"series":{"id":1,"slug":"test-series","title":"Test Series","description":"A description.","cover":"https://cdn.example.com/test.jpg","status":"ongoing","type":"manhwa","author":"Author X","artist":"Artist Y","genres":[{"id":1,"name":"Action","slug":"action"}],"public_url":"/comics/test-series-abc123"}}
    """.trimIndent()

    private val chaptersJson = """
        {"data":[{"id":10,"number":1,"slug":"chapter-1","page_count":3,"published_at":"2026-12-01T10:00:00.000000Z"}]}
    """.trimIndent()

    private val pagesJson = """
        {"data":{"access_gate":"","chapter":{"id":10,"number":1,"pages":[{"url":"https://cdn.example.com/test/1/01.jpg","width":800,"height":1200}]}}}
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/series?") -> MockResponse().setBody(listJson)
                    path == "/api/series/test-series-abc123/chapters/1" -> MockResponse().setBody(pagesJson)
                    path == "/api/series/test-series-abc123/chapters" -> MockResponse().setBody(chaptersJson)
                    path == "/api/series/test-series-abc123" -> MockResponse().setBody(detailJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = AsuraScansSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses api series title cover and public url`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Test Series", result[0].title)
        assertEquals("https://cdn.example.com/test.jpg", result[0].coverUrl)
        assertEquals("/comics/test-series-abc123", result[0].url)
    }

    @Test
    fun `full flow parses details, chapters and pages`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("A description.", details.description)
        assertEquals(listOf("Action"), details.genres)
        assertEquals("MANHWA", details.contentType)
        assertEquals("ongoing", details.status)
        assertEquals("Author X", details.author)

        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals(1f, chapters[0].chapterNumber)
        assertEquals("/comics/test-series-abc123/chapter/1", chapters[0].url)
        assertTrue(chapters[0].dateUpload > 0L)

        val pages = source.getPageList(chapters[0])
        assertEquals(1, pages.size)
        assertEquals("https://cdn.example.com/test/1/01.jpg", pages[0].url)
    }

    @Test
    fun `legacy library url formats still resolve through slug extraction`() = runTest {
        // stare tvary z asuracomic.net ery ("/series/{slug}") i bez hash pripony -
        // API slug je tolerantni, ale extractor musi predat spravnou cast cesty.
        val legacy = com.haise.jiyu.source.SManga(
            sourceId = "asurascans", url = "/series/test-series-abc123", title = "Test Series", coverUrl = null,
        )
        val chapters = source.getChapterList(legacy)
        assertEquals(1, chapters.size)
    }

    @Test
    fun `malformed JSON throws instead of silently returning empty`() {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        server.start()
        val emptySource = AsuraScansSource(redirectingClient(server))
        assertThrows(org.json.JSONException::class.java) {
            runBlocking { emptySource.getPopular(1) }
        }
    }
}
