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
}
