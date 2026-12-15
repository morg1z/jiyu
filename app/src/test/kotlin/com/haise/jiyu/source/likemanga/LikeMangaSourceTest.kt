package com.haise.jiyu.source.likemanga

import com.haise.jiyu.source.MangaFilter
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
 * Fixtury podle živého HTML/REST na `mgread.io` (ověřeno 2026-12-15 po přesunu
 * `likemanga.ink` → `mgread.io`, WordPress šablona `init-manga`).
 */
class LikeMangaSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: LikeMangaSource
    private val paths = mutableListOf<String>()

    private val rankingHtml = """
        <html><body>
        <div class="manga-item-grid">
          <div class="uk-panel">
            <a href="https://mgread.io/manga/to-a-new-life/">
              <img class="image-3-4" src="https://mgread.io/wp-content/uploads/2026/04/cover.webp" alt="Cover image of To a New Life">
            </a>
            <h2><a class="uk-link-heading" href="https://mgread.io/manga/to-a-new-life/">To a New Life</a></h2>
          </div>
        </div>
        </body></html>
    """.trimIndent()

    private val advancedFilterHtml = """
        <html><body>
        <form action="https://mgread.io/advanced-filter/">
          <label><input type="checkbox" name="genre[]" value="action"> Action</label>
          <label><input type="checkbox" name="genre[]" value="manhwa"> Manhwa</label>
        </form>
        <div class="manga-item-details uk-panel">
          <a href="https://mgread.io/manga/to-a-new-life/"><img src="https://mgread.io/wp-content/uploads/2026/04/cover.webp"></a>
          <h2><a class="uk-link-heading" href="https://mgread.io/manga/to-a-new-life/">To a New Life</a></h2>
        </div>
        </body></html>
    """.trimIndent()

    private val searchHtml = """
        <html><body>
        <div class="blog-block">
          <h1 id="search-title">Results for: <span>new</span></h1>
          <article class="uk-grid-small">
            <a href="https://mgread.io/manga/to-a-new-life/">
              <img src="https://mgread.io/wp-content/uploads/2026/04/thumb.webp" class="wp-post-image">
            </a>
            <h2><a class="uk-link-heading" href="https://mgread.io/manga/to-a-new-life/"><mark>To</mark> a New Life</a></h2>
          </article>
        </div>
        <aside>
          <div class="manga-item-ranking">
            <h3><a class="uk-link-heading" href="https://mgread.io/manga/sidebar-noise/">Sidebar Noise</a></h3>
          </div>
        </aside>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <div data-im-share-card="{&quot;title&quot;:&quot;To a New Life&quot;,&quot;alt&quot;:&quot;Doom Breaker / Reincarnation&quot;,&quot;type&quot;:&quot;comic&quot;,&quot;genres&quot;:[&quot;Action&quot;,&quot;Manhwa&quot;],&quot;status&quot;:&quot;Ongoing&quot;,&quot;rating&quot;:{&quot;value&quot;:4.8,&quot;count&quot;:9},&quot;cover_raw&quot;:&quot;https://mgread.io/wp-content/uploads/2026/04/cover-raw.webp&quot;}"></div>
        <h1 id="manga-title" data-id="140043">To a New Life</h1>
        <div id="manga-description"><p>Zephyr returns ten years into the past.</p></div>
        <a href="https://mgread.io/genre/action/">Action</a>
        <a href="https://mgread.io/genre/manhwa/">Manhwa</a>
        </body></html>
    """.trimIndent()

    private val chaptersPage1 = """
        {"items":[{"id":771502,"number":2,"slug":"chapter-2","title":"Awakening","created_at":"2026-12-11 21:42:40","lock_type":"none"}],"total_pages":2,"current_page":1}
    """.trimIndent()

    private val chaptersPage2 = """
        {"items":[{"id":771501,"number":1,"slug":"chapter-1","title":"","created_at":"2026-12-10 10:00:00","lock_type":"none"}],"total_pages":2,"current_page":2}
    """.trimIndent()

    private val pagesHtml = """
        <html><body>
        <div id="chapter-content" class="uk-article image-based">
          <img alt="Chapter 1 - Image 1" src="https://mg.mgread.io/140043/1/1.jpg">
          <img data-original-src="https://mg.mgread.io/140043/1/2.jpg" src="data:image/svg+xml,%3Csvg%3E%3C/svg%3E">
        </div>
        </body></html>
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
                    path.startsWith("/manga-ranking/") || path.startsWith("/recently-updated/") ->
                        MockResponse().setBody(rankingHtml)
                    path.startsWith("/advanced-filter/") ->
                        MockResponse().setBody(advancedFilterHtml)
                    path.startsWith("/?s=") ->
                        MockResponse().setBody(searchHtml)
                    path == "/manga/to-a-new-life/" ->
                        MockResponse().setBody(detailHtml)
                    path.startsWith("/wp-json/initmanga/v1/chapters") && path.contains("paged=1") ->
                        MockResponse().setBody(chaptersPage1)
                    path.startsWith("/wp-json/initmanga/v1/chapters") && path.contains("paged=2") ->
                        MockResponse().setBody(chaptersPage2)
                    path == "/manga/to-a-new-life/chapter-1/" ->
                        MockResponse().setBody(pagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = LikeMangaSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `homepage points to mgread io and getPopular parses ranking and latest grids`() = runTest {
        assertEquals("https://mgread.io", source.homepageUrl)
        val popular = source.getPopular(1)
        assertEquals(1, popular.size)
        assertEquals("To a New Life", popular[0].title)
        assertEquals("https://mgread.io/manga/to-a-new-life/", popular[0].url)
        assertEquals("https://mgread.io/wp-content/uploads/2026/04/cover.webp", popular[0].coverUrl)
        assertTrue(paths.last().startsWith("/manga-ranking/"))

        source.getPopular(2, MangaFilter(sortBy = "latest"))
        assertEquals("/recently-updated/page/2/", paths.last())
    }

    @Test
    fun `search parses main blog-block results without sidebar ranking noise`() = runTest {
        val result = source.search("new", 1)
        assertEquals(1, result.size)
        assertEquals("To a New Life", result[0].title)
    }

    @Test
    fun `getAvailableTags and genre filter use advanced-filter endpoint`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("action", "manhwa"), tags.map { it.id })

        val filtered = source.getPopular(1, MangaFilter(genres = listOf("action")))
        assertEquals(1, filtered.size)
        assertTrue(paths.last().contains("/advanced-filter/?genre%5B%5D=action&paged=1"))
    }

    @Test
    fun `getMangaDetails migrates legacy likemanga ink URL and parses share-card + DOM`() = runTest {
        val legacy = SManga(sourceId = "likemanga", url = "https://likemanga.ink/manga/to-a-new-life/", title = "Old", coverUrl = null)
        val details = source.getMangaDetails(legacy)
        assertEquals("To a New Life", details.title)
        assertEquals("https://mgread.io/wp-content/uploads/2026/04/cover-raw.webp", details.coverUrl)
        assertEquals("Zephyr returns ten years into the past.", details.description)
        assertEquals("ongoing", details.status)
        assertEquals(listOf("Action", "Manhwa"), details.genres)
        assertEquals("MANHWA", details.contentType)
        assertEquals(listOf("Doom Breaker", "Reincarnation"), details.alternateTitles)
    }

    @Test
    fun `getChapterList paginates initmanga REST API across all pages`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals("Chapter 2: Awakening", chapters[0].name)
        assertEquals("https://mgread.io/manga/to-a-new-life/chapter-2/", chapters[0].url)
        assertTrue(chapters[0].dateUpload > 0L)
        assertEquals(1f, chapters[1].chapterNumber)
        assertEquals("Chapter 1", chapters[1].name)
    }

    @Test
    fun `getPageList prefers data-original-src over svg placeholder`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://mg.mgread.io/140043/1/1.jpg", pages[0].url)
        assertEquals("https://mg.mgread.io/140043/1/2.jpg", pages[1].url)
    }

    @Test
    fun `broken HTML throws SourceParseException and HTTP 500 throws IOException`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html>empty</html>")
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
