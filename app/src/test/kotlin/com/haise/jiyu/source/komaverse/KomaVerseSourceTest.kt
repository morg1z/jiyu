package com.haise.jiyu.source.komaverse

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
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
 * Fixtury podle živého KomaVerse JSON API na `kumapoi.cc` (ověřeno 2026-12-15
 * po přesunu `kombatch.cc` → `kumapoi.cc`).
 */
class KomaVerseSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: KomaVerseSource
    private val paths = mutableListOf<String>()

    private val bootstrapJson = """
        {"cache_version":1,"genres":[{"name":"Action","count":155},{"name":"Romance","count":1935}]}
    """.trimIndent()

    private val latestJson = """
        {
          "items": [
            {
              "id": 5071,
              "slug": "test-series",
              "title": "Test Series",
              "cover_image": "/uploads/covers/test-series.jpg",
              "status": "Completed",
              "type": "Manhwa",
              "genres": "Action,Romance"
            }
          ],
          "total": 1,
          "totalPages": 1
        }
    """.trimIndent()

    private val seriesJson = """
        {
          "series": {
            "id": 5071,
            "slug": "test-series",
            "title": "Test Series",
            "alt_title": "Alt One / Alt Two",
            "cover_image": "/uploads/covers/test-series.jpg",
            "status": "Completed",
            "type": "Manhwa",
            "author": "Ikumo Taisuke",
            "artist": "-",
            "genres": "Action,Romance",
            "synopsis": "A sample synopsis.",
            "rating": 8.8
          },
          "chapters": [
            {
              "id": 71747,
              "chapter_number": "5 End",
              "title": "Test Series Chapter 5",
              "slug": "test-series-chapter-5-end",
              "published_at": "2026-12-15T09:00:52.939Z"
            },
            {
              "id": 71734,
              "chapter_number": "4",
              "title": "Test Series Chapter 4",
              "slug": "test-series-chapter-4",
              "published_at": "2026-12-14T09:00:52.034Z"
            }
          ]
        }
    """.trimIndent()

    private val readJson = """
        {
          "series": {"id": 5071, "slug": "test-series", "title": "Test Series"},
          "chapter": {
            "id": 71747,
            "chapter_number": "5 End",
            "images": [
              "https://cdn.example.com/01.jpg",
              "/uploads/pages/02.jpg"
            ]
          }
        }
    """.trimIndent()

    @Before
    fun setUp() {
        paths.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths += path
                return when {
                    path == "/api/bootstrap" -> MockResponse().setBody(bootstrapJson)
                    path.startsWith("/api/latest") -> MockResponse().setBody(latestJson)
                    path == "/api/series/test-series" -> MockResponse().setBody(seriesJson)
                    path == "/api/read/test-series/5%20End" -> MockResponse().setBody(readJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = KomaVerseSource(
            id = "ext:kombatch",
            name = "KomBatch (Kumapoi)",
            baseUrl = "https://kumapoi.cc",
            client = redirectingClient(server),
            languageOverride = "id",
            isAdultOverride = true,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular and search parse KomaVerse latest API and pass filter params`() = runTest {
        val list = source.getPopular(1, MangaFilter(genres = listOf("Action"), status = "completed", comicTypes = listOf("Manhwa")))
        assertEquals(1, list.size)
        assertEquals("Test Series", list[0].title)
        assertEquals("/series/test-series", list[0].url)
        assertEquals("https://kumapoi.cc/uploads/covers/test-series.jpg", list[0].coverUrl)
        assertEquals("MANHWA", list[0].contentType)
        assertTrue(paths.last().contains("genre=Action"))
        assertTrue(paths.last().contains("status=Completed"))
        assertTrue(paths.last().contains("type=Manhwa"))

        val searchRes = source.search("test", 1)
        assertEquals(1, searchRes.size)
        assertTrue(paths.last().contains("q=test"))
    }

    @Test
    fun `getAvailableTags parses bootstrap genres`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("Action", "Romance"), tags.map { it.id })
    }

    @Test
    fun `getMangaDetails supports legacy kombatch URLs and parses metadata`() = runTest {
        val legacy = SManga(sourceId = "ext:kombatch", url = "https://kombatch.cc/manga/test-series/", title = "Old", coverUrl = null)
        val details = source.getMangaDetails(legacy)
        assertEquals("Test Series", details.title)
        assertEquals("Ikumo Taisuke", details.author)
        assertEquals(null, details.artist)
        assertEquals("completed", details.status)
        assertEquals("A sample synopsis.", details.description)
        assertEquals(listOf("Action", "Romance"), details.genres)
        assertEquals(listOf("Alt One", "Alt Two"), details.alternateTitles)
        assertEquals(8.8, details.rating!!, 0.01)
    }

    @Test
    fun `getChapterList and getPageList handle spaced chapter numbers like 5 End`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(5f, chapters[0].chapterNumber)
        assertEquals(4f, chapters[1].chapterNumber)
        assertTrue(chapters[0].dateUpload > 0L)

        val pages = source.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals("https://cdn.example.com/01.jpg", pages[0].url)
        assertEquals("https://kumapoi.cc/uploads/pages/02.jpg", pages[1].url)
    }

    @Test
    fun `malformed JSON throws SourceParseException and HTTP 500 throws IOException`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html>not json</html>")
        }
        assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPopular(1) }
        }
        assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPageList(SChapter("ext:kombatch", "/series/test-series", "/read/test-series/5 End", "Ch 5", 5f, 0L)) }
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500)
        }
        assertThrows(IOException::class.java) {
            runBlocking { source.getPopular(1) }
        }
    }
}
