package com.haise.jiyu.source.wprest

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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WpRestNovelSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: WpRestNovelSource

    private val categoriesJson = """[
        {"id":1,"name":"Uncategorized","slug":"uncategorized","count":5,"link":"https://x.test/category/uncategorized/"},
        {"id":39,"name":"My &amp; Novel","slug":"my-novel","count":17,"link":"https://x.test/category/my-novel/","description":"<p>Series description.</p>"},
        {"id":40,"name":"Content Cover Novel","slug":"content-cover","count":4,"link":"https://x.test/category/content-cover/","description":""}
    ]"""

    private val recentEmbeddedPostsJson = """[
        {"id":201,"categories":[39],"jetpack_featured_media_url":"https://x.test/wp-content/uploads/2021/02/jetpack-fallback.jpg","_embedded":{"wp:featuredmedia":[{"source_url":"https://x.test/wp-content/uploads/2021/02/embedded-cover.jpg"}]}}
    ]"""

    private val cat40OldestPostJson = """[
        {"id":301,"jetpack_featured_media_url":"","content":{"rendered":"<p><img src=\"https://s.w.org/images/core/emoji/1.png\"/></p><p><img src=\"https://x.test/wp-content/uploads/2022/07/cover.jpg?w=317&#038;ssl=1\"/></p><p>Prologue text.</p>"}}
    ]"""

    private val postsJson = """[
        {"id":101,"date":"2025-01-02T10:00:00","link":"https://x.test/2025/01/ch-1/","slug":"ch-1","title":{"rendered":"Chapter 1"}},
        {"id":102,"date":"2025-01-09T10:00:00","link":"https://x.test/2025/01/ch-2/","slug":"ch-2","title":{"rendered":"Chapter 2"}}
    ]"""

    private val postJson = """[{"content":{"rendered":"<p>Chapter text here.</p><p>More.</p>"}}]"""

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/wp-json/wp/v2/categories?") && "slug=" in path ->
                        MockResponse().setBody("""[{"id":39,"name":"My Novel","slug":"my-novel","description":"<p>Series description.</p>"}]""")
                    path.startsWith("/wp-json/wp/v2/categories") -> MockResponse().setBody(categoriesJson)
                    path.startsWith("/wp-json/wp/v2/posts?per_page=100&_embed=wp:featuredmedia") ->
                        MockResponse().setBody(recentEmbeddedPostsJson)
                    path.startsWith("/wp-json/wp/v2/posts?categories=40&per_page=1") ->
                        MockResponse().setBody(cat40OldestPostJson)
                    path.startsWith("/wp-json/wp/v2/posts?categories=39") -> MockResponse().setBody(postsJson)
                    path.startsWith("/wp-json/wp/v2/posts?slug=") -> MockResponse().setBody(postJson)
                    else -> MockResponse().setResponseCode(404).setBody("[]")
                }
            }
        }
        server.start()
        val api = server.url("/wp-json/wp/v2").toString().trimEnd('/')
        source = WpRestNovelSource(
            id = "ext:test", name = "Test", baseUrl = "https://x.test", apiBase = api,
            client = OkHttpClient(),
        )
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `browse returns categories as series, uncategorized excluded, and resolves embedded and content covers`() = runTest {
        val r = source.getPopular(1)
        assertEquals(2, r.size)
        assertEquals("My & Novel", r[0].title)
        assertEquals("https://x.test/category/my-novel/", r[0].url)
        assertEquals("Series description.", r[0].description)
        assertEquals("https://x.test/wp-content/uploads/2021/02/embedded-cover.jpg", r[0].coverUrl)
        // Kategorie bez featured_media (vzor oasistranslations): přeskakuje emoji a bere reálný cover z obsahu
        assertEquals("Content Cover Novel", r[1].title)
        assertEquals("https://x.test/wp-content/uploads/2022/07/cover.jpg?w=317&ssl=1", r[1].coverUrl)
    }

    @Test
    fun `normalizeCoverUrl routes wordpress_com uploads through i0_wp_com CDN while leaving self-hosted unchanged`() {
        assertEquals(
            "https://i0.wp.com/hasutl.wordpress.com/wp-content/uploads/2020/11/001.jpg",
            source.normalizeCoverUrl("https://hasutl.wordpress.com/wp-content/uploads/2020/11/001.jpg"),
        )
        assertEquals(
            "https://i0.wp.com/oasistranslations.wordpress.com/wp-content/uploads/2020/03/chapter0.jpg?w=1100",
            source.normalizeCoverUrl("https://oasistranslations.wordpress.com/wp-content/uploads/2020/03/chapter0.jpg?w=1100"),
        )
        assertEquals(
            "https://i0.wp.com/oasistranslations.wordpress.com/wp-content/uploads/2018/07/cover.jpg?w=605&ssl=1",
            source.normalizeCoverUrl("https://i0.wp.com/oasistranslations.wordpress.com/wp-content/uploads/2018/07/cover.jpg?w=605&ssl=1"),
        )
        assertEquals(
            "https://example.org/wp-content/uploads/2020/11/001.jpg",
            source.normalizeCoverUrl("https://example.org/wp-content/uploads/2020/11/001.jpg"),
        )
    }

    @Test
    fun `browse gracefully leaves coverUrl null when posts endpoints fail`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.startsWith("/wp-json/wp/v2/categories")) {
                    MockResponse().setBody(categoriesJson)
                } else {
                    MockResponse().setResponseCode(500)
                }
            }
        }
        val r = source.getPopular(1)
        assertEquals(2, r.size)
        assertNull(r[0].coverUrl)
        assertNull(r[1].coverUrl)
    }

    @Test
    fun `chapters resolve category slug to id and list posts`() = runTest {
        val chapters = source.getChapterList(SManga("ext:test", "https://x.test/category/my-novel/", "T", null))
        assertEquals(2, chapters.size)
        // Nejnovější první (kontrakt) - API dodává asc, výsledek obrácený
        assertEquals("Chapter 2", chapters[0].name)
        assertEquals("Chapter 1", chapters[1].name)
        assertTrue(chapters[0].dateUpload > 0)
    }

    @Test
    fun `page list fetches post content by slug`() = runTest {
        val pages = source.getPageList(
            SChapter("ext:test", "https://x.test/category/my-novel/", "https://x.test/2025/01/ch-1/", "Ch 1", 1f, 0L)
        )
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertTrue(pages[0].url.contains("Chapter text here."))
    }
}
