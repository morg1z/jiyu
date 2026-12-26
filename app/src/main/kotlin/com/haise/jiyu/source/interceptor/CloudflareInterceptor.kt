package com.haise.jiyu.source.interceptor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.haise.jiyu.settings.SettingsKeys
import com.haise.jiyu.util.CloudflareBlockedException
import com.haise.jiyu.util.CloudflareProtectedException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import android.util.Log
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CloudflareInterceptor @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dataStore: DataStore<Preferences>,
) : Interceptor {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * cf_clearance vyresene pres WebView se cachuji per-host, jinak by kazdy
     * dalsi zablokovany pozadavek na tu samou domenu (napr. dalsi stranka
     * vypisu) znovu spoustel cely WebView flow (~1-15s). TTL je konzervativni
     * odhad - Cloudflare Managed Challenge clearance v praxi obvykle vydrzi
     * casto i nekolik hodin, presna doba se ale lisi web od webu a nikde se
     * neda precist z odpovedi predem (2 hodiny je porad konzervativni oproti
     * realne pozorovane dobe, jen o dost min casta nez puvodnich 25 minut).
     * Cache se navic persistuje do DataStore, aby vyresena vyzva prezila i
     * restart appky (jinak by se po kazdem cold startu muselo resit znovu,
     * i kdyz clearance jeste realne plati).
     */
    private data class CachedClearance(val cookies: String, val expiresAt: Long)
    // Vsechny per-host mapy omezene LRU - scrapeovana stranka muze vnutit requesty na
    // libovolne hosty a bez stropu by se cache neomezene nafukovaly (audit).
    private val clearanceCache = com.haise.jiyu.util.boundedLruMap<String, CachedClearance>(MAX_HOSTS)
    private val clearanceTtlMs = TimeUnit.HOURS.toMillis(2)

    /**
     * Kdyz reseni (tiche i interaktivni) pro host selze - typicky trvaly "Sorry,
     * you have been blocked" misto resitelne vyzvy - nema smysl to zkouset znovu
     * pro kazdy dalsi pozadavek na stejnou domenu (dalsi obalka v knihovne, dalsi
     * stranka kapitoly...). Bez tehle cache by se interaktivni dialog objevoval
     * znovu a znovu hned po zavreni predchoziho, prakticky bez moznosti appku
     * pouzivat. Po vyprseni cooldownu se zkusi znovu (treba uz block pominul).
     */
    private val failureCache = com.haise.jiyu.util.boundedLruMap<String, Long>(MAX_HOSTS)
    private val failureCooldownMs = TimeUnit.MINUTES.toMillis(10)

    /**
     * Klasifikace hostu jako BROWSER_TRUSTED: Cloudflare nasazeni, kde prohlizecovy klient
     * (WebView) dostane rovnou skutecny obsah zcela BEZ vyzvy, zatimco OkHttp je challengovany
     * kvuli TLS/header fingerprintu. U takovych hostu je architektura cf_clearance mrtva z
     * principu - vyzva se nikdy nezobrazi, takze se cookie nikdy nevydava (on-device mereni
     * 2026-12: japscan serviruje realny katalog do WebView za ~1s ve vsech konfiguracich).
     * Misto reseni se HTML GET pozadavky tahaji pres skryty WebView (viz [WebViewHtmlFetcher])
     * a vraci jako synteticke odpovedi. Klasifikace se zjisti jednorazove pri selhani solve
     * flow (probe fetch) a persistuje - opakovane zbytecne solve pokusy by staly 15-18s za
     * kazdy request.
     */
    private val hostClasses = com.haise.jiyu.util.boundedLruMap<String, CachedHostClass>(MAX_HOSTS)
    private val hostClassTtlMs = TimeUnit.DAYS.toMillis(7)
    private val browserHtmlCache = BrowserHtmlCache()

    /** Soubezne pozadavky na stejny host cekaji na JEDNO reseni, ne kazdy spousti vlastni WebView/dialog. */
    private val hostLocks = HostRequestLocks()

    /**
     * Hromadne sweepy pres desitky zdroju najednou (ComicKChapterResolver, CrossSourceSearch,
     * Comic/Novel resolver) interaktivni vyzvu potlacuji pres [InteractiveChallengePolicy.suppressed] -
     * priznak je ThreadLocal vazany na korutinu sweepu, takze potlaceni plati jen pro pozadavky
     * tohohle hledani a nikdy nezasahne do soubezne PRIMEHO prochazeni zdroje uzivatelem ve
     * foregroundu (driv to delal globalni `suppressInteractiveChallenge` flag - audit SRC-2:
     * behem okna sweepu dostal i uzivateluv foreground request jen potlacenou cestu a o dva
     * soubezne sweepy se flag navzajem predcasne vypinal). Tichy WebView pokus (bezinterakcni
     * Managed Challenge) v potlacenem kontextu porad probehne, jen se preskoci dialog -
     * zdroj, ktery potrebuje skutecnou CAPTCHU, se bere jako nedostupny pro tenhle pokus.
     */
    private val interactiveSuppressed: Boolean
        get() = InteractiveChallengePolicy.isSuppressed

    // Načte se líně při prvním požadavku (na vlákně OkHttp), ne v konstruktoru - ten běží při startu
    // Hiltu na main vlákně a runBlocking nad DataStore by tam blokoval start aplikace.
    private val persistedCacheLoaded: Unit by lazy { loadPersistedCache() }

    private fun loadPersistedCache() {
        loadPersistedHostClasses()
        try {
            val json = runBlocking { dataStore.data.first()[SettingsKeys.CLOUDFLARE_CLEARANCE_CACHE] }
            if (json.isNullOrBlank()) return
            val obj = JSONObject(json)
            val now = System.currentTimeMillis()
            obj.keys().forEach { host ->
                val entry = obj.optJSONObject(host) ?: return@forEach
                val expiresAt = entry.optLong("expiresAt")
                val cookies = entry.optString("cookies")
                if (expiresAt > now && cookies.isNotBlank()) {
                    clearanceCache[host] = CachedClearance(cookies, expiresAt)
                }
            }
        } catch (_: Exception) { /* poskozeny/prazdny zaznam - zacneme s prazdnou cache */ }
    }

    private fun loadPersistedHostClasses() {
        try {
            val json = runBlocking { dataStore.data.first()[SettingsKeys.CLOUDFLARE_HOST_CLASSES] }
            val (parsed, changed) = parsePersistedHostClasses(json, System.currentTimeMillis(), hostClassTtlMs)
            parsed.forEach { (host, entry) -> hostClasses[host] = entry }
            if (changed) persistHostClassesAsync()
        } catch (_: Exception) { /* poskozeny zaznam - klasifikace se zjisti znovu */ }
    }

    private fun activeHostClass(host: String, now: Long = System.currentTimeMillis()): String? {
        val entry = hostClasses[host] ?: return null
        if (entry.expiresAt <= now) {
            hostClasses.remove(host)
            browserHtmlCache.clearHost(host)
            persistHostClassesAsync()
            return null
        }
        return entry.kind
    }

    private fun persistHostClassesAsync() {
        ioScope.launch {
            try {
                val now = System.currentTimeMillis()
                val entries = synchronized(hostClasses) { hostClasses.entries.associate { it.key to it.value } }
                dataStore.edit { it[SettingsKeys.CLOUDFLARE_HOST_CLASSES] = serializeHostClasses(entries, now) }
            } catch (_: Exception) { /* perzistence je jen optimalizace */ }
        }
    }

    /**
     * Stahne HTML GET stranku pres skryty WebView (browser-trusted CF nasazeni, viz hostClasses)
     * a zabalí ji do synteticke OkHttp odpovedi. Null kdyz fetch selze, je zrusen nebo vrati
     * challenge/nepovolene presmerovani. Uspechy drzi kratkodoba pametova cache (CF-12).
     */
    private fun fetchViaWebViewAsResponse(
        request: Request,
        isCancelled: () -> Boolean,
        useCache: Boolean = false,
    ): Response? {
        if (isCancelled()) return null
        val pageUrl = request.url.toString()
        val host = request.url.host
        if (useCache) {
            browserHtmlCache.get(request, AndroidSharedCookieStore.cookiesFor(pageUrl))?.let { cached ->
                buildSyntheticWebViewResponse(request, cached)?.let { resp ->
                    logCf(host, "webview_fetch cache_hit len=${cached.html.length}")
                    return resp
                }
            }
        }
        logCf(host, "webview_fetch start")
        val fetched = runCatching {
            WebViewHtmlFetcher(context, mainHandler).fetch(pageUrl, isCancelled = isCancelled)
        }.getOrNull() ?: run {
            logCf(host, "webview_fetch null")
            return null
        }
        // Challenge kontrola jen pro HTML payloady - JSON nemuze byt CF mezistranka
        // (vyzva je vzdy html dokument).
        val isJson = fetched.contentType.contains("json", ignoreCase = true)
        if (!isJson && WebViewHtmlFetcher.looksLikeChallengeHtml(fetched.html)) {
            logCf(host, "webview_fetch challenge_html len=${fetched.html.length}")
            return null
        }
        val synthetic = buildSyntheticWebViewResponse(request, fetched) ?: run {
            logCf(host, "webview_fetch disallowed_final_url")
            return null
        }
        if (isCancelled()) {
            synthetic.close()
            return null
        }
        browserHtmlCache.put(request, AndroidSharedCookieStore.cookiesFor(pageUrl), fetched)
        logCf(host, "webview_fetch ok status=${fetched.status} len=${fetched.html.length} ct=${fetched.contentType.take(30)}")
        return synthetic
    }

    private fun persistCacheAsync() {
        ioScope.launch {
            try {
                val obj = JSONObject()
                // Snapshot pod zamkem mapy - synchronizedMap nema atomickou iteraci
                // jako ConcurrentHashMap a soubezny put by mohl hodit CME (audit).
                val entries = synchronized(clearanceCache) {
                    clearanceCache.entries.map { it.key to it.value }
                }
                entries.forEach { (host, c) ->
                    obj.put(host, JSONObject().put("cookies", c.cookies).put("expiresAt", c.expiresAt))
                }
                dataStore.edit { it[SettingsKeys.CLOUDFLARE_CLEARANCE_CACHE] = obj.toString() }
            } catch (_: Exception) { /* perzistence je jen optimalizace, nesmi shodit request */ }
        }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        // Hromadné hledání: výzvu neřešit (žádný WebView ani dialog), viz InteractiveChallengePolicy.noSolve.
        if (InteractiveChallengePolicy.isNoSolve) return interceptWithoutSolving(chain)
        persistedCacheLoaded
        val request = chain.request()
        val host = request.url.host

        val cached = clearanceCache[host]?.takeIf { it.expiresAt > System.currentTimeMillis() }
        val requestToTry = if (cached != null) request.withClearance(cached.cookies) else request

        val response = chain.proceed(requestToTry)
        if (!isCloudflareBlocked(response)) return response
        logCf(host, "blocked_initial code=${response.code} cfMitigated=${response.header("cf-mitigated")} cached=${cached != null}")
        // Zaznamenat host pro proaktivni warm-up. Bez kicku: vyzvu resi primo tenhle pozadavek a
        // soubezny warm-up by se s nim jen predbihal o zamek hosta.
        recordProtectedHost(host, kick = false)
        val unsolvable = isUnsolvableWafBlock(response)
        // 403 s JSON tělem = brána na API endpointu (např. "Missing token"), ne stránka s výzvou: řešit se má na
        // hlavní stránce webu (tam se cookie získá), ne načítáním samotného API v neviditelném WebView.
        val jsonGate = response.header("Content-Type")?.contains("json", ignoreCase = true) == true
        response.close()
        if (cached != null) clearanceCache.remove(host)

        if (unsolvable) {
            failureCache[host] = System.currentTimeMillis()
            throw CloudflareBlockedException(host, request.url.toString())
        }

        if (isInFailureCooldown(host)) throw CloudflareProtectedException(host, request.url.toString())

        val call = chain.call()
        val isCancelled = { call.isCanceled() || Thread.currentThread().isInterrupted }
        // Omezení parkování vláken na zámku téhož hosta (audit CF-06):
        // - potlačené požadavky na pozadí (hromadné obnovení / prefetch) nečekají za cizím řešením,
        // - požadavky bez UI čekají nejvýš 1 souběžný řádek a max 25 s (tichý solver),
        // - popředí s UI dovolí max 3 čekající (např. detail + kapitoly sdílejí 1 vyřešení).
        // Odmítnutí ani zrušení nikdy nezakládá failure cooldown.
        val suppressed = interactiveSuppressed
        val hasUi = CloudflareChallengeBridge.hasUi
        val maxWaiters = when {
            suppressed -> 0
            hasUi -> MAX_FOREGROUND_HOST_WAITERS
            else -> MAX_NON_UI_HOST_WAITERS
        }
        val maxWaitMs = when {
            suppressed -> 0L
            hasUi -> AUTO_SOLVE_WAIT_SECONDS * 1000L
            else -> NON_UI_HOST_LOCK_WAIT_MS
        }
        val lock = try {
            hostLocks.acquire(host, maxWaiters = maxWaiters, maxWaitMs = maxWaitMs, isCancelled = isCancelled)
        } catch (_: java.io.InterruptedIOException) {
            throw CloudflareProtectedException(host, request.url.toString())
        }
        lock.use {
            if (isCancelled()) throw CloudflareProtectedException(host, request.url.toString())
            // Mezitim uz mohlo jine (souběžné) vlakno pro tenhle host uspet nebo
            // selhat - pokud ano, staci pouzit vysledek, ne spoustet dalsi WebView/dialog.
            clearanceCache[host]?.takeIf { it.expiresAt > System.currentTimeMillis() }?.let {
                return chain.proceed(request.withClearance(it.cookies))
            }
            if (isInFailureCooldown(host)) throw CloudflareProtectedException(host, request.url.toString())

            // Blokace znamená, že cookies, které jsme poslali (i ty sdílené z WebView), web nechce - smažou se, ať je
            // nový pokus nepovažuje za "už vyřešeno" jen proto, že tam cf_clearance pořád leží.
            CloudflareCookies.clear(request.url.toString())

            val url = if (jsonGate) request.url.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
            else request.url.toString()

            // Browser-trusted fast path: klasifikovany host preskoci solve flow cele (je mrtve
            // z principu, viz hostClasses) a stranka se stahne primo pres WebView. Kdyz fetch
            // vrati challenge html, klasifikace zastarala - zahodit a pokracovat normalne.
            if (activeHostClass(host) == HOST_CLASS_BROWSER_TRUSTED && request.method == "GET") {
                fetchViaWebViewAsResponse(request, isCancelled, useCache = true)?.let { return it }
                if (isCancelled()) throw CloudflareProtectedException(host, request.url.toString())
                logCf(host, "browser_trusted revalidate - klasifikace zahozena")
                hostClasses.remove(host)
                browserHtmlCache.clearHost(host)
                persistHostClassesAsync()
            }

            val interactive = !interactiveSuppressed && !chain.call().isCanceled()
            val solveStartMs = System.currentTimeMillis()
            logCf(host, "solve_start interactive=$interactive hasUi=${CloudflareChallengeBridge.hasUi}")
            var capturedPage: WebViewHtmlFetcher.Fetched? = null
            val cookies = if (interactive && CloudflareChallengeBridge.hasUi) {
                // Appka je v popředí: dialog si výzvu nejdřív zkusí sám v PŘIPOJENÉM (neviditelném) WebView
                // v reálné velikosti, kde Turnstile funguje spolehlivěji než v odpojeném, a až pak se ukáže.
                // Odpojený tichý WebView by tu jen zbytečně spolkl až 15 s.
                CloudflareChallengeBridge.awaitUserSolve(url, host, timeoutSeconds = AUTO_SOLVE_WAIT_SECONDS, isCancelled = isCancelled)
            } else {
                // Na pozadí (nebo bez obrazovky) jen tichý pokus - vyřeší bezinterakční "Managed Challenge".
                // Fallback na awaitUserSolve jen kdyz UI skutecne sbira vyzvy - jinak by tu vlakno
                // zbytecne stalo cely timeout (nikdo pending neslucha, viz hasUi).
                val silentResult = solveCloudflareSynchronously(url, host, isCancelled)
                if (silentResult != null) {
                    capturedPage = silentResult.page
                    silentResult.cookies
                } else if (interactive && CloudflareChallengeBridge.hasUi) {
                    CloudflareChallengeBridge.awaitUserSolve(url, host, timeoutSeconds = AUTO_SOLVE_WAIT_SECONDS, isCancelled = isCancelled)
                } else {
                    null
                }
            }

            if (isCancelled()) throw CloudflareProtectedException(host, request.url.toString())
            if (cookies == null) {
                logCf(host, "solve_null afterMs=${System.currentTimeMillis() - solveStartMs}")
                // Klasifikacni sonda: mozna host vubec nevyzve prohlizece (browser-trusted
                // nasazeni) - pak solve z principu nemuze uspet, ale primo fetchovana stranka
                // projde. Probe bezi jen jednou per host (vysledek se persistuje). Podminka
                // hostClasses[host] == null: zahozena/zastarala klasifikace se zjisti znovu.
                if (request.method == "GET" && activeHostClass(host) == null && !isCancelled()) {
                    fetchViaWebViewAsResponse(request, isCancelled)?.let {
                        if (it.isSuccessful) {
                            hostClasses[host] = CachedHostClass(HOST_CLASS_BROWSER_TRUSTED, System.currentTimeMillis() + hostClassTtlMs)
                            persistHostClassesAsync()
                            logCf(host, "classified browser_trusted")
                        }
                        return it
                    }
                }
                // Kdyz to bylo "jen" potlacene (viz InteractiveChallengePolicy.suppressed), nejde o
                // skutecne zjisteny trvaly block - do failureCache se to nedava, aby pozdejsi
                // PRIME prochazeni tohohle zdroje (mimo hromadne hledani) porad dostalo sanci
                // na skutecnou interaktivni vyzvu, misto aby ho cooldown preskocil bez ptani.
                if (isCancelled()) throw CloudflareProtectedException(host, request.url.toString())
                if (!interactiveSuppressed) failureCache[host] = System.currentTimeMillis()
                throw CloudflareProtectedException(host, request.url.toString())
            }
            logCf(host, "solve_cookies afterMs=${System.currentTimeMillis() - solveStartMs} hasClearance=${cookies.contains("cf_clearance")} len=${cookies.length}")

            // Primarny vysledok silent solve je DOM stranky zachyteny primo ve WebView,
            // ktery vyzvou prosel - obslouzil ho prohlizec, takze nehrozi fingerprint-mismatch
            // replaye pres OkHttp (viz SolveResult). Serviruje se jen kdyz finalUrl odpovida
            // puvodnimu pozadavku (host + cesta + query, CF-12), ne pri jsonGate na rootu `/`.
            val fetched = capturedPage
            if (fetched != null && !jsonGate && request.method == "GET" &&
                isCapturedDomCompatible(request.url, fetched.finalUrl)
            ) {
                buildSyntheticWebViewResponse(request, fetched)?.let { resp ->
                    if (!resp.isSuccessful) return resp
                    AndroidCookieEditor.flush()
                    clearanceCache[host] = CachedClearance(cookies, System.currentTimeMillis() + clearanceTtlMs)
                    persistCacheAsync()
                    logCf(host, "solve_dom_served len=${fetched.html.length}")
                    return resp
                }
            }

            // Cookie z WebView (cf_clearance) neni zaruka uspechu - napr. kdyz chybi dalsi
            // cookie jako __cf_bm, nebo interaktivni reseni bylo neuplne. Bez tyhle kontroly
            // by se takova neplatna clearance ulozila do cache na 25 minut a uzivatel by
            // dalsich 25 minut dostaval 403 bez jakekoli dalsi sance to zkusit znovu.
            val retried = chain.proceed(request.withClearance(cookies))
            if (isCloudflareBlocked(retried)) {
                logCf(host, "retry_blocked code=${retried.code} cfMitigated=${retried.header("cf-mitigated")} server=${retried.header("Server")} ray=${retried.header("cf-ray")}")
                retried.close()
                // Clearance replay pres OkHttp je fingerprint-mismatch risk - WebView fetch
                // tu je spolehliva zachrana pro HTML GET: prohlizec vyzvu projde sam (ma
                // browser fingerprint a v cookie store uz casto i cerstvou cf_clearance ze
                // solve) a vrati realny obsah. Zafunguje-li, host se klasifikuje jako
                // browser_trusted (= HTML tohohle hostu se obsluhuje WebView tierem) -
                // semanticky presne "challenged-and-webview-served", ale fast path je stejny.
                if (request.method == "GET" && !isCancelled()) {
                    fetchViaWebViewAsResponse(request, isCancelled)?.let {
                        if (!it.isSuccessful) return it
                        AndroidCookieEditor.flush()
                        clearanceCache[host] = CachedClearance(cookies, System.currentTimeMillis() + clearanceTtlMs)
                        persistCacheAsync()
                        if (activeHostClass(host) != HOST_CLASS_BROWSER_TRUSTED) {
                            hostClasses[host] = CachedHostClass(HOST_CLASS_BROWSER_TRUSTED, System.currentTimeMillis() + hostClassTtlMs)
                            persistHostClassesAsync()
                        }
                        logCf(host, "retry_rescued_by_webview")
                        return it
                    }
                }
                // Stejně jako u neúspěšného řešení výš: neúspěch na pozadí nesmí uživateli na 10 minut zavřít web.
                if (isCancelled()) throw CloudflareProtectedException(host, request.url.toString())
                if (!interactiveSuppressed) failureCache[host] = System.currentTimeMillis()
                throw CloudflareProtectedException(host, request.url.toString())
            }
            logCf(host, "retry_ok code=${retried.code}")

            AndroidCookieEditor.flush()
            clearanceCache[host] = CachedClearance(cookies, System.currentTimeMillis() + clearanceTtlMs)
            persistCacheAsync()
            return retried
        }
    }

    /**
     * Varianta pro OBRÁZKY (Coil, čtečka): použije už získanou clearance, ale výzvu nikdy neřeší - žádný WebView,
     * dialog ani zámek hostitele. Obrázek je vedlejší zdroj: kdyby čekal na řešení výzvy, držel by po dobu až
     * desítek sekund vlákno a slot hostitele a s ním se zdržely i ostatní obrázky (obálky, loga). Clearance
     * získává požadavek na stránku zdroje (viz [intercept]); tady stačí rychle selhat.
     */
    fun interceptWithoutSolving(chain: Interceptor.Chain): Response {
        persistedCacheLoaded
        val request = chain.request()
        val host = request.url.host
        val cached = clearanceCache[host]?.takeIf { it.expiresAt > System.currentTimeMillis() }
        val response = chain.proceed(if (cached != null) request.withClearance(cached.cookies) else request)
        if (!isCloudflareBlocked(response)) return response
        // I obrazkove CDN hosty (fmcdn.mfcdn.net apod.) se uci - warm-up pak ziska clearance i pro ne.
        recordProtectedHost(host, kick = true)
        val unsolvable = isUnsolvableWafBlock(response)
        response.close()
        val url = request.url.toString()
        throw if (unsolvable) CloudflareBlockedException(host, url) else CloudflareProtectedException(host, url)
    }

    /**
     * Ruční "Vyřešit ověření" z chybové hlášky (viz `ErrorAction.SolveCloudflare`): přeskočí cooldown po dřívějším
     * neúspěchu, zkusí tiché řešení a pak ukáže viditelný dialog. Vrací `true`, když se povedlo získat clearance
     * cookies (další požadavek na host ji použije; kdyby přesto nestačila, projde normální cestou znovu).
     */
    suspend fun solveNow(url: String): Boolean = solve(url, allowDialog = true)

    /**
     * Proaktivní warm-up na pozadí (viz [CloudflareWarmup]). Na rozdíl od [solveNow] výzvu NIKDY nepředá uživateli,
     * ani když je appka v popředí - nikdo o ten web právě nežádá. Dřív se tu dialog otevíral přes úvodního
     * průvodce, knihovnu i rozečtenou kapitolu (audit CF-01).
     */
    suspend fun solveForWarmup(url: String): Boolean = solve(url, allowDialog = false)

    /** Má host platnou clearance v cache (neexpirovana)? Warm-up tak preskoci uz vyresene domeny. */
    fun hasValidClearance(host: String): Boolean {
        persistedCacheLoaded
        return clearanceCache[host]?.expiresAt?.let { it > System.currentTimeMillis() } == true
    }

    /** Web clearance prokazatelně odmítl (probe s ní dostal výzvu) - warm-up ji má získat znovu. */
    internal fun dropClearance(host: String) {
        clearanceCache.remove(host)
        browserHtmlCache.clearHost(host)
    }

    /**
     * Poznamena host jako Cloudflare-chraneny do sdilene sady pro [CloudflareWarmup] (persistuje se do
     * DataStore). Volano z vlakna site - zapis se deleguje na [ioScope], aby nikdy neblokoval request.
     * In-memory dedup ([recordedHosts]) zabrani tomu, aby davka obrazku na CF hostu psala do
     * DataStore pro kazdy request zvlast.
     */
    private val recordedHosts = com.haise.jiyu.util.boundedLruMap<String, Boolean>(MAX_HOSTS)

    private fun recordProtectedHost(host: String, kick: Boolean) {
        // On-demand reseni tohoto konkretniho hosta na pozadi (throttle je uvnitr kicku) -
        // i kdyz tenhle request selze, dalsi uz projdou s cerstvou clearance.
        if (kick) CloudflareWarmup.kick(host)
        if (recordedHosts.put(host, true) == true) return
        val seenAt = System.currentTimeMillis()
        ioScope.launch {
            try {
                dataStore.edit { prefs ->
                    val json = prefs[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS]
                    prefs[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS] = mergeWarmupHost(json, host, now = seenAt)
                }
            } catch (_: Exception) { /* zaznam je jen proaktivni optimalizace */ }
        }
    }

    private suspend fun solve(url: String, allowDialog: Boolean): Boolean = withContext(Dispatchers.IO) {
        val host = try { url.toHttpUrl().host } catch (_: IllegalArgumentException) { return@withContext false }
        val lock = try {
            // Warm-up (allowDialog=false) nesmí stát ve frontě za aktivním řešením uživatele (CF-06).
            hostLocks.acquire(
                host = host,
                maxWaiters = if (allowDialog) MAX_FOREGROUND_HOST_WAITERS else 0,
                maxWaitMs = if (allowDialog) AUTO_SOLVE_WAIT_SECONDS * 1000L else 0L,
            ) { !isActive }
        } catch (_: java.io.InterruptedIOException) {
            return@withContext false
        }
        val cookies = lock.use {
            // Než se warm-up dostal na řadu, mohl výzvu vyřešit uživatelův požadavek - platnou clearance nezahazovat.
            if (!allowDialog && hasValidClearance(host)) return@withContext true
            failureCache.remove(host)
            clearanceCache.remove(host)
            browserHtmlCache.clearHost(host)
            CloudflareCookies.clear(url)
            obtainClearance(
                allowDialog = allowDialog,
                hasUi = CloudflareChallengeBridge.hasUi,
                silent = { solveCloudflareSynchronously(url, host) { !isActive }?.cookies },
                dialog = { CloudflareChallengeBridge.awaitUserSolve(url, host, timeoutSeconds = AUTO_SOLVE_WAIT_SECONDS) },
            )
        }
        if (cookies == null) return@withContext false
        AndroidCookieEditor.flush()
        clearanceCache[host] = CachedClearance(cookies, System.currentTimeMillis() + clearanceTtlMs)
        persistCacheAsync()
        true
    }

    private fun logCf(host: String, msg: String) {
        // Diagnostika reseni CF vyzvi - bojiste, kde se bez mereni neda delat
        // spolehliva korenova analyza (viz dokumentovane regrese 2026-12).
        Log.i("CfSolve", "$host: $msg")
    }

    private fun isInFailureCooldown(host: String): Boolean {
        val failedAt = failureCache[host] ?: return false
        if (System.currentTimeMillis() - failedAt >= failureCooldownMs) {
            failureCache.remove(host)
            return false
        }
        return true
    }

    private fun Request.withClearance(cookies: String): Request {
        val ua = CloudflareUserAgent.value(context)
        val builder = newBuilder()
            .header("Cookie", mergeCookieHeaders(header("Cookie"), cookies))
            // Stejný UA jako WebView, který clearance získal (viz CloudflareUserAgent) - cookie patří konkrétní identitě.
            .header("User-Agent", ua)
        // Browser-fidelity hlavičky: cf_clearance samotna zarukou neni - Cloudflare u casti
        // pozadavku presto znovu vyzve podle risk skore (on-device mereni 2026-12: stejny
        // solve jednou retry_ok 200, podruhe retry 403 s cf-mitigated=challenge). OkHttp
        // defaulty posilaji request bez jedine prohlizecove hlavicky, coz je anomalie proti
        // tomu, ze clearance vydal prohlizec. Hlavicky pridavame jen kdyz je zdroj sam
        // nenastavil - nikdy neprepisujeme jeho zamer.
        if (header("Accept") == null) {
            builder.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
        }
        if (header("Accept-Language") == null) {
            val locale = java.util.Locale.getDefault()
            val lang = locale.toLanguageTag()
            val base = locale.language
            builder.header("Accept-Language", if (lang == base) "$lang;q=0.9" else "$lang,$base;q=0.9,en;q=0.8")
        }
        if (header("Upgrade-Insecure-Requests") == null) {
            builder.header("Upgrade-Insecure-Requests", "1")
        }
        // sec-ch-ua client hints konzistentni se spoofovanym reduced UA - skutecny Chrome
        // je posila pri kazde navigaci a jejich absence u "Chrome" UA je sama o sobe anomalie.
        val major = Regex("""Chrome/(\d+)""").find(ua)?.groupValues?.get(1)
        if (major != null && header("sec-ch-ua") == null) {
            builder.header("sec-ch-ua", "\"Not_A Brand\";v=\"8\", \"Chromium\";v=\"$major\", \"Google Chrome\";v=\"$major\"")
            builder.header("sec-ch-ua-mobile", "?1")
            builder.header("sec-ch-ua-platform", "\"Android\"")
        }
        return builder.build()
    }

    /**
     * Vysledek silent solve: cookies vzdy, plus - kdyz se podari - outerHTML skutecne
     * stranky, kterou WebView po pruchodu vyzvou sam nacetl. Html je klicove: cf_clearance
     * je vazana na TLS/HTTP fingerprint prohlizece, ktery ji ziskal, a replay pres OkHttp
     * (cizi JA3) Cloudflare casto znovu vyzve (on-device mereni 2026-12: dragontea solve
     * za 902ms, ale retry 403 cf-mitigated=challenge). DOM z WebView je proto jediny
     * spolehlivy zpusob, jak ziskat obsah HTML stranek - fingerprint se shoduje vzdy,
     * protoze request obslouzil primo prohlizec.
     */
    private data class SolveResult(val cookies: String, val page: WebViewHtmlFetcher.Fetched?)

    @SuppressLint("SetJavaScriptEnabled")
    private fun solveCloudflareSynchronously(url: String, host: String, isCancelled: () -> Boolean): SolveResult? {
        var result: SolveResult? = null
        val latch = CountDownLatch(1)
        val engineUserAgent = CloudflareUserAgent.value(context)
        // Referenci na WebView drzime mimo post lambdu, aby ho po cancelu slo bezpecne
        // znicit i mimo postovane handlery (poll runnable jinak bezel az do 15s timeoutu).
        val webViewRef = java.util.concurrent.atomic.AtomicReference<WebView?>()

        mainHandler.post {
            lateinit var webView: WebView
            // Dokonci solve zachycenim DOM: po pruchodu vyzvou ma WebView skutecnou stranku
            // uz nactenou a obslouzil ji prohlizec, takze zadny fingerprint-mismatch replay
            // neni potreba (viz SolveResult). Kdyz capture do 2s neodpovi (umirajici WebView),
            // fallback na cookies-only, aby se vubec neztratily.
            var status: Int? = 200
            var navigation = 0
            lateinit var finishWithCapture: (String) -> Unit
            webView = WebView(context).apply {
                webViewRef.set(this)
                com.haise.jiyu.util.WebViewHardening.layoutOffscreen(this) // 0x0 viewport je bot-detekcni signal
                com.haise.jiyu.util.WebViewHardening.applyDefaults(this)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    userAgentString = engineUserAgent
                    // Obrazky zamerne NEchame zapnute (default): mereni na zarizeni
                    // (CfSolverMatrixProbe 2026-12) ukazalo, ze neinteraktivni Turnstile
                    // prochazi s nactenymi obrazky za ~3-4s, zatimco bez nich az ~14s
                    // (tesne pred timeoutem) - prohlizec, kdy nestahne jediny obrazek,
                    // je pro behavioralni skorovani bot signal.
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                        navigation++
                        status = 200
                    }

                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, error: WebResourceResponse) {
                        if (request.isForMainFrame) status = error.statusCode
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) status = null
                    }

                    override fun onPageFinished(view: WebView, finishedUrl: String) {
                        Log.i("CfSolve", "$host: silent pageFinished")
                        // Poll smycka se NESPOUSTI tady, ale casove po loadUrl (viz nize) -
                        // u interaktivni Turnstile vyzvy (japscan 2026-12) pageFinished
                        // nikdy nenastane, protoze challenge dokument drzi nedokoncene
                        // subresourcy, takze poll ani auto-tap odtud nikdy nevystrelil
                        // a solver skoncil solve_null po timeoutu (device-verifikovano).
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        // Presny host nebo jeho subdomena - drive `host.contains(host)` povolilo
                        // i evil-a.to / a.to.attacker.com (audit): challenge stranka pak mohla
                        // navigovat skryte WebView na cizi domenu a cist tam jeho cookies.
                        val reqHost = request.url.host.orEmpty()
                        return !(reqHost == host || reqHost.endsWith(".$host"))
                    }
                }
                // CF-09 / SEC-2: tichý solver nesmí ukládat third-party tracking cookies.
                // Ověřeno na reálném SM-S948B (2026-12-26): dragontea.ink (3,1 s) i
                // mangahub.fr (3,2 s) získají platnou cf_clearance i se zablokovanými 3P cookies.
                CookieManager.getInstance().setAcceptCookie(true)
                com.haise.jiyu.util.WebViewHardening.blockThirdPartyCookies(this)
                loadUrl(url)
            }

            // Poll smycka casovana od loadUrl, NE z onPageFinished (ten u interaktivni
            // vyzvy nikdy nenastane). Struktura zachovana z puvodni implementace:
            // cf_clearance = okamzity accept; auto-tap pro interaktivni Turnstile; slabsi
            // settled+cookies signal pro custom JS+PoW gaty typu BatCave.
            //
            // Auto-tap timing je kotveny na PRVNI SPATRENI turnstile iframu, ne na
            // pageFinished: neinteraktivni vyzva projde sama za 1-4s od renderu a ziska
            // cf_clearance driv, nez tap vubec prijde na radu (takze auto-pass nijak
            // nerusime); u interaktivni tap vystreli az je iframe realne v DOM, coz je
            // jediny spolehlivy signal renderu, kdyz pageFinished neexistuje.
            val tracker = SolveTracker()
            var lastPollState: String? = null
            var iframeFirstSeenAt = 0L
            var tapsUsed = 0
            var lastTapAt = 0L
            val poll = object : Runnable {
                override fun run() {
                    if (latch.count == 0L) return
                    val currentUrl = webView.url ?: url
                    val cookies = CookieManager.getInstance().getCookie(currentUrl)
                        ?: CookieManager.getInstance().getCookie(url)
                    val settledOnTarget = currentUrl == url
                    // cf_clearance je primo dukaz o pruchodu vyzvou - viz puvodni komentar:
                    // u mangahub-class managed challenge zustava PAGE_STATE v "wait" i sekundy
                    // po vydani cookie, takze cekani na "ok" palilo 7-8s z limitu.
                    if (cookies?.contains("cf_clearance") == true) {
                        Log.i("CfSolve", "$host: silent ACCEPT cf_clearance")
                        finishWithCapture(cookies)
                        return
                    }
                    // Auto-tap pokus (jen kdyz vyzva stale trva - bez cf_clearance).
                    val nowTap = android.os.SystemClock.uptimeMillis()
                    if (tapsUsed < SILENT_MAX_TAP_ATTEMPTS &&
                        nowTap - lastTapAt >= SILENT_TAP_RETRY_INTERVAL_MS
                    ) {
                        webView.evaluateJavascript(CF_FIND_TURNSTILE_IFRAME_JS) { rawPoint ->
                            if (latch.count == 0L) return@evaluateJavascript
                            val point = parseSilentTapPoint(rawPoint, webView.resources.displayMetrics.density)
                            if (point != null) {
                                val nowCb = android.os.SystemClock.uptimeMillis()
                                if (iframeFirstSeenAt == 0L) {
                                    iframeFirstSeenAt = nowCb
                                    Log.i("CfSolve", "$host: silent autotap iframe first seen")
                                } else if (nowCb - iframeFirstSeenAt >= SILENT_FIRST_TAP_DELAY_MS) {
                                    tapsUsed++
                                    lastTapAt = nowCb
                                    Log.i("CfSolve", "$host: silent autotap #$tapsUsed x=${point.first.toInt()} y=${point.second.toInt()}")
                                    dispatchSilentTap(webView, point.first, point.second, tapsUsed)
                                }
                            }
                        }
                    }
                    // Slabsi signal pro custom JS+PoW gaty typu BatCave, kde zadna cf_clearance
                    // neexistuje: settled na cilove URL + jakekoli cookies + stabilita stavu.
                    val hasClearance = settledOnTarget && !cookies.isNullOrBlank()
                    if (!hasClearance) {
                        tracker.onPoll(false, null)
                        mainHandler.postDelayed(this, 500L)
                        return
                    }
                    webView.evaluateJavascript(CF_PAGE_STATE_JS) { raw ->
                        if (latch.count == 0L) return@evaluateJavascript
                        val state = com.haise.jiyu.util.decodeJsResult(raw)
                        if (state != lastPollState) {
                            lastPollState = state
                            Log.i("CfSolve", "$host: silent poll state=$state cookiesLen=${cookies.length}")
                        }
                        if (tracker.onPoll(true, state)) {
                            Log.i("CfSolve", "$host: silent ACCEPT state=$state")
                            finishWithCapture(cookies)
                        } else {
                            mainHandler.postDelayed(this, 500L)
                        }
                    }
                }
            }
            mainHandler.postDelayed(poll, 500L)

            finishWithCapture = { cookies ->
                val done = java.util.concurrent.atomic.AtomicBoolean(false)
                // cf_clearance se vydava v okamziku pruchodu, ale challenge dokument se za
                // realny obsah vymeni az o par sekund pozdeji (reload/dosazeni). Capture hned
                // po accept by proto zachytil challenge DOM (on-device 2026-12: dragontea
                // capture len=45268 = porad vyzva). Proto capture opakujeme, dokud obsah
                // nevypada realne - s kratkym deadlinem, at solve zustane rychly.
                val captureDeadline = System.currentTimeMillis() + 6_000L
                val capture = object : Runnable {
                    override fun run() {
                        if (done.get() || latch.count == 0L) return
                        val current = navigation
                        webView.evaluateJavascript("document.documentElement.outerHTML") { rawHtml ->
                            if (done.get() || latch.count == 0L) return@evaluateJavascript
                            val html = com.haise.jiyu.source.domscraper.WebViewDomScraper.decodeOuterHtml(rawHtml)
                            val stillChallenge = html != null && WebViewHtmlFetcher.looksLikeChallengeHtml(html)
                            if (stillChallenge && System.currentTimeMillis() < captureDeadline) {
                                mainHandler.postDelayed(this, 700L)
                                return@evaluateJavascript
                            }
                            if (!done.compareAndSet(false, true)) return@evaluateJavascript
                            Log.i("CfSolve", "$host: silent capture html=${html?.length ?: -1} challenge=$stillChallenge")
                            val finalUrl = webView.url
                            val code = status
                            val page = if (current == navigation && !stillChallenge && html != null && finalUrl != null && code != null) {
                                WebViewHtmlFetcher.Fetched(html, finalUrl, code, "text/html")
                            } else null
                            result = SolveResult(cookies, page)
                            latch.countDown()
                            runCatching { webView.destroy() }
                        }
                    }
                }
                capture.run()
                mainHandler.postDelayed({
                    if (done.compareAndSet(false, true) && latch.count > 0L) {
                        result = SolveResult(cookies, null)
                        latch.countDown()
                        runCatching { webView.destroy() }
                    }
                }, 7_000L)
            }

            mainHandler.postDelayed({
                if (latch.count > 0) {
                    val cookies = CookieManager.getInstance().getCookie(url)
                    val settledOnTarget = webView.url == url
                    val usable = cookies?.takeIf { it.contains("cf_clearance") || (settledOnTarget && it.isNotBlank()) }
                    Log.i("CfSolve", "$host: silent TIMEOUT result=${if (usable != null) "cookies" else "null"}")
                    if (usable != null) {
                        finishWithCapture(usable)
                    } else {
                        latch.countDown()
                        webView.destroy()
                    }
                }
            }, 15_000L)
        }

        // Po zrušení volání (zavřená obrazovka, zastavený worker) se přestane čekat - jinak by vlákno a
        // per-host permit držely až 18 s zbytečně.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        while (System.nanoTime() < deadline && !latch.await(250, TimeUnit.MILLISECONDS)) {
            if (isCancelled()) {
                Log.i("CfSolve", "$host: silent CANCELLED")
                // Bez countDown+destroy by poll runnable na WebView bezel az do sveho 15s
                // timeoutu - zombie WebView a drzene prostredky i po navratu (audit).
                mainHandler.post {
                    if (latch.count > 0L) {
                        latch.countDown()
                        runCatching { webViewRef.get()?.destroy() }
                    }
                }
                return null
            }
        }
        return result
    }

    companion object {
        // Fallback v reduced tvaru, ktery posila skutecny Chrome na Androidu (viz CloudflareUserAgent) -
        // pouziva se jen kdyz engine UA nelze zjistit vubec. Verze zamerne vysssi major; Cloudflare
        // akceptuje i mirne starsi Chrome, ale prehnane stary (120 a mene) uz samotny je bot signal.
        const val CHROME_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}

