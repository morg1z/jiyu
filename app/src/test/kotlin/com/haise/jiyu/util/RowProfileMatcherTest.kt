package com.haise.jiyu.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RowProfileMatcherTest {

    /** Profil s `rows` řádky; řádek = trojice [mean, left, right]. */
    private fun sig(rows: Int, value: (Int) -> Triple<Float, Float, Float>): RowSignature {
        val d = FloatArray(rows * 3)
        for (r in 0 until rows) {
            val (m, l, rr) = value(r)
            d[r * 3] = m; d[r * 3 + 1] = l; d[r * 3 + 2] = rr
        }
        return RowSignature(rows, d)
    }

    /** Deterministický "obsahový" řádek - měnící se struktura po ose i v řádku. */
    private fun contentRow(r: Int): Triple<Float, Float, Float> {
        val m = 40f + ((r * 37 + r * r * 7) % 170)
        return Triple(m, (m + (r % 5) * 30) % 256f, (m * 0.7f + (r % 3) * 40) % 256f)
    }

    @Test
    fun `jehla se najde na spravnem offsetu v delsim senu`() {
        // Sena = 300 radku obsahu; jehla = rady 120..145 téhož obsahu (simulace:
        // spodek stranky A lezi uvnitr vysoké donor stranky).
        val hay = sig(300) { contentRow(it) }
        val needle = sig(26) { contentRow(120 + it) }
        val m = RowProfileMatcher.findStrip(needle, hay)
        assertEquals(120, m?.row)
        assertTrue((m?.score ?: 0f) > 0.95f)
    }

    @Test
    fun `jehla se najde i se summem - rekompresni sum znackuje jen malo`() {
        val hay = sig(300) { contentRow(it) }
        val needle = sig(26) {
            val (m, l, r) = contentRow(200 + it)
            Triple(m + 6f, l - 4f, r + 3f) // jpg vs webp sum
        }
        val m = RowProfileMatcher.findStrip(needle, hay)
        assertEquals(200, m?.row)
        assertTrue((m?.score ?: 0f) >= RowProfileMatcher.MIN_MATCH_SCORE)
    }

    @Test
    fun `cizi obsah se nenajde - pod prahem`() {
        val hay = sig(200) { contentRow(it) }
        // Jehla z jine "stranky" - jiny generator (contentRow je mod-170 periodicky,
        // posunuta varianta teze funkce by se nasla jako shoda).
        val needle = sig(26) {
            val m = 190f - ((it * 53 + it * it * 11) % 150)
            Triple(m, (m * 0.4f + (it % 7) * 20) % 256f, (m * 1.3f + (it % 4) * 35) % 256f)
        }
        assertNull(RowProfileMatcher.findStrip(needle, hay))
    }

    @Test
    fun `jehla delsi nez sena vraci null`() {
        assertNull(RowProfileMatcher.findStrip(sig(30) { contentRow(it) }, sig(10) { contentRow(it) }))
    }

    @Test
    fun `edgeStrip preskoci okraj a vrati informativni pas`() {
        // Stranka: 3 bile okrajove radky, pak obsah
        val page = sig(60) { if (it < 3) Triple(255f, 255f, 255f) else contentRow(it) }
        val top = RowProfileMatcher.edgeStrip(page, top = true, skipEdge = 1)
        // strip zacina radek 1 (preskoceny okraj) a natahne se az po informativni cast
        assertTrue(top != null)
        // od r.1 obsah zacina na r.3 -> prvni 2 radky strip jsou bile, zbytek obsah
        assertTrue(top!!.isInformative(0, top.rows))
    }

    @Test
    fun `edgeStrip zdola bere spodni pas`() {
        val page = sig(60) { contentRow(it) }
        val bottom = RowProfileMatcher.edgeStrip(page, top = false, count = 20, skipEdge = 2)
        assertTrue(bottom != null)
        assertEquals(20, bottom!!.rows)
        // over obsah = slice radku 38..57 (posledni radek slice = index 57)
        assertEquals(contentRow(57).first, bottom.feature(19, 0), 0.01f)
    }

    @Test
    fun `edgeStrip na holou stranku vrati null - bile stranky se nehledaji`() {
        val blank = sig(80) { Triple(250f, 250f, 250f) }
        assertNull(RowProfileMatcher.edgeStrip(blank, top = true, maxCount = 40))
    }

    @Test
    fun `rowToSource mapuje radek profilu na radek obrazku`() {
        val sig = RowSignature(100, FloatArray(300))
        assertEquals(0, RowProfileMatcher.rowToSource(0, sig, 1000))
        assertEquals(500, RowProfileMatcher.rowToSource(50, sig, 1000))
        assertEquals(1000, RowProfileMatcher.rowToSource(100, sig, 1000))
    }

    @Test
    fun `isInformative rozlisi obsah od plochy`() {
        val content = sig(30) { contentRow(it) }
        val blank = sig(30) { Triple(255f, 255f, 255f) }
        assertTrue(content.isInformative(0, 30))
        assertTrue(!blank.isInformative(0, 30))
        // kratasi pas nez 4 radky nikdy neinformativni
        assertTrue(!content.isInformative(0, 3))
    }


    // -- JIYU-26: pageSimilarity (celostrankova verifikace donor splicingu) --
    // Realne stranky maji KONTINUALNI obsah - sousedni radky si jsou podobne
    // (contentRow je schvalne pseudo-nahodny pro strip testy, tady by skalovaci
    // vzorkovani +-1 radek simuloval sum, ktery v realu neexistuje). smoothRow
    // modeluje plynulou kresbu s vertikalni strukturou i asymetrii v radku.
    private fun smoothRow(r: Int, phase: Float = 0f, freq: Float = 0.11f): Triple<Float, Float, Float> {
        val t = (r * freq + phase)
        val m = 60f + 120f * (0.5f + 0.5f * kotlin.math.sin(t))
        val asym = 25f * kotlin.math.sin(t * 0.7f + 1f)
        return Triple(m, (m + asym).coerceIn(0f, 255f), (m - asym).coerceIn(0f, 255f))
    }

    @Test
    fun `pageSimilarity - identicky profil skoruje 1`() {
        val a = sig(100) { smoothRow(it) }
        assertEquals(1f, RowProfileMatcher.pageSimilarity(a, a) ?: 0f, 0.001f)
    }

    @Test
    fun `pageSimilarity - rekomprimovana kopie s malym sumem nad prahem`() {
        val a = sig(120) { smoothRow(it) }
        // jpg vs webp: sum +-5 bodu jasu
        val b = sig(120) {
            val (m, l, r) = smoothRow(it)
            Triple((m + 4f).coerceIn(0f, 255f), (l - 3f).coerceIn(0f, 255f), (r + 5f).coerceIn(0f, 255f))
        }
        val score = RowProfileMatcher.pageSimilarity(a, b)
        assertTrue("score=$score", (score ?: 0f) >= RowProfileMatcher.MIN_PAGE_SIMILARITY)
    }

    @Test
    fun `pageSimilarity - o 5 procent jina vyska (prescaling) porad nad prahem`() {
        val a = sig(120) { smoothRow(it) }
        // tentyz obsah natizeny na 126 radku (mirne jina sifra rezu u donoru)
        val b = sig(126) { smoothRow((it * 120) / 126) }
        val score = RowProfileMatcher.pageSimilarity(a, b)
        assertTrue("score=$score", (score ?: 0f) >= RowProfileMatcher.MIN_PAGE_SIMILARITY)
    }

    @Test
    fun `pageSimilarity - cizi stranka pod prahem`() {
        val a = sig(120) { smoothRow(it) }
        // jina kresba: posunuta faze i frekvence = jiny obsah stranky
        val foreign = sig(120) { smoothRow(it, phase = 2.4f, freq = 0.17f) }
        val score = RowProfileMatcher.pageSimilarity(a, foreign)
        assertTrue("score=$score", (score ?: 1f) < RowProfileMatcher.MIN_PAGE_SIMILARITY)
    }

    @Test
    fun `pageSimilarity - vyrazne jina vyska profilu zamitne jako jiny rez`() {
        val a = sig(120) { smoothRow(it) }
        // webtoon rezanec: dvojnasobna vyska = donor reze jinak -> 0, rozhodne zamitnuti
        val tall = sig(240) { smoothRow(it / 2) }
        assertEquals(0f, RowProfileMatcher.pageSimilarity(a, tall) ?: -1f, 0.001f)
    }

    @Test
    fun `pageSimilarity - hola stranka je neprukazna - null`() {
        val blank = sig(100) { Triple(252f, 252f, 252f) }
        val blank2 = sig(100) { Triple(250f, 250f, 250f) }
        assertNull(RowProfileMatcher.pageSimilarity(blank, blank2))
    }

    @Test
    fun `pageSimilarity - hola host vs obsahovy donor je mismatch - 0`() {
        val blank = sig(100) { Triple(252f, 252f, 252f) }
        val content = sig(100) { smoothRow(it) }
        assertEquals(0f, RowProfileMatcher.pageSimilarity(blank, content) ?: -1f, 0.001f)
        assertEquals(0f, RowProfileMatcher.pageSimilarity(content, blank) ?: -1f, 0.001f)
    }

    @Test
    fun `pageSimilarity - prazdne profily jsou neprukazne`() {
        val tiny = sig(4) { smoothRow(it) }
        val normal = sig(100) { smoothRow(it) }
        assertNull(RowProfileMatcher.pageSimilarity(tiny, normal))
    }
}
