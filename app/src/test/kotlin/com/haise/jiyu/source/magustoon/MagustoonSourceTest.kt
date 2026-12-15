package com.haise.jiyu.source.magustoon

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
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
 * Fixtury podle živého REST API `api.magustoon.org/api/v1` (ověřeno 2026-12-15):
 * `/api/v1/series`, `/api/v1/series/genres`, `/api/v1/series/search?q=...`,
 * `/api/v1/series/{slug}`, `/api/v1/series/{slug}/chapters`, `/api/v1/series/{slug}/chapters/{chapterSlug}`.
 */
class MagustoonSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: MagustoonSource
    private val paths = mutableListOf<String>()

    private val seriesListJson = """
        {"data":[{"id":204,"slug":"the-count-s-secret-maid","title":"The Count’s Secret Maid","cover":"https://media.magustoon.org/upload/cover.jpg","type":"MANHWA","status":"ONGOING"}]}
    """.trimIndent()

    private val genresJson = """[{"id":1,"name":"Action","slug":"action"},{"id":6,"name":"Drama","slug":"drama"}]"""

    private val detailJson = """
        {
          "id": 204,
          "slug": "the-count-s-secret-maid",
          "title": "The Count’s Secret Maid",
          "alternativeTitles": "Alt One\nAlt Two",
          "description": "A secret maid story.",
          "author": "Author A",
          "artist": "Artist B",
          "cover": "https://media.magustoon.org/upload/cover.jpg",
          "type": "MANHWA",
          "status": "ONGOING",
          "genres": [{"id":6,"name":"Drama"}],
          "stats": {"averageRating": 4.55}
        }
    """.trimIndent()

    private val chaptersPage1 = """
        {"data":[{"id":52253,"slug":"chapter-2","number":2,"title":"Reveal","isFree":false,"price":100,"createdAt":"2026-12-15T02:57:14.716Z"}],"totalItems":2,"totalPages":2,"current":1,"next":2}
    """.trimIndent()

    private val chaptersPage2 = """
        {"data":[{"id":43714,"slug":"chapter-1","number":1,"title":null,"isFree":true,"price":0,"createdAt":"2026-12-01T02:57:14.716Z"}],"totalItems":2,"totalPages":2,"current":2,"next":null}
    """.trimIndent()

    private val freeChapterJson = """
        {
          "id": 43714,
          "slug": "chapter-1",
          "number": 1,
          "isFree": true,
          "requiresPurchase": false,
          "images": [
            {"url": "https://media.magustoon.org/upload/p2.webp", "order": 1},
            {"url": "https://media.magustoon.org/upload/p1.webp", "order": 0}
          ]
        }
    """.trimIndent()

    private val lockedChapterJson = """
        {"id":52253,"slug":"chapter-2","number":2,"isFree":false,"price":100,"requiresPurchase":true,"images":[]}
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
                    path == "/api/v1/series/genres" -> MockResponse().setBody(genresJson)
                    path.startsWith("/api/v1/series/search?") -> MockResponse().setBody(seriesListJson)
                    path == "/api/v1/series/the-count-s-secret-maid" -> MockResponse().setBody(detailJson)
                    path == "/api/v1/series/the-count-s-secret-maid/chapters?page=1&perPage=100" -> MockResponse().setBody(chaptersPage1)
                    path == "/api/v1/series/the-count-s-secret-maid/chapters?page=2&perPage=100" -> MockResponse().setBody(chaptersPage2)
                    path == "/api/v1/series/the-count-s-secret-maid/chapters/chapter-1" -> MockResponse().setBody(freeChapterJson)
                    path == "/api/v1/series/the-count-s-secret-maid/chapters/chapter-2" -> MockResponse().setBody(lockedChapterJson)
                    path.startsWith("/api/v1/series?") -> MockResponse().setBody(seriesListJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = MagustoonSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular maps sorts and genre filter to API v1 series endpoint`() = runTest {
        val list = source.getPopular(1, MangaFilter(sortBy = "popular", genres = listOf("drama")))
        assertEquals(1, list.size)
        assertEquals("The Count’s Secret Maid", list[0].title)
        assertEquals("/series/the-count-s-secret-maid", list[0].url)
        assertTrue(paths.last().contains("sort=popular"))
        assertTrue(paths.last().contains("genre=drama"))

        source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertTrue(paths.last().contains("sort=latest"))
        source.getPopular(1, MangaFilter(sortBy = "title"))
        assertTrue(paths.last().contains("sort=alphabetical"))
    }

    @Test
    fun `search calls series search endpoint and getAvailableTags reads genres`() = runTest {
        val found = source.search("maid", 1)
        assertEquals(1, found.size)
        assertTrue(paths.last().startsWith("/api/v1/series/search?q=maid"))

        val tags = source.getAvailableTags()
        assertEquals(listOf("action", "drama"), tags.map { it.id })
    }

    @Test
    fun `getMangaDetails parses author, artist, genres, alt titles and rating`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("A secret maid story.", details.description)
        assertEquals("Author A", details.author)
        assertEquals("Artist B", details.artist)
        assertEquals(listOf("Drama"), details.genres)
        assertEquals(listOf("Alt One", "Alt Two"), details.alternateTitles)
        assertEquals(4.55, details.rating!!, 0.01)
    }

    @Test
    fun `getChapterList paginates chapters API and getPageList sorts by order`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals("Chapter 2: Reveal", chapters[0].name)
        assertEquals(1f, chapters[1].chapterNumber)
        assertEquals("Chapter 1", chapters[1].name)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://media.magustoon.org/upload/p1.webp", pages[0].url)
        assertEquals("https://media.magustoon.org/upload/p2.webp", pages[1].url)
    }

    @Test
    fun `locked chapter throws SourceParseException and HTTP 500 throws IOException`() {
        val locked = SChapter("magustoon", "/series/the-count-s-secret-maid", "/series/the-count-s-secret-maid/chapter-2", "Ch 2", 2f, 0L)
        assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPageList(locked) }
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500)
        }
        assertThrows(IOException::class.java) {
            runBlocking { source.getPopular(1) }
        }
    }
}
