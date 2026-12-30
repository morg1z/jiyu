package com.haise.jiyu.source.interceptor

import android.annotation.SuppressLint
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeProvider
import android.webkit.CookieManager
import androidx.core.view.doOnLayout
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject

/**
 * Globální pozorovatel [CloudflareChallengeBridge] - když tichý WebView solve v CloudflareInterceptor nestačí
 * (typicky Turnstile), spustí se tady neviditelný WebView, který výzvu vyřeší sám (viz
 * [CloudflareChallengeAttempt]). Nic se uživateli neukazuje. Vložit jednou nahoře ve stromu (MainActivity),
 * aby fungoval na jakékoli obrazovce.
 */
@Composable
fun CloudflareChallengeHost() {
    val pending by CloudflareChallengeBridge.pending.collectAsStateWithLifecycle()
    // Když aktivita přejde do ON_STOP (na pozadí / zhasnutý displej), collectAsStateWithLifecycle
    // přestane odebírat _pending, ale ponechá poslední hodnotu — InvisibleAutoTapAttempt by tak
    // zůstal živý a jeho postDelayed timer by na pozadí dál polloval i po timeoutu výzvy.
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (!lifecycleState.isAtLeast(Lifecycle.State.STARTED)) return
    pending?.let { challenge ->
        CloudflareChallengeAttempt(
            challenge = challenge,
            // id vyzvy se zachyti v lambde - zpozdene WebView callbacky muzou dobehnout
            // az po vymene pending vyzvy a bez id by vysledek dopadl te nove (audit).
            onDone = { cookies -> CloudflareChallengeBridge.resolve(challenge.id, cookies) },
        )
    }
}

/**
 * Automatický pokus o vyřešení jedné [PendingChallenge]. WebView je NEVIDITELNÝ a nereaguje na skutečné dotyky
 * uživatele (appka se dá dál normálně ovládat); stránku výzvy načte v reálné velikosti a sám opakovaně "klikne" na
 * Turnstile checkbox. Když se do [AUTO_TAP_TIMEOUT_MS] nenajde cf_clearance, výzva se vzdá ([onDone] s `null`) -
 * uživateli se NIKDY neukazuje okno ani se po něm nechce ověření.
 */
@Composable
private fun CloudflareChallengeAttempt(challenge: PendingChallenge, onDone: (String?) -> Unit) {
    // Dvoufazovy tok: nejdriv neviditelny auto-tap (uzivatel nic nevnima), teprve kdyz
    // nevyjde (interaktivni vyzva ve stuck variante, widget se nikdy nerenderuje -
    // japscan 2026-12), padne zpatky na viditelny dialog, kde checkbox odklepne clovek
    // jednim tahem. Bez teto faze byly interaktivni zdroje po selhani auto-tapu mrtve
    // bez jakekoli zachrany (device-verifikovano: "Nacteni selhalo" bez alternativy).
    var visiblePhase by remember(challenge) { androidx.compose.runtime.mutableStateOf(false) }
    if (!visiblePhase) {
        InvisibleAutoTapAttempt(
            challenge = challenge,
            onSolved = onDone,
            onGiveUp = {
                android.util.Log.i("CfSolve", "${challenge.host}: autotap gave up - visible dialog")
                visiblePhase = true
            },
        )
    } else {
        VisibleSolveDialog(challenge = challenge, onDone = onDone)
    }
}

