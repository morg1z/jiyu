package com.haise.jiyu.source.interceptor

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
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

    /** Spusti automaticky warm-up - volat jednou z Application.onCreate. Idempotentni. */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        // 1) Pocatecni kolo - zpozdene, at WebView nesoutezi se startem appky o main thread.
        scope.launch {
            delay(INITIAL_DELAY_MS)
            warmupOnce()
        }
        // 2) Zmena site = nova IP = clearance neplati (viz trida) - revalidace vsech hostu.
        runCatching {
            context.getSystemService(ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        scope.launch { warmupOnce(revalidate = true) }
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
        if (!mutex.tryLock()) return
        try {
            if (!isOnline()) return
            val now = System.currentTimeMillis()
            val json = dataStore.data.first()[SettingsKeys.CLOUDFLARE_WARMUP_HOSTS]
            val due = warmupHostsDue(json, now, RETRY_BACKOFF_MS)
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
        val ok = runCatching { interceptor.solveForWarmup("https://$host/") }.getOrDefault(false)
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

// ─── Ciste funkce nad persistovanym JSON (kvuli JVM testum bez Androidu) ──────
// Format: {"host": lastFailAtMs} - klic = CF-chraneny host, hodnota = cas posledniho
// neuspesneho warm-up pokusu (0 = jeste nikdy realne neselhalo). Hosty s platnou
// clearance se preskakuji jeste predtim, nez se na backoff vubec koukne.

/**
 * Prida host do sady (existujici lastFailAt zachova). Kapacita je omezena - naučene hosty
 * zapisuje interceptor podle CF odpovedi, a web (nebo jeho inzerat/obrazkovy CDN) by mohl
 * vracet CF-vypadajici 403 naschval a sadu si nadnafukovat - warm-up by pak spoustel
 * WebView na stovky cizich domen (audit). Pres strop se nove hosty ignoruji - dosavadni
 * nauceni zustavají.
 */
internal const val MAX_WARMUP_HOSTS = 100
internal fun mergeWarmupHost(json: String?, host: String): String {
    val obj = json.toWarmupJson()
    if (!obj.has(host) && obj.length() >= MAX_WARMUP_HOSTS) return obj.toString()
    if (!obj.has(host)) obj.put(host, 0L)
    return obj.toString()
}

/** Zapise cas neuspesneho warm-up pokusu (ridici backoff). */
internal fun markWarmupFailed(json: String?, host: String, now: Long): String {
    val obj = json.toWarmupJson()
    obj.put(host, now)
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
    val lastFail = json.toWarmupJson().optLong(host, 0L)
    return lastFail > 0L && now - lastFail < backoffMs
}

/**
 * Hosty ke spracovani v tomto kole (abecedne, deterministicky - JSONObject.keys() poradi nedrzi).
 * Hosty v backoffu po selhani se preskakuji.
 */
internal fun warmupHostsDue(json: String?, now: Long, backoffMs: Long): List<String> =
    json.toWarmupJson().keys().asSequence().toList().sorted()
        .filterNot { isWarmupBackedOff(json, it, now, backoffMs) }

private fun String?.toWarmupJson(): JSONObject =
    if (isNullOrBlank()) JSONObject() else try { JSONObject(this) } catch (_: Exception) { JSONObject() }
