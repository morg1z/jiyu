package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleRenderStyleTest {

    // ── snapBubbleBg ────────────────────────────────────────────────────────

    @Test
    fun `near white is snapped to pure white keeping alpha`() {
        val nearWhite = 0xFFF2F2F2.toInt()
        assertEquals(0xFFFFFFFF.toInt(), snapBubbleBg(nearWhite))
    }

    @Test
    fun `near black is snapped to pure black keeping alpha`() {
        val nearBlack = 0xFF0A0A0A.toInt()
        assertEquals(0xFF000000.toInt(), snapBubbleBg(nearBlack))
    }

    @Test
    fun `mid-tone colored bubble is not snapped`() {
        val orange = 0xFFE8A030.toInt()
        assertEquals(orange, snapBubbleBg(orange))
    }

    @Test
    fun `alpha channel is preserved when snapping`() {
        val translucentNearWhite = 0x80F5F5F5.toInt()
        assertEquals(0x80FFFFFF.toInt(), snapBubbleBg(translucentNearWhite))
    }

    // ── averageArgb ─────────────────────────────────────────────────────────

    @Test
    fun `averages each color channel independently`() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        assertEquals(0xFF7F7F7F.toInt(), averageArgb(white, black))
    }

    @Test
    fun `alpha channel comes from the first color`() {
        val a = 0x80FF0000.toInt()
        val b = 0xFF0000FF.toInt()
        // alpha z a (0x80); r=(0xFF+0x00)/2=0x7F; g=(0x00+0x00)/2=0x00; b=(0x00+0xFF)/2=0x7F
        assertEquals(0x807F007F.toInt(), averageArgb(a, b))
    }

    @Test
    fun `averaging identical colors returns the same color`() {
        val orange = 0xFFE8A030.toInt()
        assertEquals(orange, averageArgb(orange, orange))
    }

    // ── patchMeanArgb ───────────────────────────────────────────────────────

    private fun solid(color: Int): (Int, Int) -> Int = { _, _ -> color }

    @Test
    fun `light patch returns light color so text picks black`() {
        val mean = patchMeanArgb(solid(0xFFF5F5F5.toInt()), width = 100, height = 100)!!
        // prumerna svetla barva -> luminance > 0.5 -> renderer zvoli cerne pismo
        assertEquals(0xFFF5F5F5.toInt(), mean)
    }

    @Test
    fun `dark patch returns dark color so text picks white`() {
        val mean = patchMeanArgb(solid(0xFF101018.toInt()), width = 100, height = 100)!!
        assertEquals(0xFF101018.toInt(), mean)
    }

    @Test
    fun `only the center region counts - dark corners do not pollute the mean`() {
        // Simulace nahlášené chyby: záplata je ve středu světlá (bublina), ale její okraje
        // zasahují do tmavé kresby - barva textu se má řídit středem (oblast 20-80 %),
        // kam se text sází, ne průměrem celé plochy.
        val color = { x: Int, y: Int ->
            if (x < 20 || x >= 80 || y < 20 || y >= 80) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val mean = patchMeanArgb(color, width = 100, height = 100)!!
        assertEquals(0xFFFFFFFF.toInt(), mean)
    }

    @Test
    fun `mixed center averages the channels`() {
        val color = { x: Int, _: Int -> if (x < 50) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        val mean = patchMeanArgb(color, width = 100, height = 100)!!
        assertEquals(0xFF7F7F7F.toInt(), mean)
    }

    @Test
    fun `degenerate patch returns null so caller can fall back to the ring sample`() {
        assertEquals(null, patchMeanArgb(solid(0xFFFFFFFF.toInt()), width = 0, height = 0))
        assertEquals(null, patchMeanArgb(solid(0xFFFFFFFF.toInt()), width = 1, height = 1))
    }

    // ── matchOriginalCase ───────────────────────────────────────────────────

    @Test
    fun `uppercase latin original uppercases the translation`() {
        assertEquals("PO ZAPLACENÍ VODY", matchOriginalCase("Po zaplacení vody", "AFTER PAYING THE WATER BILL"))
    }

    @Test
    fun `lowercase latin original keeps translation casing`() {
        assertEquals("Ahoj kámo", matchOriginalCase("Ahoj kámo", "hey there buddy"))
    }

    @Test
    fun `cjk original defaults to uppercase (comic lettering convention)`() {
        assertEquals("TO JE JASNÉ.", matchOriginalCase("To je jasné.", "내일 어둠 탐사"))
    }

    @Test
    fun `czech diacritics uppercase correctly`() {
        assertEquals("ŘÍKÁŠ ŽE?", matchOriginalCase("Říkáš že?", "YOU SAY?"))
    }

    @Test
    fun `soft hyphens in display text survive uppercasing`() {
        val withSoftHyphen = "roz­dělit"
        assertEquals("ROZ­DĚLIT", matchOriginalCase(withSoftHyphen, "SPLIT"))
    }

    // ── patchLuminanceSpread / strokeWidthFactorForSpread (2E2 kontrast) ────

    /** Syntetická záplata width x height z pixelové funkce. */
    private fun spreadOf(width: Int, height: Int, px: (x: Int, y: Int) -> Int): Float? =
        patchLuminanceSpread(px, width, height)

    private val black = 0xFF000000.toInt()
    private val white = 0xFFFFFFFF.toInt()

    @Test
    fun `uniform white patch has near zero luminance spread`() {
        val spread = spreadOf(100, 100) { _, _ -> white }
        assertEquals(0f, spread!!, 0.01f)
    }

    @Test
    fun `half black half white patch has high luminance spread`() {
        val spread = spreadOf(100, 100) { x, _ -> if (x < 50) black else white }
        assertTrue("spread $spread má být vysoký (busy art)", spread!! > 0.8f)
    }

    @Test
    fun `slightly noisy uniform patch stays low spread`() {
        // bílá s JPEG šumem +-8% - stále vizuálně uniformní podklad
        val spread = spreadOf(100, 100) { x, y ->
            val noise = ((x * 31 + y * 17) % 41) - 20 // -20..20
            val v = (235 + noise).coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        assertTrue("spread $spread má zůstat pod prahem uniformity", spread!! < 0.15f)
    }

    @Test
    fun `degenerate region returns null spread`() {
        assertEquals(null, spreadOf(2, 2) { _, _ -> white })
    }

    @Test
    fun `spread below threshold keeps base stroke factor`() {
        assertEquals(STROKE_WIDTH_BASE_FACTOR, strokeWidthFactorForSpread(0.10f), 0.001f)
    }

    @Test
    fun `spread above threshold reaches max stroke factor`() {
        assertEquals(STROKE_WIDTH_MAX_FACTOR, strokeWidthFactorForSpread(0.65f), 0.001f)
    }

    @Test
    fun `null spread keeps base stroke factor (uniform bg path)`() {
        assertEquals(STROKE_WIDTH_BASE_FACTOR, strokeWidthFactorForSpread(null), 0.001f)
    }

    @Test
    fun `stroke factor interpolates linearly in transition band`() {
        val mid = strokeWidthFactorForSpread((STROKE_SPREAD_LOW + STROKE_SPREAD_HIGH) / 2f)
        val expected = (STROKE_WIDTH_BASE_FACTOR + STROKE_WIDTH_MAX_FACTOR) / 2f
        assertEquals(expected, mid, 0.001f)
    }

    @Test
    fun `stroke factor is monotonically non-decreasing in spread`() {
        var prev = 0f
        var s = 0f
        while (s <= 1f) {
            val f = strokeWidthFactorForSpread(s)
            assertTrue("factor($s)=$f < $prev", f >= prev)
            prev = f
            s += 0.05f
        }
    }

    // ── translationHorizontalPaddingDp (2E3 přetčení) ───────────────────────

    @Test
    fun `wide box keeps full 6dp horizontal padding`() {
        assertEquals(6f, translationHorizontalPaddingDp(200f), 0.01f)
        assertEquals(6f, translationHorizontalPaddingDp(120f), 0.01f)
    }

    @Test
    fun `narrow box gets proportionally smaller padding`() {
        val padding = translationHorizontalPaddingDp(60f)
        assertTrue("padding $padding má být menší než 6dp", padding < 6f)
        assertTrue("padding $padding má být aspoň 2dp floor", padding >= 2f)
    }

    @Test
    fun `very narrow box hits the 2dp floor`() {
        assertEquals(2f, translationHorizontalPaddingDp(20f), 0.01f)
    }

    @Test
    fun `padding is monotonically non-decreasing in width`() {
        var prev = 0f
        var w = 10f
        while (w <= 300f) {
            val p = translationHorizontalPaddingDp(w)
            assertTrue("padding($w)=$p < $prev", p >= prev)
            prev = p
            w += 10f
        }
    }
    @Test
    fun `the tightened white snap boundary is inclusive at 240 and exclusive below it`() {
        val boundary = 0xFFF0F0F0.toInt() // luminance 240/255 = 0.941
        val justBelow = 0xFFEFEFEF.toInt() // 239/255 = 0.937
        assertEquals(0xFFFFFFFF.toInt(), snapBubbleBg(boundary))
        assertEquals(justBelow, snapBubbleBg(justBelow))
    }

    @Test
    fun `the tightened black snap boundary is inclusive at 15 and exclusive above it`() {
        val boundary = 0xFF0F0F0F.toInt() // luminance 15/255 = 0.059
        val justAbove = 0xFF101010.toInt() // 16/255 = 0.063
        assertEquals(0xFF000000.toInt(), snapBubbleBg(boundary))
        assertEquals(justAbove, snapBubbleBg(justAbove))
    }

}

