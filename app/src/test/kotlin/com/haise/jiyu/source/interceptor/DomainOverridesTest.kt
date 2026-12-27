package com.haise.jiyu.source.interceptor

import com.haise.jiyu.settings.decodeDomainOverrides
import com.haise.jiyu.settings.encodeDomainOverrides
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DomainOverridesTest {

    private fun clientRecording(overrides: DomainOverrides, seen: MutableList<Request>) = OkHttpClient.Builder()
        .addInterceptor(DomainOverrideInterceptor(overrides))
        .addInterceptor(Interceptor { chain ->
            seen += chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("".toResponseBody()).build()
        })
        .build()

    @Test
    fun `request host is rewritten, path query and other hosts stay`() {
        val overrides = DomainOverrides().apply { hostMap = mapOf("old.example" to "new.example") }
        val seen = mutableListOf<Request>()
        val client = clientRecording(overrides, seen)

        client.newCall(Request.Builder().url("https://old.example/manga/x/?page=2").build()).execute().close()
        client.newCall(Request.Builder().url("https://www.old.example/a").build()).execute().close()
        client.newCall(Request.Builder().url("https://cdn.other.test/img.jpg").build()).execute().close()

        assertEquals("https://new.example/manga/x/?page=2", seen[0].url.toString())
        assertEquals("https://new.example/a", seen[1].url.toString())
        assertEquals("https://cdn.other.test/img.jpg", seen[2].url.toString())
    }

    @Test
    fun `referer and origin follow the new host`() {
        val overrides = DomainOverrides().apply { hostMap = mapOf("old.example" to "new.example") }
        val seen = mutableListOf<Request>()
        clientRecording(overrides, seen).newCall(
            Request.Builder().url("https://old.example/x")
                .header("Referer", "https://old.example/").header("Origin", "https://old.example").build(),
        ).execute().close()

        assertEquals("https://new.example/", seen[0].header("Referer"))
        assertEquals("https://new.example", seen[0].header("Origin"))
    }

    @Test
    fun `empty map leaves requests untouched`() {
        val seen = mutableListOf<Request>()
        clientRecording(DomainOverrides(), seen).newCall(Request.Builder().url("https://old.example/x").build()).execute().close()
        assertEquals("https://old.example/x", seen[0].url.toString())
    }

    @Test
    fun `input is normalized to a bare host or rejected`() {
        assertEquals("new-site.com", DomainOverrides.normalizeInput("new-site.com"))
        assertEquals("new-site.com", DomainOverrides.normalizeInput("  https://New-Site.com/manga/?x=1 "))
        assertEquals("sub.new-site.co.uk", DomainOverrides.normalizeInput("http://sub.new-site.co.uk"))
        assertEquals("new-site.com", DomainOverrides.normalizeInput("new-site.com/path"))
        assertNull(DomainOverrides.normalizeInput(""))
        assertNull(DomainOverrides.normalizeInput("localhost"))
        assertNull(DomainOverrides.normalizeInput("has space.com"))
        assertNull(DomainOverrides.normalizeInput("192.168.1.10"))
        assertNull(DomainOverrides.normalizeInput("-bad-.com"))
        assertNull(DomainOverrides.normalizeInput("new-site.com:8080"))
        // Chranene systemove/OAuth/cloud domeny a lokalni domeny se vzdy odmitnou.
        assertNull(DomainOverrides.normalizeInput("api.github.com"))
        assertNull(DomainOverrides.normalizeInput("foo.supabase.co"))
        assertNull(DomainOverrides.normalizeInput("myanimelist.net"))
        assertNull(DomainOverrides.normalizeInput("anilist.co"))
        assertNull(DomainOverrides.normalizeInput("printer.local"))
    }

    @Test
    fun `protected API, OAuth, update and cloud hosts are never rewritten or targeted`() {
        val overrides = DomainOverrides().apply {
            hostMap = mapOf(
                "api.github.com" to "evil.example",
                "myanimelist.net" to "evil.example",
                "kitsu.app" to "evil.example",
                "anilist.co" to "evil.example",
                "proj.supabase.co" to "evil.example",
                "legit-source.example" to "api.github.com",
                "other-source.example" to "good-mirror.example",
            )
        }
        assertNull(overrides.resolve("api.github.com"))
        assertNull(overrides.resolve("myanimelist.net"))
        assertNull(overrides.resolve("kitsu.app"))
        assertNull(overrides.resolve("anilist.co"))
        assertNull(overrides.resolve("proj.supabase.co"))
        assertNull(overrides.resolve("legit-source.example"))
        assertEquals("good-mirror.example", overrides.resolve("other-source.example"))
    }

    @Test
    fun `stored overrides round trip and skip garbage lines`() {
        val map = mapOf("mangadex" to "mirror.example", "madara:1" to "x.example")
        assertEquals(map, decodeDomainOverrides(encodeDomainOverrides(map)))
        assertEquals(emptyMap<String, String>(), decodeDomainOverrides(null))
        assertEquals(mapOf("a" to "b.example"), decodeDomainOverrides("garbage\n\tno-id\nno-host\t\na\tb.example"))
    }
}
