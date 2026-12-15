package com.haise.jiyu.source

import android.content.Context
import com.haise.jiyu.data.db.CustomSourceDao
import com.haise.jiyu.di.hotlinkRefererPrefixes
import com.haise.jiyu.di.hotlinkRefererSuffixes
import com.haise.jiyu.di.hotlinkReferers
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.comic.ComicSiteSource
import com.haise.jiyu.source.comix.ComixCapture
import com.haise.jiyu.source.comix.ComixPageRunner
import com.haise.jiyu.source.freewebnovel.FreeWebNovelEngine
import com.haise.jiyu.source.ifreedom.IFreedomSource
import com.haise.jiyu.source.interceptor.CloudflareInterceptor
import com.haise.jiyu.source.interceptor.DomainOverrides
import com.haise.jiyu.source.komaverse.KomaVerseSource
import com.haise.jiyu.source.lightnovelwp.LightNovelWpSource
import com.haise.jiyu.source.madara.MadaraSource
import com.haise.jiyu.source.mangacloud.MangaCloudSession
import com.haise.jiyu.source.mangathemesia.MangaThemesiaSource
import com.haise.jiyu.source.meowingtoons.MeowingToonsSource
import com.haise.jiyu.source.nextseries.NextSeriesSource
import com.haise.jiyu.source.novelcool.NovelCoolEngine
import com.haise.jiyu.source.ranobescom.RanobesComSource
import com.haise.jiyu.source.readnovelfull.ReadNovelFullSource
import com.haise.jiyu.source.readwn.ReadWnSource
import com.haise.jiyu.source.vcomics.VComicsSource
import com.haise.jiyu.source.wprest.WpRestNovelSource
import com.haise.jiyu.source.zeistmanga.ZeistMangaSource
import com.haise.jiyu.util.SourceParseException
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import kotlin.system.measureTimeMillis

/**
 * Komplexni ziva inventura VSECH zdroju registrovanych v [SourceManager]
 * (staticSources + communitySources + novelCommunitySources) pro tracker JIYU-61.
 *
 * Na rozdil od [LiveSourceHarness.buildSources] (ktery vynechava zdroje s jinymi
 * konstruktorovymi parametry nez OkHttpClient) instancuje 100 % registraci vcetne
 * MangaDex, ComicK, DemonicScans, Mangago, Comix, MangaCloud a zdroju oznacenych
 * `isBroken = true`.
 *
 * Spousti se jen s `-Djiyu.live=true` (volitelne `-Djiyu.live.filter=<prefix>`).
 * Respektuje nizkou koncurenci (`Semaphore(4)`), minimalni rozestup per host (300 ms)
 * a hlavicku HTTP 429 / Retry-After. Vystup uklada do `build/reports/source-inventory-raw.json`.
 */
class LiveSourceInventoryAuditTest {

    private data class RegisteredSource(
        val registry: String,
        val source: MangaSource,
    )

    private class HostTelemetry {
        @Volatile var lastHttpCode: Int? = null
        @Volatile var serverHeader: String? = null
        @Volatile var cfMitigated: String? = null
        @Volatile var cfRay: String? = null
        @Volatile var rateLimited429: Boolean = false
        @Volatile var retryAfterRaw: String? = null
        val requestCount = AtomicInteger(0)
        val lastRequestAt = AtomicLong(0L)
        val hostLock = Any()
    }

    private val telemetryByHost = ConcurrentHashMap<String, HostTelemetry>()

    private fun hostTelemetry(host: String): HostTelemetry =
        telemetryByHost.computeIfAbsent(host.lowercase()) { HostTelemetry() }

    private fun parseRetryAfterMs(raw: String?): Long {
        if (raw.isNullOrBlank()) return 3_000L
        raw.trim().toLongOrNull()?.let { sec -> return (sec * 1000L).coerceIn(1_000L, 15_000L) }
        return runCatching {
            val target = ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
            val diff = target.toEpochMilli() - Instant.now().toEpochMilli()
            diff.coerceIn(1_000L, 15_000L)
        }.getOrDefault(3_000L)
    }

