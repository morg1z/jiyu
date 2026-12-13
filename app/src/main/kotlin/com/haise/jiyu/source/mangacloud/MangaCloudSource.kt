package com.haise.jiyu.source.mangacloud

import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.haise.jiyu.settings.SettingsKeys
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Ziska relacni cookie pro api.mangacloud.org. Produkcni implementace
 * [WebViewMangaCloudSession] tise na pozadi nacte homepage v WebView a
 * pockej na dobehnuti Turnstile flow; v testech se nahrazuje fejkem,
 * aby se nemuselo cekat na skutecny WebView.
 */
interface MangaCloudSession {
    fun getCookie(): String?
}

/**
 * Cesta zamezujici opakovanym 30s cekanim na WebView bootstrap, kdyz predchozi pokus
 * selhal (Turnstile nedobehl, cookie prisla prazdna). Bez tehle pauzy by KAZDA dalsi
 * karta/scroll/otevreni zdroje znovu spustilo cely 30s bootstrap - uzivateli se to jevi
 * jako appka, ktera se navzdy tocí. Stejny vzor uz pouziva `CloudflareInterceptor.
 * failureCache` pro jine zdroje - jen prenesen sem jako samostatna, cistne testovatelna
 * trida (bez zavislosti na WebView/Handler), protoze [WebViewMangaCloudSession] jako
 * celek neni realisticke jednotkove testovat.
 */
internal class FailureCooldown(
    private val cooldownMs: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    // null = "jeste nikdy neselhalo", NE cas 0 - jinak by cerstva instance vysla jako
    // "v cooldownu", kdykoliv by `now()` bylo bliz nule nez cooldownMs (chytilo to
    // FailureCooldownTest s pevnym testovacim hodinami).
    private val lastFailureAt = AtomicReference<Long?>(null)

    fun isActive(): Boolean {
        val failedAt = lastFailureAt.get() ?: return false
        return now() - failedAt < cooldownMs
    }

    fun recordFailure() { lastFailureAt.set(now()) }
}

/**
 * Produkcni implementace [MangaCloudSession]. MangaCloud (mangacloud.org)
 * je Vite/React SPA, cele API bezi na api.mangacloud.org. Kazdy pozadavek
 * na API vyzaduje relacni cookie, kterou frontend ziska tak, ze na
 * homepage tise (bez interakce) vyresi neviditelny Cloudflare Turnstile a
 * vysledny token posle na POST /auth/alive s `credentials: include` -
 * odpoved nastavi HttpOnly cookie platnou pro cely *.mangacloud.org
 * (tedy i pro api. subdoménu). Bez teto cookie API vraci 409/401 i na
 * cistá GET volani bez auth.
 */
