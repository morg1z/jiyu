package com.haise.jiyu.source.comichubfree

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

/**
 * ComicHubFree - fixtures podle živého probu 2026-12-15 (katalog /comic-list,
 * karty `<a href=...comic/slug>název</a>`, issue tabulka s `<time datetime>`,
 * čtečka s `select[name=page_select]` a per-page obrázky `/issue-N/imgid/P.jpg`).
 */
class ComicHubFreeSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ComicHubFreeSource

    private val listHtml = """
        <html><body>
        <div class="item"><a href="https://comichubfree.com/comic/absolute-superman">Absolute Superman</a></div>
        <div class="item"><a href="https://comichubfree.com/comic/batman-2025">Batman (2025)</a></div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head>
        <title>Absolute Superman Comics Online | ComicHubFree</title>
        <meta name="description" content="SUPERSTARS JASON AARON AND RAFA SANDOVAL UNLEASH A SHOCKING NEW TAKE ON THE LAST SON OF KRYPTON!">
        </head><body>
        <img src="https://blogger.googleusercontent.com/img/b/R29vZ2xl/cover.jpg">
        <div>Status: Ongoing</div>
        <table>
        <tr><td><a href="https://comichubfree.com/absolute-superman/issue-2">Absolute Superman Issue #2</a></td>
            <td class="chapter-date"><time datetime="2024-12-04">4-Dec-2024</time></td></tr>
        <tr><td><a href="https://comichubfree.com/absolute-superman/issue-1">Absolute Superman Issue #1</a></td>
            <td class="chapter-date"><time datetime="2024-11-06">6-Nov-2024</time></td></tr>
        </table>
        </body></html>
    """.trimIndent()

    private fun readerHtml(pages: Int) = buildString {
        append("<html><body><select name=\"page_select\" class=\"full-select\">")
        append("<option value=\"https://comichubfree.com/absolute-superman/issue-1\" selected>1</option>")
        for (p in 2..pages) {
            append("<option value=\"https://comichubfree.com/absolute-superman/issue-1/$p\">$p</option>")
        }
        append("</select>")
        append("<img src=\"https://comichubfree.com/favicon.png\">")
        append("</body></html>")
    }

    private fun pageHtml(page: Int) = """
        <html><body>
        <img src="https://comichubfree.com/favicon.png">
        <img src="https://comichubfree.com/absolute-superman/issue-1/294789/$page.jpg">
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/comic-list") -> MockResponse().setBody(listHtml)
                    path.startsWith("/comic-updates") -> MockResponse().setBody(listHtml)
                    path.startsWith("/action-comic") -> MockResponse().setBody(listHtml)
                    path.startsWith("/search-comic") -> MockResponse().setBody(listHtml)
                    path.startsWith("/comic/absolute-superman") -> MockResponse().setBody(detailHtml)
                    // čtečka: base = stránka 1 (s page_select), /N = per-page dokument s obrázkem
                    path.matches(Regex("/absolute-superman/issue-1/\\d+")) -> {
                        val p = path.removePrefix("/absolute-superman/issue-1/").toInt()
                        MockResponse().setBody(pageHtml(p))
                    }
                    path == "/absolute-superman/issue-1" -> MockResponse().setBody(
                        readerHtml(3).replace("</body>", "<img src=\"https://comichubfree.com/absolute-superman/issue-1/294789/1.jpg\"></body>")
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = ComicHubFreeSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses cards with title and deterministic cover`() = runTest {
        val result = source.getPopular(1)
        assertEquals(2, result.size)
        assertEquals("Absolute Superman", result[0].title)
        assertEquals("/comic/absolute-superman", result[0].url)
        assertEquals("https://comichubfree.com/images/series/absolute-superman.jpg", result[0].coverUrl)
        assertEquals("COMIC", result[0].contentType)
    }

    @Test
    fun `getPopular latest sortBy uses comic-updates`() = runTest {
        val result = source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertEquals(2, result.size)
    }

    @Test
    fun `genre filter uses genre-comic path`() = runTest {
        val result = source.getPopular(1, MangaFilter(genres = listOf("action")))
        assertEquals(2, result.size)
    }

    @Test
    fun `getMangaDetails extracts description status and cover`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("Absolute Superman", details.title)
        assertEquals("ongoing", details.status)
        assertTrue(details.description.orEmpty().contains("JASON AARON"))
    }

    @Test
    fun `getChapterList parses issues with dates sorted ascending`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(1.0f, chapters[0].chapterNumber)
        assertEquals(2.0f, chapters[1].chapterNumber)
        assertEquals("/absolute-superman/issue-1", chapters[0].url)
        assertTrue(chapters[0].dateUpload > 0)
        assertTrue(chapters[0].dateUpload < chapters[1].dateUpload)
    }

    @Test
    fun `getPageList walks per-page documents and extracts issue images`() = runTest {
        val manga = source.getPopular(1).first()
        val chapter = source.getChapterList(manga).first()
        val pages = source.getPageList(chapter)
        assertEquals(3, pages.size)
        assertEquals("https://comichubfree.com/absolute-superman/issue-1/294789/1.jpg", pages[0].url)
        assertEquals("https://comichubfree.com/absolute-superman/issue-1/294789/3.jpg", pages[2].url)
        // favicon se nesmí zamést mezi stránky
        assertTrue(pages.none { it.url.contains("favicon") })
    }

    @Test
    fun `getAvailableTags exposes genre taxonomy`() = runTest {
        val tags = source.getAvailableTags()
        assertTrue(tags.size >= 20)
        assertTrue(tags.any { it.id == "superhero" })
        assertTrue(tags.all { it.kind == "genre" })
    }
}
