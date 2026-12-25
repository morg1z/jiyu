package com.haise.jiyu.source.interceptor

import android.content.Context
import android.os.Handler
import io.mockk.mockk
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WebViewHtmlFetcherTest {

    @Test
    fun `challenge titles in any locale are detected`() {
        assertTrue(WebViewHtmlFetcher.looksLikeChallengeHtml("""<html><head><title>Just a moment...</title></head><body>x</body></html>"""))
        assertTrue(WebViewHtmlFetcher.looksLikeChallengeHtml("""<html><head><title>Okamžik…</title></head><body>x</body></html>"""))
        assertTrue(WebViewHtmlFetcher.looksLikeChallengeHtml("""<html><head><title>Un instant...</title></head><body>x</body></html>"""))
        assertTrue(WebViewHtmlFetcher.looksLikeChallengeHtml("""<html><head><title>Chwileczkę…</title></head><body>x</body></html>"""))
    }

    @Test
    fun `hard block titles are detected`() {
        assertTrue(WebViewHtmlFetcher.looksLikeChallengeHtml("""<html><head><title>Attention Required! | Cloudflare</title></head><body>x</body></html>"""))
    }

    @Test
    fun `small pages with multiple cf markers are detected`() {
        val html = """<html><head><title>Site</title><script src="x"></script></head>
            <body><div id="challenge-running"></div><script>window._cf_chl_opt={};</script></body></html>"""
        assertTrue(WebViewHtmlFetcher.looksLikeChallengeHtml(html))
    }

    @Test
    fun `large challenge in a language missing from the title list is detected`() {
        val html = """<html lang="nl"><head><title>Een ogenblik geduld</title></head><body>
            <script>(function(){window._cf_chl_opt = {cvId: '3'};})();</script>${"<p>x</p>".repeat(6_000)}</body></html>"""
        assertTrue(html.length > 45_000)
        assertTrue(WebViewHtmlFetcher.looksLikeChallengeHtml(html))
    }

    @Test
    fun `real large catalog pages are not challenges even with cf beacon scripts`() {
        // Skutecne stranky za CF casto obsahuji "challenge-platform" beacon (mangahub mereni) -
        // samotny vyskyt nesmi znamenat vyzvu, jinak by fallback nikdy nic neserviroval.
        val big = buildString {
            append("""<html><head><title>Mangahub - Lire Manga</title>""")
            append("""<script src="https://challenges.cloudflare.com/turnstile/beacon.js"></script>""")
            append("</head><body>")
            repeat(500) { append("<div class=\"manga-item\">title $it with some longer text content</div>") }
            append("</body></html>")
        }
        assertTrue("fixture musi byt velka stranka", big.length > 30_000)
        assertFalse(WebViewHtmlFetcher.looksLikeChallengeHtml(big))
    }

    @Test
    fun `real small pages without cf markers are not challenges`() {
        val html = """<html><head><title>Manga detail</title></head><body><h1>Title</h1><p>desc</p></body></html>"""
        assertFalse(WebViewHtmlFetcher.looksLikeChallengeHtml(html))
    }

    @Test
    fun `real french titles containing challenge phrases are not challenges`() {
        // "un instant" je bezna francouzska fraze - titulek katalogu/detaily ji muze
        // legitimne obsahovat; full-match semantika ho nesmi oznacit jako vyzvu.
        val html = """<html><head><title>Un instant de bonheur - Scan VF</title></head><body><h1>manga</h1></body></html>"""
        assertFalse(WebViewHtmlFetcher.looksLikeChallengeHtml(html))
    }

    @Test
    fun `small page with a single weak marker is not enough`() {
        // Jeden slaby marker muze byt nahoda (zdrojovy text, zmineny nazev) - vyzaduje se kombinace.
        val html = """<html><head><title>Detail</title></head><body><div>turnstile jako slovo v textu a challenges.cloudflare.com zminka</div></body></html>"""
        assertFalse(WebViewHtmlFetcher.looksLikeChallengeHtml(html))
    }

    // ── CF-11: Navigation allowlist & synthetic response fidelity ───────────

    @Test
    fun `navigation allowlist permits same host, subdomain, and www apex but blocks cross-domain and spoofed hosts`() {
        assertTrue(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "https://manga.example/catalog"))
        assertTrue(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "https://cdn.manga.example/page"))
        assertTrue(isAllowedWebViewNavigation("https://www.manga.example".toHttpUrl(), "https://manga.example/catalog"))
        assertFalse(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "https://evil.example/phish"))
        assertFalse(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "https://evil-manga.example/"))
        assertFalse(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "https://manga.example.evil.com/"))
        assertFalse(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "chrome-error://chromewebdata/"))
        assertFalse(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "file:///etc/hosts"))
        assertFalse(isAllowedWebViewNavigation("https://manga.example".toHttpUrl(), "javascript:alert(1)"))
    }

    @Test
    fun `synthetic response rebases finalUrl, propagates HTTP error codes, and rejects cross-host redirects`() {
        val req = Request.Builder().url("https://manga.example/old-slug").build()

        val redirected = WebViewHtmlFetcher.Fetched(
            html = "<html><body>real page</body></html>",
            finalUrl = "https://www.manga.example/new-slug",
            status = 200,
            contentType = "text/html; charset=utf-8",
        )
        val okResp = buildSyntheticWebViewResponse(req, redirected)
        assertNotNull(okResp)
        assertEquals(200, okResp!!.code)
        assertEquals("https://www.manga.example/new-slug", okResp.request.url.toString())
        assertTrue(okResp.isSuccessful)

        val notFound = WebViewHtmlFetcher.Fetched(
            html = "<html><body>Not Found</body></html>",
            finalUrl = "https://manga.example/old-slug",
            status = 404,
            contentType = "text/html",
        )
        val errResp = buildSyntheticWebViewResponse(req, notFound)
        assertNotNull(errResp)
        assertEquals(404, errResp!!.code)
        assertFalse("HTTP 404 from WebView must not masquerade as 200 OK", errResp.isSuccessful)

        val hijacked = WebViewHtmlFetcher.Fetched(
            html = "<html><body>parked ad domain</body></html>",
            finalUrl = "https://parked-ads.example/landing",
            status = 200,
            contentType = "text/html",
        )
        assertNull("cross-domain redirect must be rejected", buildSyntheticWebViewResponse(req, hijacked))
    }

    // ── CF-12: Captured DOM URL matching & short-TTL BrowserHtmlCache ───────

    @Test
    fun `captured DOM compatibility requires matching path and query parameters`() {
        val req = "https://manga.example/catalog?page=2#top".toHttpUrl()
        assertTrue(isCapturedDomCompatible(req, "https://manga.example/catalog/?page=2"))
        assertFalse("query mismatch must not serve wrong page", isCapturedDomCompatible(req, "https://manga.example/catalog?page=1"))
        assertFalse("root page must not be served for deep path", isCapturedDomCompatible(req, "https://manga.example/"))
        assertFalse("different host must be rejected", isCapturedDomCompatible(req, "https://other.example/catalog?page=2"))
    }

    @Test
    fun `BrowserHtmlCache caches 2xx entries per full URL, expires by TTL, skips errors and clears per host`() {
        val cache = BrowserHtmlCache(maxEntries = 4, ttlMs = TimeUnit.MINUTES.toMillis(3), maxEntryChars = 1_000)
        fun request(url: String) = Request.Builder().url(url).build()
        val now = 10_000_000L
        val page1 = WebViewHtmlFetcher.Fetched("<html>page1</html>", "https://a.example/list?p=1", 200, "text/html")
        val page2 = WebViewHtmlFetcher.Fetched("<html>page2</html>", "https://a.example/list?p=2", 200, "text/html")
        val other = WebViewHtmlFetcher.Fetched("<html>other</html>", "https://b.example/list", 200, "text/html")
        val err = WebViewHtmlFetcher.Fetched("<html>404</html>", "https://a.example/missing", 404, "text/html")
        val huge = WebViewHtmlFetcher.Fetched("x".repeat(1_001), "https://a.example/huge", 200, "text/html")

        cache.put(request("https://a.example/list?p=1"), null, page1, now)
        cache.put(request("https://a.example/list?p=2"), null, page2, now)
        cache.put(request("https://b.example/list"), null, other, now)
        cache.put(request("https://a.example/missing"), null, err, now)
        cache.put(request("https://a.example/huge"), null, huge, now)

        assertEquals(page1, cache.get(request("https://a.example/list?p=1"), null, now + 1_000))
        assertEquals(page2, cache.get(request("https://a.example/list?p=2"), null, now + 1_000))
        assertNull("non-2xx responses must not be cached", cache.get(request("https://a.example/missing"), null, now + 1_000))
        assertNull("oversized entries must not be cached", cache.get(request("https://a.example/huge"), null, now + 1_000))
        assertNull("expired entries must return null", cache.get(request("https://a.example/list?p=1"), null, now + TimeUnit.MINUTES.toMillis(3)))

        cache.clearHost("a.example")
        assertNull(cache.get(request("https://a.example/list?p=2"), null, now + 1_000))
        assertEquals("clearHost must not evict unrelated host", other, cache.get(request("https://b.example/list"), null, now + 1_000))
    }

    // ── CF-05: Pre-cancelled fetch returns immediately without creating WebView ──

    @Test
    fun `cancelled fetch returns null immediately without touching Android WebView`() {
        val fetcher = WebViewHtmlFetcher(mockk<Context>(), mockk<Handler>())
        assertNull(fetcher.fetch("https://manga.example/catalog", isCancelled = { true }))
    }

    @Test
    fun `reject downgrade port changes userinfo and ambiguous captures`() {
        val target = "https://manga.example/page".toHttpUrl()
        for (candidate in listOf("http://manga.example/page", "https://manga.example:444/page",
            "https://user@manga.example/page", "https://manga.example.evil.org/page")) {
            assertFalse(candidate, isAllowedWebViewNavigation(target, candidate))
        }
        assertFalse(isCapturedDomCompatible(target, null))
        assertFalse(isCapturedDomCompatible(target, "https://cdn.manga.example/page"))
        val req = Request.Builder().url(target).header("Authorization", "test").header("Cookie", "test").build()
        val fetched = WebViewHtmlFetcher.Fetched("text", "https://www.manga.example/page")
        val response = requireNotNull(buildSyntheticWebViewResponse(req, fetched))
        assertNull(response.request.header("Cookie"))
        assertNull(response.request.header("Authorization"))
        assertNull(buildSyntheticWebViewResponse(req.newBuilder().head().build(), fetched))
    }

    @Test
    fun `never reuse across a session or store personalized or redirected content`() {
        val cache = BrowserHtmlCache(maxEntries = 1)
        val req = Request.Builder().url("https://a.example/list").build()
        val page = WebViewHtmlFetcher.Fetched("text", req.url.toString(), 200, "text/html")
        for (header in listOf("Authorization", "Cookie", "Cache-Control", "X-Api-Key", "Range")) {
            val private = req.newBuilder().header(header, "no-store").build()
            cache.put(req, null, page)
            assertNull(cache.get(private, null))
            cache.put(private, null, page)
            assertNull(cache.get(req, null))
        }
        cache.put(req, "session=test", page)
        assertNull(cache.get(req, null))
        cache.put(req, null, page)
        assertNull(cache.get(req, "session=test"))
        assertNull(cache.get(req, null))
        cache.put(req, null, page.copy(contentType = "application/json"))
        assertNull(cache.get(req, null))
        cache.put(req, null, page.copy(finalUrl = "https://a.example/login"))
        assertNull(cache.get(req, null))
        cache.put(req, null, page)
        val other = req.newBuilder().url("https://a.example/next").build()
        cache.put(other, null, page.copy(finalUrl = other.url.toString()))
        assertNull(cache.get(req, null))
        assertEquals(page.html, cache.get(other, null)?.html)
    }

    @Test
    fun `same host waiter cancels while other hosts proceed under churn`() {
        val locks = HostRequestLocks()
        val pool = Executors.newSingleThreadExecutor()
        try {
            locks.acquire("a") { false }.use {
                repeat(150) { locks.acquire("b$it") { false }.close() }
                val started = CountDownLatch(1)
                val cancel = AtomicBoolean()
                val waiter = pool.submit<Boolean> {
                    try {
                        locks.acquire("a") { started.countDown(); cancel.get() }.close()
                        false
                    } catch (_: InterruptedIOException) { true }
                }
                assertTrue(started.await(2, TimeUnit.SECONDS))
                assertFalse(waiter.isDone)
                cancel.set(true)
                assertTrue(waiter.get(2, TimeUnit.SECONDS))
            }
            pool.submit { locks.acquire("a") { false }.close() }.get(2, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }
}
