package com.haise.jiyu.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinHasherTest {

    @Test
    fun `valid pin lengths and blank rejection`() {
        assertFalse(PinHasher.isValidPin(""))
        assertFalse(PinHasher.isValidPin("   "))
        assertFalse(PinHasher.isValidPin("123"))
        assertTrue(PinHasher.isValidPin("1234"))
        assertTrue(PinHasher.isValidPin("12345678"))
        assertTrue(PinHasher.isValidPin("1234567890123456"))
        assertFalse(PinHasher.isValidPin("12345678901234567"))
    }

    @Test
    fun `hash verifies matching pin and rejects wrong pin`() {
        val stored = PinHasher.hash("4829".toCharArray())
        assertTrue(stored.startsWith("v1:${PinHasher.DEFAULT_ITERATIONS}:"))
        assertTrue(PinHasher.verify("4829".toCharArray(), stored))
        assertFalse(PinHasher.verify("4828".toCharArray(), stored))
        assertFalse(PinHasher.verify("48290".toCharArray(), stored))
    }

    @Test
    fun `same pin produces different salted hashes`() {
        val h1 = PinHasher.hash("1357".toCharArray())
        val h2 = PinHasher.hash("1357".toCharArray())
        assertNotEquals(h1, h2)
        assertTrue(PinHasher.verify("1357".toCharArray(), h1))
        assertTrue(PinHasher.verify("1357".toCharArray(), h2))
    }

    @Test
    fun `malformed or weak iteration hashes are rejected`() {
        assertFalse(PinHasher.verify("1234".toCharArray(), ""))
        assertFalse(PinHasher.verify("1234".toCharArray(), "v2:120000:aaaa:bbbb"))
        assertFalse(PinHasher.verify("1234".toCharArray(), "v1:1000:AAAAAAAAAAAAAAAAAAAAAA==:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="))
        assertFalse(PinHasher.verify("1234".toCharArray(), "v1:120000:not-base64!:bad"))
    }

    @Test
    fun `throttle escalates lockout after five failed attempts and caps at 300s`() {
        assertEquals(0L, AppLockThrottle.lockoutDurationMs(0))
        assertEquals(0L, AppLockThrottle.lockoutDurationMs(4))
        assertEquals(15_000L, AppLockThrottle.lockoutDurationMs(5))
        assertEquals(30_000L, AppLockThrottle.lockoutDurationMs(6))
        assertEquals(60_000L, AppLockThrottle.lockoutDurationMs(7))
        assertEquals(120_000L, AppLockThrottle.lockoutDurationMs(8))
        assertEquals(240_000L, AppLockThrottle.lockoutDurationMs(9))
        assertEquals(300_000L, AppLockThrottle.lockoutDurationMs(10))
        assertEquals(300_000L, AppLockThrottle.lockoutDurationMs(50))
    }
}
