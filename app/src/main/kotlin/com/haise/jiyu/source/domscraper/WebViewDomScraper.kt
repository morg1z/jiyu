package com.haise.jiyu.source.domscraper

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.haise.jiyu.util.WebViewHardening
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** Výsledek renderování: hydratovaný DOM + případně zachycené síťové požadavky. */
class RenderedPage(
    val html: String,
    val finalUrl: String,
    val capturedUrls: List<String> = emptyList(),
)

/**
 * Zobecněný skrytý-WebView renderer pro CSR/anti-scraping weby (tier 2-3 scraping
 * architektury, viz docs/scraping/TIERED_EXTRACTION.md). Rozhraním kvůli JVM
 * testům - produkce používá [WebViewDomScraper], testy fake/null implementaci.
 *
 * Kdy použít: zdroj nejdřív zkusí levnou cestu (OkHttp + Jsoup nad SSR HTML)
 * a teprve když parsuje 0 výsledků ze stránky, která zjevně obsah má (adaptivní
 * eskalace), požádá o vyrenderovaný DOM - React/HTMX/Next.js aplikace se
 * hydratuje sama svým JavaScriptem a stejné CSS selektory pak fungují bez
 * reverse engineeringu interních API.
 */
interface DomScraper {
    /**
     * Vyrenderuje [url] ve skrytém WebView a vrátí hydratovaný DOM (outerHTML).
     * Čeká na [waitSelector] (CSS) - pokud null, čeká [settleMs] po onPageFinished.
     * Null při chybě/timeoutu.
     */
    suspend fun renderHtml(
        url: String,
        waitSelector: String? = null,
        timeoutMs: Long = 30_000L,
        settleMs: Long = 1_500L,
    ): RenderedPage?

    /**
     * Jako [renderHtml], ale navíc zachytává URL všech síťových požadavků stránky
     * odpovídající [captureRegex] - pro anti-scraping weby, které kreslí stránky
     * do <canvas> a skrývají image URL před markup parserem (RinkoComics pattern).
     * Požadavky se normálně nechají načíst (stránka je potřebuje k vykreslení),
     * jen se poznačí jejich URL.
     */
    suspend fun renderAndCapture(
        url: String,
        captureRegex: Regex,
        waitSelector: String? = null,
        timeoutMs: Long = 30_000L,
        settleMs: Long = 1_500L,
    ): RenderedPage?
}

/**
 * Produkční implementace nad skrytým WebView. Bezpečnostní pozice:
 * - [WebViewHardening.applyDefaults] - žádný file/content přístup, geolokace vypnutá.
 * - JavaScript je zapnutý nutně (to je smysl tieru), ale WebView není nikdy
 *   viditelné, neukládá formuláře a po dokončení se vždy zničí.
 * - Běhy serializuje mutex - WebView je drahý a souběžné rendery by stejně
 *   čekaly na main thread; zdroje tak nemůžou zaplavit zařízení desítkami instancí.
 * - Third-party cookies blokovány (SEC-2 konzistence se silent solverem).
 *
 * Polling běží přes Handler/postDelayed na main threadu - žádné globální
 * coroutine scopy, všechno se ukončí zničením WebView.
 */
@Singleton
class WebViewDomScraper @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : DomScraper {
    private val mutex = Mutex()

    override suspend fun renderHtml(
        url: String,
        waitSelector: String?,
        timeoutMs: Long,
        settleMs: Long,
    ): RenderedPage? = render(url, captureRegex = null, waitSelector, timeoutMs, settleMs)

    override suspend fun renderAndCapture(
        url: String,
        captureRegex: Regex,
        waitSelector: String?,
        timeoutMs: Long,
        settleMs: Long,
    ): RenderedPage? = render(url, captureRegex, waitSelector, timeoutMs, settleMs)

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun render(
        url: String,
        captureRegex: Regex?,
        waitSelector: String?,
        timeoutMs: Long,
        settleMs: Long,
    ): RenderedPage? = mutex.withLock {
        withTimeoutOrNull(timeoutMs) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    val webView = try {
                        WebView(context)
                    } catch (_: Throwable) {
                        cont.resume(null)
                        return@suspendCancellableCoroutine
                    }
                    // viz layoutOffscreen - nulovy viewport lame lazy/virtualizovany render
                    com.haise.jiyu.util.WebViewHardening.layoutOffscreen(webView)
                    val handler = Handler(Looper.getMainLooper())
                    val captured = mutableListOf<String>()
                    // vse (WebView callbacky i handler polling) bezi na main threadu - volatile zbytecne
                    var pageFinished = false
                    var finished = false

                    fun finish(result: RenderedPage?) {
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        if (cont.isActive) cont.resume(result)
                        try { webView.destroy() } catch (_: Throwable) { }
                    }

                    fun extractDom() {
                        webView.evaluateJavascript("document.documentElement.outerHTML") { raw ->
                            val html = decodeOuterHtml(raw)
                            if (html != null) {
                                val urls = synchronized(captured) { captured.toList() }
                                finish(RenderedPage(html, webView.url ?: url, urls))
                            } else {
                                finish(null)
                            }
                        }
                    }

                    /** Handler polling: čekej na waitSelector (nebo settle) a pak vytáhni DOM. */
                    fun pollCondition() {
                        if (finished) return
                        if (!pageFinished) {
                            handler.postDelayed({ pollCondition() }, 120)
                            return
                        }
                        if (waitSelector == null) {
                            // bez selektoru: settle okno po onPageFinished a hotovo
                            handler.postDelayed({ extractDom() }, settleMs)
                            return
                        }
                        webView.evaluateJavascript(
                            "document.querySelector(${JSONObject.quote(waitSelector)}) != null",
                        ) { raw ->
                            if (raw?.trim() == "true") {
                                extractDom()
                            } else {
                                // selektor se zatím neobjevil - zkus znovu; timeout
                                // hlídá vnější withTimeoutOrNull
                                handler.postDelayed({ pollCondition() }, 250)
                            }
                        }
                    }

                    WebViewHardening.applyDefaults(webView)
                    WebViewHardening.blockThirdPartyCookies(webView)
                    webView.settings.apply {
                        javaScriptEnabled = true
                        // CSR aplikace (Next.js/HTMX weby) typicky potřebují DOM storage.
                        domStorageEnabled = true
                    }
                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val reqUrl = request.url?.toString() ?: return null
                            if (captureRegex != null && captureRegex.containsMatchIn(reqUrl)) {
                                synchronized(captured) { if (reqUrl !in captured) captured.add(reqUrl) }
                            }
                            // null = nechat požadavek normálně doběhnout, jen pozorujeme.
                            return null
                        }

                        override fun onPageFinished(view: WebView, finishedUrl: String?) {
                            pageFinished = true
                        }
                    }
                    cont.invokeOnCancellation {
                        // Ne webView.post: WebView není v okně, takže by se úklid nikdy neprovedl (audit CF-08).
                        handler.post {
                            finish(null)
                        }
                    }
                    webView.loadUrl(url)
                    pollCondition()
                }
            }
        }
    }

    companion object {
        /** evaluateJavascript vrací JSON-quotovaný string - dekóduj zpět na HTML. */
        internal fun decodeOuterHtml(raw: String?): String? {
            if (raw == null || raw == "null") return null
            return try {
                val arr = org.json.JSONArray("[$raw]")
                arr.getString(0).takeIf { it.length > 50 }
            } catch (_: Exception) {
                null
            }
        }
    }
}
