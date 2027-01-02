package com.haise.jiyu.source

import android.content.Context
import com.haise.jiyu.data.db.CustomSourceDao
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.comix.ComixCapture
import com.haise.jiyu.source.comix.ComixPageRunner
import com.haise.jiyu.source.interceptor.CloudflareInterceptor
import com.haise.jiyu.source.interceptor.DomainOverrides
import com.haise.jiyu.source.mangacloud.MangaCloudSession
import com.haise.jiyu.source.mangafire.MangaFireKeyHarvester
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sdílená infrastruktura pro kontraktní i živé (live) testy zdrojů.
 *
 * - [buildAllRegisteredSources] instancuje 100 % registrací ze [SourceManager]
 *   (staticSources + communitySources + novelCommunitySources) bez mockovaných zdrojů.
 * - [strippedLikeProduction] sjednocuje tvar vstupů s tím, co do zdrojů skutečně posílá
 *   [com.haise.jiyu.data.repository.MangaRepository] (prevence regresí typu SRC-01).
 * - Pomocníky pro pořadí stránek a relevanci hledání sdílí [LiveSourceSmokeTest] i
 *   [LiveSourceInventoryAuditTest].
 *
 * POZOR: živé testy používají holý OkHttpClient (bez Cloudflare řešiče, DoH, limitů
 * požadavků a hotlink hlaviček z `AppModule`), takže FAIL může znamenat i to, že web
 * vyžaduje appčí interceptory - je to vodítko, ne verdikt.
 */
internal object LiveSourceHarness {

    data class RegisteredSource(
        val registry: String,
        val source: MangaSource,
    )

    /** Nesmyslný dotaz pro negativní kontrolu hledání (zdroj nesmí vrátit výsledky ani katalog). */
    const val NEGATIVE_SEARCH_QUERY = "jiyu_nonexistent_zzxq9k7m"

    fun newClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun buildSources(client: OkHttpClient): List<MangaSource> =
        buildAllRegisteredSources(client).map { it.source }

