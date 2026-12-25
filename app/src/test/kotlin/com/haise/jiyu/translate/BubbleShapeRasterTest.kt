package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleShapeRasterTest {

    private val size = 300
    private val toPx = { f: Float -> (f * size).toInt() }

    /** Obdélníková bublina 30..270 px, obrys vzorkovaný jen co 15 px. */
    private val sparseShape = (30..270 step 15).map {
        BubbleShapePoint(yF = it / size.toFloat(), leftF = 0.1f, rightF = 0.9f)
    }

    @Test
    fun `rows between the sampled ones are inside`() {
        val inside = rasterizeShape(sparseShape, size, size, toPx, toPx)!!
        val filledRows = (0 until size).filter { inside[it * size + size / 2] }
        assertEquals((30..270).toList(), filledRows)
    }

    @Test
    fun `slanted edges are followed between samples`() {
        val shape = listOf(BubbleShapePoint(0f, 0.4f, 0.6f), BubbleShapePoint(0.5f, 0.1f, 0.9f))
        val inside = rasterizeShape(shape, size, size, toPx, toPx)!!
        fun width(y: Int) = (0 until size).count { inside[y * size + it] }
        assertEquals(60, width(0))
        assertEquals(150, width(75))
        assertEquals(240, width(150))
    }

    @Test
    fun `shape outside the patch gives no mask`() {
        assertNull(rasterizeShape(sparseShape, size, size, { it.times(size).toInt() - 1000 }, toPx))
        assertNull(rasterizeShape(null, size, size, toPx, toPx))
    }

    /** Stejný stav jako na telefonu: velké písmo ve velkém rozlišení, obrys jen po 15 px. */
    @Test
    fun `no original ink survives in a white bubble`() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        // Čtyři "písmena": svislé tahy 8 px široké a 60 px vysoké.
        val glyphs = listOf(90, 120, 150, 180)
        val source = PixelSource { x, y -> if (y in 120 until 180 && glyphs.any { x in it until it + 8 }) black else white }

        val patch = buildTextPatch(
            source = source, imageWidth = size, imageHeight = size,
            left = 0, top = 0, right = size, bottom = size, bgArgb = white,
            textLeft = 85, textTop = 115, textRight = 195, textBottom = 185,
            insidePolygon = rasterizeShape(sparseShape, size, size, toPx, toPx),
        )
        val leftover = patch.count { luminanceOf(it) < 200 }
        assertTrue("leftover ink pixels: $leftover", leftover == 0)
    }
}
