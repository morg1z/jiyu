package com.haise.jiyu.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WebViewHardeningTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("src/main/kotlin/$relativePath"),
            File("app/src/main/kotlin/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("Source file not found: $relativePath (cwd=${File(".").absolutePath})")
    }

    @Test
    fun `isSafeWebViewHttpsUrl permits public https and blocks non-https, userinfo and local hosts`() {
        assertTrue(WebViewHardening.isSafeWebViewHttpsUrl("https://mangadex.org/login"))
        assertTrue(WebViewHardening.isSafeWebViewHttpsUrl("https://challenges.cloudflare.com/turnstile"))

        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl(null))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl(""))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("http://mangadex.org/login"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("file:///etc/hosts"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("content://com.haise.jiyu.provider/shared/x"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("javascript:alert(1)"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("https://user:pass@mangadex.org/"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("https://127.0.0.1:8080/admin"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("https://192.168.0.1/"))
        assertFalse(WebViewHardening.isSafeWebViewHttpsUrl("https://localhost/"))
    }

    @Test
    fun `isAllowedAniListAuthUrl permits only anilist-co over https without userinfo`() {
        assertTrue(WebViewHardening.isAllowedAniListAuthUrl("https://anilist.co/api/v2/oauth/authorize?client_id=1"))
        assertTrue(WebViewHardening.isAllowedAniListAuthUrl("https://www.anilist.co/login"))

        assertFalse(WebViewHardening.isAllowedAniListAuthUrl("http://anilist.co/login"))
        assertFalse(WebViewHardening.isAllowedAniListAuthUrl("https://evil-anilist.co/login"))
        assertFalse(WebViewHardening.isAllowedAniListAuthUrl("https://anilist.co.evil.com/login"))
        assertFalse(WebViewHardening.isAllowedAniListAuthUrl("https://user@anilist.co/login"))
        assertFalse(WebViewHardening.isAllowedAniListAuthUrl("javascript:alert(1)"))
        assertFalse(WebViewHardening.isAllowedAniListAuthUrl("file:///data/local/tmp/x.html"))
    }

    @Test
    fun `WebView defaults and interactive WebView screens enforce mixed-content and URL guards`() {
        val hardening = readSource("com/haise/jiyu/util/WebViewHardening.kt")
        assertTrue(hardening.contains("MIXED_CONTENT_NEVER_ALLOW"))

        val sourceWeb = readSource("com/haise/jiyu/ui/source/SourceWebScreen.kt")
        assertTrue(sourceWeb.contains("shouldOverrideUrlLoading"))
        assertTrue(sourceWeb.contains("isSafeWebViewHttpsUrl"))

        val servicesScreen = readSource("com/haise/jiyu/ui/settings/ServicesSettingsScreen.kt")
        assertTrue(servicesScreen.contains("shouldOverrideUrlLoading"))
        assertTrue(servicesScreen.contains("isAllowedAniListAuthUrl"))
    }
}
