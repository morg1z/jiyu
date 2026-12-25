package com.haise.jiyu.util

import com.haise.jiyu.R
import com.haise.jiyu.source.SourceRateLimitedException
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ErrorMessagesTest {

    @Test
    fun `toFriendlyError maps every exception class to its typed string resource`() {
        assertEquals(
            FriendlyError.Resource(R.string.error_rate_limited_seconds, listOf(45L)),
            SourceRateLimitedException(45_000L).toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_rate_limited_generic),
            SourceRateLimitedException(0L).toFriendlyError(),
        )
        assertEquals(FriendlyError.Resource(R.string.error_no_network), NoNetworkException().toFriendlyError())
        assertEquals(FriendlyError.Resource(R.string.error_unknown_host), UnknownHostException("x").toFriendlyError())
        assertEquals(FriendlyError.Resource(R.string.error_timeout), SocketTimeoutException("x").toFriendlyError())
        assertEquals(
            FriendlyError.Resource(R.string.error_cloudflare_blocked),
            CloudflareBlockedException("h", "u").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_cloudflare_protected),
            CloudflareProtectedException("h", "u").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Literal("Custom parse error"),
            SourceParseException("Custom parse error", "u").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_chapter_preview_only),
            ChapterPreviewOnlyException("u").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_auth_required),
            AuthRequiredException("s", "u").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_interactive_action_required),
            InteractiveActionRequiredException("s", "u").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_source_moved, listOf("new.example")),
            SourceMovedException("s", "new.example").toFriendlyError(),
        )
        assertEquals(FriendlyError.Resource(R.string.error_invalid_response), JSONException("bad").toFriendlyError())
        assertEquals(FriendlyError.Resource(R.string.error_http_forbidden), IOException("HTTP 403").toFriendlyError())
        assertEquals(
            FriendlyError.Resource(R.string.error_http_not_found, listOf(404)),
            IOException("HTTP 404").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_http_server, listOf(503)),
            IOException("HTTP 503").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_http_generic, listOf(418)),
            IOException("HTTP 418").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_network_generic),
            IOException("reset").toFriendlyError(),
        )
        assertEquals(
            FriendlyError.Resource(R.string.error_unexpected, listOf("IllegalStateException")),
            IllegalStateException().toFriendlyError(),
        )
    }

    @Test
    fun `rate limited with known retry-after shows seconds to wait`() {
        val message = SourceRateLimitedException(45_000L).toFriendlyMessage()
        assertEquals("Příliš mnoho požadavků - zkus to znovu za 45s", message)
    }

    @Test
    fun `rate limited without retry-after shows generic wait message`() {
        val message = SourceRateLimitedException(0L).toFriendlyMessage()
        assertEquals("Příliš mnoho požadavků - zkus to znovu za chvíli", message)
    }

    @Test
    fun `sub-second retry-after still rounds up to at least 1s`() {
        val message = SourceRateLimitedException(400L).toFriendlyMessage()
        assertEquals("Příliš mnoho požadavků - zkus to znovu za 1s", message)
    }

    @Test
    fun `typed source exceptions keep their own user-facing message instead of generic network error`() {
        assertEquals(
            "Seznam kapitol nenalezen (změněné HTML?)",
            SourceParseException("Seznam kapitol nenalezen (změněné HTML?)", "https://example.com/a").toFriendlyMessage(),
        )
        assertEquals("Zdroj vyžaduje přihlášení", AuthRequiredException("src", "https://example.com").toFriendlyMessage())
        assertEquals("Zdroj vyžaduje akci na webu", InteractiveActionRequiredException("src", "https://example.com").toFriendlyMessage())
        assertEquals("Web se přestěhoval na new.example", SourceMovedException("src", "new.example").toFriendlyMessage())
        assertEquals("Zdroj poskytuje mimo svůj web jen ukázku kapitoly", ChapterPreviewOnlyException("https://example.com").toFriendlyMessage())
    }

    @Test
    fun `http status errors distinguish site failures from missing internet`() {
        assertEquals("Web zamítl přístup (HTTP 403)", IOException("HTTP 403 při načítání https://x.test").toFriendlyMessage())
        assertEquals("Stránka na webu neexistuje (HTTP 404)", IOException("HTTP 404 při načítání https://x.test").toFriendlyMessage())
        assertEquals("Server zdroje má výpadek (HTTP 503)", IOException("HTTP 503 při načítání https://x.test").toFriendlyMessage())
        assertEquals("Server zdroje má výpadek (HTTP 500)", IOException("MangaDex API chyba 500: https://x.test").toFriendlyMessage())
        assertEquals("Chyba sítě - zkontroluj připojení k internetu", IOException("connection reset").toFriendlyMessage())
    }

    @Test
    fun `json parse failure gets a Czech message instead of raw exception text`() {
        val msg = JSONException("Value <html> of type java.lang.String cannot be converted to JSONObject").toFriendlyMessage()
        assertTrue(msg.contains("neplatnou odpověď"))
    }
}
