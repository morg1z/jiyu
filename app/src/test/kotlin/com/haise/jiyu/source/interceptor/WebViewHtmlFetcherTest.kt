package com.haise.jiyu.source.interceptor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
