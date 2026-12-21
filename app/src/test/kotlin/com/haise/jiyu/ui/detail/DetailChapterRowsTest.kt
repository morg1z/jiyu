package com.haise.jiyu.ui.detail

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.repository.DuplicatePairKey
import com.haise.jiyu.data.repository.DuplicateUnavailableReason
import com.haise.jiyu.data.repository.DuplicateVerificationResult
import com.haise.jiyu.data.repository.LogicalChapters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailChapterRowsTest {

    private fun chapter(number: Float, id: String = "ch-$number", edition: String = "A") =
        ChapterEntity(id = id, mangaId = edition, sourceId = "src", url = "u", name = "Chapter $number", chapterNumber = number, dateUpload = 0L)

    private fun analysisOf(vararg facts: Pair<Float, String>) = LogicalChapters.analyze(
        facts.map { (n, ed) -> LogicalChapters.ChapterFact(number = n, editionId = ed) },
    )

    private fun gaps(rows: List<DetailChapterRow>) = rows.filterIsInstance<DetailChapterRow.Gap>()
    private fun numbers(rows: List<DetailChapterRow>) = rows.map {
        when (it) {
            is DetailChapterRow.Chapter -> it.entity.chapterNumber
            is DetailChapterRow.Gap -> it.logicalNumber.toFloat()
        }
    }

    @Test
    fun `spec case - A has 23 and 25, B has 24 - gap 24 fillable from B`() {
        val analysis = analysisOf(23f to "A", 25f to "A", 24f to "B")
        val rows = insertGapRows(listOf(chapter(23f), chapter(25f)), analysis, "A", ascending = true)
        assertEquals(listOf(23f, 24f, 25f), numbers(rows))
        val gap = gaps(rows).single()
        assertEquals(24, gap.logicalNumber)
        assertEquals(listOf("B"), gap.fillEditionIds)
    }

    @Test
    fun `missing everywhere is a clear unavailable state`() {
        val analysis = analysisOf(23f to "A", 25f to "A")
        val rows = insertGapRows(listOf(chapter(23f), chapter(25f)), analysis, "A", ascending = true)
        val gap = gaps(rows).single()
        assertEquals(24, gap.logicalNumber)
        assertTrue(gap.fillEditionIds.isEmpty())
    }

    @Test
    fun `descending order inserts gaps in descending positions`() {
        val analysis = analysisOf(22f to "A", 25f to "A")
        val rows = insertGapRows(listOf(chapter(25f), chapter(22f)), analysis, "A", ascending = false)
        assertEquals(listOf(25f, 24f, 23f, 22f), numbers(rows))
    }

    @Test
    fun `multi-gap run inserts every missing logical number`() {
        val analysis = analysisOf(22f to "A", 26f to "A")
        val rows = insertGapRows(listOf(chapter(22f), chapter(26f)), analysis, "A", ascending = true)
        assertEquals(listOf(22f, 23f, 24f, 25f, 26f), numbers(rows))
        assertEquals(3, gaps(rows).size)
    }

    @Test
    fun `no gap before first or after last chapter`() {
        val analysis = analysisOf(23f to "A", 25f to "A", 20f to "B", 30f to "B")
        val rows = insertGapRows(listOf(chapter(23f), chapter(25f)), analysis, "A", ascending = true)
        assertEquals(listOf(23f, 24f, 25f), numbers(rows))
    }

    @Test
    fun `parts x1 x2 count as coverage - no gap row`() {
        val analysis = analysisOf(23.1f to "A", 23.2f to "A", 25f to "A")
        val rows = insertGapRows(
            listOf(chapter(23.1f), chapter(23.2f), chapter(25f)), analysis, "A", ascending = true,
        )
        // 24 chybí všude - ano. Ale 23 je pokryté díly - mezera se nevkládá před 23.x.
        assertEquals(listOf(23.1f, 23.2f, 24f, 25f), numbers(rows))
    }

    @Test
    fun `bonus x5 does not cover and is transparent in the walk`() {
        val analysis = analysisOf(23f to "A", 23.5f to "A", 26f to "A")
        val rows = insertGapRows(
            listOf(chapter(23f), chapter(23.5f), chapter(26f)), analysis, "A", ascending = true,
        )
        // 23.5 je bonus - nepokrývá 24/25 a není boundary. Mezery 24,25 se vloří.
        val gapNumbers = gaps(rows).map { it.logicalNumber }
        assertTrue(24 in gapNumbers && 25 in gapNumbers)
        // Bonusový řádek zůstává v seznamu.
        assertTrue(rows.any { it is DetailChapterRow.Chapter && it.entity.chapterNumber == 23.5f })
    }

    @Test
    fun `zero and negative rows are transparent`() {
        val analysis = analysisOf(0f to "A", 3f to "A")
        val rows = insertGapRows(listOf(chapter(0f), chapter(3f)), analysis, "A", ascending = true)
        // boundary je jen 3 - jediný bod, žádné vkládání.
        assertTrue(gaps(rows).isEmpty())
    }

    @Test
    fun `coverage only by current edition inserts nothing`() {
        // Kapitola 24 existuje v aktuální edici, ale je skrytá (např. jazykovou
        // politikou) - hlásit mezeru nebo "dostupná v A" by bylo zavádějící.
        val analysis = analysisOf(23f to "A", 24f to "A", 25f to "A")
        val rows = insertGapRows(listOf(chapter(23f), chapter(25f)), analysis, "A", ascending = true)
        assertEquals(listOf(23f, 25f), numbers(rows))
    }

    @Test
    fun `volume scoped series never insert`() {
        val analysis = LogicalChapters.analyze(
            listOf(
                LogicalChapters.ChapterFact(number = 1f, volume = "1", editionId = "A"),
                LogicalChapters.ChapterFact(number = 1f, volume = "2", editionId = "A"),
                LogicalChapters.ChapterFact(number = 3f, volume = "1", editionId = "A"),
            ),
        )
        assertTrue(analysis.volumeScoped)
        val rows = insertGapRows(
            listOf(chapter(1f, "c1"), chapter(3f, "c3")), analysis, "A", ascending = true,
        )
        assertTrue(gaps(rows).isEmpty())
    }

    @Test
    fun `null analysis passes chapters through`() {
        val rows = insertGapRows(listOf(chapter(1f), chapter(5f)), null, "A", ascending = true)
        assertEquals(listOf(1f, 5f), numbers(rows))
    }

    @Test
    fun `duplicate scanlators of same number do not reset the boundary`() {
        val analysis = analysisOf(23f to "A", 26f to "A")
        val rows = insertGapRows(
            listOf(chapter(23f, "a"), chapter(23f, "b"), chapter(26f, "c")), analysis, "A", ascending = true,
        )
        assertEquals(listOf(23f, 23f, 24f, 25f, 26f), numbers(rows))
    }

    @Test
    fun `duplication marks key both editions by their own numbers`() {
        val candidate = LogicalChapters.DuplicationCandidate(
            firstNumber = 24f, firstEditionId = "A",
            secondNumber = 25f, secondEditionId = "B",
            evidence = listOf(LogicalChapters.DupEvidence.SameScanlator), confident = false,
        )
        val forA = duplicationMarksForEdition(listOf(candidate), "A")
        val forB = duplicationMarksForEdition(listOf(candidate), "B")
        assertEquals(listOf(24f), forA.keys.toList())
        assertEquals(listOf(25f), forB.keys.toList())
    }

    @Test
    fun `same-edition reupload keys both numbers`() {
        val candidate = LogicalChapters.DuplicationCandidate(
            firstNumber = 24f, firstEditionId = "A",
            secondNumber = 25f, secondEditionId = "A",
            evidence = listOf(LogicalChapters.DupEvidence.SameName("x")), confident = true,
        )
        val marks = duplicationMarksForEdition(listOf(candidate), "A")
        assertEquals(setOf(24f, 25f), marks.keys)
    }

    @Test
    fun `candidates of other editions are not marked`() {
        val candidate = LogicalChapters.DuplicationCandidate(
            firstNumber = 24f, firstEditionId = "B",
            secondNumber = 25f, secondEditionId = "C",
            evidence = emptyList(), confident = false,
        )
        assertTrue(duplicationMarksForEdition(listOf(candidate), "A").isEmpty())
    }

    @Test
    fun `dupMarkerStatusForCandidates povysi overenou duplicitu a utlumi vyvracenou`() {
        val c1 = LogicalChapters.DuplicationCandidate(
            firstNumber = 26f, firstEditionId = "A",
            secondNumber = 28f, secondEditionId = "B",
            evidence = listOf(LogicalChapters.DupEvidence.SameName("Arc")), confident = false,
        )
        val c2 = LogicalChapters.DuplicationCandidate(
            firstNumber = 26f, firstEditionId = "A",
            secondNumber = 29f, secondEditionId = "C",
            evidence = listOf(LogicalChapters.DupEvidence.SameName("Arc")), confident = false,
        )
        val k1Swapped = DuplicatePairKey.of("B", 28f, "A", 26f)
        val k2 = DuplicatePairKey.of(c2)

        assertEquals(DupMarkerStatus.SUSPECTED, dupMarkerStatusForCandidates(listOf(c1), emptyMap()))
        assertEquals(
            DupMarkerStatus.SUSPECTED,
            dupMarkerStatusForCandidates(
                listOf(c1),
                mapOf(k1Swapped to DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.OFFLINE)),
            ),
        )
        assertEquals(
            DupMarkerStatus.VERIFIED,
            dupMarkerStatusForCandidates(
                listOf(c1, c2),
                mapOf(
                    k1Swapped to DuplicateVerificationResult.VerifiedDuplicate(4, 4, 0.94f, 100L),
                    k2 to DuplicateVerificationResult.Refuted(0, 4, 0.22f, 100L),
                ),
            ),
        )
        assertEquals(
            DupMarkerStatus.REFUTED,
            dupMarkerStatusForCandidates(
                listOf(c1, c2),
                mapOf(
                    k1Swapped to DuplicateVerificationResult.Refuted(0, 4, 0.22f, 100L),
                    k2 to DuplicateVerificationResult.Refuted(0, 4, 0.19f, 100L),
                ),
            ),
        )
        assertEquals(
            DupMarkerStatus.SUSPECTED,
            dupMarkerStatusForCandidates(
                listOf(c1, c2),
                mapOf(k1Swapped to DuplicateVerificationResult.Refuted(0, 4, 0.22f, 100L)),
            ),
        )
    }
}
