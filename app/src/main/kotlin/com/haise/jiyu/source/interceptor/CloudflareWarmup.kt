package com.haise.jiyu.source.interceptor

import com.haise.jiyu.util.runCatchingCancellable

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.haise.jiyu.di.ImageHttpClient
import com.haise.jiyu.settings.SettingsKeys
import com.haise.jiyu.util.CloudflareBlockedException
import com.haise.jiyu.util.CloudflareProtectedException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Proaktivni reseni Cloudflare vyzv na pozadi, aby uzivatel pri prochazeni CF-chraneneho zdroje
 * nikdy necekal na WebView solve (ani nevidel neviditelny auto-tap pokus). Zdroje zname jako
 * CF-chranene se drzi v perzistentni sade ([SettingsKeys.CLOUDFLARE_WARMUP_HOSTS]):
 *
 * - **Uceni za behu** - [CloudflareInterceptor] zaznamena kazdy host, ktery vraci CF vyzvu
 *   (i z obrazkovych CDN, i z noSolve hromadnych operaci) - novy CF web se tak do warm-upu
 *   prida sam, bez zasahu do kodu.
 * - **Samo-cisteni** - web, co CF vypnul, se po probe (levny GET pres image klienta) ze sady
 *   vyradi, aby se na nem zbytecne nespoustel WebView.
 *
 * Pevny seznam webu tu ZAMERNE neni: pripravovaly by se i weby, ktere uzivatel nikdy neotevrel
 * (vcetne webu pro dospele bez povoleni).
 *
 * **Warm-up nikdy nezada nic po uzivateli** (audit CF-01): zkusi jen tichy detached WebView a pri
 * neuspechu skonci. Dialog s vyzvou smi otevrit jen pozadavek, ktery ji sam potrebuje.
 *
 * Beh: [start] se vola jednou z `JiyuApp.onCreate`. Warm-up pak jede
 * 1. kratce po startu,
 * 2. pri obnoveni site (cf_clearance je vazana na IP - prepnuti WiFi/mobilni data ji zabije,
 *    proto kolo s `revalidate` proveri i hosty s formalne platnou cache),
 * 3. periodicky (clearance cache drzi 2 h, realna cookie casto dele - re-warm udrzi cerstvost),
 * 4. on-demand pres [kick] - obrazek nebo hromadna operace, co narazi na CF a sama ji neresi,
 *    zaridi reseni toho konkretniho hosta na pozadi.
 *
 * Vsechno jede sekvencne (jeden WebView naraz), s malymi prestavkami a backoffem po selhani -
 * warm-up je "best effort" optimalizace, nikdy nesmi brzdit appku ani spamovat web.
 */