/**
 * `internal` (ne `private`) a mimo třídu, aby to šlo přímo zavolat z čistého JVM testu
 * (viz CloudflareBlockedDetectionTest) bez nutnosti sestavovat celou [CloudflareInterceptor]
 * (ta potřebuje Android Context + DataStore).
 *
 * `cf-mitigated` je hlavička, kterou Cloudflare posílá SCHVÁLNĚ pro programovou detekci
 * výzvy (hodnoty jako "challenge") - na rozdíl od sniffování textu z těla stránky není
 * závislá na tom, jak zrovna vypadá HTML aktuální verze výzvy (Cloudflare ho v čase mění,
 * viz komentář v [CloudflareInterceptor] - staré textové shody jako "cf-browser-verification"
 * už novým výzvám vůbec neodpovídají a appka se bez týhle hlavičky spoléhala jen na
 * náhodnou shodu `Server: cloudflare` + 403). Text-sniffing zůstává jako fallback pro
 * starší/neobvyklé nasazení, kde by hlavička chyběla.
 */
/**
 * Jak dlouho interceptor čeká na vyřešení výzvy přes UI most. Rozpočet musí pokrýt neviditelný
 * auto-tap pokus (~18 s) PLUS viditelnou manuální fázi, která je user-paced - při 25 s (hodnota
 * z éry čistě automatického řešení) bridge timeout viditelný dialog utlumil ~7 s po zobrazení,
 * takže uživatel checkbox ani nestihl odklepnout (device-verifikováno na japscanu 2026-12:
 * solve_null po 25 s uprostřed manuálního řešení). callTimeout klienta (150 s) to pokrývá.
 */
