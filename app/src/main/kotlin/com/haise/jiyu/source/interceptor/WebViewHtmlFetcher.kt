package com.haise.jiyu.source.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.haise.jiyu.util.WebViewHardening
import com.haise.jiyu.util.boundedLruMap
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Skrytý WebView fetcher HTML pro weby v režimu "browser-trusted" Cloudflare
 * nasazení: prohlížečovému klientovi (WebView) server důvěruje a servíruje
 * rovnou skutečný obsah bez výzvy, zatímco OkHttp je challengovaný kvůli
 * TLS/header fingerprintu. Pro takové hosty je architektura cf_clearance
 * mrtvá z principu - výzva se nikdy nezobrazí, takže se cookie nikdy nevydá
 * (měřeno CfSolverMatrixProbe 2026-12: japscan servíruje reálný katalog do
 * WebView za ~1s ve všech konfiguracích a cf_clearance se neobjeví nikdy).
 *
 * Místo řešení výzvy se proto HTML stránky stáhne celé přes WebView a výsledek
 * se vrátí jako syntetická OkHttp odpověď - parsery zdrojů pak pracují bez
 * změny (Jsoup nad stejným markup, dokonce i hydrated DOM je pro CSR weby
 * kvalitnější vstup než SSR html).
 *
 * Bezpečnostní pozice jako u solveru: WebViewHardening (žádný file/content
 * přístup), třetístranní cookies blokovány, host allowlist pro přesměrování
 * (CF-11), propagace zrušení volajícího a per-host zamykání s globálním stropem
 * souběžných WebView (CF-05).
 *
 * Použití je blokující (interceptor běží na OkHttp dispatcher vláknech).
 */