class WebViewMangaCloudSession(
    private val context: Context,
    private val dataStore: DataStore<Preferences>,
) : MangaCloudSession {

    private val webBase = "https://mangacloud.org"
    private val apiBase = "https://api.mangacloud.org"
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val cachedCookie = AtomicReference<String?>(null)
    private val cachedExpiresAt = AtomicLong(0)
    private val sessionTtlMs = TimeUnit.MINUTES.toMillis(20)
    private val failureCooldown = FailureCooldown(TimeUnit.MINUTES.toMillis(2))

    // Líně při prvním getCookie() (na vlákně zdroje), ne v init - ten běží při konstrukci singletonu,
    // případně na main vlákně při startu Hilt, a runBlocking nad DataStore by ho blokoval.
    private val persistedSessionLoaded: Unit by lazy { loadPersistedSession() }

    // Souběžná volání getCookie() sdílejí JEDEN WebView bootstrap (až 30 s) - druhé volání počká na
    // zámek a pak už najde cookie v cache, místo aby spouštělo další WebView.
    private val bootstrapLock = Any()

    // Session prezila jen v pameti - kazdy studeny start appky tak vynutil novy
    // 24-30s WebView bootstrap, i kdyz predchozi cookie by na serveru jeste
    // klidne mohla platit (viz stejny vzor v CloudflareInterceptor, jen s
    // vlastnim klicem, protoze tohle NENI Cloudflare cf_clearance, ale
    // vlastni relacni cookie MangaCloud API).
    private fun loadPersistedSession() {
        try {
            val json = runBlocking { dataStore.data.first()[SettingsKeys.MANGACLOUD_SESSION_CACHE] }
            if (json.isNullOrBlank()) return
            val obj = JSONObject(json)
            val expiresAt = obj.optLong("expiresAt")
            val cookie = obj.optString("cookie")
            if (expiresAt > System.currentTimeMillis() && cookie.isNotBlank()) {
                cachedCookie.set(cookie)
                cachedExpiresAt.set(expiresAt)
            }
        } catch (e: Exception) { e.rethrowIfControl(); /* poskozeny/prazdny zaznam - zacneme bez cache */ }
    }

    private fun persistSessionAsync(cookie: String, expiresAt: Long) {
        ioScope.launch {
            try {
                val json = JSONObject().put("cookie", cookie).put("expiresAt", expiresAt).toString()
                dataStore.edit { it[SettingsKeys.MANGACLOUD_SESSION_CACHE] = json }
            } catch (e: Exception) { e.rethrowIfControl(); /* perzistence je jen optimalizace, nesmi shodit request */ }
        }
    }

    override fun getCookie(): String? {
        persistedSessionLoaded
        cachedValidCookie()?.let { return it }
        synchronized(bootstrapLock) {
            cachedValidCookie()?.let { return it }
            if (failureCooldown.isActive()) return null
            val cookie = bootstrapViaWebView()
            if (cookie == null) {
                failureCooldown.recordFailure()
                return null
            }
            val expiresAt = System.currentTimeMillis() + sessionTtlMs
            cachedCookie.set(cookie)
            cachedExpiresAt.set(expiresAt)
            persistSessionAsync(cookie, expiresAt)
            return cookie
        }
    }

    private fun cachedValidCookie(): String? =
        cachedCookie.get()?.takeIf { System.currentTimeMillis() < cachedExpiresAt.get() }

    @SuppressLint("SetJavaScriptEnabled")
    private fun bootstrapViaWebView(): String? {
        val latch = CountDownLatch(1)
        mainHandler.post {
            lateinit var webView: WebView
            webView = WebView(context).apply {
                com.haise.jiyu.util.WebViewHardening.applyDefaults(this)
                com.haise.jiyu.util.WebViewHardening.layoutOffscreen(this) // nulovy viewport = bot signal + lazy render nic nemountuje
                com.haise.jiyu.util.WebViewHardening.blockThirdPartyCookies(this)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                }
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, url: String) {
                        // Turnstile flow ve strance ma nahodnou prodlevu 10-20s pred POST
                        // /auth/alive - drive appka VZDY cekala pevnych 24s bez ohledu na
                        // to, jak rychle flow doopravdy dobehl ("MangaCloud dlouho se
                        // nacita" v uzivatelskych hlasenich). Prvni kontrola proto necka
                        // az 8s (driv nez muze POST realne dobehnout ani v nejrychlejsim
                        // pripade - kontrolovat driv by riskovalo chytit nejakou jinou
                        // *.mangacloud.org cookie, napr. Cloudflaruv vlastni __cf_bm, jako
                        // falesny uspech), pak uz jen po 700ms - stejny vzor jako
                        // CloudflareInterceptor.solveCloudflareSynchronously.
                        val poll = object : Runnable {
                            override fun run() {
                                if (latch.count == 0L) return
                                val cookies = CookieManager.getInstance().getCookie(apiBase)
                                if (!cookies.isNullOrBlank()) {
                                    latch.countDown()
                                    webView.destroy()
                                } else {
                                    mainHandler.postDelayed(this, 700L)
                                }
                            }
                        }
                        mainHandler.postDelayed(poll, 8_000L)
                    }
                }
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                loadUrl(webBase)
            }
            mainHandler.postDelayed({
                if (latch.count > 0) {
                    webView.destroy()
                    latch.countDown()
                }
            }, 28_000L)
        }
        latch.await(30, TimeUnit.SECONDS)
        val cookies = CookieManager.getInstance().getCookie(apiBase)
        return cookies?.takeIf { it.isNotBlank() }
    }
}

/**
 * MangaCloud (mangacloud.org) - viz [WebViewMangaCloudSession] pro detaily
 * o relacni cookie, kterou API vyzaduje na kazdy request.
 */
