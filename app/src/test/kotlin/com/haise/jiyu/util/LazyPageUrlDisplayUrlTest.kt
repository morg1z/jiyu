package com.haise.jiyu.util

import com.haise.jiyu.source.Page
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * LazyPageUrl.displayUrlFor - sdilena cache-key logika readeru i detail prefetchu.
 * Coil klic musi byt identicky v obou spotrebicich, jinak se spekulativni prefetch
 * stranek mine (stahne obrazek pod jinym klicem, nez pod jakym ho reader pozdeji hleda).
 */
class LazyPageUrlDisplayUrlTest {

    @Test
    fun `resolved imageUrl wins over lazy url`() {
        val page = Page(3, "https://x/page3", imageUrl = "https://cdn/img3.jpg")
        assertEquals("https://cdn/img3.jpg", LazyPageUrl.displayUrlFor(page, "madara"))
    }

    @Test
    fun `blank imageUrl falls back to encoded lazy url`() {
        val page = Page(3, "https://x/page3", imageUrl = "  ")
        assertEquals(
            LazyPageUrl.encode("madara", 3, "https://x/page3"),
            LazyPageUrl.displayUrlFor(page, "madara"),
        )
    }

    @Test
    fun `plain url gets lazy-encoded with source and index`() {
        val page = Page(0, "https://x/p1")
        val encoded = LazyPageUrl.displayUrlFor(page, "madara")
        assertEquals("https://x/p1#jiyu_lazy=madara/0", encoded)
    }

    @Test
    fun `already marked url is not double-wrapped`() {
        val marked = LazyPageUrl.encode("donor-src", 7, "https://x/p7")
        val page = Page(2, marked)
        assertEquals(marked, LazyPageUrl.displayUrlFor(page, "madara"))
    }

    @Test
    fun `blank everything yields empty string`() {
        val page = Page(0, "")
        assertEquals("", LazyPageUrl.displayUrlFor(page, "madara"))
    }
}