class WebViewHtmlFetcher(
    private val context: Context,
    private val mainHandler: Handler = Handler(Looper.getMainLooper()),
) {

    data class Fetched(
        val html: String,
        val finalUrl: String,
        val status: Int = 200,
        val contentType: String = "",
    )

    /**
     * Stáhne [url] přes skrytý WebView a vrátí extrahovaný obsah spolu s finální URL a
     * zachyceným HTTP statusem hlavního dokumentu, nebo `null` při chybě/timeoutu/zrušení/
     * zakázaném přesměrování mimo doménu.
     *
     * MUSÍ se volat mimo main thread (blokuje).
     */
    fun fetch(
        url: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        settleMs: Long = DEFAULT_SETTLE_MS,
        isCancelled: () -> Boolean = { false },
    ): Fetched? {
        if (isCancelled() || timeoutMs <= 0) return null
        val target = url.toHttpUrlOrNull() ?: return null
        if (!isAllowedWebViewNavigation(target, url)) return null
        check(Looper.myLooper() != Looper.getMainLooper()) { "fetch() nesmí běžet na main threadu" }

        // Stejný host už serializuje CloudflareInterceptor. Na různé hosty dohromady
        // platí strop a jediný časový rozpočet zahrnující i čekání na volný slot.
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remaining() = (deadline - System.nanoTime()).coerceAtMost(POLL_NANOS)
        val session = FetchSession(target, settleMs)
        var acquired = false
        try {
            while (!acquired) {
                val wait = remaining()
                if (wait <= 0 || isCancelled()) return null
                acquired = SLOTS.tryAcquire(wait, TimeUnit.NANOSECONDS)
            }
            if (isCancelled() || remaining() <= 0) return null
            if (!mainHandler.post { session.start() }) return null
            while (!isCancelled()) {
                val wait = remaining()
                if (wait <= 0) break
                if (session.done.await(wait, TimeUnit.NANOSECONDS)) {
                    return session.result.takeUnless { isCancelled() }
                }
            }
            return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            if (acquired) {
                // Zrušení před zpracováním post() už WebView nevytvoří. Úklid proběhne
                // jednou na UI vlákně, i když čekající vlákno přerušil interrupt.
                session.closed = true
                if (!mainHandler.post {
                        try { session.destroy() } finally { SLOTS.release() }
                    }
                ) SLOTS.release()
            }
        }
    }

    /** Mimo příznak zrušení a předání výsledku přes latch patří celý stav UI vláknu. */
    private inner class FetchSession(private val target: HttpUrl, private val settleMs: Long) : WebViewClient() {
        val done = CountDownLatch(1)
        @Volatile var closed = false
        var result: Fetched? = null
        private var browser: WebView? = null
        private var status = 200
        private var navigation = 0
        private var pending: Runnable? = null

        private fun finish(value: Fetched? = null) {
            if (closed) return
            closed = true
            result = value
            done.countDown()
        }

        @SuppressLint("SetJavaScriptEnabled")
        fun start() {
            if (closed) return
            try {
                val view = WebView(context)
                browser = view
                WebViewHardening.layoutOffscreen(view)
                WebViewHardening.applyDefaults(view)
                WebViewHardening.blockThirdPartyCookies(view)
                view.settings.javaScriptEnabled = true
                view.settings.domStorageEnabled = true
                view.settings.userAgentString = CloudflareUserAgent.value(context)
                view.webViewClient = this
                if (!closed) view.loadUrl(target.toString())
            } catch (_: RuntimeException) {
                finish()
            }
        }

        fun destroy() {
            pending?.let { mainHandler.removeCallbacks(it) }
            val view = browser ?: return
            browser = null
            runCatching { view.stopLoading() }
            runCatching { view.destroy() }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (closed) return true
            if (!request.isForMainFrame || isAllowedWebViewNavigation(target, request.url.toString())) return false
            finish()
            return true
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (closed) return
            if (!isAllowedWebViewNavigation(target, url)) return finish()
            pending?.let { mainHandler.removeCallbacks(it) }
            navigation++
            status = 200
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
            if (request.isForMainFrame) status = error.statusCode
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) finish()
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (closed) return
            if (!isAllowedWebViewNavigation(target, url)) return finish()
            if (view.url != url) return
            pending?.let { mainHandler.removeCallbacks(it) }
            val current = ++navigation
            val extract = object : Runnable {
                override fun run() {
                    if (closed || current != navigation) return
                    try {
                        view.evaluateJavascript(EXTRACT_JS) { raw ->
                            if (closed || current != navigation) return@evaluateJavascript
                            val finalUrl = view.url
                            if (finalUrl == null || !isAllowedWebViewNavigation(target, finalUrl)) {
                                return@evaluateJavascript finish()
                            }
                            val payload = com.haise.jiyu.source.domscraper.WebViewDomScraper.decodeOuterHtml(raw)
                            if (payload == null) {
                                mainHandler.postDelayed(this, 700L)
                                return@evaluateJavascript
                            }
                            try {
                                val obj = org.json.JSONObject(payload)
                                val type = obj.optString("docCt").ifBlank { "text/html" }
                                val body = obj.getString("body")
                                when {
                                    type.contains("html", ignoreCase = true) && looksLikeChallengeHtml(body) ->
                                        mainHandler.postDelayed(this, 1_000L)
                                    body.isNotBlank() || status >= 400 -> finish(Fetched(body, finalUrl, status, type))
                                    else -> finish()
                                }
                            } catch (_: org.json.JSONException) {
                                finish()
                            }
                        }
                    } catch (_: RuntimeException) {
                        finish()
                    }
                }
            }
            pending = extract
            mainHandler.postDelayed(extract, settleMs)
        }
    }

    companion object {
        // Přenášíme jen jedno tělo. U JSON/textu vrací WebView samotný text uvnitř HTML obálky.
        private val EXTRACT_JS = """(function(){
            try {
                const docCt = document.contentType || 'text/html';
                const body = /html/i.test(docCt) ? document.documentElement.outerHTML : document.body.innerText;
                return JSON.stringify({docCt, body});
            } catch(e) { return ''; }
        })()""".replaceIndent("")

        private val SLOTS = Semaphore(3, true)
        private val POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(100L)
        const val DEFAULT_TIMEOUT_MS = 20_000L
        const val DEFAULT_SETTLE_MS = 1_500L

        /**
         * Pozná Cloudflare challenge/prostřední stránku v HTML textu (statically,
         * bez live DOM). Silný signál je titulek výzvy - real stránky, i když
         * obsahují Cloudflare monitorovací skripty ("challenge-platform" beacon
         * se vyskytuje i v normálních stránkách, viz mangahub měření), titulek
         * výzvy nemají. Slabší signály počítáme jen u krátkých stránek - skutečné
         * katalogy/detaily jsou řádově větší než mezistránky výzev.
         */
        fun looksLikeChallengeHtml(html: String): Boolean {
            val title = Regex("<title[^>]*>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                .find(html.lowercase())?.groupValues?.get(1)?.trim() ?: ""
            // Titulek MUSI byt cela vyzva (full match), ne substring: francouzske manga
            // katalogy muzou mit v titulku fraze jako "un instant" legitimitne a substring
            // shoda by realny obsah oznacila jako vyzvu - fetcher by pak polloval do
            // timeoutu a stranku zahodil.
            if (CHALLENGE_TITLE_REGEX.matches(title)) return true
            // Nastavení výzvy zapisuje jen její vlastní stránka (beacon na běžných stránkách používá
            // __CF$cv), takže platí v každém jazyce i u výzev nad 30 kB (změřeno 45 kB).
            if (CHALLENGE_CONFIG_REGEX.containsMatchIn(html)) return true
            if (html.length > 30_000) return false
            val lower = html.lowercase()
            var markers = 0
            if ("cf-chl" in lower || "_cf_chl_opt" in lower) markers++
            if ("challenge-running" in lower || "challenge-stage" in lower) markers++
            if ("turnstile" in lower && "challenges.cloudflare.com" in lower) markers++
            if (CHALLENGE_TITLE_REGEX.containsMatchIn(lower)) markers++
            return markers >= 2
        }

        private val CHALLENGE_CONFIG_REGEX = Regex("""window\._cf_chl_opt\s*=""")

        private val CHALLENGE_TITLE_REGEX = Regex(
            "(just a moment|un instant|einen moment|un momento|um momento|один момент|bir dakika|chwileczk[^\\s.…]*|okamžik|okamzik)[.…\\s]*" +
                "|attention required!?\\s*(\\|\\s*cloudflare)?\\s*" +
                "|access denied\\s*"
        )
    }
}

