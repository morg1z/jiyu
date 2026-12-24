package com.haise.jiyu.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Cisty bbox scan alpha obsahu - indexova matematika nad row-major polem,
 * ktera by pri off-by-one posunula/rozsekla logo. Bitmapa sama je android
 * zavislost, proto je scan oddeleny jako pure funkce.
 */
class AlphaTrimTransformationTest {

    private fun opaque(x: Int, y: Int) = (0xFF shl 24) or (y shl 16) or (x shl 8)
    private val TRANSPARENT = 0

    /** Canvas w×h, opaque jen v obdelniku [x0,y0,x1,y1] (inkluzivni). */
    private fun canvas(w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int): IntArray {
        val px = IntArray(w * h) { TRANSPARENT }
        for (y in y0..y1) for (x in x0..x1) px[y * w + x] = opaque(x, y)
        return px
    }

    @Test
    fun `bbox of content sitting in the upper half (cocomic case)`() {
        // Replika cocomic loga: obsah x 148-363 / y 0-251 v canvasu 512x512.
        val px = canvas(512, 512, 148, 0, 363, 251)
        val b = AlphaTrimTransformation.contentBounds(px, 512, 512)!!
        assertEquals(148, b.left)
        assertEquals(0, b.top)
        assertEquals(363, b.right)
        assertEquals(251, b.bottom)
    }

    @Test
    fun `full bleed content yields the whole canvas`() {
        val px = canvas(64, 64, 0, 0, 63, 63)
        val b = AlphaTrimTransformation.contentBounds(px, 64, 64)!!
        assertEquals(0, b.left); assertEquals(0, b.top)
        assertEquals(63, b.right); assertEquals(63, b.bottom)
    }

    @Test
    fun `fully transparent input has no content`() {
        assertNull(AlphaTrimTransformation.contentBounds(IntArray(100) { TRANSPARENT }, 10, 10))
    }

    @Test
    fun `a single opaque pixel is found exactly`() {
        val px = IntArray(64) { TRANSPARENT }
        px[3 * 8 + 5] = opaque(5, 3) // x=5, y=3 v canvasu 8x8
        val b = AlphaTrimTransformation.contentBounds(px, 8, 8)!!
        assertEquals(5, b.left); assertEquals(3, b.top)
        assertEquals(5, b.right); assertEquals(3, b.bottom)
    }

    @Test
    fun `barely visible edge pixels below the alpha threshold are ignored`() {
        // Antialiased okraj: pixel s alpha 5 (pod prahem 8) na x=0, skutecny
        // obsah zacina az x=10 - bbox nesmi zahynout na prusvit.
        val px = canvas(32, 32, 10, 4, 20, 20)
        px[0] = (5 shl 24) // alpha 5 na [0,0] - pod prahem
        val b = AlphaTrimTransformation.contentBounds(px, 32, 32)!!
        assertEquals(10, b.left)
        assertEquals(4, b.top)
    }
}
