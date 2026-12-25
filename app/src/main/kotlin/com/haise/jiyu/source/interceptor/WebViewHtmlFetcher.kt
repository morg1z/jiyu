package com.haise.jiyu.source.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import com.haise.jiyu.util.WebViewHardening
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
 * přístup), třetístranní cookies blokovány, WebView se po použití zničí.
 * Běhy jsou serializované globálním zámkem - paralelní skryté WebView jsou
 * drahé a tato cesta se používá jen pro CF-blokované hosty.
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
     * Stáhne [url] pres fetch()-proxy ve skrytém WebView a vrátí SUROVÉ telo odpovědi
     * (html i json - na content-type nezalezi), nebo null při chybě/timeoutu.
     *
     * Proč fetch-proxy a ne navigace + DOM: cf_clearance je vazana na TLS/HTTP fingerprint
     * prohlizece, ktery ji ziskal - replay pres OkHttp Cloudflare casto znovu vyzve
     * (on-device mereni 2026-12: dragontea solve za 902ms, retry 403 cf-mitigated=challenge).
     * fetch() z javascriptu bezi v sitovem stacku prohlizece - fingerprint, cookies,
     * sec-fetch hlavicky vse sedi - a navic vraci raw text i pro JSON/ajax endpointy,
     * ktere navigovane WebView zobrazi v destruktivnim viewer wrapperu (nebo vubec).
     * Bez teto vrstvy byl mangahub-class flow mrtvy na /ajax/chapters/ (detail-prose,
     * kapitoly ne).
     *
     * Prubeh: navigace na ROOT hostu (vyzva v nem projde sama, browser-trusted hosty
     * rovnou serviruji obsah) -> ceke nez stranka neni challenge -> fetch(targetUrl)
     * v kontextu stranky (same-origin, credentials:include) -> polling window.__cfetch.
     *
     * MUSÍ se volat mimo main thread (blokuje).
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun fetch(url: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS, settleMs: Long = DEFAULT_SETTLE_MS): Fetched? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "fetch() nesmí běžet na main threadu" }
        runCatching { url.toHttpUrl() }.getOrNull() ?: return null
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<Fetched?>()
        val webViewRef = AtomicReference<WebView?>()

        synchronized(FETCH_LOCK) {
            mainHandler.post {
                lateinit var webView: WebView
                try {
                    webView = WebView(context)
                } catch (_: Throwable) {
                    latch.countDown()
                    return@post
                }
                webViewRef.set(webView)
                webView.apply {
                    WebViewHardening.layoutOffscreen(this)
                    WebViewHardening.applyDefaults(this)
                    WebViewHardening.blockThirdPartyCookies(this)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // Stejná identita jako solver - reduced Chrome UA (viz CloudflareUserAgent).
                    settings.userAgentString = CloudflareUserAgent.value(context)

                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, finishedUrl: String) {
                            android.util.Log.i("CfSolve", "${hostOf(url)}: wvf pageFinished url=${finishedUrl.take(60)}")
                            // Primarna navigace primo na cil - prohlizecova navigace je nejsilnejsi
                            // primitivum: XHR fetch() umi Cloudflare od navigace odlisit a vyzvat
                            // ho i kdyz stranky prochazi (on-device 2026-12: japscan root nav ok,
                            // fetch() na deep 403). Extrakce je contentType-aware: html -> outerHTML,
                            // json/text -> document.body.innerText (WebView viewer zobrazi raw telo,
                            // takze i ajax/json endpointy vrazej presne payload parseru).
                            val deadlineMs = System.currentTimeMillis() + timeoutMs - 2_000L
                            val extract = object : Runnable {
                                override fun run() {
                                    if (latch.count == 0L) return
                                    view.evaluateJavascript(EXTRACT_JS) { raw ->
                                        if (latch.count == 0L) return@evaluateJavascript
                                        val payload = com.haise.jiyu.source.domscraper.WebViewDomScraper.decodeOuterHtml(raw)
                                        if (payload == null) {
                                            if (System.currentTimeMillis() < deadlineMs) {
                                                mainHandler.postDelayed(this, 700L)
                                            } else {
                                                latch.countDown()
                                                runCatching { view.destroy() }
                                            }
                                            return@evaluateJavascript
                                        }
                                        try {
                                            val obj = org.json.JSONObject(payload)
                                            val docCt = obj.optString("docCt", "")
                                            val html = obj.optString("html", "")
                                            val text = obj.optString("text", "")
                                            val isHtmlDoc = docCt.contains("html", ignoreCase = true) || docCt.isBlank()
                                            val body = if (isHtmlDoc) html else text
                                            val challenge = isHtmlDoc && looksLikeChallengeHtml(html)
                                            if (challenge && System.currentTimeMillis() < deadlineMs) {
                                                android.util.Log.i("CfSolve", "${hostOf(url)}: wvf waiting challenge len=${html.length}")
                                                mainHandler.postDelayed(this, 1_000L)
                                                return@evaluateJavascript
                                            }
                                            android.util.Log.i("CfSolve", "${hostOf(url)}: wvf extract ct=$docCt len=${body.length} challenge=$challenge start=${body.take(70).replace("\n", " ")}")
                                            if (!challenge && body.length > 50) {
                                                resultRef.set(Fetched(body, view.url ?: url, 200, docCt.ifBlank { "text/html" }))
                                            }
                                        } catch (_: Exception) {
                                            android.util.Log.i("CfSolve", "${hostOf(url)}: wvf extract parse error")
                                        }
                                        latch.countDown()
                                        runCatching { view.destroy() }
                                    }
                                }
                            }
                            mainHandler.postDelayed(extract, settleMs)
                        }
                    }
                    loadUrl(url)
                }
                mainHandler.postDelayed({
                    if (latch.count > 0L) {
                        latch.countDown()
                        runCatching { webViewRef.get()?.destroy() }
                    }
                }, timeoutMs)
            }

            latch.await(timeoutMs + 5_000L, TimeUnit.MILLISECONDS)
            // Pojistka: kdyby destroy nedoběhl v handleru (timeout cesta), znic ho tady.
            if (webViewRef.get() != null) {
                mainHandler.post { runCatching { webViewRef.get()?.destroy() } }
            }
        }
        return resultRef.get()
    }

    companion object {
        /**
         * Extrakce dokumentu jako JSON string: contentType + outerHTML + innerText.
         * Pro html dokumenty se pouzije html, pro json/text viewer innerText (raw payload).
         */
        private val EXTRACT_JS = """(function(){
            try {
                return JSON.stringify({
                    docCt: document.contentType || '',
                    html: document.documentElement ? document.documentElement.outerHTML : '',
                    text: document.body ? document.body.innerText : ''
                });
            } catch(e) { return ''; }
        })()""".replaceIndent("")

        private fun hostOf(url: String): String =
            runCatching { url.toHttpUrl().host }.getOrNull() ?: url.take(30)

        private val FETCH_LOCK = Any()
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