private const val AUTO_SOLVE_WAIT_SECONDS = 90L
internal const val MAX_FOREGROUND_HOST_WAITERS = 3
internal const val MAX_NON_UI_HOST_WAITERS = 1
internal const val NON_UI_HOST_LOCK_WAIT_MS = 25_000L

/** Strop per-host map (clearance/failure/locks/recorded) - viz clearanceCache. */
private const val MAX_HOSTS = 256

/** Klasifikace hostu v hostClasses mape - viz CloudflareInterceptor.hostClasses. */
private const val HOST_CLASS_BROWSER_TRUSTED = "browser_trusted"

/** Per-host klasifikace s expiraci (audit CF-04), aby se po zmene WAF host znovu proveril. */
internal data class CachedHostClass(val kind: String, val expiresAt: Long)

/**
 * Nacte persistovane klasifikace hostu. Expirovane zaznamy vyhodi; legacy format
 * (`{"host": "browser_trusted"}`) migruje na objekt s [defaultTtlMs] a vrati `changed = true`,
 * aby se nova expirace zapsala zpet do DataStore a nezustala vecna.
 */
internal fun parsePersistedHostClasses(
    json: String?,
    now: Long,
    defaultTtlMs: Long,
): Pair<Map<String, CachedHostClass>, Boolean> {
    if (json.isNullOrBlank()) return emptyMap<String, CachedHostClass>() to false
    val obj = try { JSONObject(json) } catch (_: Exception) { return emptyMap<String, CachedHostClass>() to false }
    val result = linkedMapOf<String, CachedHostClass>()
    var changed = false
    obj.keys().forEach { host ->
        val raw = obj.opt(host)
        when (raw) {
            is JSONObject -> {
                val kind = raw.optString("kind")
                val expiresAt = raw.optLong("expiresAt", 0L)
                if (kind.isNotBlank() && expiresAt > now) {
                    result[host] = CachedHostClass(kind, expiresAt)
                } else {
                    changed = true
                }
            }
            is String -> {
                if (raw.isNotBlank()) {
                    result[host] = CachedHostClass(raw, now + defaultTtlMs)
                }
                changed = true
            }
            else -> changed = true
        }
    }
    return result to changed
}