    /** Zdvorily interceptor: per-host pauza 300 ms + respektovani 429/Retry-After (max 1 retry). */
    private val politeInterceptor = Interceptor { chain ->
        val req = chain.request()
        val host = req.url.host.lowercase()
        val t = hostTelemetry(host)

        fun waitTurn() {
            val sleepMs: Long
            synchronized(t.hostLock) {
                val now = System.currentTimeMillis()
                val elapsed = now - t.lastRequestAt.get()
                sleepMs = (300L - elapsed).coerceAtLeast(0L)
                t.lastRequestAt.set(now + sleepMs)
            }
            if (sleepMs > 0) Thread.sleep(sleepMs)
        }

        waitTurn()
        t.requestCount.incrementAndGet()
        var resp: Response = chain.proceed(req)
        t.lastHttpCode = resp.code
        resp.header("Server")?.let { t.serverHeader = it }
        resp.header("Cf-Mitigated")?.let { t.cfMitigated = it }
        resp.header("CF-Ray")?.let { t.cfRay = it }

        if (resp.code == 429) {
            val retryAfter = resp.header("Retry-After")
            t.rateLimited429 = true
            t.retryAfterRaw = retryAfter
            val waitMs = parseRetryAfterMs(retryAfter)
            resp.close()
            Thread.sleep(waitMs)
            t.requestCount.incrementAndGet()
            resp = chain.proceed(req)
            t.lastHttpCode = resp.code
            resp.header("Server")?.let { t.serverHeader = it }
            resp.header("Cf-Mitigated")?.let { t.cfMitigated = it }
            resp.header("CF-Ray")?.let { t.cfRay = it }
        }
        resp
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(50, TimeUnit.SECONDS)
        .followRedirects(true)
        .addInterceptor(politeInterceptor)
        .build()

    private val diagClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private fun buildAllRegisteredSources(): List<RegisteredSource> {
        val tempCacheDir = File(System.getProperty("java.io.tmpdir"), "jiyu-inventory-audit-cache").apply { mkdirs() }
        val settings = mockk<SettingsRepository>(relaxed = true).apply {
            every { showAdultSources } returns flowOf(true)
            every { appMode } returns flowOf(AppMode.SOURCES)
            every { sourceDomainOverrides } returns flowOf(emptyMap())
            every { mangadexChapterLanguage } returns flowOf("English")
            every { comickUpdatesCountries } returns flowOf(emptySet())
            every { comickUpdatesDemographics } returns flowOf(emptySet())
            every { comickUpdatesMatureFlags } returns flowOf(emptySet())
        }
        val dao = mockk<CustomSourceDao>(relaxed = true).apply {
            every { observeAll() } returns emptyFlow()
        }
        val context = mockk<Context>(relaxed = true).apply {
            every { cacheDir } returns tempCacheDir
        }
        val cfInterceptor = mockk<CloudflareInterceptor>(relaxed = true).apply {
            every { intercept(any()) } answers {
                val chain = firstArg<Interceptor.Chain>()
                chain.proceed(chain.request())
            }
        }
        val mangaCloudSession = object : MangaCloudSession {
            override fun getCookie(): String? = null
        }
        val comixRunner = object : ComixPageRunner {
            override suspend fun capture(
                url: String,
                html: String,
                script: String,
                contentFilter: String?,
                timeoutMs: Long,
                blockNetworkImages: Boolean,
                tallViewport: Boolean,
            ): ComixCapture = throw UnsupportedOperationException("WebView required in JVM harness")
        }

        fun resolveArg(type: Class<*>): Any? = when (type) {
            OkHttpClient::class.java -> client
            SettingsRepository::class.java -> settings
            CustomSourceDao::class.java -> dao
            DomainOverrides::class.java -> DomainOverrides()
            Context::class.java -> context
            CloudflareInterceptor::class.java -> cfInterceptor
            MangaCloudSession::class.java -> mangaCloudSession
            ComixPageRunner::class.java -> comixRunner
            else -> null
        }

        fun buildSource(type: Class<*>): Any? {
            for (c in type.constructors) {
                val args = c.parameterTypes.map { resolveArg(it) }
                if (args.all { it != null }) {
                    return c.newInstance(*args.toTypedArray())
                }
            }
            return null
        }

        fun instantiateManagerArg(type: Class<*>): Any {
            resolveArg(type)?.let { return it }
            if (MangaSource::class.java.isAssignableFrom(type)) {
                buildSource(type)?.let { return it }
                System.err.println("WARNING: Falling back to mock for MangaSource ${type.name}")
                return io.mockk.mockkClass(type.kotlin, relaxed = true)
            }
            return io.mockk.mockkClass(type.kotlin, relaxed = true)
        }

        val ctor = SourceManager::class.java.constructors.single()
        val manager = ctor.newInstance(*ctor.parameterTypes.map { instantiateManagerArg(it) }.toTypedArray())

        @Suppress("UNCHECKED_CAST")
        fun sourcesIn(fieldName: String): List<MangaSource> =
            SourceManager::class.java.getDeclaredField(fieldName).apply { isAccessible = true }.get(manager) as List<MangaSource>

        val all = buildList {
            sourcesIn("staticSources").forEach { add(RegisteredSource("static", it)) }
            sourcesIn("communitySources").forEach { add(RegisteredSource("community", it)) }
            sourcesIn("novelCommunitySources").forEach { add(RegisteredSource("novel_community", it)) }
        }
        val mockCount = all.count { it.source.javaClass.name.contains("Subclass") }
        require(mockCount == 0) { "Expected 0 mocked sources, found $mockCount" }
        return all
    }

    private fun engineName(src: MangaSource): String = when (src) {
        is MadaraSource -> "MadaraSource"
        is MangaThemesiaSource -> "MangaThemesiaSource"
        is KomaVerseSource -> "KomaVerseSource"
        is ZeistMangaSource -> "ZeistMangaSource"
        is ComicSiteSource -> "ComicSiteSource"
        is MeowingToonsSource -> "MeowingToonsSource"
        is NextSeriesSource -> "NextSeriesSource"
        is VComicsSource -> "VComicsSource"
        is LightNovelWpSource -> "LightNovelWpSource"
        is WpRestNovelSource -> "WpRestNovelSource"
        is FreeWebNovelEngine -> "FreeWebNovelEngine"
        is NovelCoolEngine -> "NovelCoolEngine"
        is IFreedomSource -> "IFreedomSource"
        is ReadWnSource -> "ReadWnSource"
        is ReadNovelFullSource -> "ReadNovelFullSource"
        is RanobesComSource -> "RanobesComSource"
        else -> "Custom (${src.javaClass.simpleName})"
    }

    private fun categoryFor(contentType: String): String = when (contentType.uppercase()) {
        "NOVEL" -> "novel"
        "COMIC" -> "comic"
        else -> "manga"
    }

    private fun extractDomain(url: String?): String? =
        url?.let { runCatching { URI(it).host?.lowercase() }.getOrNull() }

    private fun canonicalHost(host: String?): String =
        host?.lowercase()?.removePrefix("www.").orEmpty()

    private data class DiagResult(
        val dnsResolved: Boolean,
        val dnsAddresses: List<String>,
        val httpCode: Int?,
        val redirectChain: List<String>,
        val finalUrl: String?,
        val finalHost: String?,
        val domainChanged: Boolean,
        val serverHeader: String?,
        val cfMitigated: String?,
        val cfRay: String?,
        val contentType: String?,
        val pageTitle: String?,
        val bodyBytes: Int,
        val cloudflareDetected: Boolean,
        val parkedDetected: Boolean,
        val shutdownDetected: Boolean,
        val csrShellDetected: Boolean,
        val errorClass: String?,
        val errorMessage: String?,
        val archiveCloudflareDetected: Boolean,
    )

    private val cfMarkers = listOf(
        "just a moment", "_cf_chl_opt", "cf_chl_", "verify you are human",
        "enable javascript and cookies", "attention required", "turnstile-response",
        "checking your browser", "ddos-guard", "challenge_required", "__gatekeeper_challenge",
        "challenges.cloudflare.com",
    )

    private val parkedMarkers = listOf(
        "router.parklogic.com", "parklogic", "sedoparking", "sedo.com", "afternic",
        "hugedomains", "dan.com", "bodis.com", "parkingcrew", "domain for sale",
        "buy this domain", "this domain is for sale", "domain has expired",
        "expired domain", "survey-smiles.com", "window.location.href=\"/lander\"",
        "location.href=\"/lander\"", "location.href='/lander'", "godaddy", "namecheap parking",
        "inquire about this domain", "is available for purchase",
    )

    private val shutdownMarkers = listOf(
        "coda-cj.jp/closed", "permanently closed", "has been shut down", "shutting down",
        "discontinued", "service closed", "account suspended", "this site is suspended",
        "product activation error", "website is currently unavailable",
        "we are closed", "farewell", "site has been closed", "coming soon", "under maintenance",
    )

    private val htmlTagRegex = Regex(
        """<(?:/?)(?:!doctype|html|head|body|div|script|style|iframe|section|article|main|nav|header|footer|meta|link)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val novelStubRegex = Regex(
        """just a moment|verify you are human|enable javascript|checking your browser|cloudflare|403 forbidden|404 not found|access denied|subscribe to read|unlock this chapter|buy coins""",
        RegexOption.IGNORE_CASE,
    )

    private fun looksLikeChallenge(code: Int?, body: String, path: String, cfMitigated: String?, server: String?): Boolean {
        if (!cfMitigated.isNullOrBlank()) return true
        if (path.startsWith("/_c") || path.startsWith("/__gatekeeper")) return true
        if (cfMarkers.any { body.contains(it, ignoreCase = true) }) return true
        if ((code == 403 || code == 503) && (server?.contains("cloudflare", ignoreCase = true) == true || server?.contains("ddos-guard", ignoreCase = true) == true)) {
            return true
        }
        return false
    }

    private suspend fun runDiagnosticProbe(homepageUrl: String?): DiagResult = withContext(Dispatchers.IO) {
        if (homepageUrl.isNullOrBlank()) {
            return@withContext DiagResult(
                dnsResolved = false, dnsAddresses = emptyList(), httpCode = null,
                redirectChain = emptyList(), finalUrl = null, finalHost = null, domainChanged = false,
                serverHeader = null, cfMitigated = null, cfRay = null, contentType = null,
                pageTitle = null, bodyBytes = 0, cloudflareDetected = false, parkedDetected = false,
                shutdownDetected = false, csrShellDetected = false,
                errorClass = "NoHomepageUrl", errorMessage = "homepageUrl is null",
                archiveCloudflareDetected = false,
            )
        }
        val origHost = extractDomain(homepageUrl)
        val dnsAddrs = try {
            if (origHost != null) InetAddress.getAllByName(origHost).mapNotNull { it.hostAddress }.distinct().take(4)
            else emptyList()
        } catch (e: UnknownHostException) {
            return@withContext DiagResult(
                dnsResolved = false, dnsAddresses = emptyList(), httpCode = null,
                redirectChain = emptyList(), finalUrl = null, finalHost = null, domainChanged = false,
                serverHeader = null, cfMitigated = null, cfRay = null, contentType = null,
                pageTitle = null, bodyBytes = 0, cloudflareDetected = false, parkedDetected = false,
                shutdownDetected = false, csrShellDetected = false,
                errorClass = "UnknownHostException", errorMessage = e.message,
                archiveCloudflareDetected = false,
            )
        } catch (e: Throwable) {
            emptyList()
        }

        val redirects = mutableListOf<String>()
        var currentUrl: String = homepageUrl!!
        var finalCode: Int? = null
        var server: String? = null
        var cfMitigated: String? = null
        var cfRay: String? = null
        var contentType: String? = null
        var body = ""
        var errCls: String? = null
        var errMsg: String? = null

        try {
            for (hop in 0..5) {
                val req = Request.Builder()
                    .url(currentUrl)
                    .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .build()
                diagClient.newCall(req).execute().use { resp ->
                    finalCode = resp.code
                    server = resp.header("Server") ?: server
                    cfMitigated = resp.header("Cf-Mitigated") ?: cfMitigated
                    cfRay = resp.header("CF-Ray") ?: cfRay
                    contentType = resp.header("Content-Type")
                    val loc = resp.header("Location")
                    if (resp.code in 300..399 && !loc.isNullOrBlank()) {
                        val nextUrl = resp.request.url.resolve(loc)?.toString() ?: loc
                        redirects += "${resp.code} -> $nextUrl"
                        currentUrl = nextUrl
                    } else {
                        body = resp.body?.string().orEmpty().take(120_000)
                        return@use
                    }
                }
                if (finalCode !in 300..399) break
            }
        } catch (e: Throwable) {
            errCls = e.javaClass.simpleName
            errMsg = e.message?.take(200)
        }

        val finalHost = extractDomain(currentUrl)
        val finalPath = runCatching { URI(currentUrl).path.orEmpty() }.getOrDefault("")
        val domainChanged = origHost != null && finalHost != null &&
            canonicalHost(origHost) != canonicalHost(finalHost)

        val doc = runCatching { Jsoup.parse(body, currentUrl) }.getOrNull()
        val title = doc?.title()?.trim()?.take(120)?.ifBlank { null }
        val lowerBody = body.lowercase()
        val cfHit = looksLikeChallenge(finalCode, body, finalPath, cfMitigated, server)
        val parkedHit = parkedMarkers.any { lowerBody.contains(it) } ||
            redirects.any { r -> listOf("lander", "parklogic", "sedo", "survey-smiles", "expired", "afternic", "dan.com", "hugedomains").any { m -> r.lowercase().contains(m) } }
        val shutdownHit = shutdownMarkers.any { lowerBody.contains(it) } ||
            redirects.any { it.contains("closed", ignoreCase = true) }
        val textLen = doc?.body()?.text()?.trim()?.length ?: 0
        val csrHit = finalCode == 200 && !cfHit && !parkedHit && !shutdownHit && (
            (textLen < 400 && (lowerBody.contains("__next_data__") || lowerBody.contains("__nuxt") || lowerBody.contains("id=\"root\"") || lowerBody.contains("id=\"app\"") || lowerBody.contains("vite"))) ||
                (lowerBody.contains("enable javascript to run this app"))
            )

        // Probe up to 2 archive links if homepage was 200 and clean (catches archive-only CF like Japscan)
        var archiveCf = false
        if (finalCode == 200 && !cfHit && doc != null) {
            val links = doc.select("a[href]")
                .mapNotNull { it.absUrl("href").ifBlank { null } }
                .filter { extractDomain(it) == finalHost && it != currentUrl }
                .filter { Regex("manga|comic|series|novel|catalog|archive|library|directory|list", RegexOption.IGNORE_CASE).containsMatchIn(it) }
                .distinct()
                .take(2)
            for (link in links) {
                runCatching {
                    val req = Request.Builder().url(link)
                        .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
                        .build()
                    client.newCall(req).execute().use { r ->
                        val b = r.body?.string().orEmpty().take(50_000)
                        if (looksLikeChallenge(r.code, b, r.request.url.encodedPath, r.header("Cf-Mitigated"), r.header("Server"))) {
                            archiveCf = true
                        }
                    }
                }
                if (archiveCf) break
            }
        }

        DiagResult(
            dnsResolved = dnsAddrs.isNotEmpty() || finalCode != null,
            dnsAddresses = dnsAddrs,
            httpCode = finalCode,
            redirectChain = redirects,
            finalUrl = currentUrl,
            finalHost = finalHost,
            domainChanged = domainChanged,
            serverHeader = server,
            cfMitigated = cfMitigated,
            cfRay = cfRay,
            contentType = contentType,
            pageTitle = title,
            bodyBytes = body.length,
            cloudflareDetected = cfHit,
            parkedDetected = parkedHit,
            shutdownDetected = shutdownHit,
            csrShellDetected = csrHit,
            errorClass = errCls,
            errorMessage = errMsg,
            archiveCloudflareDetected = archiveCf,
        )
    }

    private suspend fun probeMediaUrl(url: String, fallbackReferer: String?): Pair<Int, String?> = withContext(Dispatchers.IO) {
        runCatching {
            val host = url.toHttpUrlOrNull()?.host.orEmpty()
            val hotlink = hotlinkReferers[host]
                ?: hotlinkRefererSuffixes.entries.find { (s, _) -> host == s || host.endsWith(".$s") }?.value
                ?: hotlinkRefererPrefixes.entries.find { (p, _) -> host.startsWith(p) }?.value
            val effReferer = hotlink ?: fallbackReferer
            client.newCall(
                Request.Builder().url(url)
                    .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
                    .apply { if (effReferer != null) header("Referer", effReferer) }
                    .get().build(),
            ).execute().use { resp ->
                resp.code to resp.header("Content-Type")
            }
        }.getOrDefault(-1 to null)
    }

    private fun classifyFailure(
        src: MangaSource,
        thrown: Throwable?,
        diag: DiagResult?,
        hostTele: HostTelemetry?,
    ): Pair<String, String> {
        if (src.id == "comix") {
            return if (diag?.dnsResolved == false) "FAIL" to "dns_dead"
            else "WARN" to "webview_required_jvm"
        }
        if (src.id == "mangacloud") {
            return "CLOUDFLARE" to "webview_turnstile_session_required"
        }

        if (thrown != null) {
            if (LiveSourceHarness.isCloudflare(thrown)) {
                val msg = (thrown.message ?: "").lowercase()
                val sub = when {
                    msg.contains("turnstile") -> "cf_turnstile"
                    msg.contains("403") -> "cf_403_waf"
                    msg.contains("503") -> "cf_503_challenge"
                    else -> "cf_challenge"
                }
                return "CLOUDFLARE" to sub
            }
            if (thrown is UnknownHostException || thrown.cause is UnknownHostException) return "FAIL" to "dns_dead"
            if (thrown is SSLException || thrown.cause is SSLException) return "FAIL" to "ssl_error"
            if (thrown is SocketTimeoutException || thrown.cause is SocketTimeoutException) return "FAIL" to "connection_timeout"
            if (thrown is ConnectException || thrown.cause is ConnectException) return "FAIL" to "connection_refused"
            if (thrown is SourceParseException) {
                if (diag?.cloudflareDetected == true || diag?.archiveCloudflareDetected == true) {
                    return "CLOUDFLARE" to "cf_challenge_on_archive"
                }
                if (diag?.parkedDetected == true) return "FAIL" to "parked_or_expired_domain"
                if (diag?.shutdownDetected == true) return "FAIL" to "service_shutdown"
                if (diag?.domainChanged == true) return "FAIL" to "domain_redirect"
                return "FAIL" to "parse_error"
            }
            val msg = thrown.message.orEmpty()
            Regex("""HTTP (\d{3})""").find(msg)?.groupValues?.get(1)?.toIntOrNull()?.let { code ->
                if (diag?.cloudflareDetected == true || diag?.archiveCloudflareDetected == true) {
                    return "CLOUDFLARE" to (if (code == 404) "cf_custom_gatekeeper" else "cf_403_waf")
                }
                when (code) {
                    429 -> return "FAIL" to "http_429_rate_limited"
                    403 -> return if (diag?.cloudflareDetected == true || !hostTele?.cfRay.isNullOrBlank()) "CLOUDFLARE" to "cf_403_waf" else "FAIL" to "http_403_blocked"
                    404, 410 -> return "FAIL" to "http_${code}_not_found"
                    in 520..526 -> return "FAIL" to "http_${code}_cloudflare_origin_error"
                    in 500..599 -> return "FAIL" to "http_${code}_server_error"
                    in 400..499 -> return "FAIL" to "http_${code}_client_error"
                }
            }
        }

        if (diag != null) {
            if (!diag.dnsResolved && diag.errorClass == "UnknownHostException") return "FAIL" to "dns_dead"
            if (diag.cloudflareDetected || diag.archiveCloudflareDetected) return "CLOUDFLARE" to (if (diag.archiveCloudflareDetected && !diag.cloudflareDetected) "cf_challenge_on_archive" else "cf_managed_challenge")
            if (diag.parkedDetected) return "FAIL" to "parked_or_expired_domain"
            if (diag.shutdownDetected) return "FAIL" to "service_shutdown"
            if (diag.httpCode == null) {
                return when (diag.errorClass) {
                    "SocketTimeoutException" -> "FAIL" to "connection_timeout"
                    "ConnectException" -> "FAIL" to "connection_refused"
                    "SSLHandshakeException", "SSLPeerUnverifiedException", "SSLException" -> "FAIL" to "ssl_error"
                    else -> "FAIL" to "connection_dead"
                }
            }
            when (diag.httpCode) {
                429 -> return "FAIL" to "http_429_rate_limited"
                403 -> return if (!diag.cfRay.isNullOrBlank() || diag.serverHeader?.contains("cloudflare", ignoreCase = true) == true) "CLOUDFLARE" to "cf_403_waf" else "FAIL" to "http_403_blocked"
                404, 410 -> return "FAIL" to "http_${diag.httpCode}_not_found"
                in 520..526 -> return "FAIL" to "http_${diag.httpCode}_cloudflare_origin_error"
                in 500..599 -> return "FAIL" to "http_${diag.httpCode}_server_error"
                in 400..499 -> return "FAIL" to "http_${diag.httpCode}_client_error"
            }
            if (diag.domainChanged) return "FAIL" to "domain_redirect"
            if (diag.csrShellDetected) return "FAIL" to "csr_spa_shell"
        }

        if (hostTele?.rateLimited429 == true) return "FAIL" to "http_429_rate_limited"
        hostTele?.lastHttpCode?.let { code ->
            if (code == 403) return if (!hostTele.cfRay.isNullOrBlank()) "CLOUDFLARE" to "cf_403_waf" else "FAIL" to "http_403_blocked"
            if (code == 404 || code == 410) return "FAIL" to "http_${code}_not_found"
            if (code in 520..526) return "FAIL" to "http_${code}_cloudflare_origin_error"
            if (code in 500..599) return "FAIL" to "http_${code}_server_error"
            if (code in 400..499) return "FAIL" to "http_${code}_client_error"
        }
        return "FAIL" to "empty_catalog_parser_drift"
    }

    private fun rootCauseCategory(status: String, subtype: String?): String = when {
        status == "OK" -> "healthy"
        status == "CLOUDFLARE" -> "cloudflare_or_waf"
        subtype in setOf("webview_required_jvm", "webview_turnstile_session_required") -> "webview_required"
        subtype in setOf("dns_dead", "parked_or_expired_domain", "service_shutdown", "connection_refused") -> "service_shutdown_or_dead"
        subtype in setOf("domain_redirect", "parse_error", "empty_catalog_parser_drift", "csr_spa_shell", "empty_chapters", "empty_pages", "novel_html_shell", "http_404_not_found", "http_410_not_found") -> "parser_or_domain_change"
        subtype?.startsWith("http_5") == true || subtype in setOf("connection_timeout", "connection_dead", "ssl_error", "http_429_rate_limited", "http_400_client_error") -> "server_or_network_error"
        subtype in setOf("http_403_blocked") -> "bot_block_non_cf"
        status == "WARN" -> "minor_degradation"
        else -> "unknown_failure"
    }

    private fun lookupTelemetry(domain: String?): HostTelemetry? {
        if (domain.isNullOrBlank()) return null
        telemetryByHost[domain.lowercase()]?.let { return it }
        val base = canonicalHost(domain)
        if (base.isBlank()) return null
        return telemetryByHost.entries
            .firstOrNull { (k, _) ->
                val ck = canonicalHost(k)
                ck == base || ck.endsWith(".$base")
            }?.value
    }

    private suspend fun auditOne(reg: RegisteredSource): JSONObject {
        val src = reg.source
        val domain = extractDomain(src.homepageUrl)
        val notes = mutableListOf<String>()
        var status = "OK"
        var errorSubtype: String? = null
        var listingOk = false
        var readingOk = false

        var pop1Count: Int? = null
        var pop1Covers: Int? = null
        var pop1Ms: Long? = null
        var pop2Count: Int? = null
        var pop2Dupes: Boolean? = null
        var pop2Ms: Long? = null
        var lat1Count: Int? = null
        var lat1SameAsPop: Boolean? = null
        var lat1Ms: Long? = null

        var searchSupported: Boolean? = null
        var searchTerm: String? = null
        var searchCount: Int? = null
        var searchFoundProbe: Boolean? = null
        var searchMs: Long? = null

        var tagsCount: Int? = null
        var tagFilterCount: Int? = null
        var tagFilterEffective: Boolean? = null
        var tagUsed: String? = null

        var detailMs: Long? = null
        var detailHasDesc: Boolean? = null
        var chaptersMs: Long? = null
        var chaptersCount: Int? = null
        var pagesMs: Long? = null
        var pagesCount: Int? = null

        var novelSentinelOk: Boolean? = null
        var novelTextChars: Int? = null
        var novelTextWords: Int? = null
        var novelTextParagraphs: Int? = null
        var novelHasHtmlTags: Boolean? = null
        var novelTextVerdict: String? = null
        var novelSample: String? = null

        val coverChecks = mutableListOf<String>()
        var pageImageCheck: String? = null
        var diag: DiagResult? = null
        var thrownError: Throwable? = null

        val totalMs = measureTimeMillis {
            try {
                val timeoutMs = if (src.isBroken) 45_000L else 150_000L
                withTimeout(timeoutMs) {
                    // For known WebView-only sources, run diagnostic directly + attempt pop1
                    if (src.id == "comix" || src.id == "mangacloud") {
                        diag = runDiagnosticProbe(src.homepageUrl)
                        runCatching { src.getPopular(1) }.onFailure { thrownError = it }
                        val (st, sub) = classifyFailure(src, thrownError, diag, lookupTelemetry(domain))
                        status = st
                        errorSubtype = sub
                        notes += if (src.id == "comix") {
                            "Vyžaduje Android WebView (ComixPageRunner); HTTP/SSR sonda domény: HTTP ${diag?.httpCode}"
                        } else {
                            "Vyžaduje Android WebView Turnstile session cookie (WebViewMangaCloudSession); HTTP sonda: HTTP ${diag?.httpCode}"
                        }
                        return@withTimeout
                    }

                    // Step 1: Popular p1
                    val pop1Start = System.currentTimeMillis()
                    val pop1 = try {
                        src.getPopular(1)
                    } catch (e: Throwable) {
                        thrownError = e
                        null
                    }
                    pop1Ms = System.currentTimeMillis() - pop1Start

                    if (pop1 == null || pop1.isEmpty()) {
                        diag = runDiagnosticProbe(src.homepageUrl)
                        val (st, sub) = classifyFailure(src, thrownError, diag, lookupTelemetry(domain))
                        status = st
                        errorSubtype = sub
                        if (thrownError != null) {
                            notes += "popular p1: ${thrownError!!.javaClass.simpleName}: ${thrownError!!.message?.take(120)}"
                        } else {
                            notes += "popular p1 prázdný (HTTP ${diag?.httpCode ?: "ERR"})"
                        }
                        return@withTimeout
                    }

                    listingOk = true
                    pop1Count = pop1.size
                    pop1Covers = pop1.count { !it.coverUrl.isNullOrBlank() }
                    val pop1Urls = pop1.map { it.url }
                    val pop1UrlSet = pop1Urls.toSet()

                    delay(200)

                    // Step 2: Popular p2 (pagination)
                    runCatching {
                        val t0 = System.currentTimeMillis()
                        val p2 = src.getPopular(2)
                        pop2Ms = System.currentTimeMillis() - t0
                        pop2Count = p2.size
                        pop2Dupes = p2.isNotEmpty() && p2.map { it.url }.toSet() == pop1UrlSet
                        if (p2.isEmpty()) notes += "popular p2 prázdná"
                        if (pop2Dupes == true) notes += "popular p2 == p1 (duplicitní stránkování)"
                    }.onFailure { e ->
                        notes += "popular p2: ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                    }

                    delay(200)

                    // Step 3: Latest p1
                    if (src.supportsSortOrder) {
                        runCatching {
                            val t0 = System.currentTimeMillis()
                            val lat1 = src.getPopular(1, MangaFilter(sortBy = "latest"))
                            lat1Ms = System.currentTimeMillis() - t0
                            lat1Count = lat1.size
                            val same = lat1.isNotEmpty() && lat1.map { it.url } == pop1Urls
                            lat1SameAsPop = same
                            if (lat1.isEmpty()) notes += "latest p1 prázdná"
                            if (same) notes += "latest == popular"
                        }.onFailure { e ->
                            notes += "latest p1: ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                        }
                        delay(200)
                    }

                    // Step 4: Search
                    val probeTitle = pop1.first().title
                    val term = probeTitle.split(Regex("\\s+"))
                        .firstOrNull { it.length >= 4 && it.first().isLetter() }
                        ?: probeTitle.split(Regex("\\s+")).firstOrNull().orEmpty()
                    searchTerm = term
                    if (term.isNotBlank()) {
                        try {
                            val t0 = System.currentTimeMillis()
                            val sr = src.search(term, 1, MangaFilter())
                            searchMs = System.currentTimeMillis() - t0
                            searchSupported = true
                            searchCount = sr.size
                            searchFoundProbe = sr.any { it.title.equals(probeTitle, ignoreCase = true) }
                            if (sr.isEmpty()) notes += "search '$term' = 0 výsledků"
                        } catch (_: UnsupportedOperationException) {
                            searchSupported = false
                            notes += "search není podporovaný"
                        } catch (e: Throwable) {
                            searchSupported = true
                            notes += "search: ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                        }
                        delay(200)
                    }

                    // Step 5: Tags
                    if (src.supportsTagFilter) {
                        runCatching {
                            val tags = src.getAvailableTags()
                            tagsCount = tags.size
                            if (tags.isEmpty()) {
                                notes += "getAvailableTags = 0 tagů"
                            } else {
                                var foundNonEmpty = false
                                var eff = false
                                for (tag in tags.take(2)) {
                                    delay(150)
                                    val filtered = runCatching { src.getPopular(1, MangaFilter(genres = listOf(tag.id))) }
                                        .onFailure { notes += "tag filtr '${tag.label}': ${it.javaClass.simpleName}: ${it.message?.take(70)}" }
                                        .getOrNull() ?: break
                                    tagUsed = tag.label
                                    tagFilterCount = filtered.size
                                    if (filtered.isNotEmpty()) {
                                        foundNonEmpty = true
                                        eff = filtered.map { it.url } != pop1Urls
                                        if (!eff) notes += "tag filtr '${tag.label}' vrací identický listing"
                                        break
                                    }
                                }
                                tagFilterEffective = foundNonEmpty && eff
                                if (!foundNonEmpty && tagFilterCount == 0) notes += "tag filtr = 0 výsledků"
                            }
                        }.onFailure { e ->
                            notes += "tagy: ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                        }
                        delay(200)
                    }

                    // Step 6: Detail + Chapters + Pages (up to 2 titles)
                    var anyChapters = false
                    var bestPages: List<Page> = emptyList()
                    var readerCfError: Throwable? = null
                    var readerError: Throwable? = null

                    for (manga in pop1.take(2)) {
                        delay(200)
                        val detail = try {
                            val t0 = System.currentTimeMillis()
                            src.getMangaDetails(manga).also { detailMs = System.currentTimeMillis() - t0 }
                        } catch (e: Throwable) {
                            if (LiveSourceHarness.isCloudflare(e)) readerCfError = e else readerError = e
                            notes += "detail '${manga.title.take(30)}': ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                            continue
                        }
                        detailHasDesc = !detail.description.isNullOrBlank()

                        delay(200)
                        val chaps = try {
                            val t0 = System.currentTimeMillis()
                            src.getChapterList(detail).also { chaptersMs = System.currentTimeMillis() - t0 }
                        } catch (e: Throwable) {
                            if (LiveSourceHarness.isCloudflare(e)) readerCfError = e else readerError = e
                            notes += "chapters '${manga.title.take(30)}': ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                            continue
                        }
                        chaptersCount = chaps.size
                        if (chaps.isEmpty()) continue
                        anyChapters = true

                        // For ComicK tracker-only mode, getPageList intentionally doesn't serve images
                        if (src.id == "comick") {
                            pagesCount = 0
                            notes += "tracker/katalogový režim (kapitoly se čtou přes cross-source resolver)"
                            readingOk = true
                            break
                        }

                        // Try up to 3 chapters (first, last, middle) to handle coin-locked latest chapters
                        val candidates = listOf(chaps.first(), chaps.last(), chaps[chaps.size / 2]).distinctBy { it.url }
                        for (ch in candidates) {
                            delay(200)
                            val p = try {
                                val t0 = System.currentTimeMillis()
                                src.getPageList(ch).also { pagesMs = System.currentTimeMillis() - t0 }
                            } catch (e: Throwable) {
                                if (LiveSourceHarness.isCloudflare(e)) readerCfError = e else readerError = e
                                notes += "pageList '${ch.name.take(30)}': ${e.javaClass.simpleName}: ${e.message?.take(80)}"
                                emptyList()
                            }
                            if (p.isNotEmpty()) {
                                bestPages = p
                                break
                            }
                        }
                        if (bestPages.isNotEmpty()) break
                    }

                    pagesCount = bestPages.size

                    if (src.contentType == "NOVEL") {
                        when {
                            readerCfError != null -> {
                                status = "CLOUDFLARE"
                                errorSubtype = "cf_on_chapter_text"
                                novelTextVerdict = "BLOCKED_CF"
                            }
                            !anyChapters -> {
                                status = "FAIL"
                                errorSubtype = "empty_chapters"
                                novelTextVerdict = "NO_CHAPTERS"
                                notes += "0 kapitol u zkoušených titulů"
                            }
                            bestPages.isEmpty() -> {
                                status = "FAIL"
                                errorSubtype = "empty_chapter_content"
                                novelTextVerdict = "NO_PAGES"
                                notes += "prázdný text kapitoly (0 stránek)"
                            }
                            else -> {
                                val sentinel = bestPages.any { it.imageUrl == "novel://text" }
                                val joinedText = bestPages.joinToString("\n") { it.url }.trim()
                                val chars = joinedText.length
                                val words = joinedText.split(Regex("\\s+")).count { it.isNotBlank() }
                                val paras = joinedText.lines().count { it.isNotBlank() }
                                val hasHtml = htmlTagRegex.containsMatchIn(joinedText)
                                val isStub = novelStubRegex.containsMatchIn(joinedText.take(600))
                                novelSentinelOk = sentinel
                                novelTextChars = chars
                                novelTextWords = words
                                novelTextParagraphs = paras
                                novelHasHtmlTags = hasHtml
                                novelSample = joinedText.replace(Regex("\\s+"), " ").take(120)

                                when {
                                    hasHtml -> {
                                        novelTextVerdict = "HTML_SHELL"
                                        status = "FAIL"
                                        errorSubtype = "novel_html_shell"
                                        notes += "kapitola vrací HTML shell místo čistého textu"
                                    }
                                    !sentinel -> {
                                        novelTextVerdict = "MISSING_SENTINEL"
                                        status = "FAIL"
                                        errorSubtype = "novel_missing_sentinel"
                                        notes += "chybí sentinel novel://text"
                                    }
                                    isStub && chars < 500 -> {
                                        novelTextVerdict = "STUB_OR_GATE"
                                        status = if (joinedText.contains("cloudflare", ignoreCase = true) || joinedText.contains("just a moment", ignoreCase = true)) "CLOUDFLARE" else "FAIL"
                                        errorSubtype = if (status == "CLOUDFLARE") "cf_on_chapter_text" else "novel_stub_or_paywall"
                                        notes += "text kapitoly vypadá jako brána/stub ($chars zn.)"
                                    }
                                    chars < 150 || words < 25 -> {
                                        novelTextVerdict = "TOO_SHORT"
                                        notes += "velmi krátký text kapitoly ($chars zn., $words slov)"
                                        readingOk = true
                                    }
                                    else -> {
                                        novelTextVerdict = "REAL_TEXT"
                                        readingOk = true
                                    }
                                }
                            }
                        }
                    } else if (src.id != "comick") {
                        when {
                            readerCfError != null -> {
                                status = "CLOUDFLARE"
                                errorSubtype = "cf_on_detail_or_pages"
                            }
                            !anyChapters -> {
                                status = "FAIL"
                                errorSubtype = "empty_chapters"
                                notes += "0 kapitol u zkoušených titulů"
                            }
                            bestPages.isEmpty() -> {
                                status = "FAIL"
                                errorSubtype = "empty_pages"
                                notes += "0 stránek v kapitole (zkoušeny až 3 kapitoly)"
                            }
                            else -> {
                                readingOk = true
                                // Probe first page image URL
                                val firstPage = bestPages.first()
                                val imgUrl = runCatching { src.getImageUrl(firstPage) }.getOrElse { firstPage.url }
                                if (imgUrl.startsWith("http")) {
                                    val (ic, ict) = probeMediaUrl(imgUrl, src.homepageUrl ?: imgUrl)
                                    pageImageCheck = "$ic/${ict ?: "?"}"
                                    if (ic !in 200..299) notes += "obrázek stránky HTTP $ic"
                                    else if (ict != null && !ict.startsWith("image/") && !ict.contains("octet-stream")) {
                                        notes += "stránka není obrázek ($ict)"
                                    }
                                } else {
                                    pageImageCheck = "non-http:${imgUrl.take(40)}"
                                    notes += "stránka nemá http URL"
                                }
                            }
                        }
                    }

                    // Step 7: Cover probe (up to 2 covers)
                    val covers = pop1.mapNotNull { it.coverUrl?.takeIf { u -> u.startsWith("http") } }.distinct().take(2)
                    if (covers.isEmpty()) {
                        notes += "žádný coverUrl v listingu"
                    } else {
                        for (cUrl in covers) {
                            val (cc, cct) = probeMediaUrl(cUrl, src.homepageUrl)
                            coverChecks += "$cc/${cct ?: "?"}"
                            if (cc !in 200..299) notes += "cover HTTP $cc"
                        }
                    }

                    if (status == "OK" && notes.isNotEmpty()) {
                        status = "WARN"
                        if (errorSubtype == null) errorSubtype = "minor_warning"
                    }
                }
            } catch (e: Throwable) {
                thrownError = e
                diag = runDiagnosticProbe(src.homepageUrl)
                val (st, sub) = classifyFailure(src, e, diag, lookupTelemetry(domain))
                status = st
                errorSubtype = sub
                notes += "celková chyba: ${e.javaClass.simpleName}: ${e.message?.take(120)}"
            }
        }

        val hostTele = lookupTelemetry(domain)
        val rcc = rootCauseCategory(status, errorSubtype)

        return JSONObject().apply {
            put("id", src.id)
            put("name", src.name)
            put("registry", reg.registry)
            put("className", src.javaClass.simpleName)
            put("engine", engineName(src))
            put("homepageUrl", src.homepageUrl ?: JSONObject.NULL)
            put("domain", domain ?: JSONObject.NULL)
            put("language", src.language)
            put("contentType", src.contentType)
            put("category", categoryFor(src.contentType))
            put("isAdult", src.isAdult)
            put("isBrokenDeclared", src.isBroken)
            put("brokenReasonDeclared", src.brokenReason ?: JSONObject.NULL)
            put("includeInGlobalSearch", src.includeInGlobalSearch)
            put("requiresWebView", src.id in setOf("comix", "mangacloud"))
            put("supportsWebViewEscalation", src is MeowingToonsSource)

            put("capabilities", JSONObject().apply {
                put("searchSupported", searchSupported ?: JSONObject.NULL)
                put("supportsSortOrder", src.supportsSortOrder)
                put("availableSorts", JSONArray(src.availableSorts.sorted()))
                put("supportsTagFilter", src.supportsTagFilter)
                put("supportsStatusFilter", src.supportsStatusFilter)
                put("availableStatuses", JSONArray(src.availableStatuses))
                put("supportsYearFilter", src.supportsYearFilter)
                put("supportsExcludeTags", src.supportsExcludeTags)
                put("supportsMultiSelectFilters", src.supportsMultiSelectFilters)
                put("supportsMinChaptersFilter", src.supportsMinChaptersFilter)
                put("supportsSortDirection", src.supportsSortDirection)
                put("availableDemographics", JSONArray(src.availableDemographics.map { it.id }))
                put("availableComicTypes", JSONArray(src.availableComicTypes.map { it.id }))
                put("availableCreatedRanges", JSONArray(src.availableCreatedRanges.map { it.id }))
                put("supportsChapterComments", src.supportsChapterComments)
            })

            put("status", status)
            put("errorSubtype", errorSubtype ?: JSONObject.NULL)
            put("rootCauseCategory", rcc)
            put("listingOk", listingOk)
            put("readingOk", readingOk)
            put("totalMs", totalMs)

            put("probe", JSONObject().apply {
                put("pop1Count", pop1Count ?: JSONObject.NULL)
                put("pop1Covers", pop1Covers ?: JSONObject.NULL)
                put("pop1Ms", pop1Ms ?: JSONObject.NULL)
                put("pop2Count", pop2Count ?: JSONObject.NULL)
                put("pop2Dupes", pop2Dupes ?: JSONObject.NULL)
                put("pop2Ms", pop2Ms ?: JSONObject.NULL)
                put("lat1Count", lat1Count ?: JSONObject.NULL)
                put("lat1SameAsPop", lat1SameAsPop ?: JSONObject.NULL)
                put("lat1Ms", lat1Ms ?: JSONObject.NULL)
                put("searchTerm", searchTerm ?: JSONObject.NULL)
                put("searchCount", searchCount ?: JSONObject.NULL)
                put("searchFoundProbe", searchFoundProbe ?: JSONObject.NULL)
                put("searchMs", searchMs ?: JSONObject.NULL)
                put("tagsCount", tagsCount ?: JSONObject.NULL)
                put("tagUsed", tagUsed ?: JSONObject.NULL)
                put("tagFilterCount", tagFilterCount ?: JSONObject.NULL)
                put("tagFilterEffective", tagFilterEffective ?: JSONObject.NULL)
                put("detailMs", detailMs ?: JSONObject.NULL)
                put("detailHasDesc", detailHasDesc ?: JSONObject.NULL)
                put("chaptersMs", chaptersMs ?: JSONObject.NULL)
                put("chaptersCount", chaptersCount ?: JSONObject.NULL)
                put("pagesMs", pagesMs ?: JSONObject.NULL)
                put("pagesCount", pagesCount ?: JSONObject.NULL)
                put("coverChecks", JSONArray(coverChecks))
                put("pageImageCheck", pageImageCheck ?: JSONObject.NULL)
                put("rateLimited429", hostTele?.rateLimited429 ?: false)
                put("retryAfter", hostTele?.retryAfterRaw ?: JSONObject.NULL)
                put("lastHttpCode", hostTele?.lastHttpCode ?: JSONObject.NULL)
                put("serverHeader", hostTele?.serverHeader ?: JSONObject.NULL)
                put("cfRay", hostTele?.cfRay ?: JSONObject.NULL)
            })

            if (src.contentType == "NOVEL") {
                put("novelCheck", JSONObject().apply {
                    put("verdict", novelTextVerdict ?: JSONObject.NULL)
                    put("sentinelOk", novelSentinelOk ?: JSONObject.NULL)
                    put("chars", novelTextChars ?: JSONObject.NULL)
                    put("words", novelTextWords ?: JSONObject.NULL)
                    put("paragraphs", novelTextParagraphs ?: JSONObject.NULL)
                    put("hasHtmlTags", novelHasHtmlTags ?: JSONObject.NULL)
                    put("sample", novelSample ?: JSONObject.NULL)
                })
            }

            diag?.let { d ->
                put("diagnostics", JSONObject().apply {
                    put("dnsResolved", d.dnsResolved)
                    put("dnsAddresses", JSONArray(d.dnsAddresses))
                    put("httpCode", d.httpCode ?: JSONObject.NULL)
                    put("redirectChain", JSONArray(d.redirectChain))
                    put("finalUrl", d.finalUrl ?: JSONObject.NULL)
                    put("finalHost", d.finalHost ?: JSONObject.NULL)
                    put("domainChanged", d.domainChanged)
                    put("serverHeader", d.serverHeader ?: JSONObject.NULL)
                    put("cfMitigated", d.cfMitigated ?: JSONObject.NULL)
                    put("cfRay", d.cfRay ?: JSONObject.NULL)
                    put("contentType", d.contentType ?: JSONObject.NULL)
                    put("pageTitle", d.pageTitle ?: JSONObject.NULL)
                    put("bodyBytes", d.bodyBytes)
                    put("cloudflareDetected", d.cloudflareDetected)
                    put("archiveCloudflareDetected", d.archiveCloudflareDetected)
                    put("parkedDetected", d.parkedDetected)
                    put("shutdownDetected", d.shutdownDetected)
                    put("csrShellDetected", d.csrShellDetected)
                    put("errorClass", d.errorClass ?: JSONObject.NULL)
                    put("errorMessage", d.errorMessage ?: JSONObject.NULL)
                })
            }

            put("notes", JSONArray(notes))
        }
    }

    @Test
    fun `full live inventory audit of all registered sources`() {
        assumeTrue("živý audit se spouští jen s -Djiyu.live=true", System.getProperty("jiyu.live") == "true")

        val filterRaw = System.getProperty("jiyu.live.filter").orEmpty().trim()
        val filterTokens = filterRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val all = buildAllRegisteredSources()
            .filter { reg ->
                filterTokens.isEmpty() || filterTokens.any { tok ->
                    reg.source.id == tok || reg.source.id.startsWith(tok)
                }
            }

        val startedAt = Instant.now().toString()
        println("=== JIYU-61 Full Source Inventory Audit ===")
        println("Total registered sources to audit: ${all.size} (static=${all.count { it.registry == "static" }}, community=${all.count { it.registry == "community" }}, novel_community=${all.count { it.registry == "novel_community" }})")

        val gate = Semaphore(4)
        val completed = AtomicInteger(0)
        val total = all.size

        val results = runBlocking {
            all.map { reg ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        auditOne(reg).also { obj ->
                            val n = completed.incrementAndGet()
                            println("[$n/$total] ${obj.getString("category").padEnd(5)} ${obj.getString("id").padEnd(26)} -> ${obj.getString("status").padEnd(10)} (${obj.optString("errorSubtype", "-")}) ${obj.getLong("totalMs")}ms")
                        }
                    }
                }
            }.awaitAll()
        }.sortedWith(compareBy({ it.getString("category") }, { it.getString("registry") }, { it.getString("id") }))

        val root = JSONObject().apply {
            put("auditDate", startedAt)
            put("totalRegisteredSources", results.size)
            put("sources", JSONArray(results))
        }

        val out = File("build/reports/source-inventory-raw.json")
        out.parentFile?.mkdirs()
        out.writeText(root.toString(2))
        println("Saved raw inventory JSON to: ${out.absolutePath}")

        // Print summary table to stdout
        for (cat in listOf("manga", "novel", "comic")) {
            val sub = results.filter { it.getString("category") == cat }
            val byStatus = sub.groupingBy { it.getString("status") }.eachCount()
            println("SUMMARY $cat (n=${sub.size}): OK=${byStatus["OK"] ?: 0}, WARN=${byStatus["WARN"] ?: 0}, FAIL=${byStatus["FAIL"] ?: 0}, CLOUDFLARE=${byStatus["CLOUDFLARE"] ?: 0}")
        }
    }
}
