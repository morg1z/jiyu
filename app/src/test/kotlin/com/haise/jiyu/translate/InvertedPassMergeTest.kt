package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testy sloučení invertovaného OCR průchodu s normálním - [mergeInvertedPassLines].
 *
 * Produkční motivace (F3, audit yaoshenji ch.2): bílý text na tmavých panelech ML Kit
 * v normální polaritě zhalucinuje do tečkově-interpunkčního šumu (`(t.`, `|..`). Dosavadní
 * dedup invertované kandidáty potlačil KDYKOLIV se překrývaly s normální řádkou - i když
 * ta normální byl totální šum a invertovaná četla čistě. Degenerovaná normální řádka
 * teď invertovaného kandidáta nepotlačí a sama ustoupí.
 */
class InvertedPassMergeTest {

    private fun line(text: String, left: Float = 0.1f, top: Float = 0.1f, right: Float = 0.4f, bottom: Float = 0.13f) =
        RawTextBlock(text = text, leftF = left, topF = top, rightF = right, bottomF = bottom)

    @Test
    fun `non-overlapping inverted line is added and tagged`() {
        val normal = listOf(line("正常文本", top = 0.5f, bottom = 0.53f))
        val inverted = listOf(line("白色文字", top = 0.1f, bottom = 0.13f))
        val out = mergeInvertedPassLines(normal, inverted)
        assertEquals(2, out.size)
        val inv = out.single { it.text == "白色文字" }
        assertTrue(inv.fromInvertedPass)
        assertFalse(out.single { it.text == "正常文本" }.fromInvertedPass)
    }

    @Test
    fun `overlapping fine normal line suppresses inverted candidate - existing behavior`() {
        val normal = listOf(line("清晰的文字"))
        val inverted = listOf(line("清晰的文字"))
        val out = mergeInvertedPassLines(normal, inverted)
        assertEquals(1, out.size)
        assertFalse(out[0].fromInvertedPass)
    }

    @Test
    fun `degenerate normal line does NOT suppress inverted candidate - production case`() {
        // produkční `(t.` místo 杜泽…… - normální průchod viděl jen hrany tahů
        val normal = listOf(line("(t."))
        val inverted = listOf(line("杜泽……"))
        val out = mergeInvertedPassLines(normal, inverted)
        assertEquals(1, out.size)
        assertEquals("杜泽……", out[0].text)
        assertTrue(out[0].fromInvertedPass)
    }

    @Test
    fun `cjk-heavy partial garbage normal line still suppresses inverted - conservative`() {
        // částečně přečtená čínština není degenerate - swap riskuje korupci dobrého čtení,
        // tyhle případy řeší rescue/eskalace, ne dedup
        val normal = listOf(line("军之城成破灭前2很多族"))
        val inverted = listOf(line("光辉之城破灭前很多族"))
        val out = mergeInvertedPassLines(normal, inverted)
        assertEquals(1, out.size)
        assertFalse(out[0].fromInvertedPass)
    }

    @Test
    fun `blank normal output over ink does not suppress inverted`() {
        val normal = listOf(line("…"))
        val inverted = listOf(line("杜泽"))
        val out = mergeInvertedPassLines(normal, inverted)
        assertEquals(1, out.size)
        assertTrue(out[0].fromInvertedPass)
    }

    @Test
    fun `degenerate normal elsewhere on page is not dropped - only the overlapping one`() {
        val degenerateFar = line("(t.", top = 0.5f, bottom = 0.53f)
        val fine = line("清晰的文字")
        val inverted = listOf(line("白色文字"))
        val out = mergeInvertedPassLines(listOf(degenerateFar, fine), inverted)
        // degenerate far-away řádka zůstává (nesouvisí s inverzí), fine suppressne inverted
        assertEquals(2, out.size)
        assertTrue(out.none { it.fromInvertedPass })
    }

    @Test
    fun `overlap below half does not interact`() {
        val normal = listOf(line("(t.", top = 0.1f, bottom = 0.13f))
        // inverze posunutá tak, že překryv je jen ~30% výšky
        val inverted = listOf(line("杜泽", top = 0.121f, bottom = 0.151f))
        val out = mergeInvertedPassLines(normal, inverted)
        assertEquals(2, out.size)
    }

    // ── provenance propagace přes merge chainu ──

    @Test
    fun `mergeNearbyLines propagates inverted provenance when any member has it`() {
        val inv = RawTextBlock(text = "白色", leftF = 0.1f, topF = 0.1f, rightF = 0.3f, bottomF = 0.12f, fromInvertedPass = true)
        val norm = RawTextBlock(text = "文字", leftF = 0.1f, topF = 0.125f, rightF = 0.3f, bottomF = 0.145f)
        val out = mergeNearbyLines(listOf(inv, norm))
        assertEquals(1, out.size)
        assertTrue(out[0].fromInvertedPass)
    }

    @Test
    fun `mergeNearbyLines keeps normal blocks unflagged`() {
        val a = RawTextBlock(text = "白色", leftF = 0.1f, topF = 0.1f, rightF = 0.3f, bottomF = 0.12f)
        val b = RawTextBlock(text = "文字", leftF = 0.1f, topF = 0.125f, rightF = 0.3f, bottomF = 0.145f)
        val out = mergeNearbyLines(listOf(a, b))
        assertEquals(1, out.size)
        assertFalse(out[0].fromInvertedPass)
    }

    @Test
    fun `mergeArtCaptionBlocks propagates inverted provenance`() {
        // dva caption řádky na stejné ose pod sebou, mimo YOLO boxy
        val inv = RawTextBlock(text = "白色文字", leftF = 0.2f, topF = 0.1f, rightF = 0.5f, bottomF = 0.12f, fromInvertedPass = true)
        val norm = RawTextBlock(text = "第二行字", leftF = 0.2f, topF = 0.125f, rightF = 0.5f, bottomF = 0.145f)
        val out = mergeArtCaptionBlocks(listOf(inv, norm), emptyList())
        assertEquals(1, out.size)
        assertTrue(out[0].fromInvertedPass)
    }
}