internal fun serializeHostClasses(entries: Map<String, CachedHostClass>, now: Long): String {
    val obj = JSONObject()
    entries.forEach { (host, entry) ->
        if (entry.kind.isNotBlank() && entry.expiresAt > now) {
            obj.put(host, JSONObject().put("kind", entry.kind).put("expiresAt", entry.expiresAt))
        }
    }
    return obj.toString()
}


/** Auto-tap konstanty silent solveru - zrcadli overlay solver (CloudflareChallengeDialog). */
private const val SILENT_FIRST_TAP_DELAY_MS = 8_000L
private const val SILENT_TAP_RETRY_INTERVAL_MS = 2_500L
private const val SILENT_MAX_TAP_ATTEMPTS = 3
private const val SILENT_TAP_PRESS_MS = 90L

/**
 * Parsuje vysledek [CF_FIND_TURNSTILE_IFRAME_JS] - viz parseTapPoint v dialogu,
 * ze ktereho je tahle logika portovana (CSS px -> device px pres density).
 */
private fun parseSilentTapPoint(raw: String?, density: Float): Pair<Float, Float>? {
    if (raw.isNullOrBlank() || raw == "null") return null
    return try {
        val decoded = com.haise.jiyu.util.decodeJsResult(raw) ?: raw
        val obj = org.json.JSONObject(decoded)
        val x = obj.optDouble("x").takeIf { !it.isNaN() } ?: return null
        val y = obj.optDouble("y").takeIf { !it.isNaN() } ?: return null
        (x.toFloat() * density) to (y.toFloat() * density)
    } catch (_: Exception) {
        null
    }
}

