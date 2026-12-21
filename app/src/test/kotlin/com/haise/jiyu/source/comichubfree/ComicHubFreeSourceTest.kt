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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * ComicHubFree - fixtures podle živého probu 2026-12-15:
 * - popular `/popular-comic`: karty `a.image` s lazyload `<img data-src>` (src je base64
 *   placeholder), cover soubory číslované interním ID serie - ze slugu neodvoditelné
 * - detail: `table.chapter-list` s `<time datetime>`, kapitoly `/{slug}/issue-N`
 *   i ne-issue typy (`annual-N`); one-shoty tabulku nemají, jen READ NOW `/{slug}/full`
 * - čtečka `select[name=page_select]`, obrázek `/{slug}/{kap}/{interni-id}/{strana}.jpg`
 */
class ComicHubFreeSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ComicHubFreeSource

    // karty ve tvaru živého /popular-comic: lazyload img, base64 src + data-src cover
    private val popularHtml = """
        <html><body>
        <div class="cartoon-box"><a href="https://comichubfree.com/comic/absolute-superman" class="image" itemprop="url">
          <img class="lazyload" src="data:image/png;base64,iVBORw0KGgo=" width="80" height="104"
               data-src="https://comichubfree.com/images/series/5101.jpg" alt="Comic cover for Absolute Superman"></a>
          <a href="https://comichubfree.com/comic/absolute-superman" class="name"><span itemprop="name">Absolute Superman</span></a></div>
        <div class="cartoon-box"><a href="https://comichubfree.com/comic/batman-2025" class="image" itemprop="url">
          <img class="lazyload" src="data:image/png;base64,iVBORw0KGgo=" width="80" height="104"
               data-src="https://comichubfree.com/images/series/5300.jpg" alt="Comic cover for Batman (2025)"></a>
          <a href="https://comichubfree.com/comic/batman-2025" class="name"><span itemprop="name">Batman (2025)</span></a></div>
        </body></html>
    """.trimIndent()

    // /comic-updates: hl-box karty bez obrázků, titulek v span[itemprop=name]
    private val updatesHtml = """
        <html><body>
        <div class="hl-box" itemscope itemtype="https://schema.org/ComicSeries">
          <div class="hlb-t"><a href="https://comichubfree.com/comic/absolute-superman" class="hlb-name" itemprop="url">
            <span itemprop="name">Absolute Superman</span></a></div>
          <ul class="hlb-list"><li><a href="https://comichubfree.com/absolute-superman/issue-2">Absolute Superman Issue #2</a></li></ul>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head>
        <title>Absolute Superman Comics Online | ComicHubFree</title>
        <meta name="description" content="SUPERSTARS JASON AARON AND RAFA SANDOVAL UNLEASH A SHOCKING NEW TAKE ON THE LAST SON OF KRYPTON!">
        </head><body>
        <img src="https://blogger.googleusercontent.com/img/b/R29vZ2xl/cover.jpg">
        <div>Status: Ongoing</div>
        <table class="table chapter-list"><tbody id="list">
        <tr><td><a href="https://comichubfree.com/absolute-superman/annual-1">Absolute Superman Annual 1</a></td>
            <td class="chapter-date"><time datetime="2025-10-19">19-Oct-2025</time></td></tr>
        <tr><td><a href="https://comichubfree.com/absolute-superman/issue-2">Absolute Superman Issue #2</a></td>
            <td class="chapter-date"><time datetime="2024-12-04">4-Dec-2024</time></td></tr>
        <tr><td><a href="https://comichubfree.com/absolute-superman/issue-1">Absolute Superman Issue #1</a></td>
            <td class="chapter-date"><time datetime="2024-11-06">6-Nov-2024</time></td></tr>
        </tbody></table>
        </body></html>
    """.trimIndent()

    // one-shot: žádná tabulka kapitol, jen READ NOW na /full
    private val oneshotDetailHtml = """
        <html><head><title>.357! Comics Online | ComicHubFree</title></head><body>
        <div>Status: Completed</div>
        <a href="https://comichubfree.com/357/full">READ NOW</a>
        </body></html>
    """.trimIndent()

    private fun readerHtml(slugPath: String, pages: Int, withImage: Boolean) = buildString {
        append("<html><body><select name=\"page_select\" class=\"full-select\">")
        append("<option value=\"https://comichubfree.com/$slugPath\" selected>1</option>")
        for (p in 2..pages) {
            append("<option value=\"https://comichubfree.com/$slugPath/$p\">$p</option>")
        }
        append("</select>")
        append("<img src=\"https://comichubfree.com/images/site/comichubfree-share.jpg\">")
        if (withImage) {
            append("<img src=\"https://comichubfree.com/$slugPath/294789/1.jpg\">")
        }
        append("</body></html>")
    }

    private fun pageHtml(slugPath: String, page: Int) = """
        <html><body>
        <img src="https://comichubfree.com/images/site/comichubfree-share.jpg">
        <img src="https://comichubfree.com/$slugPath/294789/$page.jpg">
        </body></html>
    """.trimIndent()

    // all-pages dokument podle živého probu 2026-12-21 (invincible/issue-127/all):
    // první strana v src, zbytek lazyload v data-src se src=loading placeholder;
    // schema.org markup v hlavičce opakuje první obrázek (dedup test)
    private fun allPagesHtml(slugPath: String, pages: Int) = buildString {
        append("<html><head>")
        append("<script type=\"application/ld+json\">{\"image\":\"https://comichubfree.com/$slugPath/294789/1.jpg\"}</script>")
        append("</head><body>")
        for (p in 1..pages) {
            if (p == 1) {
                append("<img class=\"chapter_img\" src=\"https://comichubfree.com/$slugPath/294789/1.jpg\" alt=\"page 1\">")
            } else {
                append("<img class=\"chapter_img lazyload\" src=\"https://comichubfree.com/images/site/loading-small.gif\" data-src=\"https://comichubfree.com/$slugPath/294789/$p.jpg\" alt=\"page $p\">")
            }
        }
        append("</body></html>")
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/popular-comic") -> MockResponse().setBody(popularHtml)
                    path.startsWith("/comic-updates") -> MockResponse().setBody(updatesHtml)
                    path.startsWith("/action-comic") -> MockResponse().setBody(popularHtml)
                    path.startsWith("/search-comic") -> MockResponse().setBody(popularHtml)
                    path.startsWith("/comic/absolute-superman") -> MockResponse().setBody(detailHtml)
                    path.startsWith("/comic/357") -> MockResponse().setBody(oneshotDetailHtml)
                    path.matches(Regex("/absolute-superman/issue-1/\\d+")) -> {
                        val p = path.removePrefix("/absolute-superman/issue-1/").toInt()
                        MockResponse().setBody(pageHtml("absolute-superman/issue-1", p))
                    }
                    path == "/absolute-superman/issue-1" -> MockResponse().setBody(
                        readerHtml("absolute-superman/issue-1", 3, withImage = true)
                    )
                    // issue-2 má /all dokument - primární cesta; issue-1 /all nemá
                    // (404 z else větve) a slouží jako test per-page fallbacku
                    path == "/absolute-superman/issue-2/all" -> MockResponse().setBody(
                        allPagesHtml("absolute-superman/issue-2", 5)
                    )
                    path.matches(Regex("/357/full/\\d+")) -> {
                        val p = path.removePrefix("/357/full/").toInt()
                        MockResponse().setBody(pageHtml("357/full", p))
                    }
                    path == "/357/full" -> MockResponse().setBody(
                        readerHtml("357/full", 2, withImage = true)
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
    fun `getPopular parses rich cards with lazyload data-src cover`() = runTest {
        val result = source.getPopular(1)
        assertEquals(2, result.size)
        assertEquals("Absolute Superman", result[0].title)
        assertEquals("/comic/absolute-superman", result[0].url)
        // cover z data-src, ne base64 placeholder src
        assertEquals("https://comichubfree.com/images/series/5101.jpg", result[0].coverUrl)
        assertEquals("COMIC", result[0].contentType)
    }

    @Test
    fun `getPopular latest sortBy reads comic-updates hl-box cards without covers`() = runTest {
        val result = source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertEquals(1, result.size)
        assertEquals("Absolute Superman", result[0].title)
        // updates karty obrázky nemají - cover zůstane prázdný (UI placeholder),
        // slug-based fallback by ukazoval cizí komiks (číselná interní ID)
        assertNull(result[0].coverUrl)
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
    fun `getChapterList parses issues and annuals with dates sorted ascending`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(3, chapters.size)
        // vzestupně: issue-1 (1.0), annual-1 (1.0+0.3 offset), issue-2 (2.0)
        assertEquals(1.0f, chapters[0].chapterNumber)
        assertEquals(1.3f, chapters[1].chapterNumber)
        assertEquals("/absolute-superman/annual-1", chapters[1].url)
        assertEquals(2.0f, chapters[2].chapterNumber)
        assertEquals("/absolute-superman/issue-2", chapters[2].url)
        assertTrue(chapters[0].dateUpload > 0)
        assertTrue(chapters[0].dateUpload < chapters[2].dateUpload)
    }

    @Test
    fun `getChapterList synthesizes single full chapter for one-shots`() = runTest {
        val manga = com.haise.jiyu.source.SManga(
            sourceId = "comichubfree", url = "/comic/357", title = ".357!", coverUrl = null, contentType = "COMIC",
        )
        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals("/357/full", chapters[0].url)
        assertEquals(1.0f, chapters[0].chapterNumber)
    }

    @Test
    fun `getPageList walks per-page documents and extracts numbered images`() = runTest {
        val manga = source.getPopular(1).first()
        val chapter = source.getChapterList(manga).first { it.url.contains("issue-1") }
        val pages = source.getPageList(chapter)
        assertEquals(3, pages.size)
        assertEquals("https://comichubfree.com/absolute-superman/issue-1/294789/1.jpg", pages[0].url)
        assertEquals("https://comichubfree.com/absolute-superman/issue-1/294789/3.jpg", pages[2].url)
        // share/logo obrázky se nesmí zamést mezi stránky
        assertTrue(pages.none { it.url.contains("images/site") })
    }

    @Test
    fun `getPageList prefers all-pages document in single request`() = runTest {
        val manga = source.getPopular(1).first()
        val chapter = source.getChapterList(manga).first { it.url.endsWith("issue-2") }
        val pages = source.getPageList(chapter)
        assertEquals(5, pages.size)
        // seřazené podle číselného segmentu, indexy 0..4
        assertEquals("https://comichubfree.com/absolute-superman/issue-2/294789/1.jpg", pages[0].url)
        assertEquals("https://comichubfree.com/absolute-superman/issue-2/294789/5.jpg", pages[4].url)
        // loading placeholder se nepropagoval - lazyload strany přečteny z data-src
        assertTrue(pages.none { it.url.contains("images/site") })
    }

    @Test
    fun `getPageList falls back to per-page when all-pages document missing`() = runTest {
        // issue-1 /all v mocku nemá (404) - implicitní test fallbacku: výsledek musí
        // být stejný jako před zavedením /all cesty
        val manga = source.getPopular(1).first()
        val chapter = source.getChapterList(manga).first { it.url.contains("issue-1") }
        val pages = source.getPageList(chapter)
        assertEquals(3, pages.size)
        assertEquals("https://comichubfree.com/absolute-superman/issue-1/294789/1.jpg", pages[0].url)
    }

    @Test
    fun `getPageList reads one-shot full chapters`() = runTest {
        val manga = com.haise.jiyu.source.SManga(
            sourceId = "comichubfree", url = "/comic/357", title = ".357!", coverUrl = null, contentType = "COMIC",
        )
        val chapter = source.getChapterList(manga).first()
        val pages = source.getPageList(chapter)
        assertEquals(2, pages.size)
        assertEquals("https://comichubfree.com/357/full/294789/1.jpg", pages[0].url)
    }

    @Test
    fun `getAvailableTags exposes genre taxonomy`() = runTest {
        val tags = source.getAvailableTags()
        assertTrue(tags.size >= 20)
        assertTrue(tags.any { it.id == "superhero" })
        assertTrue(tags.all { it.kind == "genre" })
    }
}
