package com.haise.jiyu.source.meowingtoons

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.domscraper.DomScraper
import com.haise.jiyu.source.domscraper.RenderedPage
import okhttp3.OkHttpClient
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
 * Parser nove HTMX sablony meowing webu (prepis 2026-12-13, overeno zive na
 * timelesstoons.net): SSR listing /recently-updated (article.ru-card), SSR search
 * /?q= (#series-grid), SSR detail + staticky chapter fragment endpoint
 * /?_chapters_html=1 (JSON rows_html), SSR stranky (img.reader-page[data-page]).
 * Plus adaptivni eskalace tier1->tier2 pro pripad vypnuti SSR listingu.
 */
class MeowingToonsEscalationTest {

    private lateinit var server: MockWebServer

    // ---- fixture odpovidajici zivemu markupu (zkracene, ale strukturalne verne) ----

    private val recentHtml = """
        <html><body>
        <article class="ru-card">
          <a class="ru-cover" href="/soul-blade-chronicles"><img class="ru-cover-img" data-src="https://wsrv.nl/?url=cdn.meowing.org/uploads/cov1.avif&amp;w=200&amp;q=55" src="data:image/gif;base64,x"></a>
          <h2 class="ru-title"><a href="/soul-blade-chronicles">Soul Blade Chronicles</a></h2>
          <a class="ru-row" href="/soul-blade-chronicles-chapter-11">Chapter 11</a>
        </article>
        <article class="ru-card">
          <a class="ru-cover" href="/second-series"><img class="ru-cover-img" data-src="https://wsrv.nl/?url=cdn.meowing.org/uploads/cov2.avif&amp;w=200&amp;q=55"></a>
          <h2 class="ru-title"><a href="/second-series">Second Series</a></h2>
        </article>
        </body></html>
    """.trimIndent()

    private val searchHtml = """
        <html><body>
        <div id="series-grid">
          <a href="/soul-blade-chronicles" data-type="manga" data-status="ongoing">
            <div><img alt="Soul Blade Chronicles" data-src="https://wsrv.nl/?url=cdn.meowing.org/uploads/cov1.avif&amp;w=200&amp;q=55"></div>
          </a>
          <a href="/recently-updated">nav link - neni manga</a>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <h1>Soul Blade Chronicles</h1>
        <p id="series-desc">Epic sword adventure.</p>
        <div><svg></svg>Ongoing series</div>
        <a href="/?browse&amp;tag%5B%5D=action">Action</a>
        <a href="/?browse&amp;tag%5B%5D=sci-fi">Sci-fi</a>
        <div id="chapters-list" class="custom-scrollbar" data-series-uid="uid123" data-series-slug="soul-blade-chronicles"></div>
        </body></html>
    """.trimIndent()

    // rows_html v JSON ma escapovane uvozovky - v Kotlin raw stringu je piseme primo
    // rows jako ciste HTML; JSON escaping dela helper programove (zadne rucni backslashe)
    private fun chaptersJson(rows: String, count: Int = 2): String {
        val escaped = rows.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return """{"success":true,"chapter_count":$count,"rows_html":"$escaped"}"""
    }

    private val chapterRow2 = """<a href="/soul-blade-chronicles-chapter-2" class="chapter-row" data-ch-uid="u2" data-ch-url="/soul-blade-chronicles-chapter-2" data-ch-label="Chapter 2" data-ch-locked="0" data-ch-date="2026-12-12T09:43:30+00:00">x</a>"""
    private val chapterRow1 = """<a href="/soul-blade-chronicles-chapter-1" class="chapter-row" data-ch-uid="u1" data-ch-url="/soul-blade-chronicles-chapter-1" data-ch-label="Chapter 1" data-ch-locked="0" data-ch-date="2026-12-01T09:43:30+00:00">x</a>"""
    private val chapterRows = chapterRow2 + "\n" + chapterRow1

    private val lockedRow = """<a href="/soul-blade-chronicles-chapter-5" class="chapter-row" data-ch-uid="u5" data-ch-url="/soul-blade-chronicles-chapter-5" data-ch-label="Chapter 5" data-ch-locked="1" data-ch-date="2026-12-12T09:43:30+00:00">x</a>"""


    private val chapterPageHtml = """
        <html><body>
        <div class="reader-page-ph"><img class="reader-page w-full block" data-page="1" src="https://cdn.meowing.org/uploads/p1.avif" alt="Page 1"></div>
        <div class="reader-page-ph"><img class="reader-page w-full block" data-page="2" src="https://cdn.meowing.org/uploads/p2.avif" alt="Page 2"></div>
        <div class="reader-page-ph"><img class="reader-page w-full block" data-page="10" src="https://cdn.meowing.org/uploads/p10.avif" alt="Page 10"></div>
        </body></html>
    """.trimIndent()

    // CSR shell - zadne ru-card v statickem html (simulace vypnuteho SSR)
    private val csrShellHtml = """
        <html><body><div id="app"></div><script>window.__APP__={}</script></body></html>
    """.trimIndent()

    private class FakeScraper(
        private val rendered: RenderedPage?,
    ) : DomScraper {
        var calls = 0
            private set

        override suspend fun renderHtml(
            url: String,
            waitSelector: String?,
            timeoutMs: Long,
            settleMs: Long,
        ): RenderedPage? {
            calls++
            return rendered
        }

        override suspend fun renderAndCapture(
            url: String,
            captureRegex: Regex,
            waitSelector: String?,
            timeoutMs: Long,
            settleMs: Long,
        ): RenderedPage? {
            calls++
            return rendered
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun dispatch(routes: Map<String, String>) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                val body = routes.entries.firstOrNull { (k, _) -> path.startsWith(k) }?.value
                    ?: return MockResponse().setResponseCode(404)
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
    }

    private fun source(scraper: DomScraper? = null) = MeowingToonsSource(
        id = "test", name = "Test", baseUrl = server.url("/").toString().trimEnd('/'),
        client = OkHttpClient(), domScraper = scraper,
    )

    // ---------- listing ----------

    @Test
    fun `listing z SSR karet - tituly, slugy, wsrv covery`() = runTest {
        dispatch(mapOf("/recently-updated" to recentHtml))
        val s = source()
        assertEquals(false, s.supportsSortOrder)
        val list = s.getPopular(1, MangaFilter())
        assertEquals(2, list.size)
        val first = list[0]
        assertEquals("Soul Blade Chronicles", first.title)
        assertTrue(first.url.endsWith("/soul-blade-chronicles"))
        // cover je plna wsrv URL vcetne parametru, entity dekodovane jsoupem
        assertEquals("https://wsrv.nl/?url=cdn.meowing.org/uploads/cov1.avif&w=200&q=55", first.coverUrl)
    }

    @Test
    fun `SSR listing se NEeskaluje do WebView - statika staci`() = runTest {
        dispatch(mapOf("/recently-updated" to recentHtml))
        val scraper = FakeScraper(RenderedPage(recentHtml, "", emptyList()))
        source(scraper).getPopular(1, MangaFilter())
        assertEquals(0, scraper.calls)
    }

    @Test
    fun `CSR shell listing eskaluje do WebView a parsuje hydratovany DOM`() = runTest {
        dispatch(mapOf("/recently-updated" to csrShellHtml))
        val scraper = FakeScraper(RenderedPage(recentHtml, "", emptyList()))
        val list = source(scraper).getPopular(1, MangaFilter())
        assertEquals(1, scraper.calls)
        assertEquals(2, list.size)
    }

    @Test
    fun `CSR shell bez scraperu vrati prazdno misto padu`() = runTest {
        dispatch(mapOf("/recently-updated" to csrShellHtml))
        assertTrue(source(null).getPopular(1, MangaFilter()).isEmpty())
    }

    // ---------- search ----------

    @Test
    fun `search parsuje series-grid a preskoci navigacni odkazy`() = runTest {
        dispatch(mapOf("/?q=" to searchHtml))
        val list = source().search("soul", 1, MangaFilter())
        assertEquals(1, list.size)
        assertEquals("Soul Blade Chronicles", list[0].title)
        assertTrue(list[0].url.endsWith("/soul-blade-chronicles"))
    }

    // ---------- detail ----------

    @Test
    fun `detail - title, desc, status badge, genres z browse linku`() = runTest {
        dispatch(mapOf("/soul-blade-chronicles" to detailHtml))
        val manga = SManga(sourceId = "test", url = server.url("/soul-blade-chronicles").toString(), title = "x", coverUrl = null)
        val d = source().getMangaDetails(manga)
        assertEquals("Soul Blade Chronicles", d.title)
        assertEquals("Epic sword adventure.", d.description)
        assertEquals("Ongoing", d.status)
        assertEquals(listOf("Action", "Sci-fi"), d.genres)
    }

    // ---------- kapitoly ----------

    @Test
    fun `kapitoly z fragment endpointu - cisla, datum, desc poradi`() = runTest {
        dispatch(mapOf(
            "/soul-blade-chronicles" to detailHtml,
            "/?_chapters_html=1" to chaptersJson(chapterRows),
        ))
        val manga = SManga(sourceId = "test", url = server.url("/soul-blade-chronicles").toString(), title = "x", coverUrl = null)
        val chapters = source().getChapterList(manga)
        assertEquals(2, chapters.size)
        // desc poradi - nejnovejsi prvni (konvence projektu)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals(1f, chapters[1].chapterNumber)
        assertTrue(chapters[0].url.endsWith("/soul-blade-chronicles-chapter-2"))
        assertEquals("Chapter 2", chapters[0].name)
        // ISO datum sparsovane (ne fallback now) - 2026-12-12 je v minulosti
        assertTrue(chapters[0].dateUpload < System.currentTimeMillis())
    }

    @Test
    fun `zamcene kapitoly se preskakuji`() = runTest {
        dispatch(mapOf(
            "/soul-blade-chronicles" to detailHtml,
            "/?_chapters_html=1" to chaptersJson(lockedRow + "\n" + chapterRows),
        ))
        val manga = SManga(sourceId = "test", url = server.url("/soul-blade-chronicles").toString(), title = "x", coverUrl = null)
        val chapters = source().getChapterList(manga)
        assertTrue(chapters.none { it.chapterNumber == 5f })
        assertEquals(2, chapters.size)
    }

    @Test
    fun `chapter paginace partu - iteruje dokud rows chodi`() = runTest {
        // part=0 vrati ch2, part=1 vrati ch1, part=2 prazdno -> stop
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                val body = when {
                    path.startsWith("/soul-blade-chronicles") -> detailHtml
                    path.contains("part=0") -> chaptersJson(chapterRows.split("\n")[0])
                    path.contains("part=1") -> chaptersJson(chapterRows.split("\n")[1])
                    path.contains("part=2") -> """{"success":true,"chapter_count":2,"rows_html":""}"""
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        val manga = SManga(sourceId = "test", url = server.url("/soul-blade-chronicles").toString(), title = "x", coverUrl = null)
        val chapters = source().getChapterList(manga)
        assertEquals(2, chapters.size)
    }

    @Test
    fun `detail bez chapters-list uid vrati prazdne kapitoly`() = runTest {
        dispatch(mapOf("/soul-blade-chronicles" to "<html><body><h1>x</h1></body></html>"))
        val manga = SManga(sourceId = "test", url = server.url("/soul-blade-chronicles").toString(), title = "x", coverUrl = null)
        assertTrue(source().getChapterList(manga).isEmpty())
    }

    // ---------- stranky ----------

    @Test
    fun `stranky razene podle data-page - ne DOM poradi`() = runTest {
        dispatch(mapOf("/soul-blade-chronicles-chapter-1" to chapterPageHtml))
        val ch = SChapter(sourceId = "test", mangaUrl = "m", url = server.url("/soul-blade-chronicles-chapter-1").toString(), name = "c", chapterNumber = 1f, dateUpload = 0L)
        val pages = source().getPageList(ch)
        assertEquals(3, pages.size)
        // fixture ma DOM poradi 1,2,10 -> data-page razeni: 1,2,10 (numericke, ne lexikalni)
        assertEquals("https://cdn.meowing.org/uploads/p1.avif", pages[0].imageUrl)
        assertEquals("https://cdn.meowing.org/uploads/p2.avif", pages[1].imageUrl)
        assertEquals("https://cdn.meowing.org/uploads/p10.avif", pages[2].imageUrl)
        assertEquals(0, pages[0].index)
    }
}