/**
 * Kdo výzvu mimo interceptor řeší. S [allowDialog] = false se [dialog] nezavolá nikdy. Ruční řešení v popředí
 * jde naopak rovnou přes připojený WebView v dialogu, kde Turnstile funguje spolehlivěji než v odpojeném.
 */
internal fun obtainClearance(
    allowDialog: Boolean,
    hasUi: Boolean,
    silent: () -> String?,
    dialog: () -> String?,
): String? = when {
    !allowDialog -> silent()
    hasUi -> dialog()
    else -> silent() ?: dialog()
}

/**
 * Realna touch udalost do (odpojeneho) solver WebView - trusted input, ktery
 * synteticky JS click nenapodobi. attempt posouva misto o par pixelu, kdyz
 * odhad souradnic minul (widget se behem nacitani posunul).
 */
private fun dispatchSilentTap(view: android.webkit.WebView, x: Float, y: Float, attempt: Int) {
    val tx = x + (attempt - 1) * 3f
    val downTime = android.os.SystemClock.uptimeMillis()
    val down = android.view.MotionEvent.obtain(downTime, downTime, android.view.MotionEvent.ACTION_DOWN, tx, y, 0)
    view.dispatchTouchEvent(down)
    down.recycle()
    view.postDelayed({
        val up = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_UP, tx, y, 0)
        view.dispatchTouchEvent(up)
        up.recycle()
    }, SILENT_TAP_PRESS_MS + attempt * 15L)
}

