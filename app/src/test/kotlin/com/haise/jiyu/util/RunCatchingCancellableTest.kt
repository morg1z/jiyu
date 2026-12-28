package com.haise.jiyu.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RunCatchingCancellableTest {

    @Test
    fun `returns success when block completes`() {
        val result = runCatchingCancellable { 42 }
        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrNull())
    }

    @Test
    fun `wraps regular exceptions as failure`() {
        val result = runCatchingCancellable { throw IllegalStateException("boom") }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalStateException)
    }

    @Test(expected = CancellationException::class)
    fun `always rethrows CancellationException`() {
        runCatchingCancellable { throw CancellationException("cancelled") }
    }

    @Test(expected = CancellationException::class)
    fun `rethrows CancellationException inside suspend block`() = runBlocking {
        suspend fun cancelledWork(): String {
            throw CancellationException("job cancelled")
        }
        runCatchingCancellable { cancelledWork() }
        Unit
    }
}
