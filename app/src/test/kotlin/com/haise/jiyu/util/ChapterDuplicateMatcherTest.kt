package com.haise.jiyu.util

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit testy multi-page podobnostní logiky pro on-demand obsahovou verifikaci duplicit (JIYU-36).
 */
class ChapterDuplicateMatcherTest {

    private fun sig(rows: Int, value: (Int) -> Triple<Float, Float, Float>): RowSignature {
        val data = FloatArray(rows * 3)
        for (r in 0 until rows) {
            val (m, l, rr) = value(r)
            data[r * 3] = m
            data[r * 3 + 1] = l
            data[r * 3 + 2] = rr
        }
        return RowSignature(rows, data)
    }

    /** Deterministický profil "stránky" podle seed ID – hladká kresba s asymetrií vlevo/vpravo. */
    private fun storyPage(seed: Int, rows: Int = 120, noise: Float = 0f): RowSignature {
        val phase = seed * 1.37f
        val freq1 = 0.08f + (seed % 5) * 0.023f
        val freq2 = 0.19f + (seed % 7) * 0.017f
        return sig(rows) { r ->
            val t1 = r * freq1 + phase
            val t2 = r * freq2 + phase * 1.7f
            val m = (128f + 55f * sin(t1) + 35f * cos(t2) + noise).coerceIn(0f, 255f)
            val asym = 34f * sin(t1 * 0.65f + seed * 0.9f) + 18f * cos(t2 * 0.5f)
            val left = (m + asym - noise * 0.5f).coerceIn(0f, 255f)
            val right = (m - asym + noise * 0.5f).coerceIn(0f, 255f)
            Triple(m, left, right)
        }
    }

    /** Sloučí dva po sobě jdoucí profily do jednoho vysokého webtoon pásu. */
    private fun concat(top: RowSignature, bottom: RowSignature): RowSignature {
        val data = FloatArray((top.rows + bottom.rows) * 3)
        System.arraycopy(top.data, 0, data, 0, top.data.size)
        System.arraycopy(bottom.data, 0, data, top.data.size, bottom.data.size)
        return RowSignature(top.rows + bottom.rows, data)
    }

    private fun blankPage(rows: Int = 120): RowSignature =
        sig(rows) { Triple(250f, 250f, 250f) }

    // ─── Vzorkování kotevních stránek (vynechání cover/intro a outro) ────────

    @Test
    fun `selectAnchorIndices preskoci cover na indexu 0 i outro na konci`() {
        val anchors20 = ChapterDuplicateMatcher.selectAnchorIndices(20)
        assertEquals(4, anchors20.size)
        assertFalse("index 0 (cover/intro) nesmí být kotva", 0 in anchors20)
        assertFalse("poslední index (credits) nesmí být kotva", 19 in anchors20)
        assertEquals(anchors20.sorted(), anchors20)
        assertTrue(anchors20.first() >= 2 && anchors20.last() <= 17)
    }

    @Test
    fun `selectAnchorIndices pro kratke kapitoly 4 az 6 vybere jen vnitrni stranky`() {
        assertEquals(listOf(1, 2), ChapterDuplicateMatcher.selectAnchorIndices(4))
        assertEquals(listOf(1, 2, 3), ChapterDuplicateMatcher.selectAnchorIndices(5))
        assertEquals(listOf(1, 2, 3, 4), ChapterDuplicateMatcher.selectAnchorIndices(6))
    }

    @Test
    fun `selectAnchorIndices pro mene nez 3 stranky vraci prazdno - nerozhoduje z coveru`() {
        assertTrue(ChapterDuplicateMatcher.selectAnchorIndices(0).isEmpty())
        assertTrue(ChapterDuplicateMatcher.selectAnchorIndices(1).isEmpty())
        assertTrue(ChapterDuplicateMatcher.selectAnchorIndices(2).isEmpty())
        // 3 stránky = 2 ne-cover stránky (1, 2), index 0 se přeskočí.
        assertEquals(listOf(1, 2), ChapterDuplicateMatcher.selectAnchorIndices(3))
    }

    @Test
    fun `progressiveTargetBatches zacina proporcnimi indexy a respektuje rozpocet`() {
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(20) // [4, 8, 11, 15]
        val batches = ChapterDuplicateMatcher.progressiveTargetBatches(anchors, 20, 20, shiftTolerance = 2, maxBudget = 14)
        assertTrue(batches.isNotEmpty())
        assertEquals(anchors, batches.first())
        val all = batches.flatten()
        assertEquals("bez duplicitních stažení", all.distinct().size, all.size)
        assertTrue("nepřekročí rozpočet", all.size <= 14)
    }