/**
 * Viditelny fallback dialog po nezdaru neviditelneho auto-tapu: plny WebView s vyzvou,
 * uzivatel odklepne Turnstile checkbox sam. Poll na cf_clearance bezi casove (NE z
 * onPageFinished - u interaktivni vyzvy nemusi nikdy nastat, stejna lekcie jako u
 * silent/dialog auto-tap solveru).
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun VisibleSolveDialog(challenge: PendingChallenge, onDone: (String?) -> Unit) {
    val stopped = remember(challenge) { booleanArrayOf(false) }
    val pendingRunnables = remember(challenge) { mutableListOf<Runnable>() }
    DisposableEffect(challenge) { onDispose { stopped[0] = true } }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = { onDone(null) },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        androidx.compose.material3.Surface(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.92f),
        ) {
            Column(Modifier.fillMaxWidth().fillMaxHeight()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Web ${challenge.host} vyžaduje jedno ověření, že nejsi robot. Vyřeš prosím výzvu níže.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    androidx.compose.material3.TextButton(onClick = { onDone(null) }) {
                        Text("Zavřít")
                    }
                }
                AndroidView(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            com.haise.jiyu.util.WebViewHardening.applyDefaults(this)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.userAgentString = CloudflareUserAgent.value(ctx)
                            webViewClient = object : WebViewClient() {}
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            // Casovy poll od loadUrl: zaskrtnuti checkboxu casto clearance vyda
                            // bez dalsiho plneho nacteni stranky, takze onPageFinished neni
                            // spolehlivy trigger (historicka chyba - uzivatel vyresil, ale
                            // appka to nepoznala a zavreni dialogu se bralo jako selhani).
                            //
                            // Druhy dokoncovaci signal: stranka prejde do stabilniho stavu "ok"
                            // (skutecny obsah, ne vyzva) i bez cf_clearance - japscan 2026-12
                            // serviruje vyzvu jen PROBABILISTICKY a prima WebView navigace casto
                            // projde primo na obsah; vyzva sama (window._cf_chl_opt) se v
                            // CF_PAGE_STATE_JS hlasi jako "wait", takze "ok" = vyzva tu neni
                            // nebo uz je vyresena. Interceptor pak muze klasifikovat host
                            // browser_trusted a obslouzit ho WebView tierem.
                            var stableOkCount = 0
                            val poll = object : Runnable {
                                override fun run() {
                                    if (stopped[0]) return
                                    val cookies = CookieManager.getInstance().getCookie(challenge.url)
                                    if (cookies?.contains("cf_clearance") == true) {
                                        android.util.Log.i("CfSolve", "${challenge.host}: visible dialog SOLVED clearance")
                                        onDone(cookies)
                                        return
                                    }
                                    evaluateJavascript(CF_PAGE_STATE_JS) { raw ->
                                        if (stopped[0]) return@evaluateJavascript
                                        val state = com.haise.jiyu.util.decodeJsResult(raw)
                                        if (state == "ok") {
                                            stableOkCount++
                                            if (stableOkCount >= 3) {
                                                android.util.Log.i("CfSolve", "${challenge.host}: visible dialog SOLVED real-content state")
                                                onDone(cookies.orEmpty().ifBlank { "state_ok=1" })
                                                return@evaluateJavascript
                                            }
                                        } else {
                                            stableOkCount = 0
                                        }
                                        postDelayed(this, 500L)
                                    }
                                }
                            }
                            pendingRunnables += poll
                            postDelayed(poll, 500L)
                            loadUrl(challenge.url)
                        }
                    },
                    onRelease = {
                        pendingRunnables.forEach { r -> it.removeCallbacks(r) }
                        pendingRunnables.clear()
                        it.stopLoading()
                        it.destroy()
                    },
                )
            }
        }
    }
}

/**
 * WebView, který ignoruje dotyky uživatele (celoobrazovkový neviditelný překryv by jinak blokoval appku), ale přijímá
 * dotyky, které do něj pošle appka sama přes [tap] (klik na Turnstile checkbox).
 *
 * UI-L1: Neviditelný překryv nesmí publikovat virtuální DOM strom Chromia do TalkBacku /
 * accessibility služeb (jinak čtečka obrazovky nabízí neviditelné odkazy Cloudflare nad knihovnou).
 */
internal class SilentWebView(context: android.content.Context) : WebView(context) {
    private var allowTouch = false

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        isLongClickable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = allowTouch && super.dispatchTouchEvent(event)

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? = null

