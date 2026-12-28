package com.haise.jiyu.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/**
 * Čistý JVM test rozhodovací logiky [ErrorReporter.isExpectedNoise] - samotné odeslání do
 * Crashlytics/logcatu otestovat nejde (potřebuje Android + Firebase), ale to, CO se za
 * chybu vůbec považuje, ano. A právě na tom záleží: kdyby sem propadl běžný síťový šum,
 * skutečné chyby se v dashboardu utopí a nástroj přestane být k něčemu.
 */
class ErrorReporterTest {

    @Test
    fun `cancelling a coroutine is not an error`() {
        // Uzivatel odlistoval pryc / ViewModel zanikl - normalni rizeni toku, ne defekt.
        assertTrue(ErrorReporter.isExpectedNoise(CancellationException("scope closed")))
    }

    @Test
    fun `network failures are treated as expected noise, not defects`() {
        // Appka leze na desitky cizich webu - vypadek je provozni stav, ne chyba v kodu.
        assertTrue(ErrorReporter.isExpectedNoise(UnknownHostException("no dns")))
        assertTrue(ErrorReporter.isExpectedNoise(SocketTimeoutException("timeout")))
        assertTrue(ErrorReporter.isExpectedNoise(InterruptedIOException("interrupted")))
        assertTrue(ErrorReporter.isExpectedNoise(IOException("socket closed")))
    }

    @Test
    fun `a genuine programming error is reportable`() {
        assertFalse(ErrorReporter.isExpectedNoise(IllegalStateException("bad state")))
        assertFalse(ErrorReporter.isExpectedNoise(NullPointerException()))
        assertFalse(ErrorReporter.isExpectedNoise(IndexOutOfBoundsException("idx 5")))
    }

    @Test
    fun `a malformed server response is reportable, not silently dropped`() {
        // Presne tenhle druh chyby se driv polykal: zdroj zmenil HTML/JSON, parsovani
        // spadlo, appka ukazala prazdny seznam a nikdo se nedozvedel proc.
        assertFalse(ErrorReporter.isExpectedNoise(org.json.JSONException("no value for id")))
        assertFalse(ErrorReporter.isExpectedNoise(NumberFormatException("not a number")))
    }

    @Test
    fun `sanitizeSensitiveText redacts bearer tokens, JWTs, headers, query secrets and provider keys`() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1c2VyLTEyMyIsInJvbGUiOiJhdXRoZW50aWNhdGVkIn0.signaturePayload123"
        val raw = buildString {
            append("Authorization: Bearer super_secret_token_987654; ")
            append("Cookie: cf_clearance=abc123; session=xyz789\n")
            append("URL https://alice:hunter2@proxy.example/cb?access_token=tok123&code=pkce999&page=2 ")
            append("jwt=$jwt ")
            append("keys sk-proj1234567890abcdef gsk_1234567890abcdefgh AIzaSyD1234567890abcdefghij")
        }

        val sanitized = ErrorReporter.sanitizeSensitiveText(raw)

        assertFalse(sanitized.contains("super_secret_token_987654"))
        assertFalse(sanitized.contains("cf_clearance=abc123"))
        assertFalse(sanitized.contains("hunter2"))
        assertFalse(sanitized.contains("tok123"))
        assertFalse(sanitized.contains("pkce999"))
        assertFalse(sanitized.contains("signaturePayload123"))
        assertFalse(sanitized.contains("sk-proj1234567890abcdef"))
        assertFalse(sanitized.contains("gsk_1234567890abcdefgh"))
        assertFalse(sanitized.contains("AIzaSyD1234567890abcdefghij"))
        assertTrue("Non-secret query parameters remain intact", sanitized.contains("page=2"))
    }

    @Test
    fun `sanitizeSensitiveText leaves ordinary diagnostic messages untouched`() {
        val msg = "source:comix:chapterList failed parsing chapter 42 on page 3"
        assertEquals(msg, ErrorReporter.sanitizeSensitiveText(msg))
    }

    @Test
    fun `suppressed exceptions and cyclic references never restore raw diagnostic text`() {
        val outer = IllegalStateException("download failed")
        val nested = IOException("https://example.org?token=private_value", outer)
        outer.addSuppressed(nested)

        val sanitized = ErrorReporter.sanitizeThrowable(outer)
        assertTrue(sanitized.suppressed.single().message.orEmpty().contains("[REDACTED]"))
        assertFalse(sanitized.stackTraceToString().contains("private_value"))
    }

    @Test
    fun `sanitizeThrowable returns original instance when clean and redacts sensitive messages and causes`() {
        val clean = IllegalStateException("chapter list empty for manga 123")
        assertSame(clean, ErrorReporter.sanitizeThrowable(clean))

        val rootCause = RuntimeException("HTTP 401 with Bearer my_secret_oauth_token_12345")
        val outer = IllegalStateException("Failed refresh for https://api.example?refresh_token=ref_999", rootCause)
        val sanitized = ErrorReporter.sanitizeThrowable(outer)

        assertFalse(sanitized.message.orEmpty().contains("ref_999"))
        assertFalse(sanitized.cause?.message.orEmpty().contains("my_secret_oauth_token_12345"))
        assertTrue(sanitized.toString().contains("IllegalStateException"))
        assertTrue(sanitized.cause.toString().contains("RuntimeException"))
    }
}