internal fun isCloudflareBlocked(response: Response): Boolean {
    if (response.code in listOf(403, 503)) {
        if (response.header("cf-mitigated")?.contains("challenge", ignoreCase = true) == true) return true
        // Hard WAF block ("you have been blocked") neni resitelna vyzva, ale porad jde o
        // blokaci - patri do typed-error vetve (CloudflareBlockedException), ne do passthrough.
        if (isUnsolvableWafBlock(response)) return true
        val body = response.peekBody(8 * 1024).string()
        if (body.contains("cf-browser-verification") ||
            body.contains("challenge-running") ||
            body.contains("jschl_vc") ||
            body.contains("cf_clearance") ||
            body.contains("challenge-platform") ||
            // Fallback "Server: cloudflare + 403" - ale jen kdyz telo vypada jako
            // resitelna challenge STRANKA. Drive stacily hlavicky samotne a JAKAKOLI
            // obycejna 403 (WAF hard block, geo-block, spatny Referer na CDN za CF edge)
            // spustila cele solve-flow vcetne interaktivniho WebView dialogu (audit).
            (response.header("Server")?.contains("cloudflare") == true && response.code == 403 &&
                (body.contains("challenge", ignoreCase = true) ||
                    body.contains("just a moment", ignoreCase = true) ||
                    body.contains("turnstile", ignoreCase = true)))
        ) return true
    }
    // Nektere sity (napr. BatCave) maji nad Cloudflare vlastni JS+PoW branu na urovni
    // originu, co "podezrelym" klientum (nahlasene: appcinu OkHttp requestu, byt s korektnimi
    // prohlizecovymi hlavickami) misto skutecneho 403 servíruje STEJNOU vyzvu maskovanou jako
    // nevinna 404 - schvalne, aby odradila automatizovane opakovane pokusy. Konkretni status
    // kod se proto NEKONTROLUJE (na rozdil od bloku vyse) - staci Cloudflare edge (Server
    // hlavicka) + charakteristicke znacky tehle konkretni fingerprint+proof-of-work vyzvy.
    // Zamerne AZ JAKO DRUHY, samostatny krok (ne slouceny do bloku vyse) - ten 403/503 blok
    // ma zustat presne podle puvodni zdokumentovane logiky (viz CloudflareBlockedDetectionTest).
    // Hlavička se kontroluje PŘED čtením těla - jinak by se 8 KB těla zkopírovalo u každé odpovědi,
    // včetně obrázků.
    if (response.header("Server")?.contains("cloudflare") != true) return false
    val body = response.peekBody(8 * 1024).string()
    return body.contains("navigator.webdriver") && body.contains("pow_nonce")
}