@Singleton
class MangaCloudSource @Inject constructor(
    private val client: OkHttpClient,
    private val session: MangaCloudSession,
) : MangaSource {

    override val id = "mangacloud"
    override val name = "MangaCloud"
    override val supportsSortOrder: Boolean get() = false
    // Zanry ("tags") jsou jen v per-manga detailu; API nema endpoint pro
    // browsable seznam (overeno: /tags, /tag, /genres -> Conflict).
    override val supportsTagFilter: Boolean get() = false
    override val homepageUrl get() = "https://mangacloud.org"

    private val apiBase = "https://api.mangacloud.org"
    private val cdnBase = "https://pika.mangacloud.org"

    private fun apiGet(path: String): String {
        val cookie = session.getCookie()
        val builder = Request.Builder().url("$apiBase$path")
        if (cookie != null) builder.header("Cookie", cookie)
        return client.newCall(builder.build()).execute().use { it.bodyOrThrow("$apiBase$path") }
    }

    private fun apiPost(path: String, jsonBody: JSONObject): String {
        val cookie = session.getCookie()
        val body = jsonBody.toString().toRequestBody("application/json".toMediaType())
        val builder = Request.Builder().url("$apiBase$path").post(body)
        if (cookie != null) builder.header("Cookie", cookie)
        return client.newCall(builder.build()).execute().use { it.bodyOrThrow("$apiBase$path") }
    }

    private fun coverUrl(comicId: String, cover: JSONObject?): String? {
        if (cover == null) return null
        val coverId = cover.optString("id").ifBlank { return null }
        val format = cover.optString("f").ifBlank { return null }
        return "$cdnBase/$comicId/$coverId.$format"
    }

    private fun mangaFromJson(json: JSONObject): SManga? {
        val mangaId = json.optString("id").ifBlank { return null }
        val title = json.optString("title").ifBlank { return null }
        return SManga(
            sourceId = id,
            url = "/$mangaId",
            title = title,
            coverUrl = coverUrl(mangaId, json.optJSONObject("cover")),
        )
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (page == 1) {
                val json = JSONObject(apiGet("/comic-popular-view/today"))
                val arr = json.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
                (0 until arr.length()).mapNotNull { mangaFromJson(arr.getJSONObject(it)) }
            } else {
                val body = JSONObject().put("page", page).put("sort", "chapter_date-DESC")
                val json = JSONObject(apiPost("/comic/library", body))
                val arr = json.optJSONArray("data") ?: JSONArray()
                (0 until arr.length()).mapNotNull { mangaFromJson(arr.getJSONObject(it)) }
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val body = JSONObject().put("terms", query)
            val json = JSONObject(apiPost("/search", body))
            val arr = json.optJSONArray("data") ?: JSONArray()
            (0 until arr.length()).mapNotNull { mangaFromJson(arr.getJSONObject(it)) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val mangaId = manga.url.removePrefix("/")
            val json = JSONObject(apiGet("/comic/$mangaId")).getJSONObject("data")
            val genres = json.optJSONArray("tags")?.let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it).optString("name") }
            } ?: emptyList()

            manga.copy(
                title = json.optString("title").ifBlank { manga.title },
                coverUrl = coverUrl(mangaId, json.optJSONObject("cover")) ?: manga.coverUrl,
                description = json.optString("description").ifBlank { null },
                author = json.optString("authors").ifBlank { null },
                genres = genres,
                status = json.optString("status").ifBlank { null },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val mangaId = manga.url.removePrefix("/")
            val json = JSONObject(apiGet("/comic/$mangaId")).getJSONObject("data")
            val arr = json.optJSONArray("chapters") ?: JSONArray()
            (0 until arr.length()).map { i ->
                val c = arr.getJSONObject(i)
                val chapterId = c.getString("id")
                val num = c.optDouble("number", 0.0).toFloat()
                val chName = c.optString("name").ifBlank { null }
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = "/$mangaId/$chapterId",
                    name = chName ?: "Chapter ${if (num == num.toInt().toFloat()) num.toInt().toString() else num.toString()}",
                    chapterNumber = num,
                    dateUpload = parseIso(c.optString("created_date")),
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun parseIso(text: String?): Long = try {
        java.time.Instant.parse(text).toEpochMilli()
    } catch (e: Exception) { e.rethrowIfControl();
        System.currentTimeMillis()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val (mangaId, chapterId) = chapter.url.removePrefix("/").split("/", limit = 2)
                .let { it[0] to it[1] }
            val json = JSONObject(apiGet("/chapters/$chapterId")).getJSONObject("data")
            val images = json.optJSONArray("images") ?: JSONArray()
            (0 until images.length()).mapNotNull { i ->
                val img = images.getJSONObject(i)
                val imgId = img.optString("id").ifBlank { return@mapNotNull null }
                val format = img.optString("f").ifBlank { return@mapNotNull null }
                val url = "$cdnBase/$mangaId/$chapterId/$imgId.$format"
                Page(i, url, url)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
