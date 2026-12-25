package com.haise.jiyu.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Regresní testy pro READER-07: look-ahead okno webtoon čtečky respektuje omezený režim
 * (úsporný režim / málo RAM / zpoplatněná síť s `prefetchPagesWifiOnly`).
 */
class WebtoonPrefetchPolicyTest {

    @Test
    fun `unconstrained mode keeps 5 ahead and 4 behind lookahead window`() {
        assertEquals(WebtoonPrefetchWindow(ahead = 5, behind = 4), webtoonPrefetchWindow(limitPrefetch = false))
        assertEquals(
            listOf(12, 13, 14, 15, 16, 9, 8, 7, 6),
            computeWebtoonPrefetchIndices(firstVisible = 10, lastVisible = 11, totalItems = 30, limitPrefetch = false),
        )
    }

    @Test
    fun `constrained mode shrinks lookahead window to 1 ahead and 1 behind`() {
        assertEquals(WebtoonPrefetchWindow(ahead = 1, behind = 1), webtoonPrefetchWindow(limitPrefetch = true))
        assertEquals(
            listOf(12, 9),
            computeWebtoonPrefetchIndices(firstVisible = 10, lastVisible = 11, totalItems = 30, limitPrefetch = true),
        )
    }

    @Test
    fun `clamps prefetch indices at chapter boundaries`() {
        assertEquals(
            listOf(1),
            computeWebtoonPrefetchIndices(firstVisible = 0, lastVisible = 0, totalItems = 5, limitPrefetch = true),
        )
        assertEquals(
            listOf(3),
            computeWebtoonPrefetchIndices(firstVisible = 4, lastVisible = 4, totalItems = 5, limitPrefetch = true),
        )
        assertEquals(
            emptyList<Int>(),
            computeWebtoonPrefetchIndices(firstVisible = 0, lastVisible = 0, totalItems = 1, limitPrefetch = false),
        )
        assertEquals(
            emptyList<Int>(),
            computeWebtoonPrefetchIndices(firstVisible = 0, lastVisible = 0, totalItems = 0, limitPrefetch = false),
        )
    }
}
