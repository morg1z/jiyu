package com.haise.jiyu.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Multi-tag typ obsahu ("MANGA|NOVEL") - smíšené zdroje jako Tsundoku (novely i manga
 * v jednom katalogu) mají být viditelné ve filtrech obou kategorií, ale per-titul
 * stamping a behaviorální větve scraperu řídí jen primární (první) složka.
 */
class ContentTypeMultiTagTest {

    @Test
    fun `primary of plain type is the type itself`() {
        assertEquals("MANGA", primaryContentType("MANGA"))
        assertEquals("NOVEL", primaryContentType("NOVEL"))
    }

    @Test
    fun `primary of multi tag is the first component`() {
        assertEquals("MANGA", primaryContentType("MANGA|NOVEL"))
        assertEquals("NOVEL", primaryContentType("NOVEL|MANGA"))
    }

    @Test
    fun `primary never returns pipe remainder even with multiple components`() {
        assertEquals("MANGA", primaryContentType("MANGA|NOVEL|COMIC"))
    }

    @Test
    fun `includes matches plain type exactly like equality did`() {
        assertTrue(contentTypeIncludes("NOVEL", "NOVEL"))
        assertTrue(contentTypeIncludes("COMIC", "COMIC"))
        assertFalse(contentTypeIncludes("NOVEL", "COMIC"))
        assertFalse(contentTypeIncludes("MANGA", "NOVEL"))
    }

    @Test
    fun `includes matches any component of multi tag`() {
        assertTrue(contentTypeIncludes("MANGA|NOVEL", "MANGA"))
        assertTrue(contentTypeIncludes("MANGA|NOVEL", "NOVEL"))
        assertFalse(contentTypeIncludes("MANGA|NOVEL", "COMIC"))
    }

    @Test
    fun `includes does not match substrings of longer tokens`() {
        // "MANGA" nesmí matchnout uvnitř tokenů - jen celé složky (MANHWA/MANHUA
        // jsou samostatné typy, ne shluky).
        assertFalse(contentTypeIncludes("MANHWA", "MANGA"))
        assertFalse(contentTypeIncludes("MANHUA", "MANGA"))
    }

    @Test
    fun `includes tolerates whitespace and case`() {
        assertTrue(contentTypeIncludes("MANGA | NOVEL", "novel"))
        assertTrue(contentTypeIncludes("manga|novel", "MANGA"))
    }
}
