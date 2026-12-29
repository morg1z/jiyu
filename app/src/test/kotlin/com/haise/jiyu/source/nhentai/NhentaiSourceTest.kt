package com.haise.jiyu.source.nhentai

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
 * nhentai v1 API (/api/galleries/..., /api/gallery/{id}) je vyrazena, pouziva
 * se v2 (/api/v2/...) - viz komentar v NhentaiSource.kt. Listing endpointy
 * vraci jen ploche pole (english_title/thumbnail, zadne tag objekty), detail
 * endpoint vraci bohatou strukturu (title objekt, plne tagy, "pages" pole
 * s hotovou cestou k souboru vcetne pripony).
 */
class NhentaiSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: NhentaiSource

    private val listItemJson = """
        {"id": 999, "media_id": "12345", "english_title": "Test Gallery", "japanese_title": "テスト", "thumbnail": "galleries/12345/thumb.webp", "num_pages": 2}
    """.trimIndent()

    // "/galleries" (obecny vypis pouzity pro getPopular) vraci na rozdil od
    // "/galleries/popular" objekt s "result" polem, ne holé pole - overeno zivym
    // volanim API (viz komentar v NhentaiSource.kt).
    private val galleriesListJson = """{ "result": [ $listItemJson ] }"""
    private val searchJson = """{ "result": [ $listItemJson ] }"""
    private val categoryTagsJson = """{ "result": [ {"id":1,"type":"category","name":"manga","slug":"manga","count":100} ] }"""
    private val languageTagsJson = """{ "result": [ {"id":2,"type":"language","name":"english","slug":"english","count":100} ] }"""
    private val tagTagsJson = """{ "result": [ {"id":3,"type":"tag","name":"big breasts","slug":"big-breasts","count":235000} ] }"""

    private val galleryDetailJson = """
        {
          "id": 999,
          "media_id": "12345",
          "num_pages": 2,
          "title": {"english": "Test Gallery", "pretty": "Test", "japanese": "テスト"},
          "cover": {"path": "galleries/12345/cover.webp.webp"},
          "pages": [
            {"number": 1, "path": "galleries/12345/1.webp"},
            {"number": 2, "path": "galleries/12345/2.webp"}
          ],
          "tags": [
            {"type": "artist", "name": "Some Artist"},
            {"type": "tag", "name": "comedy"}
          ]
        }
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v2/tags/category") -> MockResponse().setBody(categoryTagsJson)
                    path.startsWith("/api/v2/tags/language") -> MockResponse().setBody(languageTagsJson)
                    path.startsWith("/api/v2/tags/tag") -> MockResponse().setBody(tagTagsJson)
                    path.startsWith("/api/v2/search") -> MockResponse().setBody(searchJson)
                    path.startsWith("/api/v2/galleries/999") -> MockResponse().setBody(galleryDetailJson)
                    path.startsWith("/api/v2/galleries?") -> MockResponse().setBody(galleriesListJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = NhentaiSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses title and cover from flat list item`() = runTest {
        val result = source.getPopular(1)

        assertEquals(1, result.size)
        assertEquals("Test Gallery", result[0].title)
        assertEquals("/gallery/999", result[0].url)
        assertTrue(result[0].coverUrl!!.endsWith("12345/thumb.webp"))
    }

    @Test
    fun `getPopular uses paginated search popular and latest uses paginated galleries, never fixed top-5`() = runTest {
        assertTrue(source.supportsSortOrder)
        assertTrue(source.availableSorts.containsAll(listOf("popular", "popular_today", "popular_week", "popular_month", "latest")))

        source.getPopular(2, com.haise.jiyu.source.MangaFilter(sortBy = "popular"))
        val popReq = server.takeRequest()
        assertTrue(popReq.path!!.startsWith("/api/v2/search?"))
        assertEquals("*", popReq.requestUrl!!.queryParameter("query"))
        assertEquals("popular", popReq.requestUrl!!.queryParameter("sort"))
        assertEquals("2", popReq.requestUrl!!.queryParameter("page"))
        assertTrue("nesmi volat fixni endpoint bez strankovani", !popReq.path!!.contains("/galleries/popular"))

        source.getPopular(3, com.haise.jiyu.source.MangaFilter(sortBy = "latest"))
        val latestReq = server.takeRequest()
        assertTrue(latestReq.path!!.startsWith("/api/v2/galleries?"))
        assertEquals("3", latestReq.requestUrl!!.queryParameter("page"))
    }

    @Test
    fun `getPopular maps popular_today, popular_week, and popular_month to nhentai v2 sort params`() = runTest {
        val expected = listOf(
            "popular_today" to "popular-today",
            "popular_week" to "popular-week",
            "popular_month" to "popular-month",
        )
        for ((sortBy, apiSort) in expected) {
            source.getPopular(2, com.haise.jiyu.source.MangaFilter(sortBy = sortBy))
            val req = server.takeRequest()
            assertTrue(req.path!!.startsWith("/api/v2/search?"))
            assertEquals("*", req.requestUrl!!.queryParameter("query"))
            assertEquals(apiSort, req.requestUrl!!.queryParameter("sort"))
            assertEquals("2", req.requestUrl!!.queryParameter("page"))
        }
    }

    @Test
    fun `search propagates sortBy parameter to nhentai search API`() = runTest {
        source.search("azur lane", page = 2, filter = com.haise.jiyu.source.MangaFilter(sortBy = "popular_week"))
        val req = server.takeRequest()
        assertEquals("azur lane", req.requestUrl!!.queryParameter("query"))
        assertEquals("popular-week", req.requestUrl!!.queryParameter("sort"))
        assertEquals("2", req.requestUrl!!.queryParameter("page"))
    }

    @Test
    fun `numeric gallery id search resolves gallery directly on page 1 and skips direct lookup on page 2`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v2/galleries/999") -> MockResponse().setBody(galleryDetailJson)
                    path.startsWith("/api/v2/search") -> MockResponse().setBody("""{ "result": [] }""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val page1 = source.search("#999", page = 1)
        assertEquals(1, page1.size)
        assertEquals("/gallery/999", page1[0].url)
        assertEquals("Test Gallery", page1[0].title)
        assertTrue(page1[0].coverUrl!!.endsWith("12345/cover.webp.webp"))

        val page2 = source.search("#999", page = 2)
        assertTrue("page 2 must not repeat direct gallery lookup", page2.isEmpty())
    }

    @Test
    fun `getMangaDetails resolves artist, genres and description from full tag objects`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)

        assertEquals("Some Artist", details.author)
        assertEquals(listOf("comedy"), details.genres)
        assertTrue(details.description!!.contains("Pages: 2"))
    }

    @Test
    fun `getPageList builds one URL per page directly from path field`() = runTest {
        val manga = source.getPopular(1).first()
        val chapter = source.getChapterList(manga).first()
        val pages = source.getPageList(chapter)

        assertEquals(2, pages.size)
        assertTrue(pages[0].url.endsWith("/galleries/12345/1.webp"))
        assertTrue(pages[1].url.endsWith("/galleries/12345/2.webp"))
    }

    @Test
    fun `getChapterList always returns a single synthetic chapter`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals(1f, chapters[0].chapterNumber)
    }

    @Test
    fun `getAvailableTags exposes the real tag taxonomy next to category and language`() = runTest {
        val tags = source.getAvailableTags()

        assertTrue(tags.any { it.id == "tag:big-breasts" && it.label == "big breasts" })
        assertTrue(tags.any { it.id == "category:manga" && it.label == "manga (category)" })
        assertTrue(tags.any { it.id == "language:english" && it.label == "english (language)" })
    }

    @Test
    fun `genre filter combines multiple selected tags and exclusions into a single query`() = runTest {
        // Driv se aplikoval jen prvni vybrany tag - nhentai query syntax ale umi
        // "tag:a tag:b -tag:c" (AND / NOT), coz je presne to, co uzivatel v pickeru oznaci.
        source.getPopular(
            1,
            com.haise.jiyu.source.MangaFilter(
                genres = listOf("tag:big-breasts", "language:english"),
                excludeGenres = listOf("tag:netorare"),
            ),
        )

        val request = server.takeRequest()
        assertTrue(request.path!!.startsWith("/api/v2/search"))
        assertEquals("tag:big-breasts language:english -tag:netorare", request.requestUrl!!.queryParameter("query"))
    }

    @Test
    fun `tagSearchQuery uses nhentai quoted tag syntax and gallery detail is cached between details and pages`() = runTest {
        assertEquals("tag:\"full color\"", source.tagSearchQuery(" full color "))
        assertTrue(source.supportsMultiSelectFilters)
        assertTrue(source.supportsExcludeTags)

        val manga = source.getPopular(1).first()
        server.takeRequest() // consume /api/v2/galleries?page=1
        source.getMangaDetails(manga)
        val chapter = source.getChapterList(manga).first()
        source.getPageList(chapter)

        // getMangaDetails + getPageList for the same gallery hit /api/v2/galleries/999 only ONCE.
        assertEquals(1, server.requestCount - 1)
    }

    @Test
    fun `server error throws IOException instead of returning empty`() {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500)
        }
        server.start()
        val failingSource = NhentaiSource(redirectingClient(server))

        assertThrows(java.io.IOException::class.java) {
            runBlocking { failingSource.getPopular(1) }
        }
    }

    // ── Kotatsu-style klikací autor / tag deeplinking ───────────────────────

    @Test
    fun `author search query uses nhentai artist syntax with quotes`() {
        // Detail klik předává autorovo jméno; zdroj ho překládá do vlastního
        // query syntaxu. Uvozovky jsou povinné u víceslovných jmen.
        assertEquals("artist:\"laliberte\"", source.authorSearchQuery("laliberte"))
        assertEquals("artist:\"shiba x inu\"", source.authorSearchQuery(" shiba x inu "))
    }

    @Test
    fun `author query reaches the api as artist search`() = runTest {
        // End-to-end kontrakt: search s authorSearchQuery dotazem musí na API
        // poslat artist: syntaxi (enkódovanou), ne holé jméno.
        val query = source.authorSearchQuery("laliberte")!!
        source.search(query)

        val recorded = server.takeRequest()
        val path = recorded.path.orEmpty()
        assertTrue("hledání jde na /api/v2/search, bylo: $path", path.startsWith("/api/v2/search"))
        assertTrue(
            "query nese artist: token (enkódovaný), bylo: $path",
            path.contains("artist%3A%22laliberte%22") || path.contains("artist%3A%2522laliberte%2522"),
        )
    }

    @Test
    fun `tag taxonomy labels match detail genre labels`() = runTest {
        // Kontrakt, na kterém stojí tag deeplinking z detailu: getAvailableTags()
        // label je display name ("big breasts") - přesně ten, co detail parsuje
        // z tag objektů. Kdyby se formát labelu změnil (prefixy, slugy), klik
        // na tag v detailu přestane taxonomii trefovat a tenhle test chytí drift.
        val tags = source.getAvailableTags()
        val bigBreasts = tags.firstOrNull { it.id == "tag:big-breasts" }
        assertTrue("tag:big-breasts chybí v taxonomii", bigBreasts != null)
        assertEquals("big breasts", bigBreasts!!.label)
        // id je zároveň hotový query token - filtr ho slepuje přímo do query
        assertTrue(bigBreasts.id.startsWith("tag:"))
    }
}
