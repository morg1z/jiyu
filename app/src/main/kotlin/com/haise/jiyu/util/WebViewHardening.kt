package com.haise.jiyu.util

import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Spolecne zabezpeceni pro vsechny WebView v appce (Cloudflare solver, OAuth
 * dialogy, in-app prohlizec zdroju). Stranky v nich bezi JavaScript tretich
 * stran - blokuje vsechno, co stranka k plneni ukolu nepotrebuje:
 * file:// a content:// pristup (kradez lokanich dat), geolokaci, automaticky
 * prehravane media a Safe Browsing vypnuty.
 *
 * Third-party cookies se nastavuji extra volajicim - Cloudflare Turnstile
 * iframe ve uzivatelsky viditelnem WebView (SourceWebScreen) je potrebuje,
 * silent solver/WebView bootstrap je nesmi prijimat (SEC-2).
 */
object WebViewHardening {

    /** Zakladni restrikce - volej na WebView hned po vytvoreni, pred loadUrl. */
    fun applyDefaults(webView: WebView) {
        webView.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            allowUniversalAccessFromFileURLs = false
            allowFileAccessFromFileURLs = false
            setGeolocationEnabled(false)
            setSafeBrowsingEnabled(true)
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
    }

    /**
     * Povolí jen veřejné `https://` adresy bez userinfo a mimo localhost/privátní/link-local
     * rozsahy (brání `file://`, `content://`, `javascript:`, `intent://`, cleartext HTTP i SSRF
     * na lokální služby v in-app WebView).
     */
    fun isSafeWebViewHttpsUrl(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https") return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        return CustomSourceUrlValidator.isAllowed(trimmed)
    }

    /**
     * Povolí hlavní navigaci OAuth dialogu AniList výhradně na `https://anilist.co` a její
     * subdomény (bez userinfo a bez host-suffix pastí typu `evil-anilist.co`).
     */
    fun isAllowedAniListAuthUrl(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https") return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val host = parsed.host.lowercase().trimEnd('.')
        return host == "anilist.co" || host.endsWith(".anilist.co")
    }

    /**
     * Rozměří skrytý (nepřipojený) WebView na reálnou velikost displeje. Bez toho má
     * viewport 0x0 - JS pak hlásí `innerHeight == 0`, dokument nejde scrollovat
     * (`window.scrollTo` je no-op) a hlavně virtualizované/lazy renderery (čtečky,
     * nekonečné listy) mountují jen pár počátečních položek, protože "viewport"
     * nepokryl víc. Nulové rozměry jsou zároveň bot-detekční signál. Volat hned po
     * vytvoření WebView, ještě před loadUrl/loadDataWithBaseURL.
     */
    fun layoutOffscreen(webView: WebView, heightScale: Int = 1) {
        val metrics = webView.context.resources.displayMetrics
        val w = if (metrics.widthPixels > 0) metrics.widthPixels else 1080
        val baseH = if (metrics.heightPixels > 0) metrics.heightPixels else 1920
        // heightScale > 1 pro capture virtualizovanych ctecek: kdyz je viewport
        // vysoky jako cely dokument, IntersectionObserver/scroll virtualizace
        // mountuje vsechny stranky najednou a neni potreba scrollovat (coz
        // headless WebView bez inputu casto ani neumozni).
        val h = baseH * heightScale.coerceIn(1, 32)
        val specW = android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY)
        val specH = android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        webView.measure(specW, specH)
        webView.layout(0, 0, w, h)
    }

    /** Zakaz third-party cookies pro WebView, co nepotrebuje embedded iframes. */
    fun blockThirdPartyCookies(webView: WebView) {
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
    }
}