    // ─── Multi-page vyhodnocení ──────────────────────────────────────────────

    @Test
    fun `totozna kapitola s rekompresnim sumem je VERIFIED_DUPLICATE`() {
        val pagesA = (0 until 20).associateWith { storyPage(100 + it) }
        val pagesB = (0 until 20).associateWith { storyPage(100 + it, noise = 4.5f) }
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(20)

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 20, 20, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.VERIFIED_DUPLICATE, eval.verdict)
        assertEquals(4, eval.comparedPages)
        assertEquals(4, eval.matchedPages)
        assertTrue("averageScore=${eval.averageScore}", eval.averageScore >= 0.85f)
    }

    @Test
    fun `stejny cover a credits ale ruzny vnitrni dej je REFUTED`() {
        val sharedCover = storyPage(999)
        val sharedCredits = storyPage(888)
        val pagesA = (0 until 16).associateWith { i ->
            when (i) {
                0 -> sharedCover
                15 -> sharedCredits
                else -> storyPage(100 + i)
            }
        }
        val pagesB = (0 until 16).associateWith { i ->
            when (i) {
                0 -> sharedCover
                15 -> sharedCredits
                else -> storyPage(500 + i)
            }
        }
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(16)
        assertFalse(0 in anchors)
        assertFalse(15 in anchors)

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 16, 16, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.REFUTED, eval.verdict)
        assertEquals(4, eval.comparedPages)
        assertEquals(0, eval.matchedPages)
    }

    @Test
    fun `duplicita s 2 extra intro strankami v jedne edici se overi pres shift okno`() {
        // Edice A: 18 příběhových stránek (0..17).
        // Edice B: [ExtraCover, ExtraCredit, ...stejných 18 stránek] (20 stránek, posun +2).
        val story = (0 until 18).map { storyPage(200 + it) }
        val pagesA = story.indices.associateWith { story[it] }
        val listB = listOf(storyPage(901), storyPage(902)) + story
        val pagesB = listB.indices.associateWith { listB[it] }
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(pagesA.size)

        val eval = ChapterDuplicateMatcher.evaluate(anchors, pagesA.size, pagesB.size, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.VERIFIED_DUPLICATE, eval.verdict)
        assertEquals(4, eval.matchedPages)
        assertEquals(4, eval.comparedPages)
    }

    @Test
    fun `jinak rezany webtoon (2x vyssi pasy v B) se potvrdi pres strip fallback`() {
        // Edice A: 12 stránek po 100 řádcích.
        // Edice B: 6 sloučených pásů po 200 řádcích (stejný obsah, jiné řezání).
        val slicesA = (0 until 12).map { storyPage(300 + it, rows = 100) }
        val stripsB = (0 until 6).map { i -> concat(slicesA[i * 2], slicesA[i * 2 + 1]) }
        val pagesA = slicesA.indices.associateWith { slicesA[it] }
        val pagesB = stripsB.indices.associateWith { stripsB[it] }
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(slicesA.size)

        val eval = ChapterDuplicateMatcher.evaluate(anchors, slicesA.size, stripsB.size, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.VERIFIED_DUPLICATE, eval.verdict)
        assertTrue("očekávána strip shoda", eval.details.any { it.mode == ChapterDuplicateMatcher.MatchMode.STRIP })
        assertTrue(eval.matchedPages >= 3)
    }

    @Test
    fun `jinak rezany webtoon s posunutymi rezy uprostred stranek se potvrdi`() {
        // Stejný spojitý pás 1200 řádků: A řeže po 100 řádcích (12 stránek),
        // B řeže po 200 řádcích posunuto o 50 řádků (hranice řezu padá přímo doprostřed stránek A).
        val fullStream = storyPage(42, rows = 1200)
        fun slice(from: Int, len: Int): RowSignature {
            val data = FloatArray(len * 3)
            System.arraycopy(fullStream.data, from * 3, data, 0, len * 3)
            return RowSignature(len, data)
        }
        val pagesA = (0 until 12).associateWith { i -> slice(i * 100, 100) }
        val pagesB = (0 until 6).associateWith { i ->
            val start = (i * 200 + 50).coerceAtMost(1000)
            slice(start, 200)
        }
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(12)

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 12, 6, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.VERIFIED_DUPLICATE, eval.verdict)
        assertTrue(eval.matchedPages >= 3)
    }

    @Test
    fun `cizi jinak rezany webtoon je REFUTED`() {
        val slicesA = (0 until 12).map { storyPage(300 + it, rows = 100) }
        val foreignB = (0 until 6).map { i ->
            concat(storyPage(700 + i * 2, rows = 100), storyPage(700 + i * 2 + 1, rows = 100))
        }
        val pagesA = slicesA.indices.associateWith { slicesA[it] }
        val pagesB = foreignB.indices.associateWith { foreignB[it] }
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(slicesA.size)

        val eval = ChapterDuplicateMatcher.evaluate(anchors, slicesA.size, foreignB.size, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.REFUTED, eval.verdict)
        assertEquals(0, eval.matchedPages)
    }

    @Test
    fun `opakujici se periodicky vzor v delsi strance neprojde pres distant margin`() {
        // Jedna perioda 12 řádků zopakovaná dokola v obou profilech jiné délky –
        // vzdálené offsety skórují stejně vysoko, takže distantMargin == 0 -> odmítnuto.
        fun periodic(rows: Int): RowSignature = sig(rows) { r ->
            val p = r % 12
            val m = if (p < 6) 40f else 210f
            Triple(m, (m + 20f).coerceAtMost(255f), (m - 20f).coerceAtLeast(0f))
        }
        val cmp = ChapterDuplicateMatcher.compareSignatures(periodic(60), periodic(180))
        assertNotNull(cmp)
        assertNull("periodický vzor nesmí projít jako strip match", cmp!!.second)
    }

    @Test
    fun `jedina shodna vnitrni stranka ze 4 (napr recap) je INCONCLUSIVE, nikdy VERIFIED`() {
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(20) // [4, 8, 11, 15]
        val pagesA = (0 until 20).associateWith { storyPage(100 + it) }
        val pagesB = (0 until 20).associateWith { i ->
            if (i == anchors.first()) storyPage(100 + i) else storyPage(600 + i)
        }

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 20, 20, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.INCONCLUSIVE, eval.verdict)
        assertEquals(1, eval.matchedPages)
        assertEquals(4, eval.comparedPages)
    }

    @Test
    fun `polovicni shoda 2 ze 4 je INCONCLUSIVE`() {
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(20)
        val pagesA = (0 until 20).associateWith { storyPage(100 + it) }
        val pagesB = (0 until 20).associateWith { i ->
            if (i == anchors[0] || i == anchors[1]) storyPage(100 + i) else storyPage(600 + i)
        }

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 20, 20, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.INCONCLUSIVE, eval.verdict)
        assertEquals(2, eval.matchedPages)
        assertEquals(4, eval.comparedPages)
    }

    @Test
    fun `3 ze 4 shodnych stranek (1 pozmenena cenzurovana stranka) je VERIFIED_DUPLICATE`() {
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(20)
        val pagesA = (0 until 20).associateWith { storyPage(100 + it) }
        val pagesB = (0 until 20).associateWith { i ->
            if (i == anchors[2]) storyPage(999) else storyPage(100 + i)
        }

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 20, 20, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.VERIFIED_DUPLICATE, eval.verdict)
        assertEquals(3, eval.matchedPages)
        assertEquals(4, eval.comparedPages)
    }

    @Test
    fun `hole bile stranky se ignoruji - mene nez 2 informativni znamena INCONCLUSIVE`() {
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(10) // [2, 4, 5, 7]
        val pagesA = mapOf(
            2 to blankPage(),
            4 to blankPage(),
            5 to blankPage(),
            7 to storyPage(55),
        )
        val pagesB = mapOf(
            2 to blankPage(),
            4 to blankPage(),
            5 to blankPage(),
            7 to storyPage(55),
        )

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 10, 10, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.INCONCLUSIVE, eval.verdict)
        assertEquals(1, eval.comparedPages)
    }

    @Test
    fun `prevracene poradi stranek degraduje na INCONCLUSIVE pres LNDS`() {
        // 3 vnitřní kotvy v 5stránkové kapitole: A[1..3] odpovídá B[3, 2, 1] v obráceném pořadí.
        val p1 = storyPage(11)
        val p2 = storyPage(22)
        val p3 = storyPage(33)
        val pagesA = mapOf(0 to storyPage(1), 1 to p1, 2 to p2, 3 to p3, 4 to storyPage(9))
        val pagesB = mapOf(0 to storyPage(2), 1 to p3, 2 to p2, 3 to p1, 4 to storyPage(8))
        val anchors = ChapterDuplicateMatcher.selectAnchorIndices(5) // [1, 2, 3]

        val eval = ChapterDuplicateMatcher.evaluate(anchors, 5, 5, pagesA, pagesB)
        assertEquals(ChapterDuplicateMatcher.ContentVerdict.INCONCLUSIVE, eval.verdict)
        assertEquals("LNDS z [3, 2, 1] je 1", 1, eval.matchedPages)
    }
}
