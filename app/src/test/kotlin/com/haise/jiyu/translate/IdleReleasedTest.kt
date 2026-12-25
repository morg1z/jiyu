package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Modely překladu zůstávaly v paměti až do konce procesu (audit OCR-11). */
class IdleReleasedTest {

    private class Model : AutoCloseable {
        var closed = false
        override fun close() { closed = true }
    }

    private var now = 0L
    private var shrinks = 0
    private val scheduled = ArrayDeque<Pair<Long, () -> Unit>>()
    private val loaded = mutableListOf<Model>()

    private val holder = IdleReleased(
        idleMillis = 60_000L,
        nowMillis = { now },
        schedule = { delay, check -> scheduled += (now + delay) to check },
        afterClose = { shrinks++ },
    ) { Model().also { loaded += it } }

    private fun advanceTo(time: Long) {
        now = time
        while (scheduled.isNotEmpty() && scheduled.first().first <= now) scheduled.removeFirst().second()
    }

    @Test
    fun `unused model is closed after the idle time and loaded again on demand`() {
        holder.use { }
        advanceTo(59_000)
        assertFalse(loaded.single().closed)

        advanceTo(60_000)
        assertTrue(loaded.single().closed)

        holder.use { assertFalse(it.closed) }
        assertEquals(2, loaded.size)
    }

    @Test
    fun `repeated use keeps one model and one pending check`() {
        repeat(50) { i -> advanceTo(i * 10_000L); holder.use { } }

        assertEquals(1, loaded.size)
        assertEquals(1, scheduled.size)
        assertFalse(loaded.single().closed)
    }

    @Test
    fun `model in use is never closed`() {
        holder.use { model ->
            holder.use { }
            advanceTo(600_000)
            holder.releaseIfUnused()
            holder.invalidate()
            assertFalse(model.closed)
        }
        assertTrue("invalidated model closes with its last user", loaded.single().closed)
    }

    @Test
    fun `memory pressure closes an unused model at once`() {
        holder.use { }

        holder.releaseIfUnused()

        assertTrue(loaded.single().closed)
        advanceTo(60_000)
        assertEquals(1, loaded.size)
        assertEquals("memory is handed back once per closed model", 1, shrinks)
    }

    @Test
    fun `failed use still gives the model back`() {
        runCatching { holder.use { error("inference failed") } }

        advanceTo(60_000)

        assertTrue(loaded.single().closed)
    }
}
