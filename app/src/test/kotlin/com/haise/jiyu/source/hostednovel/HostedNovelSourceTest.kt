package com.haise.jiyu.source.hostednovel

import com.haise.jiyu.source.redirectingClient
import com.haise.jiyu.util.ChapterPreviewOnlyException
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

class HostedNovelSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: HostedNovelSource

    // Markup ziveho webu 2026-12-23: Laravel + Inertia v2 SSR, data nese
    // <script data-page="app" type="application/json"> payload - HTML anchory
    // uz titul <p> ani cover <img> nemaji.
    private fun inertiaScript(component: String, propsJson: String) =
        """<script data-page="app" type="application/json">{"component":"$component","props":$propsJson}</script>"""

    private val listHtml = """
        <html><body>
        ${inertiaScript("Novels/Index", """{"novels":[{"id":1,"name":"Test Novel","link":"https://hostednovel.com/novel/test-novel","cover_url":"https://cdn.example.com/cover.jpg","status":"ongoing"}]}""")}
        </body></html>
    """.trimIndent()

    private fun chapterEntry(num: Int, title: String, visible: Boolean = true) =
        """{"id":$num,"is_visible":$visible,"title":"$title","publish_at":"2020-05-30T06:32:42+00:00","number":$num,"link":"https://hostednovel.com/novel/test-novel/chapter-$num","is_readable":true}"""

    private fun detailJson(chaptersData: String, currentPage: Int = 1, lastPage: Int = 1) =
        """{"novel":{"name":"Test Novel","description":"A test summary.","author":"Test Author","status":"ongoing"},""" +
        """"chapters":{"current_page":$currentPage,"last_page":$lastPage,"data":[$chaptersData]}}"""

    private val detailHtml = """
        <html><body>
        <h1>Test Novel</h1>
        ${inertiaScript("Novels/Show", detailJson(chapterEntry(1, "Chapter 1: The Beginning") + "," + chapterEntry(2, "Chapter 2: Continuation"), lastPage = 2))}
        </body></html>
    """.trimIndent()

    private val detailPage2Html = """
        <html><body>
        ${inertiaScript("Novels/Show", detailJson(chapterEntry(3, "Chapter 3: Finale"), currentPage = 2, lastPage = 2))}
        </body></html>
    """.trimIndent()

    private fun chapterHtml(truncated: Boolean) = """
        <html><body>
        ${inertiaScript("Novels/Chapters/Show", """{"chapter":{"parsed_content":"<p>Some chapter text here.<\/p>","content_truncated":$truncated}}""")}
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/novel/test-novel/chapter-") -> MockResponse().setBody(chapterHtml(truncated = path.endsWith("chapter-2")))
                    path == "/novel/test-novel" -> MockResponse().setBody(detailHtml)
                    path == "/novel/html-synopsis" -> MockResponse().setBody(
                        inertiaScript(
                            "Novels/Show",
                            """{"novel":{"name":"X","description":null,"synopsis":"<p dir=\"ltr\">First &amp; second.</p><p></p><p>Third.</p>"}}""",
                        ),
                    )
                    path == "/novel/test-novel?page=2" -> MockResponse().setBody(detailPage2Html)
                    path.startsWith("/novels") -> MockResponse().setBody(listHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = HostedNovelSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses novel cards`() = runTest {
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("Test Novel", result[0].title)
        assertEquals("https://cdn.example.com/cover.jpg", result[0].coverUrl)
        assertEquals("NOVEL", result[0].contentType)
    }

    @Test
    fun `search filters listing locally by title`() = runTest {
        assertEquals(1, source.search("test", 1).size)
        assertTrue(source.search("nomatch", 1).isEmpty())
    }

    @Test
    fun `getMangaDetails parses description, author and status`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("A test summary.", details.description)
        assertEquals("Test Author", details.author)
        assertEquals("Ongoing", details.status)
        assertEquals("NOVEL", details.contentType)
    }

    @Test
    fun `getChapterList paginates inertia chapters payload`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        // lastPage=2: kapitoly 1+2 z prvni stranky + kapitola 3 z ?page=2
        assertEquals(3, chapters.size)
        assertTrue(chapters.any { it.chapterNumber == 1f })
        assertTrue(chapters.any { it.chapterNumber == 2f })
        assertTrue(chapters.any { it.chapterNumber == 3f && it.name == "Chapter 3: Finale" })
        // serazeno sestupne - nejnovejsi prvni
        assertEquals(3f, chapters.first().chapterNumber)
        // publish_at ISO se parsuje do dateUpload
        assertTrue(chapters.first { it.chapterNumber == 1f }.dateUpload > 0L)
    }

    @Test
    fun `getChapterList skips invisible chapters`() = runTest {
        server.shutdown()
        server = MockWebServer()
        val hiddenDetail = """
            <html><body>
            ${inertiaScript("Novels/Show", detailJson(chapterEntry(1, "Chapter 1: Visible") + "," + chapterEntry(2, "Chapter 2: Hidden", visible = false)))}
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(hiddenDetail)
        }
        server.start()
        val s = HostedNovelSource(redirectingClient(server))
        val chapters = s.getChapterList(
            com.haise.jiyu.source.SManga(sourceId = "hostednovel", url = "https://hostednovel.com/novel/x", title = "X", coverUrl = null, contentType = "NOVEL")
        )
        assertEquals(1, chapters.size)
        assertEquals(1f, chapters.first().chapterNumber)
    }

    @Test
    fun `getPageList returns chapter text as a single novel text page`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters.first { it.chapterNumber == 1f })
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertEquals("Some chapter text here.", pages[0].url)
    }

    @Test
    fun `chapter cut short by the site is an error, not a complete chapter`() = runTest {
        val chapters = source.getChapterList(source.getPopular(1).first())
        val error = runCatching { source.getPageList(chapters.first { it.chapterNumber == 2f }) }.exceptionOrNull()
        assertTrue("expected ChapterPreviewOnlyException, got $error", error is ChapterPreviewOnlyException)
    }

    @Test
    fun `malformed HTML returns empty list, not an exception`() = runTest {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        server.start()
        val emptySource = HostedNovelSource(redirectingClient(server))
        assertTrue(emptySource.getPopular(1).isEmpty())
    }

    @Test
    fun `an HTML synopsis is shown as plain paragraphs`() = runTest {
        val details = source.getMangaDetails(
            com.haise.jiyu.source.SManga(source.id, "https://hostednovel.com/novel/html-synopsis", "X", null),
        )

        assertEquals("First & second.\n\nThird.", details.description)
    }
}
