package com.haise.jiyu.di

import com.haise.jiyu.source.SourceHttp
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class HotlinkRefererInterceptorTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun clientWithHostRewrite(originalHost: String): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(HotlinkRefererInterceptor())
            .addInterceptor { chain ->
                val req = chain.request()
                val redirected = req.newBuilder()
                    .url(req.url.newBuilder().scheme("http").host(server.hostName).port(server.port).build())
                    .header("X-Orig-Host", originalHost)
                    .build()
                chain.proceed(redirected)
            }
            .build()

    @Test
    fun `adds default desktop User-Agent and Referer for AsuraScans CDN`() {
        server.enqueue(MockResponse().setBody("ok"))
        val client = clientWithHostRewrite("cdn.asurascans.com")
        client.newCall(
            Request.Builder().url("https://cdn.asurascans.com/asura-images/covers/test.webp").build()
        ).execute().use { it.body?.string() }

        val recorded = server.takeRequest()
        assertEquals(SourceHttp.USER_AGENT_DESKTOP, recorded.getHeader("User-Agent"))
        assertEquals("https://asurascans.com/", recorded.getHeader("Referer"))
    }

    @Test
    fun `adds Comizy Referer for cmzcdna and cmzcdnb page CDNs`() {
        for (host in listOf("ex.cmzcdna.site", "dx.cmzcdnb.site")) {
            server.enqueue(MockResponse().setBody("ok"))
            val client = clientWithHostRewrite(host)
            client.newCall(
                Request.Builder().url("https://$host/e/page1.webp").build()
            ).execute().use { it.body?.string() }

            val recorded = server.takeRequest()
            assertEquals("host $host", "https://comizy.io/", recorded.getHeader("Referer"))
        }
    }

    @Test
    fun `adds fanfox Referer for fmcdn covers`() {
        // fmcdn.mfcdn.net vraci bez Refereru 403 i na tokenizovane cover URLs
        // (overeno zive 2026-12-23) - FanFox obalky v UI testu na telefonu
        // nenabehly ani po 30 s. S Referer fanfox.net odpovida CDN 200.
        server.enqueue(MockResponse().setBody("ok"))
        val client = clientWithHostRewrite("fmcdn.mfcdn.net")
        client.newCall(
            Request.Builder().url("http://fmcdn.mfcdn.net/store/manga/106/cover.jpg?token=abc").build()
        ).execute().use { it.body?.string() }

        val recorded = server.takeRequest()
        assertEquals("https://fanfox.net/", recorded.getHeader("Referer"))
    }

    @Test
    fun `adds fanfox Referer for zjcdn mangafox me chapter pages`() {
        // zjcdn.mangafox.me (stranky kapitol z chapterfun.ashx) vraci bez Refereru
        // 403 i na platne tokenizovane URL, s Referer fanfox.net 200 image/jpeg
        // (overeno zive 2026-12-23). Suffix mangafox.me kryje i shard subdomeny.
        server.enqueue(MockResponse().setBody("ok"))
        val client = clientWithHostRewrite("zjcdn.mangafox.me")
        client.newCall(
            Request.Builder().url("https://zjcdn.mangafox.me/store/manga/27418/01-131.0/compressed/f000.jpg?token=abc").build()
        ).execute().use { it.body?.string() }

        val recorded = server.takeRequest()
        assertEquals("https://fanfox.net/", recorded.getHeader("Referer"))
    }

    @Test
    fun `uses app User-Agent instead of browser UA for MangaDex API and uploads CDN`() {
        // 2026-12-16: api.mangadex.org i uploads.mangadex.org posilaji browser UA na 302 edge
        // challenge (HTML misto JSON/obrazku) - katalog i covery se pak nenactou. Nebrowser
        // UA klienta projde 200. Regrese: vychozi desktop UA sem nesmi.
        for (host in listOf("api.mangadex.org", "uploads.mangadex.org", "auth.mangadex.org")) {
            server.enqueue(MockResponse().setBody("ok"))
            val client = clientWithHostRewrite(host)
            client.newCall(
                Request.Builder().url("https://$host/test").build()
            ).execute().use { it.body?.string() }

            val recorded = server.takeRequest()
            assertEquals("host $host", SourceHttp.USER_AGENT_APP, recorded.getHeader("User-Agent"))
        }
    }

    @Test
    fun `preserves explicit User-Agent and matches WeebCentral suffix CDN`() {
        server.enqueue(MockResponse().setBody("ok"))
        val client = clientWithHostRewrite("scans-hot.planeptune.us")
        client.newCall(
            Request.Builder()
                .url("https://scans-hot.planeptune.us/manga/test/0001-001.png")
                .header("User-Agent", "CustomUA/1.0")
                .build()
        ).execute().use { it.body?.string() }

        val recorded = server.takeRequest()
        assertEquals("CustomUA/1.0", recorded.getHeader("User-Agent"))
        assertEquals("https://weebcentral.com/", recorded.getHeader("Referer"))
    }

    @Test
    fun `adds and normalizes trailing-slash Referer for Manhwa210 image CDN`() {
        val client = clientWithHostRewrite("img.manhwa210.com")

        // Bez Refereru -> doplni se s koncovym lomitkem
        server.enqueue(MockResponse().setBody("ok"))
        client.newCall(
            Request.Builder().url("https://img.manhwa210.com/07-03-2025/test.jpg").build()
        ).execute().use { it.body?.string() }
        assertEquals("https://manhwa210.com/", server.takeRequest().getHeader("Referer"))

        // Holý homepageUrl z ReaderViewModel bez "/" -> opravi se na "https://manhwa210.com/"
        server.enqueue(MockResponse().setBody("ok"))
        client.newCall(
            Request.Builder()
                .url("https://img.manhwa210.com/07-03-2025/test.jpg")
                .header("Referer", "https://manhwa210.com")
                .build()
        ).execute().use { it.body?.string() }
        assertEquals("https://manhwa210.com/", server.takeRequest().getHeader("Referer"))

        // Konkretni same-origin Referer kapitoly zustane zachovan
        server.enqueue(MockResponse().setBody("ok"))
        client.newCall(
            Request.Builder()
                .url("https://img.manhwa210.com/07-03-2025/test.jpg")
                .header("Referer", "https://manhwa210.com/manga/stop-smoking/chapter-1")
                .build()
        ).execute().use { it.body?.string() }
        assertEquals(
            "https://manhwa210.com/manga/stop-smoking/chapter-1",
            server.takeRequest().getHeader("Referer"),
        )
    }

    @Test
    fun `matches linksaya suffix CDN and overrides stale komikindo live referer`() {
        for (host in listOf("linksaya.com", "img8.linksaya.com")) {
            val client = clientWithHostRewrite(host)
            server.enqueue(MockResponse().setBody("ok"))
            client.newCall(
                Request.Builder()
                    .url("https://$host/storage/drive/test.jpg")
                    .header("Referer", "https://komikindo.live")
                    .build()
            ).execute().use { it.body?.string() }

            assertEquals("host $host", "https://komikindo.blog/", server.takeRequest().getHeader("Referer"))
        }
    }

    @Test
    fun `overrides mangacrazy referer on cdn mangadistrict com to avoid 429 hotlink block`() {
        val client = clientWithHostRewrite("cdn.mangadistrict.com")
        server.enqueue(MockResponse().setBody("ok"))
        client.newCall(
            Request.Builder()
                .url("https://cdn.mangadistrict.com/publication/manga_test/chapter-16/002.jpg")
                .header("Referer", "https://mangacrazy.net")
                .build()
        ).execute().use { it.body?.string() }

        assertEquals("https://mangadistrict.com/", server.takeRequest().getHeader("Referer"))
    }

    @Test
    fun `adds MangaFire Referer for all mfcdn page shards`() {
        for (host in listOf("k99.mfcdn1.xyz", "m3z.mfcdn2.xyz", "o48.mfcdn3.xyz")) {
            server.enqueue(MockResponse().setBody("ok"))
            val client = clientWithHostRewrite(host)
            client.newCall(
                Request.Builder().url("https://$host/mf/bc/1/01.jpg").build()
            ).execute().use { it.body?.string() }

            val recorded = server.takeRequest()
            assertEquals("host $host", "https://mangafire.to/", recorded.getHeader("Referer"))
        }
    }

    @Test
    fun `adds MangaK Referer for tx and rx page CDNs`() {
        for (host in listOf("tx.tvzkg.org", "rx.qvzra.org")) {
            server.enqueue(MockResponse().setBody("ok"))
            val client = clientWithHostRewrite(host)
            client.newCall(
                Request.Builder().url("https://$host/r/p/abc/01.webp").build()
            ).execute().use { it.body?.string() }

            val recorded = server.takeRequest()
            assertEquals("host $host", "https://mangak.io/", recorded.getHeader("Referer"))
        }
    }
}