/** Jen HTTPS na stejném portu, původní host, jeho subdomény nebo www → apex. */
internal fun isAllowedWebViewNavigation(target: HttpUrl, candidateUrl: String?): Boolean {
    val parsed = candidateUrl?.toHttpUrlOrNull() ?: return false
    if (!target.isHttps || !parsed.isHttps || parsed.port != target.port) return false
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
    if (parsed.host == target.host) return true
    if (target.topPrivateDomain() == null || parsed.topPrivateDomain() != target.topPrivateDomain()) return false
    return parsed.host.endsWith(".${target.host}") ||
        (target.host.startsWith("www.") && parsed.host == target.host.removePrefix("www."))
}

/**
 * Zda DOM zachycený během silent solve patří ke stejné URL jako původní GET požadavek (audit CF-12):
 * musí sedět host, cesta (bez koncového `/`) i query parametry — zabrání tichému vrácení úvodní
 * stránky `/` místo `/api/chapters` nebo jiné stránky paginace `?page=2`.
 */
internal fun isCapturedDomCompatible(requested: HttpUrl, capturedFinalUrl: String?): Boolean {
    if (capturedFinalUrl.isNullOrBlank()) return false
    val captured = capturedFinalUrl.toHttpUrlOrNull() ?: return false
    if (requested.host != captured.host || !isAllowedWebViewNavigation(requested, capturedFinalUrl)) return false
    val reqPath = requested.encodedPath.trimEnd('/')
    val capPath = captured.encodedPath.trimEnd('/')
    if (reqPath != capPath) return false
    return requested.encodedQuery == captured.encodedQuery
}

/**
 * Sestaví syntetickou OkHttp odpověď ze staženého obsahu WebView (audit CF-11):
 * - ověří, že [WebViewHtmlFetcher.Fetched.finalUrl] zůstala v povoleném hostu,
 * - přepíše URL na `Response.request` podle `finalUrl` (správná báze pro relativní odkazy v parseru),
 * - zachová skutečný HTTP stavový kód (např. 404/500 místo natvrdo 200).
 */