    override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent?): Boolean = false

    @SuppressLint("MissingSuperCall") // Záměrně nevolá super – neviditelný SilentWebView nesmí předávat obsah do TalkBacku.
    override fun onPopulateAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun sendAccessibilityEvent(eventType: Int) = Unit

    override fun sendAccessibilityEventUnchecked(event: AccessibilityEvent?) = Unit

    fun tap(event: MotionEvent) {
        allowTouch = true
        try { dispatchTouchEvent(event) } finally { allowTouch = false }
    }
}

// Neviditelný pokus je teď JEDINÝ automatický pokus v popředí (odpojený tichý WebView se přeskakuje), proto dostane
// víc času - pomalejší bezinterakční výzva by jinak zbytečně ukázala dialog uživateli.
private const val AUTO_TAP_TIMEOUT_MS = 18_000L
private const val AUTO_TAP_POLL_MS = 400L
private const val AUTO_TAP_RETRY_INTERVAL_MS = 2_500L
// Neinteraktivni Turnstile projde sam typicky za 3-5s (mereno CfSolverMatrixProbe
// na realnem zarizeni 2026-12). Synteticky klik v prvnich sekundach je presne to
// bot-like chovani, ktere behavioralni skorovani lovi - muze znevazit relaci driv,
// nez pasivni pruchod vubec dostal sanci. Tapy proto zustavaji jen jako posledni
// zachrana pro skutecne interaktivni widgety, ktere bez kliku cekaji donekonecna.
private const val AUTO_TAP_FIRST_TAP_DELAY_MS = 8_000L
private const val AUTO_TAP_PRESS_MS = 90L
private const val MAX_TAP_ATTEMPTS = 3

