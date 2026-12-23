package com.haise.jiyu.source.novelhall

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

class NovelHallSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: NovelHallSource

    private val homeHtml = """
        <html><body>
        <ul class="dropdown-menu">
          <li><a href="/genre/action3/" title="Action">Action</a></li>
          <li><a href="/genre/fantasy20223/" title="Fantasy">Fantasy</a></li>
          <li><a href="/tags/" title="All Genres">All Genres</a></li>
        </ul>
        </body></html>
    """.trimIndent()

    private val rankPowerPage1Html = """
        <html><body>
        <article class="novel-card">
          <a class="novel-card-cover" href="/test-series-1/" aria-label="Test Series">
            <img src="/upload/images/article/test-series-1.jpg" alt="Test Series" />
          </a>
          <div class="novel-card-body">
            <div class="novel-card-head">
              <span class="novel-rank-num is-top">1</span>
              <h2 class="novel-card-title"><a href="/test-series-1/" title="Test Series">Test Series</a></h2>
            </div>
            <div class="novel-card-meta">
              <span class="novel-card-author"><i class="fa fa-user"></i>Jane Doe</span>
              <span class="status-pill">Active</span>
            </div>
          </div>
        </article>
        </body></html>
    """.trimIndent()

    private val rankPowerPage2Html = """
        <html><body>
        <article class="novel-card">
          <a class="novel-card-cover" href="/test-series-2/" aria-label="Second Novel">
            <img src="/upload/images/article/test-series-2.jpg" alt="Second Novel" />
          </a>
          <div class="novel-card-body">
            <div class="novel-card-head">
              <span class="novel-rank-num">51</span>
              <h2 class="novel-card-title"><a href="/test-series-2/" title="Second Novel">Second Novel</a></h2>
            </div>
          </div>
        </article>
        </body></html>
    """.trimIndent()

    private val rankLatestHtml = """
        <html><body>
        <article class="novel-card">
          <a class="novel-card-cover" href="/latest-novel-3/" aria-label="Latest Novel">
            <img src="/upload/images/article/latest-novel-3.jpeg" alt="Latest Novel" />
          </a>
          <div class="novel-card-body">
            <div class="novel-card-head">
              <span class="novel-rank-num is-top">1</span>
              <h2 class="novel-card-title"><a href="/latest-novel-3/" title="Latest Novel">Latest Novel</a></h2>
            </div>
          </div>
        </article>
        </body></html>
    """.trimIndent()

    private val genrePage1Html = """
        <html><body>
        <article class="novel-card">
          <a class="novel-card-cover" href="/action-novel-1/" aria-label="Action Novel">
            <img src="/upload/images/article/action-novel-1.jpg" alt="Action Novel" />
          </a>
          <div class="novel-card-body">
            <div class="novel-card-head">
              <h2 class="novel-card-title"><a href="/action-novel-1/" title="Action Novel">Action Novel</a></h2>
            </div>
          </div>
        </article>
        </body></html>
    """.trimIndent()

    private val searchHtml = """
        <html><body>
        <article class="novel-card">
          <a class="novel-card-cover" href="/test-series-1/" aria-label="Test Series">
            <img src="/upload/images/article/test-series-1.jpg" alt="Test Series" />
          </a>
          <div class="novel-card-body">
            <div class="novel-card-head">
              <h2 class="novel-card-title"><a href="/test-series-1/" title="Test Series">Test Series</a></h2>
            </div>
          </div>
        </article>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <div class="book-main inner mt30">
          <div class="book-img hidden-xs">
            <img src="/upload/images/article/test-series-1.jpg" alt="Test Series" />
          </div>
          <div class="book-info">
            <div class="book-title-wrap"><h1>Test Series</h1></div>
            <div class="total booktag">
              <a class="red" href="/genre/urban/">Urban</a>
              <span class="blue">Author：Jane Doe<p style="display: none;"><span>0</span></p></span>
              <span class="blue">Status：Active</span>
            </div>
            <div class="intro">
              <span class="js-open-wrap">Short preview... <button type="button">more&gt;&gt;</button></span>
              <span class="js-close-wrap" style="display:none"><p>A test summary.</p> <button type="button">back&lt;&lt;</button></span>
            </div>
          </div>
        </div>
        <div class="book-catalog inner mt20">
          <h2 class="section-heading">The Newest Chapter</h2>
          <ul>
            <li><a href="/test-series-1/2.html">Chapter 2: Continuation</a></li>
          </ul>
        </div>
        <div class="book-catalog inner mt20" id="morelist">
          <div id="catalog-ranges">
            <a class="catalog-range-btn active" href="/test-series-1/">1 - 500</a>
            <a class="catalog-range-btn" href="/test-series-1/chapters/2/">501 - 1000</a>
          </div>
          <ul id="chapter-list-ul">
            <li class="chapter-li"><a href="/test-series-1/1.html">Chapter 1: Beginning</a></li>
          </ul>
        </div>
        </body></html>
    """.trimIndent()

    private val detailRange2Html = """
        <html><body>
        <div class="book-catalog inner mt20" id="morelist">
          <ul id="chapter-list-ul">
            <li class="chapter-li"><a href="/test-series-1/2.html">Chapter 2: Continuation</a></li>
          </ul>
        </div>
        </body></html>
    """.trimIndent()

    private val readerHtml = """
        <html><body><div class="entry-content" id="htmlContent">Once upon a time.<br><br>The end.</div></body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when (path) {
                    "/" -> MockResponse().setBody(homeHtml)
                    "/rank/power/" -> MockResponse().setBody(rankPowerPage1Html)
                    "/rank/power/2/" -> MockResponse().setBody(rankPowerPage2Html)
                    "/rank/latest/" -> MockResponse().setBody(rankLatestHtml)
                    "/genre/action3/", "/genre/action3/2/" -> MockResponse().setBody(genrePage1Html)
                    "/search?q=test" -> MockResponse().setBody(searchHtml)
                    "/test-series-1/" -> MockResponse().setBody(detailHtml)
                    "/test-series-1/chapters/2/" -> MockResponse().setBody(detailRange2Html)
                    "/test-series-1/1.html" -> MockResponse().setBody(readerHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = NovelHallSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses novel-card items with covers on rank power and latest endpoints`() = runTest {
        val page1 = source.getPopular(1)
        assertEquals(1, page1.size)
        assertEquals("Test Series", page1[0].title)
        assertEquals("https://www.novelhall.com/upload/images/article/test-series-1.jpg", page1[0].coverUrl)
        assertEquals("Jane Doe", page1[0].author)
        assertEquals("Active", page1[0].status)
        // Zdroj je NOVEL, ale SManga() bez explicitniho contentType by tise
        // defaultoval na "MANGA" - presne bug, kvuli kteremu appka ukazovala
        // spatny stitek u novel titulu v knihovne (viz LibraryScreen).
        assertEquals("NOVEL", page1[0].contentType)

        val page2 = source.getPopular(2)
        assertEquals(1, page2.size)
        assertEquals("Second Novel", page2[0].title)

        // Page 3 returns 404 on NovelHall ranks -> clean end of pagination
        assertTrue(source.getPopular(3).isEmpty())

        val latest = source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertEquals(1, latest.size)
        assertEquals("Latest Novel", latest[0].title)
        assertEquals("https://www.novelhall.com/upload/images/article/latest-novel-3.jpeg", latest[0].coverUrl)
    }

    @Test
    fun `getAvailableTags and genre filter parse novel-card pages with pagination`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("action3", "fantasy20223"), tags.map { it.id })

        val page1 = source.getPopular(1, MangaFilter(genres = listOf("action3")))
        val page2 = source.getPopular(2, MangaFilter(genres = listOf("action3")))
        assertEquals(1, page1.size)
        assertEquals("Action Novel", page1[0].title)
        assertEquals("NOVEL", page1[0].contentType)
        assertEquals(1, page2.size)
    }

    @Test
    fun `search queries new search endpoint and parses novel-card results`() = runTest {
        val result = source.search("test", 1)
        assertEquals(1, result.size)
        assertEquals("Test Series", result[0].title)
        assertEquals("https://www.novelhall.com/upload/images/article/test-series-1.jpg", result[0].coverUrl)
        assertEquals("NOVEL", result[0].contentType)
        assertTrue(source.search("test", 2).isEmpty())
    }

    @Test
    fun `getMangaDetails uses ownText to avoid hidden hit-counter leaking into author`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("Jane Doe", details.author)
        assertEquals("Active", details.status)
        assertEquals(listOf("Urban"), details.genres)
        assertEquals("A test summary.", details.description)
        assertEquals("NOVEL", details.contentType)
    }

    @Test
    fun `getChapterList reads morelist without duplicating newest-chapter block and follows range pages`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(1f, chapters[0].chapterNumber)
        assertEquals("/test-series-1/1.html", chapters[0].url)
        assertEquals(2f, chapters[1].chapterNumber)
        assertEquals("/test-series-1/2.html", chapters[1].url)
    }

    @Test
    fun `getPageList converts br tags to newlines instead of ignoring them`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters[0])
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertEquals("Once upon a time.\n\nThe end.", pages[0].url)
    }

    @Test
    fun `malformed HTML returns empty list, not an exception`() = runTest {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        server.start()
        val emptySource = NovelHallSource(redirectingClient(server))
        assertTrue(emptySource.getPopular(1).isEmpty())
    }
}
