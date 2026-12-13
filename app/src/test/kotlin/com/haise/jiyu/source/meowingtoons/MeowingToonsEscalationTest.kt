package com.haise.jiyu.source.meowingtoons

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.domscraper.DomScraper
import com.haise.jiyu.source.domscraper.RenderedPage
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
 * Adaptivni eskalace tier1->tier2 (docs/scraping/TIERED_EXTRACTION.md):
 * staticky HTML s kartami se pouzeze bez scraperu; CSR shell (bez series linku)
 * spusti WebView render a parsuje se hydratovany DOM; bez scraperu se vrati
 * staticke (prazdne) vysledky misto padu.
 */
class MeowingToonsEscalationTest {

    private lateinit var server: MockWebServer

    // karta odpovidajici realite: a[href^=/series/] v button s tags, title v attr
    private val ssrHtml = """
        <html><body>
        <button tags='["action"]'><a href="/series/test-title" title="Test Title"><div style="background-image:url('https://cdn.meowing.org/uploads/cover1')"></div></a></button>
        </body></html>
    """.trimIndent()

    // CSR shell - zadne series linky, jen app boot payload (stav asmotoon po redesignu)
    private val csrShellHtml = """
        <html><body><div id="app"></div><script>window.__APP__={lmOffset:0}</script></body></html>
    """.trimIndent()

    // hydratovany DOM, ktery by WebView vratil po spusteni JS
    private val hydratedHtml = ssrHtml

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

    private fun serve(body: String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody(body)
        }
    }

    @Test
    fun `static SSR with cards is used without touching scraper`() = runTest {
        serve(ssrHtml)
        val scraper = FakeScraper(RenderedPage(hydratedHtml, "https://x/"))
        val source = MeowingToonsSource("test", "Test", "https://example.com", redirectingClient(server), scraper)
        val result = source.getPopular(1, MangaFilter())
        assertEquals(1, result.size)
        assertEquals("Test Title", result[0].title)
        assertEquals(0, scraper.calls)
    }

    @Test
    fun `CSR shell escalates to rendered DOM and parses same selectors`() = runTest {
        serve(csrShellHtml)
        val scraper = FakeScraper(RenderedPage(hydratedHtml, "https://x/library/"))
        val source = MeowingToonsSource("test", "Test", "https://example.com", redirectingClient(server), scraper)
        val result = source.getPopular(1, MangaFilter())
        assertEquals(1, result.size)
        assertEquals("Test Title", result[0].title)
        assertEquals(1, scraper.calls)
    }

    @Test
    fun `CSR shell without scraper returns empty instead of crash`() = runTest {
        serve(csrShellHtml)
        val source = MeowingToonsSource("test", "Test", "https://example.com", redirectingClient(server), null)
        val result = source.getPopular(1, MangaFilter())
        assertTrue(result.isEmpty())
    }

    @Test
    fun `rendered DOM without series falls back to static result`() = runTest {
        serve(csrShellHtml)
        // renderer bezel, ale DOM je porad prazdny (web zmenil strukturu uplne)
        val scraper = FakeScraper(RenderedPage(csrShellHtml, "https://x/library/"))
        val source = MeowingToonsSource("test", "Test", "https://example.com", redirectingClient(server), scraper)
        val result = source.getPopular(1, MangaFilter())
        assertTrue(result.isEmpty())
        assertEquals(1, scraper.calls)
    }

    @Test
    fun `scraper failure falls back to static result`() = runTest {
        serve(csrShellHtml)
        val scraper = FakeScraper(null)
        val source = MeowingToonsSource("test", "Test", "https://example.com", redirectingClient(server), scraper)
        val result = source.getPopular(1, MangaFilter())
        assertTrue(result.isEmpty())
    }
}
