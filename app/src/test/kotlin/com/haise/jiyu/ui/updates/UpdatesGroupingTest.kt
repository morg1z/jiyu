package com.haise.jiyu.ui.updates

import com.haise.jiyu.data.db.UpdateItem
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JIYU-107: grupy feedu aktualizací musí být chronologické i když je vstup řazený
 * podle objevení (discoveredAt), ne podle publikace.
 */
class UpdatesGroupingTest {

    private fun item(id: String, dateUpload: Long, chapterNumber: Float = 1f) = UpdateItem(
        chapterId = id, chapterName = id, chapterNumber = chapterNumber,
        dateUpload = dateUpload, mangaId = "m", mangaTitle = "t", coverUrl = null,
        sourceId = "s", read = false,
    )

    // Dny jako "dayN" - testovaci dayKey mapuje timestamp/86400000 na label
    private val dayKey: (Long) -> String = { ts -> "day${ts / 86_400_000L}" }
    private val DAY = 86_400_000L

    @Test
    fun `groups are chronological even when discovery order is scrambled`() {
        // Regresni scenar: kapitola z day5 objevena pozde (scanlation doběhla později)
        // je ve feedu POD cerstvejsimi - bez razeni grup by "day5" vyskočil pred "day10".
        val scrambledByDiscovery = listOf(
            item("a", 10 * DAY + 100),   // day10, objeveno nejdriv
            item("b", 5 * DAY + 200),    // day5, objeveno pozdeji
            item("c", 12 * DAY + 300),   // day12, objeveno mezitim
        )
        val groups = groupUpdatesByDate(scrambledByDiscovery, "no-date", dayKey)
        assertEquals(listOf("day12", "day10", "day5"), groups.map { it.first })
    }

    @Test
    fun `items within a day group are ordered by publish time descending`() {
        val sameDay = 10 * DAY
        val updates = listOf(
            item("early", sameDay + 1000),
            item("late", sameDay + 9000),
            item("mid", sameDay + 5000),
        )
        val groups = groupUpdatesByDate(updates, "no-date", dayKey)
        assertEquals(listOf("late", "mid", "early"), groups.single().second.map { it.chapterId })
    }

    @Test
    fun `undated chapters go last sorted by chapter number descending`() {
        val updates = listOf(
            item("nodate-old", 0, chapterNumber = 3f),
            item("dated", 5 * DAY),
            item("nodate-new", 0, chapterNumber = 7f),
        )
        val groups = groupUpdatesByDate(updates, "no-date", dayKey)
        assertEquals(listOf("day5", "no-date"), groups.map { it.first })
        assertEquals(listOf("nodate-new", "nodate-old"), groups[1].second.map { it.chapterId })
    }

    @Test
    fun `empty input produces no groups`() {
        assertEquals(emptyList<Pair<String, List<UpdateItem>>>(), groupUpdatesByDate(emptyList(), "no-date", dayKey))
    }

    @Test
    fun `two items on the same day share one group regardless of discovery distance`() {
        val updates = listOf(
            item("a", 10 * DAY + 100),
            item("other-day", 3 * DAY),
            item("b", 10 * DAY + 200),
        )
        val groups = groupUpdatesByDate(updates, "no-date", dayKey)
        assertEquals(2, groups.size)
        assertEquals(listOf("b", "a"), groups[0].second.map { it.chapterId })
    }
}
