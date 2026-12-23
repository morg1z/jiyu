package com.haise.jiyu.source.vortexscans

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.redirectingClient
import com.haise.jiyu.util.SourceParseException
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

class VortexScansSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: VortexScansSource

    private val queryPopularJson = """
        {
          "posts": [
            {
              "id": 874,
              "slug": "lookismbig-deal",
              "postTitle": "Lookism:Big Deal",
              "featuredImage": "https://storage.vortexscans.org/upload/series/featured/4/cover.jpg",
              "seriesType": "MANHWA",
              "seriesStatus": "ONGOING",
              "isNovel": false
            },
            {
              "id": 900,
              "slug": "sword-clan-novel",
              "postTitle": "Sword Clan Novel",
              "featuredImage": "https://storage.vortexscans.org/upload/series/featured/4/novel.jpg",
              "seriesType": "MANHWA",
              "seriesStatus": "ONGOING",
              "isNovel": true
            }
          ]
        }
    """.trimIndent()

    private val genresJson = """
        [
          {"id": 1, "name": "Action"},
          {"id": 9, "name": "Horror"}
        ]
    """.trimIndent()

    private val postJson = """
        {
          "totalChapterCount": 2,
          "post": {
            "id": 874,
            "slug": "lookismbig-deal",
            "postTitle": "Lookism:Big Deal",
            "postContent": "<p>The story of the &lt;Lookism&gt; spin-off.</p>",
            "featuredImage": "https://storage.vortexscans.org/upload/series/featured/4/cover.jpg",
            "author": "PTJ",
            "artist": "Studio",
            "seriesType": "MANHWA",
            "seriesStatus": "ONGOING",
            "alternativeTitles": "Big Deal, Lookism Spin-Off",
            "genres": [{"id": 1, "name": "Action"}],
            "chapters": []
          }
        }
    """.trimIndent()

    private val chaptersJson = """
        {
          "post": {
            "chapters": [
              {"id": 61572, "slug": "chapter-2", "number": 2, "title": "Clash", "createdAt": "2026-12-15T13:52:56.117Z"},
              {"id": 61564, "slug": "chapter-1", "number": 1, "title": "", "createdAt": "2026-12-15T13:22:42.104Z"}
            ]
          }
        }
    """.trimIndent()

    // Server-renderovane HTML ctecky (live tvar 2026-12-23 po tokenizaci /api/chapter):
    // img tagy v ctenarskem poradi, duplicity v JS payloadu se ignoruji.
    private val chapterPagesHtml = """
        <html><body>
        <script>var x=[{url:"https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/002.webp",order:1}]</script>
        <img src="https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/001.webp" width="800" alt="Page 1"/>
        <img src="https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/002.webp" width="800" alt="Page 2"/>
        <img src="https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/001.webp" width="800" alt="dupe"/>
        <img src="https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/image_863_9e13be05.webp" width="800" alt="dimhex"/>
        <img src="https://storage.vortexscans.org/upload/series/lookismbig-deal/abc/page-0003.webp" width="800" alt="legacy"/>
        </body></html>
    """.trimIndent()

    private val lockedChapterHtml = """
        <html><body>
        <img src="https://storage.vortexscans.org/upload/series/featured/cm83/a02f7.webp"/>
        <div>Cost to Unlock: <span>5</span> coins</div>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/query") -> MockResponse().setBody(queryPopularJson)
                    path == "/api/genres" -> MockResponse().setBody(genresJson)
                    path.startsWith("/api/post?postSlug=lookismbig-deal") -> MockResponse().setBody(postJson)
                    path.startsWith("/api/chapters?postId=874") -> MockResponse().setBody(chaptersJson)
                    path == "/series/lookismbig-deal/chapter-1" -> MockResponse().setBody(chapterPagesHtml)
                    path == "/series/lookismbig-deal/chapter-99" -> MockResponse().setBody(lockedChapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = VortexScansSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses REST posts, filters out novels and sends orderBy`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Lookism:Big Deal", result[0].title)
        assertEquals("/series/lookismbig-deal", result[0].url)
        assertEquals("MANHWA", result[0].contentType)
        assertEquals("ongoing", result[0].status)
        assertTrue(server.takeRequest().path.orEmpty().contains("orderBy=totalViews"))

        source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertTrue(server.takeRequest().path.orEmpty().contains("orderBy=updatedAt"))
    }

    @Test
    fun `search passes searchTerm and getAvailableTags parses genres JSON`() = runTest {
        val found = source.search("Lookism", 1)
        assertEquals(1, found.size)
        assertTrue(server.takeRequest().path.orEmpty().contains("searchTerm=Lookism"))

        val tags = source.getAvailableTags()
        assertEquals(listOf("1", "9"), tags.map { it.id })
        assertEquals(listOf("Action", "Horror"), tags.map { it.label })
    }

    @Test
    fun `full flow parses details, paginated chapters and ordered pages`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("The story of the <Lookism> spin-off.", details.description)
        assertEquals(listOf("Action"), details.genres)
        assertEquals("PTJ", details.author)
        assertEquals("Studio", details.artist)
        assertEquals(listOf("Big Deal", "Lookism Spin-Off"), details.alternateTitles)

        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals("Chapter 2 - Clash", chapters[0].name)
        assertEquals("/series/lookismbig-deal/chapter-1", chapters[1].url)
        assertTrue(chapters[1].dateUpload > 0)

        val pages = source.getPageList(chapters[1])
        assertEquals(4, pages.size)
        assertEquals("https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/001.webp", pages[0].url)
        assertEquals("https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/002.webp", pages[1].url)
        assertEquals("https://storage.vortexscans.org//upload/series/lookismbig-deal/abc/image_863_9e13be05.webp", pages[2].url)
        assertEquals("https://storage.vortexscans.org/upload/series/lookismbig-deal/abc/page-0003.webp", pages[3].url)
    }

    @Test
    fun `getChapterList fetches multiple chapter pages in parallel and preserves exact order`() = runTest {
        val multiPostJson = """
            {"totalChapterCount": 250, "post": {"id": 999, "slug": "long-series", "chapters": []}}
        """.trimIndent()
        val page0 = """{"post":{"chapters":[{"id":3,"slug":"chapter-300","number":300,"title":"","createdAt":"2026-12-15T00:00:00Z"}]}}"""
        val page1 = """{"post":{"chapters":[{"id":2,"slug":"chapter-200","number":200,"title":"","createdAt":"2026-12-14T00:00:00Z"}]}}"""
        val page2 = """{"post":{"chapters":[{"id":1,"slug":"chapter-100","number":100,"title":"","createdAt":"2026-12-13T00:00:00Z"}]}}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/post?postSlug=long-series") -> MockResponse().setBody(multiPostJson)
                    path.startsWith("/api/chapters?postId=999&skip=0&") -> MockResponse().setBody(page0)
                    path.startsWith("/api/chapters?postId=999&skip=100&") -> MockResponse().setBody(page1)
                    path.startsWith("/api/chapters?postId=999&skip=200&") -> MockResponse().setBody(page2)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val chapters = source.getChapterList(
            com.haise.jiyu.source.SManga("vortexscans", "/series/long-series", "Long Series", null)
        )
        assertEquals(listOf(300f, 200f, 100f), chapters.map { it.chapterNumber })
    }

    @Test(expected = SourceParseException::class)
    fun `locked chapter throws SourceParseException instead of silent empty list`() = runTest {
        val locked = SChapter(
            sourceId = "vortexscans",
            mangaUrl = "/series/lookismbig-deal",
            url = "/series/lookismbig-deal/chapter-99",
            name = "Chapter 99",
            chapterNumber = 99f,
            dateUpload = 0L,
        )
        source.getPageList(locked)
    }
}