@Singleton
class CloudflareWarmup @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dataStore: DataStore<Preferences>,
    private val interceptor: CloudflareInterceptor,
    @param:ImageHttpClient private val probeClient: OkHttpClient,
) {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val started = AtomicBoolean(false)
    private val mutex = Mutex()

    /** Hosti prave reseni (kick i kola sdili stejny WebView zdroj - dedup). */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val networkRevalidateGate = NetworkRevalidateGate(NETWORK_REVALIDATE_DEBOUNCE_MS)
    private val pendingForegroundWarmup = AtomicBoolean(false)
    private val pendingForegroundRevalidate = AtomicBoolean(false)

    private fun isAppInForeground(): Boolean = runCatching {
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }.getOrDefault(true)

    /** Spusti automaticky warm-up - volat jednou z Application.onCreate. Idempotentni. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        // Pozastaveni na pozadi: kdyz periodicky timer nebo zmena site prijde v pozadi,
        // nespoustime skryty WebView/Chromium (RAM + baterie), ale dobehne po navratu do appky.
        runCatching {
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                        override fun onStart(owner: LifecycleOwner) {
                            val revalidate = pendingForegroundRevalidate.getAndSet(false)
                            val regular = pendingForegroundWarmup.getAndSet(false)
                            if (revalidate || regular) {
                                scope.launch { warmupOnce(revalidate = revalidate) }
                            }
                        }
                    })
                }
            }
        }
        // 1) Pocatecni kolo - zpozdene, at WebView nesoutezi se startem appky o main thread.
        scope.launch {
            delay(INITIAL_DELAY_MS)
            warmupOnce()
        }
        // 2) Zmena site = nova IP = clearance neplati (viz trida) - revalidace jen pri skutecne
        // zmene site (ignoruje uvodni callback pri registraci i rychle prepinani < 15 min, audit CF-07).
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (networkRevalidateGate.onNetworkAvailable(network.networkHandle, System.currentTimeMillis())) {
                            scope.launch { warmupOnce(revalidate = true) }
                        }
                    }
                })
        }
        // 3) Periodicky re-warm - vetsina kol skonci hned (vsechny hosty maji platnou clearance).
        scope.launch {
            while (true) {
                delay(REWARM_INTERVAL_MS)
                warmupOnce()
            }
        }
        // 4) On-demand kicky z interceptoru - host, co prave bloknul request, se resi hned.
        scope.launch {
            kicks.collect { host -> warmupHost(host) }
        }
    }

    private fun isOnline(): Boolean = runCatching {
        context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null
    }.getOrDefault(true) // kdyz se stav site zjistit neda, zkusit normalne (probe sam selze rychle)

    /**
     * Jedno kompletni kolo pres vsechny dluzne hosty. [revalidate] (zmena site): proveri i hosty
     * s formalne platnou clearance - ta po prepnuti site (nova IP) typicky neplati; probe pres
     * skutecny request to pozna a host se pre-resi.
     */
    private suspend fun warmupOnce(revalidate: Boolean = false) {
        if (!isAppInForeground()) {
            if (revalidate) pendingForegroundRevalidate.set(true) else pendingForegroundWarmup.set(true)
            return
        }
        if (!mutex.tryLock()) return
        try {
            if (!isOnline()) return
            val now = System.currentTimeMillis()
            val json = dataStore.data.first()[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS]
            val due = warmupHostsDue(
                json = json,
                now = now,
                backoffMs = RETRY_BACKOFF_MS,
                maxAgeMs = WARMUP_RECENCY_MS,
                maxCount = MAX_HOSTS_PER_ROUND,
            )
            for (host in due) {
                if (!coroutineContext.isActive) break
                if (!revalidate && interceptor.hasValidClearance(host)) continue
                // Kick z prave bloknuteho requestu muze na tento host spustit vlastni solve
                // - inFlight dedup zabrani paralelnimu WebView na stejnem hostu.
                if (!inFlight.add(host)) continue
                try {
                    when (probeProtected(host)) {
                        // Web CF vypnul - ze sady pryc. Pri revalidate probe bezel S pripadnou
                        // starou clearance, takze 200 nic nevypovida o vypnuti CF - host zustava.
                        false -> if (!revalidate) removeHost(host)
                        null -> continue                    // sit/DNS chyba - priste znovu
                        true -> {                           // stale chraneny - vyresit
                            interceptor.dropClearance(host) // probe uz pripadnou cookie poslal a neprosla
                            solveAndTrack(host)
                        }
                    }
                } finally {
                    inFlight -= host
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    /**
     * Cilene reseni jednoho hosta z [kick] - request na nej prave narazil na CF, takze
     * probe se preskakuje (dukaz je cerstvy). Backoff plati i tady: interaktivni vyzvu tichy
     * pokus nevyresi nikdy, takze by kazda mrizka obalek spoustela dalsi marny WebView.
     */
    private suspend fun warmupHost(host: String) {
        if (!isAppInForeground()) return
        if (interceptor.hasValidClearance(host)) return
        val json = dataStore.data.first()[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS]
        if (isWarmupBackedOff(json, host, System.currentTimeMillis(), RETRY_BACKOFF_MS)) return
        if (!inFlight.add(host)) return
        try {
            solveAndTrack(host)
        } finally {
            inFlight -= host
        }
    }

    /** Tichy WebView solve + zapis backoffu. */
    private suspend fun solveAndTrack(host: String) {
        val ok = runCatchingCancellable { interceptor.solveForWarmup("https://$host/") }.getOrDefault(false)
        if (!ok) markFailed(host, System.currentTimeMillis())
        if (ok) delay(INTER_HOST_DELAY_MS)
    }

    /**
     * Levny probe: GET homepage pres image klienta (ma [ImageCloudflareInterceptor] - CF blok
     * hodi typovanou vyjimku, neceka na reseni). `true` = porad CF, `false` = volny web,
     * `null` = nedosazitelny (stav neznamy).
     */
    private fun probeProtected(host: String): Boolean? = try {
        probeClient.newCall(Request.Builder().url("https://$host/").build()).execute().use { resp ->
            if (resp.isSuccessful) false else if (isCloudflareBlocked(resp)) true else null
        }
    } catch (_: CloudflareProtectedException) {
        true
    } catch (_: CloudflareBlockedException) {
        true
    } catch (_: Exception) {
        null
    }

    private suspend fun markFailed(host: String, now: Long) {
        try {
            dataStore.edit { prefs ->
                val json = prefs[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS]
                prefs[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS] = markWarmupFailed(json, host, now)
            }
        } catch (_: Exception) { /* jen backoff metadata */ }
    }

    private suspend fun removeHost(host: String) {
        try {
            dataStore.edit { prefs ->
                val json = prefs[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS]
                prefs[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS] = removeWarmupHost(json, host)
            }
        } catch (_: Exception) { }
    }

    companion object {
        private val INITIAL_DELAY_MS = TimeUnit.SECONDS.toMillis(8)
        private val INTER_HOST_DELAY_MS = TimeUnit.SECONDS.toMillis(2)
        private val REWARM_INTERVAL_MS = TimeUnit.MINUTES.toMillis(45)
        /** Debounce pro revalidaci po zmene site - casty handover WiFi/mobil/VPN nesmi spustit lavinu WebView (CF-07). */
        private val NETWORK_REVALIDATE_DEBOUNCE_MS = TimeUnit.MINUTES.toMillis(15)
        /** Stari hostu bez noveho pouziti, po kterem se uz v kolech neproveruje (CF-07). */
        private val WARMUP_RECENCY_MS = TimeUnit.DAYS.toMillis(14)
        /** Strop hostu na jedno kolo warm-upu (CF-07). */
        private const val MAX_HOSTS_PER_ROUND = 10
        /** Po selhani warm-up pokusu se host zkusi znovu az za tohle - trvale blok se nedridi. */
        private val RETRY_BACKOFF_MS = TimeUnit.MINUTES.toMillis(30)

        /**
         * Kicky z interceptoru (host, co prave bloknul request) - mimo [start] (testy, proces bez
         * appky) se hodi zahodi, jinak je zbytecne bufferovat: po startu se stejne hraje plne kolo.
         */
        private val kicks = MutableSharedFlow<String>(extraBufferCapacity = 8)
        private val kickTimes = ConcurrentHashMap<String, Long>()
        private val KICK_THROTTLE_MS = TimeUnit.SECONDS.toMillis(90)

        /**
         * Zaznamenany CF host se okamzite zaridi k vyreseni na pozadi - vola CloudflareInterceptor.
         * Davka blokovanych obrazku na jednom hostu by jinak spoustela pokus o reseni pro
         * kazdy request - proto throttling na jeden kick za [KICK_THROTTLE_MS] na host.
         */
        internal fun kick(host: String) {
            val now = System.currentTimeMillis()
            val last = kickTimes[host] ?: 0L
            if (now - last < KICK_THROTTLE_MS) return
            kickTimes[host] = now
            kicks.tryEmit(host)
        }
    }
}

/**
 * Filtruje callbacky [ConnectivityManager.NetworkCallback.onAvailable] pro warm-up revalidaci (CF-07):
 * - prvni callback po registraci jen zaznamena vychozi sit (jinak by pri startu obesel [INITIAL_DELAY_MS]),
 * - opakovany callback pro stejny [networkHandle] ignoruje,
 * - skutecne prepnuti site debounceuje podle [debounceMs].
 */
internal class NetworkRevalidateGate(private val debounceMs: Long) {
    private var lastNetworkHandle: Long? = null
    private var lastTriggeredAtMs: Long = Long.MIN_VALUE

    @Synchronized
    fun onNetworkAvailable(networkHandle: Long, nowMs: Long): Boolean {
        val previous = lastNetworkHandle
        if (previous == null) {
            lastNetworkHandle = networkHandle
            return false
        }
        if (previous == networkHandle) return false
        lastNetworkHandle = networkHandle
        if (lastTriggeredAtMs != Long.MIN_VALUE && nowMs - lastTriggeredAtMs < debounceMs) {
            return false
        }
        lastTriggeredAtMs = nowMs
        return true
    }
}

// ─── Ciste funkce nad persistovanym JSON (kvuli JVM testum bez Androidu) ──────
// Format: legacy {"host": lastFailAtMs} nebo novy {"host": {"fail": lastFailAtMs, "seen": lastSeenAtMs}}.
// Hosty s platnou clearance se preskakuji jeste predtim, nez se na backoff vubec koukne.

/**
 * Prida host do sady (existujici lastFailAt zachova). Kapacita je omezena - naučene hosty
 * zapisuje interceptor podle CF odpovedi, a web (nebo jeho inzerat/obrazkovy CDN) by mohl
 * vracet CF-vypadajici 403 naschval a sadu si nadnafukovat - warm-up by pak spoustel
 * WebView na stovky cizich domen (audit). Pres strop se nove hosty ignoruji - dosavadni
 * nauceni zustavají.
 */
internal const val MAX_WARMUP_HOSTS = 100
internal fun mergeWarmupHost(json: String?, host: String, now: Long = 0L): String {
    val obj = json.toWarmupJson()
    if (!obj.has(host) && obj.length() >= MAX_WARMUP_HOSTS) return obj.toString()
    if (!obj.has(host)) {
        if (now > 0L) {
            obj.put(host, JSONObject().put("fail", 0L).put("seen", now))
        } else {
            obj.put(host, 0L)
        }
    } else if (now > 0L) {
        val (fail, seen) = readWarmupEntry(obj, host)
        obj.put(host, JSONObject().put("fail", fail).put("seen", maxOf(seen, now)))
    }
    return obj.toString()
}

/** Zapise cas neuspesneho warm-up pokusu (ridici backoff), zachova cas posledniho pouziti. */
internal fun markWarmupFailed(json: String?, host: String, now: Long): String {
    val obj = json.toWarmupJson()
    val (_, seen) = readWarmupEntry(obj, host)
    if (seen > 0L) {
        obj.put(host, JSONObject().put("fail", now).put("seen", seen))
    } else {
        obj.put(host, now)
    }
    return obj.toString()
}

/** Vyradi host ze sady (web CF vypnul - viz CloudflareWarmup.probeProtected). */
internal fun removeWarmupHost(json: String?, host: String): String {
    val obj = json.toWarmupJson()
    obj.remove(host)
    return obj.toString()
}

/** Je host po neuspesnem pokusu jeste v backoffu? */
internal fun isWarmupBackedOff(json: String?, host: String, now: Long, backoffMs: Long): Boolean {
    val obj = json.toWarmupJson()
    if (!obj.has(host)) return false
    val (lastFail, _) = readWarmupEntry(obj, host)
    return lastFail > 0L && now - lastFail < backoffMs
}

/**
 * Hosty ke zpracovani v tomto kole: nejdriv nejnoveji pouzite (u stejneho casu abecedne,
 * deterministicky). Preskakuje hosty v backoffu a hosty s casem pouziti starsim nez [maxAgeMs]
 * (legacy zaznamy bez `seen` maji `seen == 0` a neexpiruji). Omezuje pocet v jednom kole na [maxCount].
 */
internal fun warmupHostsDue(
    json: String?,
    now: Long,
    backoffMs: Long,
    maxAgeMs: Long = Long.MAX_VALUE,
    maxCount: Int = Int.MAX_VALUE,
): List<String> {
    val obj = json.toWarmupJson()
    return obj.keys().asSequence()
        .map { host -> host to readWarmupEntry(obj, host) }
        .filter { (_, entry) ->
            val (lastFail, lastSeen) = entry
            val backedOff = lastFail > 0L && now - lastFail < backoffMs
            val stale = maxAgeMs < Long.MAX_VALUE && lastSeen > 0L && now - lastSeen > maxAgeMs
            !backedOff && !stale
        }
        .sortedWith(compareByDescending<Pair<String, Pair<Long, Long>>> { it.second.second }.thenBy { it.first })
        .take(maxCount)
        .map { it.first }
        .toList()
}

private fun readWarmupEntry(obj: JSONObject, host: String): Pair<Long, Long> {
    if (!obj.has(host)) return 0L to 0L
    val entryObj = obj.optJSONObject(host)
    if (entryObj != null) {
        return entryObj.optLong("fail", 0L) to entryObj.optLong("seen", 0L)
    }
    return obj.optLong(host, 0L) to 0L
}

private fun String?.toWarmupJson(): JSONObject =
    if (isNullOrBlank()) JSONObject() else try { JSONObject(this) } catch (_: Exception) { JSONObject() }
