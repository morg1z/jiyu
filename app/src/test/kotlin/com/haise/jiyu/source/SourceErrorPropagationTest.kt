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
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Kontraktní regresní test (SRC-06): každý zdroj registrovaný v [SourceManager] musí při
 * HTTP chybě serveru (503) vyhodit výjimku místo tichého vrácení prázdného seznamu.
 *
 * Běží čistě lokálně přes OkHttp interceptor bez sítě (všech ~260 zdrojů za zlomek sekundy),
 * takže spolehlivě hlídá i nově přidané zdroje.
 */
class SourceErrorPropagationTest {

    private val httpRequests = AtomicInteger(0)

    private val failingClient: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            httpRequests.incrementAndGet()
            val req = chain.request()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .body("<html><body>Service Unavailable</body></html>".toResponseBody())
                .build()
        })
        .build()

    private fun buildAllRegisteredSources(): List<MangaSource> {
        val tempCacheDir = File(System.getProperty("java.io.tmpdir"), "jiyu-error-contract-cache").apply { mkdirs() }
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
            ): ComixCapture = throw IOException("WebView unavailable in unit test")
        }

        fun resolveArg(type: Class<*>): Any? = when (type) {
            OkHttpClient::class.java -> failingClient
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

        val all = sourcesIn("staticSources") + sourcesIn("communitySources") + sourcesIn("novelCommunitySources")
        val mockCount = all.count { it.javaClass.name.contains("Subclass") }
        require(mockCount == 0) { "Expected 0 mocked sources, found $mockCount" }
        return all
    }

    @Test
    fun `every registered source propagates HTTP 503 from getPopular instead of returning empty`() = runBlocking {
        val swallowed = mutableListOf<String>()
        for (source in buildAllRegisteredSources()) {
            val threw = try {
                source.getPopular(1)
                false
            } catch (_: IOException) {
                true
            }
            if (!threw) swallowed += "${source.id} (${source.javaClass.simpleName})"
        }
        assertTrue(
            "These sources silently swallowed HTTP 503 in getPopular(1): $swallowed",
            swallowed.isEmpty(),
        )
    }

    @Test
    fun `every registered source propagates HTTP 503 from search instead of returning empty`() = runBlocking {
        // Zdroje s explicitně vypnutým hledáním (searchSupported = false) nevysílají žádný HTTP dotaz.
        val searchDisabledIds = setOf("ext:novgo")
        val swallowed = mutableListOf<String>()
        for (source in buildAllRegisteredSources()) {
            if (source.id in searchDisabledIds) continue
            val threw = try {
                source.search("test", 1)
                false
            } catch (_: IOException) {
                true
            }
            if (!threw) swallowed += "${source.id} (${source.javaClass.simpleName})"
        }
        assertTrue(
            "These sources silently swallowed HTTP 503 in search(\"test\", 1): $swallowed",
            swallowed.isEmpty(),
        )
    }

    @Test
    fun `every registered source propagates HTTP 503 from getChapterList instead of returning empty`() = runBlocking {
        // Jednokapitolové galerie / jednosešitové komiksy syntetizují jednu kapitolu bez síťového volání.
        val syntheticSingleChapterIds = setOf(
            "hitomi", "nhentai", "readfreecomicsonline", "ehentai", "hentainexus",
            "pururin", "hdoujin", "hentaihand", "hentai3", "hentaifox", "imhentai",
            "hentaipaw", "doujiva", "hentaizap", "eahentai", "simplyhentai",
        )
        val probeUrlOverrides = mapOf(
            "comicbookplus" to "/?cid=12345",
            "naver" to "/webtoon/list?titleId=12345",
            "novelbuddy" to "/novel/test-slug::12345",
        )
        val swallowed = mutableListOf<String>()
        val unexpectedNoHttp = mutableListOf<String>()
        for (source in buildAllRegisteredSources()) {
            if (source.id in syntheticSingleChapterIds) continue
            val manga = SManga(
                sourceId = source.id,
                url = probeUrlOverrides[source.id] ?: "https://example.test/manga/12345-test-title/",
                title = "Test Title",
                coverUrl = null,
            )
            val before = httpRequests.get()
            val threw = try {
                source.getChapterList(manga)
                false
            } catch (_: IOException) {
                true
            }
            val didHttp = httpRequests.get() > before
            if (!didHttp) {
                unexpectedNoHttp += "${source.id} (${source.javaClass.simpleName}, threw=$threw)"
            } else if (!threw) {
                swallowed += "${source.id} (${source.javaClass.simpleName})"
            }
        }
        assertTrue(
            "These sources silently swallowed HTTP 503 in getChapterList: $swallowed",
            swallowed.isEmpty(),
        )
        assertTrue(
            "These sources did not issue HTTP in getChapterList (check probe URL or allowlist): $unexpectedNoHttp",
            unexpectedNoHttp.isEmpty(),
        )
    }

    @Test
    fun `every registered source propagates HTTP 503 from getMangaDetails instead of returning stale manga`() = runBlocking {
        // Zdroje bez samostatné detailní stránky (veškerá metadata už přišla v katalogu).
        val noHttpDetailsIds = setOf("luacomic", "hidamarisou")
        val probeUrlOverrides = mapOf(
            "naver" to "/webtoon/list?titleId=12345",
            "novelbuddy" to "/novel/test-slug::12345",
            "skythewood" to "https://example.test/feeds/posts/default/-/Test?alt=json",
            "readfreecomicsonline" to "/test-comic/",
        )
        val swallowed = mutableListOf<String>()
        val noHttp = mutableListOf<String>()
        for (source in buildAllRegisteredSources()) {
            if (source.id in noHttpDetailsIds) continue
            val manga = SManga(
                sourceId = source.id,
                url = probeUrlOverrides[source.id] ?: "https://example.test/manga/12345-test-title/",
                title = "Test Title",
                coverUrl = null,
            )
            val before = httpRequests.get()
            val threw = try {
                source.getMangaDetails(manga)
                false
            } catch (_: IOException) {
                true
            }
            val didHttp = httpRequests.get() > before
            if (!didHttp) {
                noHttp += "${source.id} (${source.javaClass.simpleName}, threw=$threw)"
            } else if (!threw) {
                swallowed += "${source.id} (${source.javaClass.simpleName})"
            }
        }
        assertTrue(
            "These sources silently swallowed HTTP 503 in getMangaDetails: $swallowed",
            swallowed.isEmpty(),
        )
        assertTrue(
            "These sources did not issue HTTP in getMangaDetails: $noHttp",
            noHttp.isEmpty(),
        )
    }

    @Test
    fun `every registered source propagates HTTP 503 from getPageList instead of returning empty`() = runBlocking {
        // AsmHentai skládá CDN URL stránek deterministicky z "dir|gid|pages" zjištěných už v getChapterList.
        val noHttpPagesIds = setOf("asmhentai")
        val probeChapterUrlOverrides = mapOf(
            "batcave" to "123/456/testhash",
            "naver" to "/webtoon/detail?titleId=12345&no=1",
            "readfreecomicsonline" to "/test-comic/",
            "hachirumi" to "/read/manga/test-slug/1/",
            "dankemoe" to "test-slug|ch1|group1",
            "ezmanga" to "/series/test-slug/chapter-1",
            "yaoimangaonline" to "test-slug|1",
            "hentaipaw" to "/articles/12345",
        )
        val swallowed = mutableListOf<String>()
        val noHttp = mutableListOf<String>()
        for (source in buildAllRegisteredSources()) {
            if (source.id in noHttpPagesIds) continue
            val chapter = SChapter(
                sourceId = source.id,
                mangaUrl = "https://example.test/manga/12345-test-title/",
                url = probeChapterUrlOverrides[source.id] ?: "https://example.test/manga/12345-test-title/chapter-1/",
                name = "Chapter 1",
                chapterNumber = 1f,
                dateUpload = 0L,
            )
            val before = httpRequests.get()
            val threw = try {
                source.getPageList(chapter)
                false
            } catch (_: IOException) {
                true
            }
            val didHttp = httpRequests.get() > before
            if (!didHttp) {
                noHttp += "${source.id} (${source.javaClass.simpleName}, threw=$threw)"
            } else if (!threw) {
                swallowed += "${source.id} (${source.javaClass.simpleName})"
            }
        }
        assertTrue(
            "These sources silently swallowed HTTP 503 in getPageList: $swallowed",
            swallowed.isEmpty(),
        )
        assertTrue(
            "These sources did not issue HTTP in getPageList: $noHttp",
            noHttp.isEmpty(),
        )
    }

    @Test
    fun `every lazy getImageUrl resolver propagates HTTP 503 instead of returning virtual page url`() = runBlocking {
        val lazyPageUrls = mapOf(
            "ehentai" to "https://example.test/s/abc123/12345-1",
            "fanfox" to "https://example.test/manga/test/c001/chapterfun.ashx?cid=1&page=1",
            "hentaifox" to "https://example.test/g/12345/1/",
            "imhentai" to "https://example.test/view/12345/1/",
            "mangahome" to "https://example.test/manga/test/c001/chapterfun.ashx?cid=1&page=1",
            "projectsuki" to "https://example.test/read/12345/1/1",
            "simplyhentai" to "https://example.test/gallery/test/page/100",
        )
        val byId = buildAllRegisteredSources().associateBy { it.id }
        val swallowed = mutableListOf<String>()
        for ((id, url) in lazyPageUrls) {
            val source = requireNotNull(byId[id]) { "Missing registered source $id" }
            val before = httpRequests.get()
            val threw = try {
                source.getImageUrl(Page(index = 0, url = url, imageUrl = null))
                false
            } catch (_: IOException) {
                true
            }
            if (httpRequests.get() <= before || !threw) {
                swallowed += "$id (didHttp=${httpRequests.get() > before}, threw=$threw)"
            }
        }
        assertTrue(
            "These lazy getImageUrl resolvers swallowed HTTP 503: $swallowed",
            swallowed.isEmpty(),
        )
    }
}
