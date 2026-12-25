package com.haise.jiyu.source.interceptor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Ciste JVM testy sady CF-chranenych hostu pro [CloudflareWarmup] - perzistence v JSON
 * (`{"host": lastFailAtMs}`), backoff po selhani, uceni novych hostu a samo-cisteni.
 */
class CloudflareWarmupTest {

    private val backoff = TimeUnit.MINUTES.toMillis(30)
    private val now = 1_000_000_000L

    // ── mergeWarmupHost ─────────────────────────────────────────────────────

    @Test
    fun `merge adds a new host with zero fail time`() {
        val json = mergeWarmupHost(null, "a.example")
        assertEquals(setOf("a.example"), warmupHostsDue(json, now, backoff).toSet())
    }

    @Test
    fun `merge keeps existing fail timestamp`() {
        val failed = markWarmupFailed(null, "a.example", now)
        val merged = mergeWarmupHost(failed, "a.example")
        // lastFailAt se nesmi prepsat na 0 - host zustane v backoffu.
        assertTrue(warmupHostsDue(merged, now + 1, backoff).isEmpty())
    }

    @Test
    fun `merge is idempotent`() {
        val once = mergeWarmupHost(null, "a.example")
        assertEquals(once, mergeWarmupHost(once, "a.example"))
    }

    // ── markWarmupFailed ────────────────────────────────────────────────────

    @Test
    fun `failed host enters backoff and leaves it after it expires`() {
        val json = markWarmupFailed(null, "a.example", now)
        assertTrue(warmupHostsDue(json, now + backoff - 1, backoff).isEmpty())
        assertEquals(listOf("a.example"), warmupHostsDue(json, now + backoff, backoff))
    }

    // ── removeWarmupHost ────────────────────────────────────────────────────

    @Test
    fun `remove drops the host from the set`() {
        val json = mergeWarmupHost(null, "a.example")
        val removed = removeWarmupHost(json, "a.example")
        assertTrue(warmupHostsDue(removed, now, backoff).isEmpty())
    }

    @Test
    fun `remove on missing host is a no-op`() {
        val json = mergeWarmupHost(null, "a.example")
        assertEquals(setOf("a.example"), warmupHostsDue(removeWarmupHost(json, "b.example"), now, backoff).toSet())
    }

    // ── warmupHostsDue ──────────────────────────────────────────────────────

    @Test
    fun `nothing is warmed up until the user meets a protected site`() {
        assertTrue(warmupHostsDue(null, now, backoff).isEmpty())
        assertTrue(warmupHostsDue("{tohle neni json", now, backoff).isEmpty())
    }

    @Test
    fun `learned hosts survive in the persisted json`() {
        var json: String? = null
        json = mergeWarmupHost(json, "cdn.example")
        json = mergeWarmupHost(json, "page.example")
        assertEquals(listOf("cdn.example", "page.example"), warmupHostsDue(json, now, backoff))
    }

    @Test
    fun `a host that never failed stays due regardless of backoff`() {
        val json = mergeWarmupHost(null, "a.example")
        assertEquals(listOf("a.example"), warmupHostsDue(json, now + TimeUnit.DAYS.toMillis(30), backoff))
    }

    @Test
    fun `backoff applies per host`() {
        val json = markWarmupFailed(mergeWarmupHost(null, "b.example"), "a.example", now)
        assertEquals(listOf("b.example"), warmupHostsDue(json, now + 1, backoff))
        assertTrue(isWarmupBackedOff(json, "a.example", now + 1, backoff))
        assertFalse(isWarmupBackedOff(json, "a.example", now + backoff, backoff))
        assertFalse(isWarmupBackedOff(json, "unknown.example", now, backoff))
    }

    @Test
    fun `hosts absent from json are not due`() {
        val json = mergeWarmupHost(null, "a.example")
        assertFalse(warmupHostsDue(json, now, backoff).contains("b.example"))
    }

    // ── obtainClearance (audit CF-01) ───────────────────────────────────────

    @Test
    fun `warm-up never hands the challenge to the user even with the app in foreground`() {
        for (hasUi in listOf(true, false)) {
            var silentRuns = 0
            val cookies = obtainClearance(
                allowDialog = false,
                hasUi = hasUi,
                silent = { silentRuns++; null },
                dialog = { throw AssertionError("warm-up opened a dialog, hasUi=$hasUi") },
            )
            assertEquals(null, cookies)
            assertEquals(1, silentRuns)
        }
    }

    @Test
    fun `manual solve still reaches the dialog`() {
        assertEquals("d", obtainClearance(true, hasUi = true, silent = { throw AssertionError("silent first") }, dialog = { "d" }))
        assertEquals("d", obtainClearance(true, hasUi = false, silent = { null }, dialog = { "d" }))
        assertEquals("s", obtainClearance(true, hasUi = false, silent = { "s" }, dialog = { throw AssertionError("dialog after success") }))
    }
}