/**
 * Skript vraci primo JS objekt (ne JSON.stringify) - WebView.evaluateJavascript
 * serializuje vysledek do JSON textu sam, dvoji serializace by ho jen znovu
 * naobalila do escapovaneho retezce. `iframe.contentDocument` by kvuli
 * cross-origin politice stejne selhal - appka proto cili primo na ohranicujici
 * obdelnik SAMOTNEHO iframu (checkbox je typicky poblíž jeho leveho okraje,
 * svisle uprostred), ne na skutecny checkbox uvnitr.
 *
 * Zkousi vic selektoru za sebou - ruzne weby vkladaji Turnstile widget jinak
 * (primy `src` na challenges.cloudflare.com, obalujici `.cf-turnstile` div,
 * nebo jen popisny `title` atribut) - overeno zive jen na hrstce webu, proto
 * radeji vic pokusu nez spoleh na jedinou strukturu.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun InvisibleAutoTapAttempt(
    challenge: PendingChallenge,
    onSolved: (String) -> Unit,
    onGiveUp: () -> Unit,
) {
    val stopped = remember(challenge) { booleanArrayOf(false) }
    val pendingRunnables = remember(challenge) { mutableListOf<Runnable>() }
    DisposableEffect(challenge) { onDispose { stopped[0] = true } }

    AndroidView(
        // fillMaxSize (ne 1x1dp) - stranka musí dostat skutecny viewport, jinak
        // by se Turnstile widget vyrenderoval do prakticky nulove plochy a JS
        // by nenasel zadny pouzitelny obdelnik. alpha(0f) ho jen udela vizualne
        // neviditelnym, na WebView.dispatchTouchEvent() volane primo z kodu to
        // nema vliv (a bez pointer-input modifieru Compose skrz nej propousti
        // i skutecne uzivatelske dotyky na obsah pod nim).
        modifier = Modifier
            .fillMaxSize()
            .alpha(0f)
            .clearAndSetSemantics { hideFromAccessibility() },
        factory = { ctx ->
            SilentWebView(ctx).apply {
                com.haise.jiyu.util.WebViewHardening.applyDefaults(this)
                com.haise.jiyu.util.WebViewHardening.blockThirdPartyCookies(this)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                // UA skutečného WebView (ne pevný řetězec) - viz CloudflareUserAgent.
                settings.userAgentString = CloudflareUserAgent.value(ctx)
                var tapsUsed = 0
                var lastTapAt = 0L
                var iframeFirstSeenAt = 0L
                var gaveUp = false
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        android.util.Log.i("CfSolve", "dialog pageFinished url=${url.take(60)}")
                        // Poll smycka se NESPOUSTI odsud - u interaktivni vyzvy (japscan
                        // 2026-12) pageFinished nikdy nenastane, protoze challenge dokument
                        // drzi nedokoncene subresourcy. Bezi casove od loadUrl (viz nize).
                    }
                }
                // Poll+auto-tap casovany od loadUrl. Kotva prvniho tapu je PRVNI SPATRENI
                // turnstile iframu (jediny spolehlivy render-signal, kdyz pageFinished chybi):
                // neinteraktivni vyzva projde sama za 1-4s a ziska cf_clearance driv, nez
                // tap prijde na radu, takze jeji auto-pass nerusime.
                run pollSetup@{
                    val tracker = SolveTracker()
                    val poll = object : Runnable {
                        override fun run() {
                            if (stopped[0] || gaveUp) return
                            val currentUrl = url ?: challenge.url
                            val cookies = cookieForHttpUrl(currentUrl) ?: cookieForHttpUrl(challenge.url)
                            if (cookies?.contains("cf_clearance") == true) {
                                // Cookie sama nestačí - hotovo je až když se stránka opakovaně ohlásí jako
                                // skutečná (cf_clearance se může změnit, zatímco mezistránka ještě běží).
                                evaluateJavascript(CF_PAGE_STATE_JS) { raw ->
                                    if (stopped[0] || gaveUp) return@evaluateJavascript
                                    if (tracker.onPoll(true, com.haise.jiyu.util.decodeJsResult(raw))) {
                                        android.util.Log.i("CfSolve", "dialog ACCEPT state")
                                        onSolved(cookies)
                                    } else {
                                        postDelayed(this, AUTO_TAP_POLL_MS)
                                    }
                                }
                                return
                            }
                            tracker.onPoll(false, null)
                            // Az MAX_TAP_ATTEMPTS pokusu, ne jeden - prvni odhad souradnic
                            // muze minout (jina velikost/pozice widgetu, nez appka cekala),
                            // nebo prvni klik jen otevre/prehraje animaci checkboxu bez
                            // efektu. Kazdy dalsi pokus znovu preplocuje iframe (pozice se
                            // muze behem nacitani stranky jeste posunout).
                            val now = SystemClock.uptimeMillis()
                            if (tapsUsed < MAX_TAP_ATTEMPTS && now - lastTapAt >= AUTO_TAP_RETRY_INTERVAL_MS) {
                                evaluateJavascript(CF_FIND_TURNSTILE_IFRAME_JS) { raw ->
                                    if (stopped[0] || gaveUp) return@evaluateJavascript
                                    val point = parseTapPoint(raw, resources.displayMetrics.density)
                                    if (point != null) {
                                        val nowCb = SystemClock.uptimeMillis()
                                        if (iframeFirstSeenAt == 0L) {
                                            iframeFirstSeenAt = nowCb
                                            android.util.Log.i("CfSolve", "dialog autotap iframe first seen")
                                        } else if (nowCb - iframeFirstSeenAt >= AUTO_TAP_FIRST_TAP_DELAY_MS) {
                                            tapsUsed++
                                            lastTapAt = nowCb
                                            android.util.Log.i("CfSolve", "dialog autotap #$tapsUsed x=${point.first.toInt()} y=${point.second.toInt()}")
                                            (this@apply as? SilentWebView)?.let { dispatchTap(it, point.first, point.second, tapsUsed) }
                                        }
                                    }
                                }
                            }
                            postDelayed(this, AUTO_TAP_POLL_MS)
                        }
                    }
                    pendingRunnables += poll
                    postDelayed(poll, AUTO_TAP_POLL_MS)
                }
                // CF-09 / SEC-2: third-party cookies zůstávají pro neviditelný pokus zakázané
                // (nastaveno výše přes WebViewHardening.blockThirdPartyCookies); 3P cookies
                // se povolují až v uživatelem potvrzeném VisibleSolveDialog.
                CookieManager.getInstance().setAcceptCookie(true)
                val giveUpRunnable = Runnable {
                    if (!stopped[0] && CloudflareChallengeBridge.pending.value?.id == challenge.id) {
                        gaveUp = true
                        onGiveUp()
                    }
                }
                pendingRunnables += giveUpRunnable
                postDelayed(giveUpRunnable, AUTO_TAP_TIMEOUT_MS)
                // Stránka se načte až po prvním layoutu: Turnstile potřebuje skutečný viewport, ne WebView o velikosti nula.
                doOnLayout { loadUrl(challenge.url) }
            }
        },
        onRelease = {
            pendingRunnables.forEach { r -> it.removeCallbacks(r) }
            pendingRunnables.clear()
            it.stopLoading()
            it.destroy()
        },
    )
}

/**
 * Parsuje vysledek [CF_FIND_TURNSTILE_IFRAME_JS] ("null" retezec, nebo JSON objekt
 * `{"x":..,"y":..}` v CSS pixelech WebView viewportu) a prevede na skutecne
 * pixely zarizeni pro [MotionEvent] - nasobenim density displeje. Appka
 * nenastavuje `useWideViewPort`/vlastni zoom, takze CSS px WebView viewportu
 * odpovidaji dp - tenhle prevod je proto spolehlivy pro bezne stranky, ale
 * NEnI zaruceny univerzalne (stranky s vlastnim viewport meta tagem/zoomem
 * by mohly dat mirne posunuty vysledek - viz komentar u volajici funkce,
 * cely auto-tap je "best effort", ne zaruceny bypass).
 */
