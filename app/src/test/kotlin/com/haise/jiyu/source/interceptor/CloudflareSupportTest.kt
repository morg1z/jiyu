package com.haise.jiyu.source.interceptor

import android.content.Context
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CloudflareSupportTest {

    @Before
    fun setUp() = CloudflareUserAgent.resetForTest()

    // ── User-Agent ───────────────────────────────────────────────────────────

    @Test
    fun `the webview user agent is reduced to the real chrome shape and remembered`() {
        val context = mockk<Context>()
        val engine = "Mozilla/5.0 (Linux; Android 15; Pixel 9 Build/AP3A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/141.0.7390.43 Mobile Safari/537.36"
        val reduced = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36"
        var calls = 0
        assertEquals(reduced, CloudflareUserAgent.value(context) { calls++; engine })
        assertEquals(reduced, CloudflareUserAgent.value(context) { calls++; "jiny" })
        assertEquals("druhé volání se bere z paměti", 1, calls)
    }

    @Test
    fun `reduced ua takes the chromium major version from the engine ua`() {
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36",
            CloudflareUserAgent.reduceToChromeAndroidUa(
                "Mozilla/5.0 (Linux; Android 17; SM-S948B Build/CP2A; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/159.0.8154.107 Mobile Safari/537.36"
            ),
        )
        // Uz reduced vstup zustane reduced (major se zachova).
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36",
            CloudflareUserAgent.reduceToChromeAndroidUa(
                "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"
            ),
        )
        // Bez Chrome tokenu se vrati vstup beze zmeny - lepsi nez smysluprlny fallback.
        val exotic = "Mozilla/5.0 (Linux; Android 14) Gecko/20100101 Firefox/132.0"
        assertEquals(exotic, CloudflareUserAgent.reduceToChromeAndroidUa(exotic))
    }

    @Test
    fun `reducedChromeUaFromPackageVersion parses valid major and rejects invalid versions`() {
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36",
            CloudflareUserAgent.reducedChromeUaFromPackageVersion("159.0.8154.107"),
        )
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Mobile Safari/537.36",
            CloudflareUserAgent.reducedChromeUaFromPackageVersion(" 141.0.7390.43 "),
        )
        assertEquals(null, CloudflareUserAgent.reducedChromeUaFromPackageVersion(null))
        assertEquals(null, CloudflareUserAgent.reducedChromeUaFromPackageVersion("   "))
        assertEquals(null, CloudflareUserAgent.reducedChromeUaFromPackageVersion("webview-custom"))
    }

    @Test
    fun `an unusable engine user agent falls back to the constant without caching it`() {
        val context = mockk<Context>()
        assertEquals(CloudflareInterceptor.CHROME_UA, CloudflareUserAgent.value(context) { null })
        assertEquals(CloudflareInterceptor.CHROME_UA, CloudflareUserAgent.value(context) { "   " })
        assertEquals(CloudflareInterceptor.CHROME_UA, CloudflareUserAgent.value(context) { "Mozilla/5.0 (X11; Linux) Firefox/1" })
        // Když se UA později podaří zjistit, použije se (v reduced tvaru).
        val real = "Mozilla/5.0 (Linux; Android 14) Chrome/140 Mobile"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36",
            CloudflareUserAgent.value(context) { real },
        )
    }

    // ── SolveTracker ─────────────────────────────────────────────────────────

    @Test
    fun `solved only after consecutive ok probes with the clearance cookie`() {
        val t = SolveTracker(requiredStable = 2)
        assertFalse(t.onPoll(false, "ok"))
        assertFalse("jeden ok průchod nestačí", t.onPoll(true, "ok"))
        assertTrue(t.onPoll(true, "ok"))
    }

    @Test
    fun `a wait state or a lost cookie resets the streak`() {
        val t = SolveTracker(requiredStable = 2)
        assertFalse(t.onPoll(true, "ok"))
        assertFalse(t.onPoll(true, "wait"))
        assertFalse("po přerušení se počítá znovu", t.onPoll(true, "ok"))
        assertFalse(t.onPoll(false, null))
        assertFalse(t.onPoll(true, "ok"))
        assertTrue(t.onPoll(true, "ok"))
    }

    @Test
    fun `an unusual page is accepted after enough cookie only polls`() {
        // Escape hatch je pro stranky, kde stav NELZE zjistit (null) - napr. custom
        // JS brany s neobvyklou strukturou, kam CF_PAGE_STATE_JS nesahne.
        val t = SolveTracker(requiredStable = 2, maxCookieOnlyPolls = 4)
        assertFalse(t.onPoll(true, null))
        assertFalse(t.onPoll(true, null))
        assertFalse(t.onPoll(true, "error"))
        assertTrue(t.onPoll(true, null))
    }

    @Test
    fun `an active wait state never counts toward cookie only acceptance`() {
        // Standardni CF managed challenge: stranka aktivne hlasi wait a cf cookies
        // jsou pritomne od zacatku - force-acceptance by prijala nekompletni reseni
        // jeste pred dobehnutim vyzvy (on-device regrese, harness fail za ~4s).
        val t = SolveTracker(requiredStable = 2, maxCookieOnlyPolls = 4)
        repeat(20) { assertFalse(t.onPoll(true, "wait")) }
        // Teprve kdyz wait zmizi (vyzva doresena / prestala se detekovat), pocita se znovu.
        assertFalse(t.onPoll(true, null))
        assertFalse(t.onPoll(true, null))
        assertFalse(t.onPoll(true, null))
        assertTrue(t.onPoll(true, null))
    }

    // ── čištění cookies ──────────────────────────────────────────────────────

    private class FakeEditor(private val header: String?) : CookieEditor {
        val set = mutableListOf<String>()
        var flushed = false
        override fun cookieHeader(url: String) = header
        override fun set(url: String, cookie: String) { set += cookie }
        override fun flush() { flushed = true }
    }

    @Test
    fun `only cloudflare cookies are expired, on the host and its parent domains`() {
        val editor = FakeEditor("session=abc; cf_clearance=xyz; lang=cs; __cf_bm=q")
        CloudflareCookies.clear("https://www.site.example.com/manga/", editor)

        val names = editor.set.map { it.substringBefore('=') }.toSet()
        assertEquals(setOf("cf_clearance", "__cf_bm"), names)
        assertTrue(editor.set.all { it.contains("Max-Age=0") })
        assertTrue(editor.set.any { it.contains("Domain=www.site.example.com") })
        assertTrue(editor.set.any { it.contains("Domain=.example.com") })
        assertFalse("bez domény nejvyšší úrovně", editor.set.any { it.endsWith("Domain=com") || it.endsWith("Domain=.com") })
        assertTrue(editor.flushed)
    }

    @Test
    fun `nothing happens when there are no cloudflare cookies or the url is invalid`() {
        val none = FakeEditor("session=abc; lang=cs")
        CloudflareCookies.clear("https://site.test/", none)
        assertTrue(none.set.isEmpty())
        assertFalse(none.flushed)

        val bad = FakeEditor("cf_clearance=x")
        CloudflareCookies.clear("not a url", bad)
        assertTrue(bad.set.isEmpty())
    }

    @Test
    fun `cloudflare cookie names and parent domains`() {
        assertTrue(CloudflareCookies.isCloudflareCookie("cf_clearance"))
        assertTrue(CloudflareCookies.isCloudflareCookie("cf_chl_rc_ni"))
        assertTrue(CloudflareCookies.isCloudflareCookie("_cfuvid"))
        assertFalse(CloudflareCookies.isCloudflareCookie("session"))
        assertFalse(CloudflareCookies.isCloudflareCookie("xcf_clearance"))
        assertEquals(listOf("a.b.site.com", "b.site.com", "site.com"), CloudflareCookies.hostAndParents("a.b.site.com"))
        assertEquals(listOf("site.com"), CloudflareCookies.hostAndParents("site.com"))
    }

    // ── CF_PAGE_STATE_JS full-match title regexes (audit CF-14) ──────────────

    @Test
    fun `CF_PAGE_STATE_JS title heuristics use full match and do not stall on legitimate localized titles`() {
        val waitMatch = Regex("""if \(/([^/]+)/\.test\(title\)\) return 'wait';""").find(CF_PAGE_STATE_JS)
        val errorMatch = Regex("""if \(/([^/]+)/\.test\(title\)\) return 'error';""").find(CF_PAGE_STATE_JS)
        assertTrue("wait regex missing from CF_PAGE_STATE_JS", waitMatch != null)
        assertTrue("error regex missing from CF_PAGE_STATE_JS", errorMatch != null)

        val waitRegex = Regex(waitMatch!!.groupValues[1])
        val errorRegex = Regex(errorMatch!!.groupValues[1])

        // Genuine challenge titles must match
        assertTrue(waitRegex.containsMatchIn("just a moment..."))
        assertTrue(waitRegex.containsMatchIn("un instant…"))
        assertTrue(waitRegex.containsMatchIn("okamžik…"))
        assertTrue(waitRegex.containsMatchIn("chwileczkę..."))
        assertTrue(errorRegex.containsMatchIn("attention required! | cloudflare"))
        assertTrue(errorRegex.containsMatchIn("access denied"))

        // Legitimate localized manga titles containing challenge phrases must NOT match
        assertFalse(waitRegex.containsMatchIn("un instant de bonheur - scan vf"))
        assertFalse(waitRegex.containsMatchIn("bir dakika - manga oku"))
        assertFalse(waitRegex.containsMatchIn("just a moment ago chapter 1"))
        assertFalse(errorRegex.containsMatchIn("access denied: the story of a hacker"))
    }
}
