package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MangaLinkRecoveryTest {

    private fun sManga(title: String, url: String = "https://example.com/$title") =
        SManga(sourceId = "test", url = url, title = title, coverUrl = null)

    // ── findBestTitleMatch ──────────────────────────────────────────────────

    @Test
    fun `exact case-insensitive match among multiple candidates wins`() {
        val candidates = listOf(sManga("Other Title"), sManga("Solo Leveling"), sManga("Another"))
        val result = findBestTitleMatch(candidates, "solo leveling")
        assertEquals("Solo Leveling", result?.title)
    }

    @Test
    fun `no exact match but exactly one candidate is used`() {
        val candidates = listOf(sManga("Solo Leveling: Ragnarok"))
        val result = findBestTitleMatch(candidates, "Solo Leveling")
        assertEquals("Solo Leveling: Ragnarok", result?.title)
    }

    @Test
    fun `no exact match and multiple candidates gives up`() {
        val candidates = listOf(sManga("Solo Leveling: Ragnarok"), sManga("Solo Leveling Side Story"))
        assertNull(findBestTitleMatch(candidates, "Solo Leveling"))
    }

    @Test
    fun `two exact matches is ambiguous and gives up`() {
        val candidates = listOf(sManga("Solo Leveling", "https://a.com"), sManga("Solo Leveling", "https://b.com"))
        assertNull(findBestTitleMatch(candidates, "Solo Leveling"))
    }

    @Test
    fun `empty candidate list gives up`() {
        assertNull(findBestTitleMatch(emptyList(), "Solo Leveling"))
    }

    // ── planChapterMigration ────────────────────────────────────────────────

    private fun oldChapter(
        id: String,
        number: Float,
        volume: String? = null,
        language: String? = null,
    ) = ChapterEntity(
        id = id, mangaId = "manga-1", sourceId = "test", url = "https://old.com/$id",
        name = "Ch $number", chapterNumber = number, dateUpload = 0L,
        volume = volume, language = language,
    )

    private fun newChapter(
        url: String,
        number: Float,
        volume: String? = null,
        language: String? = null,
    ) = SChapter(
        sourceId = "test", mangaUrl = "https://new.com/manga", url = url,
        name = "Ch $number", chapterNumber = number, dateUpload = 100L,
        volume = volume, language = language,
    )

    @Test
    fun `matching chapter numbers are planned for relink`() {
        val old = listOf(oldChapter("old-1", 1f), oldChapter("old-2", 2f))
        val new = listOf(newChapter("https://new.com/1", 1f), newChapter("https://new.com/2", 2f))

        val plan = planChapterMigration(old, new)

        assertEquals(2, plan.relink.size)
        assertEquals("old-1", plan.relink[0].first.id)
        assertEquals("https://new.com/1", plan.relink[0].second.url)
        assertEquals(0, plan.newOnly.size)
    }

    @Test
    fun `new chapter number with no old match is newOnly`() {
        val old = listOf(oldChapter("old-1", 1f))
        val new = listOf(newChapter("https://new.com/1", 1f), newChapter("https://new.com/2", 2f))

        val plan = planChapterMigration(old, new)

        assertEquals(1, plan.relink.size)
        assertEquals(1, plan.newOnly.size)
        assertEquals(2f, plan.newOnly[0].chapterNumber)
    }

    @Test
    fun `old chapter number with no new match is left out of the plan`() {
        val old = listOf(oldChapter("old-1", 1f), oldChapter("old-2", 2f))
        val new = listOf(newChapter("https://new.com/1", 1f))

        val plan = planChapterMigration(old, new)

        assertEquals(1, plan.relink.size)
        assertEquals("old-1", plan.relink[0].first.id)
    }

    @Test
    fun `ambiguous duplicate chapter numbers in newChapters abort migration instead of dropping chapters`() {
        // SRC-09: duplicitní čísla bez svazku/jazyka nelze bezpečně rozlišit - prázdný plán
        // migraci zruší, místo aby zahodil kapitoly nebo prohodil čtecí postup.
        val old = listOf(oldChapter("old-1", 1f))
        val new = listOf(newChapter("https://new.com/1a", 1f), newChapter("https://new.com/1b", 1f))

        val plan = planChapterMigration(old, new)

        assertEquals(0, plan.relink.size)
        assertEquals(0, plan.newOnly.size)
    }

    @Test
    fun `parser zero-collapse in newChapters aborts migration`() {
        val old = listOf(
            oldChapter("old-1", 0f),
            oldChapter("old-2", 0f),
            oldChapter("old-3", 0f),
            oldChapter("old-4", 0f),
        )
        val new = listOf(
            newChapter("https://new.com/a", 0f),
            newChapter("https://new.com/b", 0f),
            newChapter("https://new.com/c", 0f),
            newChapter("https://new.com/d", 0f),
        )

        val plan = planChapterMigration(old, new)

        assertEquals(0, plan.relink.size)
        assertEquals(0, plan.newOnly.size)
    }

    @Test
    fun `volume restarts pair each chapter to its matching volume without drops or cross-wiring`() {
        val old = listOf(
            oldChapter("v1c1", 1f, volume = "1"),
            oldChapter("v1c2", 2f, volume = "1"),
            oldChapter("v2c1", 1f, volume = "2"),
            oldChapter("v2c2", 2f, volume = "2"),
        )
        val new = listOf(
            newChapter("https://new.com/v1/1", 1f, volume = "Vol. 01"),
            newChapter("https://new.com/v1/2", 2f, volume = "Vol. 01"),
            newChapter("https://new.com/v2/1", 1f, volume = "Vol. 02"),
            newChapter("https://new.com/v2/2", 2f, volume = "Vol. 02"),
        )

        val plan = planChapterMigration(old, new)

        assertEquals(4, plan.relink.size)
        assertEquals(0, plan.newOnly.size)
        assertEquals(
            mapOf(
                "v1c1" to "https://new.com/v1/1",
                "v1c2" to "https://new.com/v1/2",
                "v2c1" to "https://new.com/v2/1",
                "v2c2" to "https://new.com/v2/2",
            ),
            plan.relink.associate { it.first.id to it.second.url },
        )
    }

    @Test
    fun `multi-language same chapter numbers pair per language`() {
        val old = listOf(
            oldChapter("en-1", 1f, language = "en"),
            oldChapter("cs-1", 1f, language = "cs"),
            oldChapter("en-2", 2f, language = "EN"),
            oldChapter("cs-2", 2f, language = "CS"),
        )
        val new = listOf(
            newChapter("https://new.com/en/1", 1f, language = "en"),
            newChapter("https://new.com/cs/1", 1f, language = "cs"),
            newChapter("https://new.com/en/2", 2f, language = "en"),
            newChapter("https://new.com/cs/2", 2f, language = "cs"),
        )

        val plan = planChapterMigration(old, new)

        assertEquals(4, plan.relink.size)
        assertEquals(0, plan.newOnly.size)
        assertEquals(
            mapOf(
                "en-1" to "https://new.com/en/1",
                "cs-1" to "https://new.com/cs/1",
                "en-2" to "https://new.com/en/2",
                "cs-2" to "https://new.com/cs/2",
            ),
            plan.relink.associate { it.first.id to it.second.url },
        )
    }

    @Test
    fun `explicitly different volumes or languages are never cross-wired`() {
        val old = listOf(
            oldChapter("v1c1", 1f, volume = "1", language = "en"),
            oldChapter("en-2", 2f, language = "en"),
        )
        val new = listOf(
            newChapter("https://new.com/v2/1", 1f, volume = "2", language = "en"),
            newChapter("https://new.com/vi/2", 2f, language = "vi"),
        )

        val plan = planChapterMigration(old, new)

        assertEquals(0, plan.relink.size)
        assertEquals(2, plan.newOnly.size)
    }

    @Test
    fun `unique chapter numbers still pair across sources when only one side carries volume or language`() {
        val old = listOf(oldChapter("old-1", 1f), oldChapter("old-2", 2f))
        val new = listOf(
            newChapter("https://new.com/1", 1f, volume = "1", language = "en"),
            newChapter("https://new.com/2", 2f, volume = "1", language = "en"),
        )

        val plan = planChapterMigration(old, new)

        assertEquals(2, plan.relink.size)
        assertEquals(0, plan.newOnly.size)
    }

    @Test
    fun `chapter numbers that differ only by float rounding noise still match`() {
        // Simuluje Double->Float (zaloha) vs String->Float (zivy zdroj) zaokrouhlovaci sum -
        // presna Float rovnost by tohle vyhodnotila jako DVE ruzne kapitoly (duplikat).
        val old = listOf(oldChapter("old-1", 1.005f))
        val new = listOf(newChapter("https://new.com/1", 1.0051f))

        val plan = planChapterMigration(old, new)

        assertEquals(1, plan.relink.size)
        assertEquals("old-1", plan.relink[0].first.id)
        assertEquals(0, plan.newOnly.size)
    }

    @Test
    fun `genuinely different chapter numbers are still NOT matched`() {
        val old = listOf(oldChapter("old-1", 1.1f))
        val new = listOf(newChapter("https://new.com/1", 1.2f))

        val plan = planChapterMigration(old, new)

        assertEquals(0, plan.relink.size)
        assertEquals(1, plan.newOnly.size)
    }
}
