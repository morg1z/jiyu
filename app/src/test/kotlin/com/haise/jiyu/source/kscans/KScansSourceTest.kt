package com.haise.jiyu.source.kscans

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

class KScansSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: KScansSource

    private val popularHtml = """
        <html><body>
        <a class="novel-item" href="/novel/62">
            <img src="/uploads/cover-62.jpg" />
            <h3 class="ni-title"><span class="trending-badge">HOT</span> Astral Sword</h3>
            <span class="category-tag">Fantasy</span>
            <span class="category-tag">Action</span>
            <span class="novel-status-badge">Ongoing</span>
        </a>
        <a class="novel-item" href="/novel/63">
            <img src="/uploads/cover-63.jpg" />
            <h3 class="ni-title">Quiet Bakery</h3>
            <span class="category-tag">Slice of Life</span>
            <span class="novel-status-badge">Completed</span>
        </a>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <h1 class="nd-title">Astral Sword</h1>
        <div class="nd-author">By Star Writer</div>
        <div class="nd-pills">
            <span class="category-tag">Fantasy</span>
            <span class="novel-status-badge">Ongoing</span>
        </div>
        <div class="nd-description">Line one.<br><br>Line two.</div>
        <a class="chapter-link" href="/novel/62/chapter/2" data-number="2"><span class="cl-text">Chapter 2 - Awakening</span></a>
        <a class="chapter-link" href="/novel/62/chapter/1" data-number="1"><span class="cl-text">Chapter 1 - Start</span></a>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body>
        <div class="chapter-text">
            <p class="chapter-title">Chapter 1 - Start</p>
            First paragraph of the novel.<br><br>Second paragraph with dialogue.
        </div>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/popular" || path == "/" -> MockResponse().setBody(popularHtml)
                    path == "/search" && request.method == "POST" -> MockResponse().setBody(popularHtml)
                    path == "/novel/62" -> MockResponse().setBody(detailHtml)
                    path == "/novel/62/chapter/1" -> MockResponse().setBody(chapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = KScansSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `contentType is NOVEL and getPopular parses list with local genre filter`() = runTest {
        assertEquals("NOVEL", source.contentType)
        val all = source.getPopular(1)
        assertEquals(2, all.size)
        assertEquals("Astral Sword", all[0].title)
        assertEquals("https://kscans.xyz/uploads/cover-62.jpg", all[0].coverUrl)
        assertEquals("NOVEL", all[0].contentType)

        val filtered = source.getPopular(1, MangaFilter(genres = listOf("Fantasy")))
        assertEquals(1, filtered.size)
        assertEquals("Astral Sword", filtered[0].title)
    }

    @Test
    fun `getMangaDetails, getChapterList and getPageList return novel text`() = runTest {
        val manga = source.getPopular(1).first()
        val detail = source.getMangaDetails(manga)
        assertEquals("Star Writer", detail.author)
        assertEquals("Line one.\n\nLine two.", detail.description)

        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals(1f, chapters[1].chapterNumber)

        val pages = source.getPageList(chapters[1])
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertTrue(pages[0].url.contains("First paragraph of the novel."))
        assertTrue(pages[0].url.contains("Second paragraph with dialogue."))
    }
}
