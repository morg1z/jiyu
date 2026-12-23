package com.haise.jiyu.source.yaoimangaonline

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SManga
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
 * YaoiMangaOnline jede cele pres WP REST API ("/wp-json/wp/v2/posts") - HTML
 * frontend je za Cloudflare. Tagy = WP post_tag termy, filtrovani pres
 * "&tags={numericId}", kapitoly = "<!--nextpage-->" segmenty post contentu.
 */
class YaoiMangaOnlineSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: YaoiMangaOnlineSource

    private val tagsJson = """[{"id":5,"name":"School Life"},{"id":9,"name":"Yaoi"}]"""

    // Jeden WP post: intro + 2 kapitoly oddelene <!--nextpage-->; druha kapitola
    // obsahuje i reklamni obrazek (ad.jpg nesedi vzoru "NN-XX.ext", filtruje se).
    private val postJson = """
        [{"slug":"test-post","title":{"rendered":"Test Post"},"modified_gmt":"2026-01-01T00:00:00",
        "content":{"rendered":"<p>Intro description.</p><!--nextpage--><p><img src=\"https://cdn.example.com/up/01-1.webp\"/></p><!--nextpage--><p><img src=\"https://cdn.example.com/up/02-1.webp\"/><img src=\"https://cdn.example.com/rec/ad.jpg\"/></p>"},
        "_embedded":{
          "wp:featuredmedia":[{"source_url":"https://cdn.example.com/cover.jpg"}],
          "wp:term":[
            [{"taxonomy":"category","name":"Ongoing"}],
            [{"taxonomy":"post_tag","name":"Yaoi"},{"taxonomy":"post_tag","name":"School Life"}],
            [{"taxonomy":"mangaka","name":"Author X"}]
          ]}}]
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/wp-json/wp/v2/tags") -> MockResponse().setBody(
                        if (path.contains("page=1")) tagsJson else "[]"
                    )
                    path.startsWith("/wp-json/wp/v2/posts") -> MockResponse().setBody(postJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = YaoiMangaOnlineSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses wp posts with embedded cover`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Test Post", result[0].title)
        assertEquals("/test-post/", result[0].url)
        assertEquals("https://cdn.example.com/cover.jpg", result[0].coverUrl)
    }

    @Test
    fun `getAvailableTags reads the wp tags endpoint`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("5", "9"), tags.map { it.id })
        assertEquals(listOf("School Life", "Yaoi"), tags.map { it.label })
    }

    @Test
    fun `getPopular with a selected genre appends the tags parameter`() = runTest {
        val result = source.getPopular(1, MangaFilter(genres = listOf("5")))
        assertEquals(1, result.size)
        assertEquals("Test Post", result[0].title)
    }

    @Test
    fun `search goes through the wp search parameter`() = runTest {
        val result = source.search("test", 1)
        assertEquals(1, result.size)
        assertEquals("Test Post", result[0].title)
    }

    @Test
    fun `getMangaDetails reads intro segment, mangaka and post_tag terms`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("Intro description.", details.description)
        assertEquals("Author X", details.author)
        assertEquals("Ongoing", details.status)
        assertEquals(listOf("Yaoi", "School Life"), details.genres)
    }

    @Test
    fun `getChapterList creates one chapter per nextpage segment`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals("test-post|1", chapters[0].url)
        assertEquals(2f, chapters[1].chapterNumber)
    }

    @Test
    fun `getPageList keeps only NN-XX page images, not recommendation ads`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters[1])
        assertEquals(1, pages.size)
        assertTrue(pages[0].url.endsWith("02-1.webp"))
    }

    @Test
    fun `getPageList parses live 2026-12 resized, plain numeric and prefixed page filenames while skipping site banners`() = runTest {
        val mixedPostJson = """
            [{"slug":"resized-post","title":{"rendered":"Resized Series"},"modified_gmt":"2026-12-20T00:00:00",
            "content":{"rendered":"<p>Series intro</p><!--nextpage--><p>Chapter 1<br /><img src=\"https://yaoimangaonline.com/wp-content/uploads/2024/09/Read-Manhwa-Message.jpg\" alt=\"Yaoi Manhwa\" /><img src=\"https://yaoimangaonline.com/wp-content/uploads/2023/01/139794_26800216.jpg\" alt=\"Yaoi Manhwa\" /><img loading=\"lazy\" src=\"https://yaoimangaonline.com/wp-content/uploads/2026/12/resized_chapter1_Series-Chapter-01-1.jpg\" alt=\"\" /><img src=\"https://yaoimangaonline.com/wp-content/uploads/2026/12/60.webp\" alt=\"\" /><img src=\"https://yaoimangaonline.com/wp-content/uploads/2026/08/panel_001-15.webp\" alt=\"\" /><img src=\"https://yaoimangaonline.com/wp-content/uploads/2024/12/e_0001.jpg\" alt=\"\" /></p>"}}]
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(mixedPostJson)
        }
        val manga = SManga("yaoimangaonline", "/resized-post/", "Resized Series", null)
        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)

        val pages = source.getPageList(chapters[0])
        assertEquals(
            listOf(
                "https://yaoimangaonline.com/wp-content/uploads/2026/12/resized_chapter1_Series-Chapter-01-1.jpg",
                "https://yaoimangaonline.com/wp-content/uploads/2026/12/60.webp",
                "https://yaoimangaonline.com/wp-content/uploads/2026/08/panel_001-15.webp",
                "https://yaoimangaonline.com/wp-content/uploads/2024/12/e_0001.jpg",
            ),
            pages.map { it.url },
        )
    }

    @Test
    fun `single-segment oneshot post exposes one chapter and extracts pages from segment 0`() = runTest {
        val oneshotJson = """
            [{"slug":"oneshot-dj","title":{"rendered":"Oneshot DJ"},"modified_gmt":"2026-12-22T00:00:00",
            "content":{"rendered":"<p>DJ: Oneshot<br />Language: Japanese</p><p><img src=\"https://yaoimangaonline.com/wp-content/uploads/2026/12/resized_nhentai-708095-Sample_1.jpg\" alt=\"\" /></p><p><img src=\"https://yaoimangaonline.com/wp-content/uploads/2026/12/resized_nhentai-708095-Sample_2.jpg\" alt=\"\" /></p>"}}]
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(oneshotJson)
        }
        val manga = SManga("yaoimangaonline", "/oneshot-dj/", "Oneshot DJ", null)
        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals("oneshot-dj|0", chapters[0].url)
        assertEquals(1f, chapters[0].chapterNumber)

        val pages = source.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertTrue(pages[0].url.endsWith("resized_nhentai-708095-Sample_1.jpg"))
        assertTrue(pages[1].url.endsWith("resized_nhentai-708095-Sample_2.jpg"))
    }

    @Test
    fun `single-segment post without page images returns no chapters`() = runTest {
        val textOnlyJson = """
            [{"slug":"notice-only","title":{"rendered":"Notice"},"modified_gmt":"2026-12-22T00:00:00",
            "content":{"rendered":"<p>Announcement text only.</p><p><img src=\"https://yaoimangaonline.com/wp-content/uploads/2024/09/Read-Manhwa-Message.jpg\" alt=\"Yaoi Manhwa\" /></p>"}}]
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(textOnlyJson)
        }
        val chapters = source.getChapterList(SManga("yaoimangaonline", "/notice-only/", "Notice", null))
        assertTrue(chapters.isEmpty())
    }

    @Test
    fun `getAvailableTags paginates multiple tag pages in parallel batches and stops on short page`() = runTest {
        val page1 = (1..100).joinToString(",", "[", "]") { """{"id":$it,"name":"Tag $it"}""" }
        val page2 = """[{"id":101,"name":"Tag 101"},{"id":102,"name":"Tag 102"}]"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.contains("&page=1&") -> MockResponse().setBody(page1)
                    path.contains("&page=2&") -> MockResponse().setBody(page2)
                    else -> MockResponse().setBody("[]")
                }
            }
        }
        val freshSource = YaoiMangaOnlineSource(redirectingClient(server))
        val tags = freshSource.getAvailableTags()
        assertEquals(102, tags.size)
        assertEquals("1", tags.first().id)
        assertEquals("102", tags.last().id)
    }

    @Test
    fun `malformed json leaves listing empty but propagates tag parse error`() = runTest {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("not json")
        }
        server.start()
        val emptySource = YaoiMangaOnlineSource(redirectingClient(server))
        assertTrue(emptySource.getPopular(1).isEmpty())
        // JIYU-63: rozbitý JSON znamená CHYBU, ne absenci tagů - tiché emptyList
        // by v pickru vypadalo jako "zdroj tagy nemá". Viz doktrínu v SourceExceptions.kt.
        assertThrows(org.json.JSONException::class.java) {
            runBlocking { emptySource.getAvailableTags() }
        }
    }
}
