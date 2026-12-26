package com.haise.jiyu.source.interceptor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * CF-09 / SEC-2 regresní smlouva: tiché/skryté/bootstrap WebView cesty nesmí znovu zapínat
 * third-party cookies po [com.haise.jiyu.util.WebViewHardening.blockThirdPartyCookies]
 * (ověřeno na SM-S948B 2026-12-26: dragontea.ink, mangahub.fr i mangacloud.org projdou
 * i se zablokovanými 3P cookies). Povolení 3P cookies patří výhradně uživatelem viditelným
 * obrazovkám ([VisibleSolveDialog], [com.haise.jiyu.ui.source.SourceWebScreen]).
 */
class ThirdPartyCookiePolicyTest {

    private fun readSource(relativePath: String): String {
        val candidates = listOf(
            File("src/main/kotlin/$relativePath"),
            File("app/src/main/kotlin/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("Source file not found: $relativePath (cwd=${File(".").absolutePath})")
    }

    @Test
    fun `silent CloudflareInterceptor solver blocks third-party cookies`() {
        val src = readSource("com/haise/jiyu/source/interceptor/CloudflareInterceptor.kt")
        assertFalse(
            "CloudflareInterceptor silent solver must not enable third-party cookies (CF-09)",
            src.contains("setAcceptThirdPartyCookies(this, true)"),
        )
        assertTrue(
            "CloudflareInterceptor silent solver must explicitly block third-party cookies",
            src.contains("WebViewHardening.blockThirdPartyCookies(this)"),
        )
    }

    @Test
    fun `InvisibleAutoTapAttempt keeps third-party cookies blocked while VisibleSolveDialog allows them`() {
        val src = readSource("com/haise/jiyu/source/interceptor/CloudflareChallengeDialog.kt")
        val invisibleStart = src.indexOf("private fun InvisibleAutoTapAttempt")
        val visibleStart = src.indexOf("private fun VisibleSolveDialog")
        assertTrue(visibleStart in 0 until invisibleStart)

        val visibleSection = src.substring(visibleStart, invisibleStart)
        val invisibleSection = src.substring(invisibleStart)

        assertTrue(
            "VisibleSolveDialog must retain 3P cookies for interactive user Turnstile challenges",
            visibleSection.contains("setAcceptThirdPartyCookies(this, true)"),
        )
        assertTrue(
            "InvisibleAutoTapAttempt must block third-party cookies",
            invisibleSection.contains("WebViewHardening.blockThirdPartyCookies(this)"),
        )
        assertFalse(
            "InvisibleAutoTapAttempt must not override blockThirdPartyCookies with true (CF-09)",
            invisibleSection.contains("setAcceptThirdPartyCookies(this, true)"),
        )
    }

    @Test
    fun `MangaCloudSource WebView bootstrap keeps third-party cookies blocked`() {
        val src = readSource("com/haise/jiyu/source/mangacloud/MangaCloudSource.kt")
        assertTrue(src.contains("WebViewHardening.blockThirdPartyCookies(this)"))
        assertFalse(
            "MangaCloudSource bootstrap must not re-enable third-party cookies (CF-09)",
            src.contains("setAcceptThirdPartyCookies(this, true)"),
        )
    }
}
