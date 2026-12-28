package com.haise.jiyu.data.repository

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DebounceAfterFirstTest {

    @Test
    fun `emits first snapshot immediately and debounces subsequent rapid updates`() = runTest {
        val upstream = MutableSharedFlow<Int>(extraBufferCapacity = 16)
        val emitted = mutableListOf<Int>()

        val job = launch {
            upstream.debounceAfterFirst(300L).collect { emitted += it }
        }
        runCurrent()

        // First emission arrives with 0 ms delay (no cold-open latency).
        upstream.tryEmit(1)
        runCurrent()
        assertEquals(listOf(1), emitted)

        // Rapid burst within 300 ms collapses into only the latest value.
        upstream.tryEmit(2)
        advanceTimeBy(100L)
        runCurrent()
        upstream.tryEmit(3)
        advanceTimeBy(100L)
        runCurrent()
        upstream.tryEmit(4)
        advanceTimeBy(299L)
        runCurrent()
        assertEquals(listOf(1), emitted)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(1, 4), emitted)

        job.cancel()
    }

    @Test
    fun `each new collector receives its own immediate first emission`() = runTest {
        val upstream = MutableSharedFlow<String>(replay = 1)
        upstream.tryEmit("initial")
        val debounced = upstream.debounceAfterFirst(300L)

        val firstCollector = mutableListOf<String>()
        val job1 = launch { debounced.collect { firstCollector += it } }
        runCurrent()
        assertEquals(listOf("initial"), firstCollector)
        job1.cancel()

        val secondCollector = mutableListOf<String>()
        val job2 = launch { debounced.collect { secondCollector += it } }
        runCurrent()
        assertEquals(listOf("initial"), secondCollector)
        job2.cancel()
    }
}
