package com.haise.jiyu.ui.browse

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.comick.ComicKSearchFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SavedFilterPresetsTest {

    @Test
    fun `round-trips MangaFilter including excludes`() {
        val original = MangaFilter(
            status = "ongoing",
            year = 2024,
            sortBy = "latest",
            sortAscending = true,
            genres = listOf("action", "fantasy"),
            excludeGenres = listOf("horror"),
            tags = listOf("isekai"),
            excludeTags = listOf("ntr"),
            demographic = listOf("seinen"),
            comicTypes = listOf("manhwa"),
            minChapters = 50,
            createdRangeDays = 30,
        )
        val restored = decodeMangaFilter(encodeMangaFilter(original))
        assertEquals(original, restored)
    }

    @Test
    fun `round-trips ComicKSearchFilters including excludes`() {
        val original = ComicKSearchFilters(
            genres = listOf("action"),
            excludeGenres = listOf("gore"),
            tags = listOf("magic"),
            excludeTags = listOf("harem"),
            demographics = listOf(1, 3),
            countries = listOf("kr"),
            status = 1,
            contentRating = "safe",
            minChapters = 25,
            yearFrom = 2020,
            yearTo = 2026,
            sortBy = "rating",
        )
        val restored = decodeComicKFilters(encodeComicKFilters(original))
        assertEquals(original, restored)
        assertTrue(original.isActive)
        assertTrue(ComicKSearchFilters(excludeGenres = listOf("gore")).isActive)
        assertTrue(ComicKSearchFilters(excludeTags = listOf("harem")).isActive)
    }

    @Test
    fun `handles corrupt preset JSON and enforces cap`() {
        assertEquals(emptyList<SavedFilterPreset>(), decodeSavedFilterPresets("{not-json"))
        assertNull(decodeMangaFilter("broken"))
        var list = emptyList<SavedFilterPreset>()
        repeat(MAX_SAVED_FILTER_PRESETS + 10) { i ->
            list = addOrReplacePreset(list, "comick", "Preset $i", "{}", nowMs = i.toLong())
        }
        assertEquals(MAX_SAVED_FILTER_PRESETS, list.size)
        val roundTripped = decodeSavedFilterPresets(encodeSavedFilterPresets(list))
        assertEquals(list, roundTripped)
    }
}