private fun cookieForHttpUrl(url: String?): String? {
    if (url.isNullOrBlank()) return null
    if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
        return null
    }
    return CookieManager.getInstance().getCookie(url)
}

private fun parseTapPoint(raw: String?, density: Float): Pair<Float, Float>? {
    if (raw.isNullOrBlank() || raw == "null") return null
    return try {
        val obj = JSONObject(raw)
        val x = obj.optDouble("x").takeIf { !it.isNaN() } ?: return null
        val y = obj.optDouble("y").takeIf { !it.isNaN() } ?: return null
        (x.toFloat() * density) to (y.toFloat() * density)
    } catch (_: Exception) {
        null
    }
}

/**
 * Skutecna Android touch udalost (ne JS `element.click()`) - ta jde skrz
 * WebView do Chromia jako "trusted" input, presne jako kdyby na displej sahl
 * clovek. Synteticky vyvolany JS click by Cloudflare poznal a ignoroval.
 *
 * `attempt` posouva misto doteku o par pixelu a mirne prodluzuje drzeni -
 * kdyz prvni presny odhad souradnic minul (napr. widget se jeste behem
 * nacitani posunul), dalsi pokus na uplne stejnem miste by nejspis minul
 * znovu ze stejneho duvodu.
 */
private fun dispatchTap(view: SilentWebView, x: Float, y: Float, attempt: Int) {
    val tx = x + (attempt - 1) * 3f
    val downTime = SystemClock.uptimeMillis()
    val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, tx, y, 0)
    view.tap(down)
    down.recycle()
    view.postDelayed({
        val up = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, tx, y, 0)
        view.tap(up)
        up.recycle()
    }, AUTO_TAP_PRESS_MS + attempt * 15L)
}
