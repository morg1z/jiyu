package com.haise.jiyu.source

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JIYU-28: invalidace překladové cache při splice musí porovnávat stejnou identitu na obou
 * stranách - fill cache ukládá `url<TAB>imageUrl`, splice strana porovnává `imageUrl ?: url`.
 * Inkonzistence by znamenala buď falešné invalidace (pálení LLM kvóty znovupřekladem celé
 * kapitoly), nebo vynechané invalidace (překlad nalepený na špatnou stránku po reindexu).
 */
class FillCacheInvalidationTest {

    @Test
    fun `line with both url and imageUrl yields the imageUrl`() {
        val urls = parseFillCachePageUrls(listOf("https://x/page1\thttps://cdn/img1"))
        assertEquals(listOf("https://cdn/img1"), urls)
    }

    @Test
    fun `dash imageUrl falls back to the url column`() {
        val urls = parseFillCachePageUrls(listOf("https://x/page1\t-"))
        assertEquals(listOf("https://x/page1"), urls)
    }

    @Test
    fun `file crop lines keep their deterministic file identity`() {
        // content-aligned donor crop: filesDir/gapfill/<key>/gap3_a.webp - deterministicke
        // jmeno je invarianta, ktera umoznuje shodu sekvence napric opakovanymi fill operacemi.
        val line = "file:///data/gapfill/k1/gap3_a.webp\tfile:///data/gapfill/k1/gap3_a.webp"
        assertEquals(listOf("file:///data/gapfill/k1/gap3_a.webp"), parseFillCachePageUrls(listOf(line)))
    }

    @Test
    fun `sequence comparison semantics - same sequence means no invalidation`() {
        val lines = listOf(
            "https://h/p1\thttps://cdn/1",
            "https://h/p2\thttps://cdn/2",
            "file:///data/gapfill/k/gap2_a.webp\tfile:///data/gapfill/k/gap2_a.webp",
        )
        val cached = parseFillCachePageUrls(lines)
        // splice strana - pages s temi imageUrl/urly
        val pages = listOf(
            Page(0, "https://h/p1", "https://cdn/1"),
            Page(1, "https://h/p2", "https://cdn/2"),
            Page(2, "file:///data/gapfill/k/gap2_a.webp", "file:///data/gapfill/k/gap2_a.webp"),
        )
        val spliceSide = pages.map { it.imageUrl ?: it.url }
        assertEquals(cached, spliceSide)
    }

    @Test
    fun `sequence comparison semantics - shifted content differs`() {
        val cached = parseFillCachePageUrls(listOf("https://h/p1\t-", "https://h/p2\t-"))
        val shifted = listOf("https://h/p1", "https://donor/inserted", "https://h/p2")
        org.junit.Assert.assertNotEquals(cached, shifted)
    }
}
