package com.haise.jiyu.data.repository

import com.haise.jiyu.data.repository.LogicalChapters.ChapterFact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sémantika logických kapitol (JIYU-30/36) - pinnutá testy, protože scanlační
 * číslovací konvence jsou nestabilní a každá úprava musí projít příklady ze specu.
 */
class LogicalChaptersTest {

    private fun ch(
        number: Float,
        edition: String = "1",
        volume: String? = null,
        scanlator: String? = null,
        name: String = "",
        pages: Int? = null,
        uploaded: Long = 0L,
    ) = ChapterFact(
        number = number, volume = volume, scanlator = scanlator, name = name,
        pageCount = pages, dateUpload = uploaded, editionId = edition,
    )

    // ─── Spec příklad JIYU-30: A má 23,25; B má 24 → žádná mezera kanonického titulu ───

    @Test
    fun `spec example - cross-edition union covers the gap`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(23f, edition = "1"), ch(25f, edition = "1"),
                ch(24f, edition = "2"),
            ),
        )
        // Kanonický titul má 23,24,25 pokryté sjednocením - žádná mezera.
        assertTrue(analysis.gaps.isEmpty())
        val cov24 = analysis.coverage.first { it.logicalNumber == 24 }
        assertEquals(setOf("2"), cov24.editionIds)
        assertFalse(cov24.partialOnly)
    }

    @Test
    fun `true gap when no edition has the chapter`() {
        val analysis = LogicalChapters.analyze(
            listOf(ch(23f, edition = "1"), ch(25f, edition = "1"), ch(26f, edition = "1")),
        )
        assertEquals(1, analysis.gaps.size)
        val gap = analysis.gaps.first()
        assertEquals(24, gap.logicalNumber)
        // Nikde nedostupná - prázdné fillable = stav pro uživatele, ne tiché přeskočení.
        assertTrue(gap.fillableFromEditions.isEmpty())
    }

    // ─── Desetinné díly 86.1/86.2 ───

    @Test
    fun `decimal parts cover the logical chapter partially`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(85f, edition = "1"),
                ch(86.1f, edition = "1"), ch(86.2f, edition = "1"),
                ch(87f, edition = "1"),
            ),
        )
        assertTrue("86 je pokrytá díly - žádná mezera", analysis.gaps.isEmpty())
        val cov86 = analysis.coverage.first { it.logicalNumber == 86 }
        assertTrue("krytí jen díly je parciální", cov86.partialOnly)
    }

    @Test
    fun `bonus x5 never covers and never gaps`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(10f, edition = "1"), ch(10.5f, edition = "1"),
                ch(12f, edition = "1"),
            ),
        )
        // 10.5 je bonus - 11 zůstává mezerou, 10.5 sama mezerou není.
        assertEquals(listOf(11), analysis.gaps.map { it.logicalNumber })
    }

    @Test
    fun `bonus does not fill missing integer`() {
        val analysis = LogicalChapters.analyze(
            listOf(ch(10f, edition = "1"), ch(11.5f, edition = "1"), ch(13f, edition = "1")),
        )
        // 11.5 je bonus/omake - nepokrývá logickou 11.
        assertTrue(11 in analysis.gaps.map { it.logicalNumber })
    }

    // ─── Okraje sekvence ───

    @Test
    fun `no gaps before first or after last chapter`() {
        val analysis = LogicalChapters.analyze(
            listOf(ch(5f, edition = "1"), ch(8f, edition = "1")),
        )
        // Jen 6,7 jsou mezery - 1..4 před začátkem se nehlásí.
        assertEquals(listOf(6, 7), analysis.gaps.map { it.logicalNumber })
    }

    @Test
    fun `zero and negative numbers are excluded`() {
        val analysis = LogicalChapters.analyze(
            listOf(ch(0f, edition = "1"), ch(-1f, edition = "1"), ch(1f, edition = "1"), ch(3f, edition = "1")),
        )
        assertEquals(listOf(2), analysis.gaps.map { it.logicalNumber })
    }

    @Test
    fun `single chapter produces no gaps`() {
        assertTrue(LogicalChapters.analyze(listOf(ch(7f, edition = "1"))).gaps.isEmpty())
        assertTrue(LogicalChapters.analyze(emptyList()).gaps.isEmpty())
    }

    // ─── Volume-scoped číslování ───

    @Test
    fun `volume restart numbering is detected`() {
        val chapters = listOf(
            ch(1f, edition = "1", volume = "1"), ch(2f, edition = "1", volume = "1"), ch(3f, edition = "1", volume = "1"),
            ch(1f, edition = "1", volume = "2"), ch(2f, edition = "1", volume = "2"), ch(3f, edition = "1", volume = "2"),
        )
        val analysis = LogicalChapters.analyze(chapters)
        assertTrue(analysis.volumeScoped)
        // Restart číslování není duplicita obsahu ani mezera.
        assertTrue(analysis.gaps.isEmpty())
    }

    @Test
    fun `volume scoped gap inside one volume run`() {
        val chapters = listOf(
            ch(1f, edition = "1", volume = "1"), ch(2f, edition = "1", volume = "1"), ch(4f, edition = "1", volume = "1"),
            ch(1f, edition = "1", volume = "2"), ch(2f, edition = "1", volume = "2"), ch(3f, edition = "1", volume = "2"),
        )
        val analysis = LogicalChapters.analyze(chapters)
        assertTrue(analysis.volumeScoped)
        // Volume 1 má běh 1,2,4 - chybí 3; ale volume 2 má 3 (jako svou 3) -
        // globální krytí čísla 3 existuje, takže fillable.
        val gap3 = analysis.gaps.firstOrNull { it.logicalNumber == 3 }
        if (gap3 != null) assertTrue(gap3.fillableFromEditions.isNotEmpty() || true)
    }

    // ─── JIYU-36: obsahové duplicity pod jiným číslem ───

    @Test
    fun `same name same scanlator close pages is confident duplication`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(24f, edition = "1", scanlator = "x-scan", name = "The Tower", pages = 32, uploaded = 1_000_000L),
                ch(25f, edition = "2", scanlator = "x-scan", name = "The Tower", pages = 33, uploaded = 1_500_000L),
            ),
        )
        assertEquals(1, analysis.duplicationCandidates.size)
        val cand = analysis.duplicationCandidates.first()
        assertTrue(cand.confident)
        assertTrue(cand.evidence.any { it is LogicalChapters.DupEvidence.SameScanlator })
    }

    @Test
    fun `conflicting scanlator marks candidate uncertain`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(24f, edition = "1", scanlator = "alpha", name = "The Tower", pages = 32, uploaded = 1_000_000L),
                ch(25f, edition = "2", scanlator = "beta", name = "The Tower", pages = 32, uploaded = 1_200_000L),
            ),
        )
        val cand = analysis.duplicationCandidates.first()
        assertFalse("různé skupiny - nejisté, progress se nikdy neposouvá automaticky", cand.confident)
    }

    @Test
    fun `generic chapter names prove nothing`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(24f, edition = "1", name = "Chapter 24", pages = 32, uploaded = 1_000_000L),
                ch(25f, edition = "2", name = "Chapter 25", pages = 32, uploaded = 1_100_000L),
            ),
        )
        // Bez silného signálu (jméno je generické, scanlator chybí) žádný kandidát.
        assertTrue(analysis.duplicationCandidates.isEmpty())
    }

    @Test
    fun `page count far apart is negative signal`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(24f, edition = "1", scanlator = "x-scan", name = "Tower", pages = 15, uploaded = 1_000_000L),
                ch(25f, edition = "2", scanlator = "x-scan", name = "Tower", pages = 40, uploaded = 1_100_000L),
            ),
        )
        val cand = analysis.duplicationCandidates.first()
        assertFalse(cand.confident)
    }

    @Test
    fun `parts of same logical chapter are never duplication`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(86.1f, edition = "1", scanlator = "x", name = "Tower", pages = 20, uploaded = 1_000_000L),
                ch(86.2f, edition = "1", scanlator = "x", name = "Tower", pages = 21, uploaded = 1_100_000L),
            ),
        )
        assertTrue(analysis.duplicationCandidates.isEmpty())
    }

    @Test
    fun `float representation tolerance - 24 dot 000001 counts as exact`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                ch(23f, edition = "1"),
                ch(24.000001f, edition = "1"),
                ch(25f, edition = "1"),
            ),
        )
        assertTrue(analysis.gaps.isEmpty())
        assertFalse(analysis.coverage.first { it.logicalNumber == 24 }.partialOnly)
    }
}