internal fun buildSyntheticWebViewResponse(
    originalRequest: Request,
    fetched: WebViewHtmlFetcher.Fetched,
    nowMs: Long = System.currentTimeMillis(),
): Response? {
    if (originalRequest.method != "GET" || fetched.status !in 200..599) return null
    if (!isAllowedWebViewNavigation(originalRequest.url, fetched.finalUrl)) return null
    val finalHttpUrl = fetched.finalUrl.toHttpUrlOrNull() ?: return null
    val effectiveRequest = if (finalHttpUrl != originalRequest.url) {
        originalRequest.newBuilder().url(finalHttpUrl).apply {
            if (finalHttpUrl.host != originalRequest.url.host) {
                removeHeader("Authorization")
                removeHeader("Cookie")
                removeHeader("Host")
            }
        }.build()
    } else {
        originalRequest
    }
    val ctHeader = fetched.contentType.substringBefore(';').ifBlank { "text/html" } + "; charset=utf-8"
    val mediaType = runCatching { ctHeader.toMediaType() }.getOrElse { "text/html; charset=utf-8".toMediaType() }
    val status = fetched.status
    val message = if (status in 200..299) "OK" else "HTTP $status"
    return Response.Builder()
        .request(effectiveRequest)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message(message)
        .header("Content-Type", mediaType.toString())
        .body(fetched.html.toResponseBody(mediaType))
        .sentRequestAtMillis(nowMs)
        .receivedResponseAtMillis(nowMs)
        .build()
}

/**
 * Krátká paměťová LRU cache pro úspěšné `browser_trusted` WebView GET odpovědi (audit CF-12):
 * syntetické odpovědi vznikají v application interceptoru nad OkHttp Cache, takže bez téhle
 * vrstvy každé opětovné otevření katalogu/detailu spouštělo nový skrytý WebView.
 */
internal class BrowserHtmlCache(
    maxEntries: Int = 12,
    private val ttlMs: Long = TimeUnit.MINUTES.toMillis(1),
    private val maxEntryChars: Int = 256_000,
) {
    private data class Entry(
        val host: String,
        val fetched: WebViewHtmlFetcher.Fetched,
        val expiresAt: Long,
    )

    private val entries = boundedLruMap<String, Entry>(maxEntries)

    // WebView u úspěšných odpovědí neposkytuje hlavičky HTTP. Omezujeme proto
    // opakované použití na krátkou dobu, anonymní HTML a původní URL bez přesměrování.
    private fun eligible(request: Request, cookies: String?): Boolean =
        request.method == "GET" && request.url.isHttps && cookies.isNullOrBlank() &&
            request.url.username.isEmpty() && request.url.password.isEmpty() &&
            request.headers.names().all { it.lowercase() in PUBLIC_HEADERS }

    @Synchronized
    fun get(request: Request, cookies: String?, nowMs: Long = monotonicMs()): WebViewHtmlFetcher.Fetched? {
        val url = request.url.toString()
        val entry = entries[url] ?: return null
        if (entry.expiresAt <= nowMs || !eligible(request, cookies)) {
            entries.remove(url)
            return null
        }
        return entry.fetched
    }

    @Synchronized
    fun put(request: Request, cookies: String?, fetched: WebViewHtmlFetcher.Fetched, nowMs: Long = monotonicMs()) {
        val url = request.url.toString()
        entries.remove(url)
        if (!eligible(request, cookies) || fetched.finalUrl != url || fetched.status != 200) return
        if (fetched.html.length > maxEntryChars || !fetched.contentType.substringBefore(';').equals("text/html", true)) return
        entries[url] = Entry(request.url.host, fetched, nowMs + ttlMs)
    }

    @Synchronized
    fun clearHost(host: String) {
        entries.entries.removeAll { it.value.host == host }
    }

    private companion object {
        val PUBLIC_HEADERS = setOf("user-agent", "referer", "accept", "accept-language", "accept-encoding")
        fun monotonicMs() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
    }
}
