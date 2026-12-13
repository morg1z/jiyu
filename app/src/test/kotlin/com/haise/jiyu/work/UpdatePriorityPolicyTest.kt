package com.haise.jiyu.work

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JIYU-108: adaptivni intervaly kontroly aktualizaci - aktivni titly casteji, neaktivni
 * zustavaji na uzivatelskem zakladu, zdrojove podlahy (ComicK 24h) se nikdy nepodejdou.
 */
class UpdatePriorityPolicyTest {

    private val now = 1_000_000_000_000L
    private val base12h = 12L * 60 * 60 * 1000

    @Test
    fun `recently read title gets the short active interval`() {
        val lastRead = now - 60 * 60 * 1000L // pred hodinu
        assertEquals(
            UpdatePriorityPolicy.ACTIVE_INTERVAL_MS,
            UpdatePriorityPolicy.effectiveIntervalMs(lastRead, now, base12h),
        )
    }

    @Test
    fun `title read a week ago stays on the user base interval`() {
        val lastRead = now - 7L * 24 * 60 * 60 * 1000
        assertEquals(base12h, UpdatePriorityPolicy.effectiveIntervalMs(lastRead, now, base12h))
    }

    @Test
    fun `never-read title stays on the user base interval`() {
        assertEquals(base12h, UpdatePriorityPolicy.effectiveIntervalMs(0L, now, base12h))
    }

    @Test
    fun `active interval wins over any longer user base`() {
        // min() semantika: i pri 6h uzivatelskem zakladu dostane aktivne cteny titul 30min
        // interval - adaptace je smysl funkce (JIYU-108), aktivita ale nikdy neprodlouzi
        // cekani nad uzivateluv zaklad.
        val base6h = 6L * 60 * 60 * 1000
        val lastRead = now - 60 * 60 * 1000L
        assertEquals(
            UpdatePriorityPolicy.ACTIVE_INTERVAL_MS,
            UpdatePriorityPolicy.effectiveIntervalMs(lastRead, now, base6h),
        )
    }

    @Test
    fun `active title checked 10 minutes ago is not due yet`() {
        val lastRead = now - 60 * 60 * 1000L
        val lastRefresh = now - 10 * 60 * 1000L
        assertFalse(UpdatePriorityPolicy.isDue(lastRead, lastRefresh, now, base12h))
    }

    @Test
    fun `active title checked 31 minutes ago is due`() {
        val lastRead = now - 60 * 60 * 1000L
        val lastRefresh = now - 31 * 60 * 1000L
        assertTrue(UpdatePriorityPolicy.isDue(lastRead, lastRefresh, now, base12h))
    }

    @Test
    fun `inactive title checked 13 hours ago is due on the 12h base`() {
        val lastRead = now - 30L * 24 * 60 * 60 * 1000
        val lastRefresh = now - 13L * 60 * 60 * 1000
        assertTrue(UpdatePriorityPolicy.isDue(lastRead, lastRefresh, now, base12h))
    }

    @Test
    fun `inactive title checked 5 hours ago is not due on the 12h base`() {
        val lastRead = now - 30L * 24 * 60 * 60 * 1000
        val lastRefresh = now - 5L * 60 * 60 * 1000
        assertFalse(UpdatePriorityPolicy.isDue(lastRead, lastRefresh, now, base12h))
    }

    @Test
    fun `source floor wins over the active interval`() {
        // ComicK varianta: i aktivne cteny titul se zdrojovou 24h podlahou se kontroluje
        // nejdrive po 24h - rate-limit ochrana zdroje ma prednost pred cerstvosti.
        val lastRead = now - 60 * 60 * 1000L
        val floor24h = 24L * 60 * 60 * 1000
        val lastRefresh = now - 2L * 60 * 60 * 1000 // pred 2h - bez podlahy by due bylo
        assertFalse(UpdatePriorityPolicy.isDue(lastRead, lastRefresh, now, base12h, sourceFloorMs = floor24h))
        val oldRefresh = now - 25L * 60 * 60 * 1000
        assertTrue(UpdatePriorityPolicy.isDue(lastRead, oldRefresh, now, base12h, sourceFloorMs = floor24h))
    }

    @Test
    fun `never-refreshed title is always due`() {
        assertTrue(UpdatePriorityPolicy.isDue(0L, 0L, now, base12h))
    }
}