    fun buildAllRegisteredSources(
        client: OkHttpClient,
        comixRunner: ComixPageRunner = object : ComixPageRunner {
            override suspend fun capture(
                url: String,
                html: String,
                script: String,
                contentFilter: String?,
                timeoutMs: Long,
                blockNetworkImages: Boolean,
                tallViewport: Boolean,
            ): ComixCapture = throw IOException("WebView unavailable in JVM test harness")
        },
    ): List<RegisteredSource> {
        val tempCacheDir = File(System.getProperty("java.io.tmpdir"), "jiyu-source-harness-cache").apply { mkdirs() }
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

        fun resolveArg(type: Class<*>): Any? = when (type) {
            OkHttpClient::class.java -> client
            SettingsRepository::class.java -> settings
            CustomSourceDao::class.java -> dao
            DomainOverrides::class.java -> DomainOverrides()
            Context::class.java -> context
            CloudflareInterceptor::class.java -> cfInterceptor
            MangaCloudSession::class.java -> mangaCloudSession
            MangaFireKeyHarvester::class.java -> MangaFireKeyHarvester.UNAVAILABLE
            ComixPageRunner::class.java -> comixRunner
            else -> null
        }

        fun buildSource(type: Class<*>): Any? {
            for (c in type.constructors) {
                val args = c.parameterTypes.map { resolveArg(it) }
                if (args.all { it != null }) return c.newInstance(*args.toTypedArray())
            }
            return null
        }

        fun instantiateManagerArg(type: Class<*>): Any {
            resolveArg(type)?.let { return it }
            if (MangaSource::class.java.isAssignableFrom(type)) {
                buildSource(type)?.let { return it }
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
        val mockCount = all.count { it.source.javaClass.name.contains("Subclass") || it.source.id.isBlank() }
        require(mockCount == 0) { "Expected 0 mocked sources, found $mockCount" }
        return all
    }

    /**
     * Přesný tvar `SChapter`, jaký v produkci konstruuje `MangaRepository.getChapterPages`:
     * pouze `sourceId`, `mangaUrl` a `url` (prázdný název, číslo 0f, datum 0L, žádné další pole).
     */
    fun SChapter.strippedLikeProduction(): SChapter = SChapter(
        sourceId = sourceId,
        mangaUrl = mangaUrl,
        url = url,
        name = "",
        chapterNumber = 0f,
        dateUpload = 0L,
    )

    /**
     * Minimální tvar `SManga` předávaný v produkci z databáze / importu do `getMangaDetails`
     * a `getChapterList` (jen základní identita a typ obsahu, bez detailních metadat z listingu).
     */
    fun SManga.strippedLikeProduction(): SManga = SManga(
        sourceId = sourceId,
        url = url,
        title = title,
        coverUrl = coverUrl,
        contentType = contentType,
    )

    private val trailingNumRegex = Regex("""(\d+)(?!.*\d)""")

    /**
     * Zkontroluje seznam URL stránek kapitoly na duplicity a rozbité pořadí (např. lexikální
     * řazení `1, 10, 11, 2`). Číselná kontrola se uplatní jen tehdy, když alespoň 80 % URL
     * (min. 3 stránky) sdílí stejnou šablonu názvu souboru s měnícím se malým číslem (<= 2000),
     * takže náhodné hashe a časová razítka nezpůsobují falešné poplachy.
     */
    fun checkPageOrderMonotonicity(urls: List<String>): String? {
        if (urls.size < 2) return null
        val dupCount = urls.size - urls.distinct().size
        if (dupCount > 0) return "duplicitní URL stránek ($dupCount×)"

        val stems = urls.map { url ->
            url.substringBefore('?').substringBefore('#')
                .substringAfterLast('/')
                .substringBeforeLast('.')
        }
        val parsed = stems.map { stem ->
            val match = trailingNumRegex.find(stem) ?: return@map null
            val num = match.groupValues[1].toIntOrNull()?.takeIf { it in 0..2000 } ?: return@map null
            val template = stem.replaceRange(match.range, "{N}")
            template to num
        }
        val nonNull = parsed.filterNotNull()
        if (nonNull.size < 3 || nonNull.size * 5 < urls.size * 4) return null
        val dominantTemplate = nonNull.groupingBy { it.first }.eachCount().maxByOrNull { it.value } ?: return null
        if (dominantTemplate.value < 3 || dominantTemplate.value * 5 < urls.size * 4) return null

        val seq = parsed.mapNotNull { entry ->
            if (entry != null && entry.first == dominantTemplate.key) entry.second else null
        }
        if (seq.distinct().size < 3) return null

        val inversions = (1 until seq.size).count { i -> seq[i] < seq[i - 1] }
        if (inversions > 0) {
            return "rozbité pořadí stránek (inverzí: $inversions, ukázka: ${seq.take(8).joinToString(",")})"
        }
        return null
    }

    /**
     * Ověří, že výsledky hledání nejsou jen ozvěnou populárního katalogu bez vazby na dotaz.
     * Vrací `null`, pokud výsledek vypadá relevantně (nebo je prázdný), jinak popis problému.
     */
    fun checkSearchRelevance(
        results: List<SManga>,
        query: String,
        popularUrls: Set<String>,
    ): String? {
        if (results.isEmpty()) return null
        val tokens = query.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 3 }
        if (tokens.isEmpty()) return null

        val anyTitleMatch = results.take(10).any { m ->
            val t = m.title.lowercase()
            tokens.any { tok -> tok in t }
        }
        if (anyTitleMatch) return null

        if (results.size >= 3 && popularUrls.isNotEmpty()) {
            val overlap = results.count { it.url in popularUrls }
            if (overlap * 5 >= results.size * 4) {
                return "search '$query' vrací téměř stejný seznam jako popular ($overlap/${results.size} shodných URL bez shody v názvu)"
            }
        }
        return null
    }

    fun isCloudflare(t: Throwable): Boolean {
        val m = (t.message ?: "") + (t.cause?.message ?: "")
        return Regex("403|503|Just a moment|challenge|cloudflare", RegexOption.IGNORE_CASE).containsMatchIn(m)
    }
}
