package com.haise.jiyu.util

import com.haise.jiyu.ui.components.SearchHighlightBackground
import com.haise.jiyu.ui.components.SearchHighlightTextColor
import com.haise.jiyu.ui.components.buildHighlightedTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchHighlightTest {

    private fun matchedPieces(text: String, query: String): List<String> =
        findSearchHighlightRanges(text, query).map { text.substring(it.first, it.last + 1) }

    @Test
    fun `highlights single prefix word case-insensitively`() {
        assertEquals(listOf("Solo"), matchedPieces("Solo Leveling", "solo"))
    }

    @Test
    fun `highlights contiguous multi-word phrase as a single merged span`() {
        assertEquals(listOf("Solo Lev"), matchedPieces("Solo Leveling", "solo lev"))
    }

    @Test
    fun `highlights non-contiguous typed words separately`() {
        assertEquals(listOf("Solo", "Tower"), matchedPieces("Solo Farming in the Tower", "solo tower"))
        assertEquals(listOf("Solo", "Leveling"), matchedPieces("Solo Leveling", "leveling solo"))
    }

    @Test
    fun `single-character query only highlights word starts, not mid-word letters`() {
        assertEquals(listOf("S"), matchedPieces("Assassin's Solo", "s"))
        assertEquals(listOf("S"), matchedPieces("Solo Leveling", "s"))
    }

    @Test
    fun `handles diacritics in both NFC and NFD forms without index drift`() {
        assertEquals(listOf("Café"), matchedPieces("Café Terrace", "cafe"))
        val nfd = "Poke\u0301mon Adventures"
        assertEquals(listOf("Poke\u0301mon"), matchedPieces(nfd, "pokemon"))
    }

    @Test
    fun `blank query produces no highlights`() {
        assertTrue(findSearchHighlightRanges("Solo Leveling", "").isEmpty())
        assertTrue(findSearchHighlightRanges("Solo Leveling", "   ").isEmpty())
        assertTrue(buildHighlightedTitle("Solo Leveling", "").spanStyles.isEmpty())
    }

    @Test
    fun `prioritizePrefixMatches puts prefix titles first and preserves relative order inside each tier`() {
        val raw = listOf(
            "Other Alt Title",
            "I Level Up Alone: Solo",
            "The Solo Leveling Side Story",
            "Solo Leveling",
            "Solo Max-Level Newbie",
        )
        val ranked = prioritizePrefixMatches(raw, "solo") { it }

        assertEquals(
            listOf(
                "Solo Leveling",
                "Solo Max-Level Newbie",
                "I Level Up Alone: Solo",
                "The Solo Leveling Side Story",
                "Other Alt Title",
            ),
            ranked,
        )
    }

    @Test
    fun `prefix ranking tolerates punctuation differences and orders all tiers cleanly`() {
        assertEquals(0, searchPrefixRank("Re:Zero - Starting Life in Another World", "re zero"))
        assertEquals(1, searchPrefixRank("The Solo Leveling", "solo lev"))
        assertEquals(1, searchPrefixRank("Omniscient Solo Reader", "solo"))
        assertEquals(2, searchPrefixRank("Prosoloist Chronicles", "solo"))
        assertEquals(3, searchPrefixRank("Prosoloist Levitation", "solo lev"))
        assertEquals(4, searchPrefixRank("Completely Different", "solo"))
    }

    @Test
    fun `buildHighlightedTitle applies yellow highlighter background and dark contrast text`() {
        val annotated = buildHighlightedTitle("Solo Farming in the Tower", "solo tower")
        assertEquals("Solo Farming in the Tower", annotated.text)
        assertEquals(2, annotated.spanStyles.size)
        val first = annotated.spanStyles[0]
        val second = annotated.spanStyles[1]
        assertEquals(0, first.start)
        assertEquals(4, first.end)
        assertEquals(SearchHighlightBackground, first.item.background)
        assertEquals(SearchHighlightTextColor, first.item.color)
        assertEquals(20, second.start)
        assertEquals(25, second.end)
        assertEquals(SearchHighlightBackground, second.item.background)
    }

    @Test
    fun `filterAndPrioritizePrefixMatches matches legacy filter-sort-take in a single pass`() {
        val pool = listOf(
            "Completely Different",
            "Prosoloist Chronicles",
            "The Solo Leveling Side Story",
            "Solo Farming in the Tower",
            "Solo Leveling",
            "I Level Up Alone: Solo",
            "Solo Max-Level Newbie",
            "Another Unrelated",
        )
        for (query in listOf("s", "solo", "solo lev", "   ")) {
            val expected = if (query.isBlank()) {
                emptyList()
            } else {
                prioritizePrefixMatches(pool.filter { searchPrefixRank(it, query) <= 2 }, query) { it }.take(4)
            }
            var titleReads = 0
            val actual = filterAndPrioritizePrefixMatches(pool, query, maxRank = 2, limit = 4) {
                titleReads++
                it
            }
            assertEquals("Mismatch for query '$query'", expected, actual)
            assertTrue("Expected single-pass O(N) reads, got $titleReads for ${pool.size} items", titleReads <= pool.size)
        }
    }
}
