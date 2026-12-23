package com.haise.jiyu.source.projectsuki

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.redirectingClient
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

class ProjectSukiSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ProjectSukiSource

    private val homeHtml = """
        <html><body>
        <h2>Latest Chapters</h2>
        <div class="item col-12 col-sm-6 col-md-6 col-lg-6 col-xl-4 pb-1">
            <div class="mr-2 float-left">
                <a href="/book/207930">
                    <img loading="lazy" class="thumbnail" src="https://projectsuki.com/images/gallery/207930/150-thumb.webp?1667431030" title="Talent-Swallowing Magician"/>
                </a>
            </div>
            <div class="details">
                <p class="title"><a class="inherit-color" href="/book/207930" title="Talent-Swallowing Magician" itemprop="title">Talent-Swallowing Magician</a></p>
            </div>
        </div>
        <div class="item col-12 col-sm-6 col-md-6 col-lg-6 col-xl-4 pb-1">
            <div class="mr-2 float-left">
                <a href="/book/12345">
                    <img loading="lazy" class="thumbnail" src="https://projectsuki.com/images/gallery/12345/150-thumb.jpg" title="Test Series"/>
                </a>
            </div>
            <div class="details">
                <p class="title"><a class="inherit-color" href="/book/12345" title="Test Series" itemprop="title">Test Series</a></p>
            </div>
        </div>
        <span class="h4">Trending</span>
        <div class="px-0 ml-2 d-flex trending my-1">
            <a class="inherit-color" href="/book/12345">
                <img class="trending-img mr-1" src="https://projectsuki.com/images/gallery/12345/thumb.jpg" alt="Test Series">
            </a>
            <div class="trending-text"><a class="inherit-color" href="/book/12345">Test Series</a></div>
        </div>
        <div class="px-0 ml-2 d-flex trending my-1">
            <a class="inherit-color" href="/book/163555">
                <img class="trending-img mr-1" src="/images/gallery/163555/150-thumb.png?1672925061" alt="Dungeon Reset">
            </a>
            <div class="trending-text"><a class="inherit-color" href="/book/163555">Dungeon Reset</a></div>
        </div>
        </body></html>
    """.trimIndent()

    private val genreHtml = """
        <html><body>
        <div class="col-6 col-sm-6 col-md-6 col-lg-6 browse">
            <a class="inherit-color p-1" href="/book/4" aria-label="Star Ocean: Blue Sphere">
                <img loading="auto" class="browse" src="https://projectsuki.com/images/gallery/4/thumb.jpg" alt="Star Ocean: Blue Sphere">
            </a>
        </div>
        </body></html>
    """.trimIndent()

    private val searchHtml = """
        <html><body>
        <div class="col-6 col-sm-6 col-md-6 col-lg-6 browse">
            <div class="mr-2 float-left">
                <a class="inherit-color p-1" href="/book/202342">
                    <img loading="auto" class="browse" src="/images/gallery/202342/thumb?">
                </a>
            </div>
            <div class="details">
                <h4><a class="inherit-color" href="/book/202342">Burial Sword Art</a></h4>
            </div>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <div class="col-4 col-md-3 strong" itemprop="author">Author:</div>
        <div class="col-8 col-md-9 comma-sep"><a href="#" class="inherit-color">Golden Dove</a></div>
        <div class="col-4 col-md-3 strong">Status:</div>
        <div class="col-8 col-md-9"><a href="#" class="inherit-color">Ongoing</a></div>
        <div class="col-4 col-md-3 strong">Genre(s):</div>
        <div class="col-8 col-md-9" itemprop="genre"><a href="/genre/action" class="inherit-color">Action</a>, <a href="/genre/drama" class="inherit-color">Drama</a></div>
        <a href="/read/12345/999/1" class="inherit-color d-flex" title="">Chapter 2</a>
        <a href="/read/12345/998/1" class="inherit-color d-flex" title="">Chapter 1</a>
        </body></html>
    """.trimIndent()

    private val readerPage1Html = """
        <html><body>
        <img class="img-fluid center-block" src="https://projectsuki.com/images/gallery/12345/abc/001?" alt="Test Series - Chapter 998 - Image 1">
        </body></html>
    """.trimIndent()

    private val readerPage2Html = """
        <html><body>
        <img class="img-fluid center-block" src="https://projectsuki.com/images/gallery/12345/abc/002?" alt="Test Series - Chapter 998 - Image 2">
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/" -> MockResponse().setBody(homeHtml)
                    path == "/browse/1" -> MockResponse().setBody("Error: SQLSTATE[HY000]: General error: 3 Error writing file '/tmp/#sql/fd=619' (Errcode: 28 \"No space left on device\")")
                    path == "/genre/action" || path == "/genre/action/2" -> MockResponse().setBody(genreHtml)
                    path.startsWith("/search") -> MockResponse().setBody(searchHtml)
                    path == "/book/12345" -> MockResponse().setBody(detailHtml)
                    path == "/read/12345/998/1" -> MockResponse().setBody(readerPage1Html)
                    path == "/read/12345/998/2" -> MockResponse().setBody(readerPage2Html)
                    path == "/read/12345/998/9999" -> MockResponse().setResponseCode(302)
                        .setHeader("Location", "/read/12345/998/2")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = ProjectSukiSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses homepage trending-img and thumbnail cards, deduplicated`() = runTest {
        val result = source.getPopular(1)
        assertEquals(3, result.size)
        assertEquals("Test Series", result[0].title)
        assertEquals("/book/12345", result[0].url)
        assertEquals("https://projectsuki.com/images/gallery/12345/thumb.jpg", result[0].coverUrl)
        assertEquals("Dungeon Reset", result[1].title)
        assertEquals("https://projectsuki.com/images/gallery/163555/150-thumb.png?1672925061", result[1].coverUrl)
        assertEquals("Talent-Swallowing Magician", result[2].title)
        assertEquals("/book/207930", result[2].url)

        // Page > 1 ends pagination cleanly without hitting broken /browse
        assertTrue(source.getPopular(2).isEmpty())
    }

    @Test
    fun `getPopular with latest sort returns homepage thumbnail cards first`() = runTest {
        val result = source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertEquals(2, result.size)
        assertEquals("Talent-Swallowing Magician", result[0].title)
        assertEquals("/book/207930", result[0].url)
        assertEquals("Test Series", result[1].title)
    }

    @Test
    fun `getPopular with genre filter still uses paginated browse cards on genre endpoint`() = runTest {
        val page1 = source.getPopular(1, MangaFilter(genres = listOf("action")))
        val page2 = source.getPopular(2, MangaFilter(genres = listOf("action")))
        assertEquals(1, page1.size)
        assertEquals("Star Ocean: Blue Sphere", page1[0].title)
        assertEquals("/book/4", page1[0].url)
        assertEquals(1, page2.size)
    }

    @Test
    fun `search parses details heading fallback and resolves relative cover URL`() = runTest {
        val result = source.search("Burial")
        assertEquals(1, result.size)
        assertEquals("Burial Sword Art", result[0].title)
        assertEquals("/book/202342", result[0].url)
        assertEquals("https://projectsuki.com/images/gallery/202342/thumb?", result[0].coverUrl)
    }

    @Test
    fun `getMangaDetails parses author, status and itemprop genre`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("Golden Dove", details.author)
        assertEquals("Ongoing", details.status)
        assertEquals(listOf("Action", "Drama"), details.genres)
    }

    @Test
    fun `getChapterList strips page number, keeping base chapter URL`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals("/read/12345/999", chapters[0].url)
        assertEquals("/read/12345/998", chapters[1].url)
    }

    @Test
    fun `getPageList discovers page count via 9999 redirect, getImageUrl resolves real image`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://projectsuki.com/images/gallery/12345/abc/001?", source.getImageUrl(pages[0]))
        assertEquals("https://projectsuki.com/images/gallery/12345/abc/002?", source.getImageUrl(pages[1]))
    }

    @Test
    fun `malformed responses return empty list, not an exception`() = runTest {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("not html")
        }
        server.start()
        val emptySource = ProjectSukiSource(redirectingClient(server))
        assertTrue(emptySource.getPopular(1).isEmpty())
    }
}