/**
 * Nektere WAF (typicky Wordfence, i kdyz bezi za Cloudflare) na skutecny hard
 * block (IP/rate-limit, ne resitelna vyzva) vraci stranku bez jakekoli
 * CAPTCHY/Turnstile widgetu k vyreseni - "Sorry, you have been blocked".
 * Ukazovat na tohle interaktivni WebView dialog uzivateli nema smysl (neni
 * co resit) a jen by po kazdem vyprseni [CloudflareInterceptor.failureCooldownMs]
 * zase vyskocil znovu - presne tenhle vzorec uzivatel nahlasil jako "kazdou
 * chvili skacou picoviny" pro fmcdn.mfcdn.net (MangaFire CDN). Detekce cili
 * primo na tenhle konkretni pripad, specifictejsi nez [isCloudflareBlocked],
 * aby nezachytila i skutecne resitelne vyzvy (Managed Challenge/Turnstile),
 * ktere pro uzivatele smysl ukazat porad maji.
 */
internal fun isUnsolvableWafBlock(response: Response): Boolean {
    if (response.code != 403) return false
    val body = response.peekBody(8 * 1024).string()
    return body.contains("you have been blocked", ignoreCase = true) &&
        body.contains("security service", ignoreCase = true)
}

/**
 * Sloučí Cookie hlavičku, kterou si požadavek nese sám (např. session zdroje), s cookies z
 * Cloudflare clearance. Při shodě jména vyhrává clearance; dřív ji clearance celou přepsala.
 */
internal fun mergeCookieHeaders(existing: String?, clearance: String): String {
    if (existing.isNullOrBlank()) return clearance
    val clearanceNames = clearance.split(";").mapNotNull { it.substringBefore('=', "").trim().ifEmpty { null } }.toSet()
    val kept = existing.split(";").map { it.trim() }
        .filter { it.isNotEmpty() && it.substringBefore('=').trim() !in clearanceNames }
    return (kept + clearance).joinToString("; ")
}

/** Cloudflare pro obrázky - viz [CloudflareInterceptor.interceptWithoutSolving]. */
class ImageCloudflareInterceptor(private val delegate: CloudflareInterceptor) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = delegate.interceptWithoutSolving(chain)
}
