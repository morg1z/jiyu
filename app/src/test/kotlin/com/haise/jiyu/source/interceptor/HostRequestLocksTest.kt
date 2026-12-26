package com.haise.jiyu.source.interceptor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Jednotkové testy pro [HostRequestLocks] (CF-06): ověřují okamžité odmítnutí pro
 * pozadí (`maxWaiters = 0`), omezení fronty čekajících, časový strop a čistý úklid mapy.
 */
class HostRequestLocksTest {

    @Test
    fun `maxWaiters zero acquires when free and fails fast when contended`() {
        val locks = HostRequestLocks()
        locks.acquire("site.test", maxWaiters = 0, maxWaitMs = 0L, isCancelled = { false }).close()
        assertEquals(0, locks.activeHostCount())

        val holderReady = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val holder = thread {
            locks.acquire("site.test", maxWaiters = 0, maxWaitMs = 0L, isCancelled = { false }).use {
                holderReady.countDown()
                releaseHolder.await(5, TimeUnit.SECONDS)
            }
        }
        assertTrue(holderReady.await(2, TimeUnit.SECONDS))
        try {
            val started = System.nanoTime()
            assertThrows(HostLockContendedException::class.java) {
                locks.acquire("site.test", maxWaiters = 0, maxWaitMs = 0L, isCancelled = { false })
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("Expected immediate fail-fast, took ${elapsedMs}ms", elapsedMs < 200L)
        } finally {
            releaseHolder.countDown()
            holder.join(3000)
        }
        assertEquals(0, locks.activeHostCount())
    }

    @Test
    fun `waiter cap admits up to maxWaiters and rejects excess callers immediately`() {
        val locks = HostRequestLocks()
        val holderReady = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val succeeded = AtomicInteger(0)

        val holder = thread {
            locks.acquire("site.test", isCancelled = { false }).use {
                holderReady.countDown()
                releaseHolder.await(5, TimeUnit.SECONDS)
            }
        }
        assertTrue(holderReady.await(2, TimeUnit.SECONDS))

        val w1 = thread {
            locks.acquire("site.test", maxWaiters = 2, isCancelled = { false }).use {
                succeeded.incrementAndGet()
            }
        }
        val w2 = thread {
            locks.acquire("site.test", maxWaiters = 2, isCancelled = { false }).use {
                succeeded.incrementAndGet()
            }
        }
        // Deterministicky počkat, až jsou oba čekající zapsaní ve frontě zámku.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (locks.waitingCount("site.test") < 2 && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        assertEquals(2, locks.waitingCount("site.test"))

        val t0 = System.nanoTime()
        assertThrows(HostLockContendedException::class.java) {
            locks.acquire("site.test", maxWaiters = 2, isCancelled = { false })
        }
        val rejectMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("Excess waiter should fail immediately, took ${rejectMs}ms", rejectMs < 200L)

        releaseHolder.countDown()
        holder.join(3000)
        w1.join(3000)
        w2.join(3000)

        assertEquals(2, succeeded.get())
        assertEquals(0, locks.activeHostCount())
    }

    @Test
    fun `maxWaitMs stops waiting promptly and releases waiter slot`() {
        val locks = HostRequestLocks()
        val holderReady = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)

        val holder = thread {
            locks.acquire("site.test", isCancelled = { false }).use {
                holderReady.countDown()
                releaseHolder.await(5, TimeUnit.SECONDS)
            }
        }
        assertTrue(holderReady.await(2, TimeUnit.SECONDS))

        val t0 = System.nanoTime()
        assertThrows(HostLockContendedException::class.java) {
            locks.acquire("site.test", isCancelled = { false }, maxWaiters = 1, maxWaitMs = 150L)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertTrue("Timed out waiter should unwind quickly, took ${elapsedMs}ms", elapsedMs in 80L..1500L)

        // Po vypršení času je slot čekajícího zase volný a nový čekající se dostane na řadu.
        val cancelled = AtomicBoolean(false)
        val t = thread {
            Thread.sleep(80)
            cancelled.set(true)
        }
        assertThrows(InterruptedIOException::class.java) {
            locks.acquire("site.test", isCancelled = { cancelled.get() }, maxWaiters = 1, maxWaitMs = 5_000L)
        }
        t.join(2000)
        releaseHolder.countDown()
        holder.join(3000)

        assertEquals(0, locks.activeHostCount())
    }
}
