package com.haise.jiyu.ui.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hláška "zdroj nemá kapitoly" se smí ukázat jen po úspěšném načtení - viz [hasNoReadableChapters]. */
class HasNoReadableChaptersTest {

    private fun check(
        sourceId: String = "mangadex",
        refreshedAt: Long = 1L,
        count: Int = 0,
        refreshing: Boolean = false,
        hasError: Boolean = false,
    ) = hasNoReadableChapters(sourceId, refreshedAt, count, refreshing, hasError)

    @Test
    fun `successful refresh with an empty list is reported`() = assertTrue(check())

    @Test
    fun `list that was never loaded, is loading or failed is not reported`() {
        assertFalse(check(refreshedAt = 0L))
        assertFalse(check(refreshing = true))
        assertFalse(check(hasError = true))
    }

    @Test
    fun `title with chapters and the ComicK catalog are not reported`() {
        assertFalse(check(count = 1))
        assertFalse(check(sourceId = "comick"))
    }
}
