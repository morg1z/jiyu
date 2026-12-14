package com.haise.jiyu.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JIYU-104: kontrakt serializované fronty startovních úloh.
 *
 * Pinuje přesně body specu "oddělit od zobrazení UI, omezit konkurenci, neskrývat chyby":
 *  - před signálem UI neběží nic,
 *  - po signálu běží úlohy sériově v registračním pořadí (žádné překryvání),
 *  - selhání úlohy nezastaví frontu (chyba se reportuje, ne polyká),
 *  - proces bez UI frontu otevře fallbackem (práce se neztratí).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StartupTaskQueueTest {

    private fun queueIn(scope: TestScope, reports: MutableList<String> = mutableListOf()): StartupTaskQueue =
        StartupTaskQueue(
            scope,
            delayMs = { ms -> kotlinx.coroutines.delay(ms) },
            reportError = { ctx, _ -> reports += ctx },
            trace = {},
        )

    @Test
    fun `pred UI signalem se nespusti zadna uloha`() = runTest {
        val q = queueIn(this)
        val ran = mutableListOf<String>()
        q.schedule(listOf(
            StartupTaskQueue.StartupTask("a") { ran += "a" },
        ))
        // Menší než fallback - bez UI signalu se nesmí spustit nic.
        testScheduler.advanceTimeBy(StartupTaskQueue.FALLBACK_NO_UI_MS - 1)
        assertTrue("před UI/fallbackem nesmí běžet nic", ran.isEmpty())
    }

    @Test
    fun `po UI signalu a grace bezou ulohy seriove v poradi registrace`() = runTest {
        val q = queueIn(this)
        val events = mutableListOf<String>()
        val gate2 = CompletableDeferred<Unit>()
        q.schedule(listOf(
            StartupTaskQueue.StartupTask("first") {
                events += "first-start"
                gate2.await() // zablokuje dokončení první úlohy
                events += "first-end"
            },
            StartupTaskQueue.StartupTask("second") { events += "second" },
        ))
        q.onUiReady()
        testScheduler.advanceTimeBy(StartupTaskQueue.GRACE_AFTER_UI_MS + 1)
        testScheduler.runCurrent()
        assertEquals(listOf("first-start"), events)
        // Druhá úloha čeká, dokud první neskončí - serializace, ne konkurence.
        gate2.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("first-start", "first-end", "second"), events)
    }

    @Test
    fun `selhani ulohy nezastavi frontu a pokracuje se dalsi`() = runTest {
        val reports = mutableListOf<String>()
        val q = queueIn(this, reports)
        val ran = mutableListOf<String>()
        q.schedule(listOf(
            StartupTaskQueue.StartupTask("boom") { throw IllegalStateException("test failure") },
            StartupTaskQueue.StartupTask("after") { ran += "after" },
        ))
        q.onUiReady()
        testScheduler.advanceTimeBy(StartupTaskQueue.GRACE_AFTER_UI_MS + 1)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("after"), ran)
        // Neskrývat chyby: selhání je reportováno pod tagem úlohy.
        assertEquals(listOf("startupTask:boom"), reports)
    }

    @Test
    fun `bez UI signalu se fronta otevre fallbackem`() = runTest {
        val q = queueIn(this)
        val ran = mutableListOf<String>()
        q.schedule(listOf(
            StartupTaskQueue.StartupTask("a") { ran += "a" },
        ))
        testScheduler.advanceTimeBy(StartupTaskQueue.FALLBACK_NO_UI_MS + StartupTaskQueue.GRACE_AFTER_UI_MS + 1)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a"), ran)
    }

    @Test
    fun `opakovany UI signal je idempotentni`() = runTest {
        val q = queueIn(this)
        val ran = mutableListOf<String>()
        q.schedule(listOf(StartupTaskQueue.StartupTask("a") { ran += "a" }))
        q.onUiReady()
        q.onUiReady()
        q.onUiReady()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("a"), ran)
    }
}
