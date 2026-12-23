package com.haise.jiyu.di

import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpsUpgradeInterceptorTest {

    private fun clientCapturing(captured: MutableList<HttpUrl>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(HttpsUpgradeInterceptor())
            // Terminální interceptor - nic neodchází na síť, jen zaznamenáme finální URL.
            .addInterceptor { chain ->
                captured += chain.request().url
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("ok".toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()

    @Test
    fun `http url se povysi na https`() {
        val captured = mutableListOf<HttpUrl>()
        clientCapturing(captured).newCall(
            // Typický tvar cover URL z mfcdn family - holé http, query token se nesmí ztratit.
            Request.Builder().url("http://fmcdn.mfcdn.net/store/manga/106/cover.jpg?token=abc123").build()
        ).execute().close()

        assertEquals(1, captured.size)
        assertTrue(captured[0].isHttps)
        assertEquals("fmcdn.mfcdn.net", captured[0].host)
        assertEquals("/store/manga/106/cover.jpg", captured[0].encodedPath)
        assertEquals("token=abc123", captured[0].query)
    }

    @Test
    fun `https url projde beze zmeny`() {
        val captured = mutableListOf<HttpUrl>()
        clientCapturing(captured).newCall(
            Request.Builder().url("https://example.com/x.png").build()
        ).execute().close()

        assertEquals("https", captured[0].scheme)
        assertEquals("example.com", captured[0].host)
    }
}
