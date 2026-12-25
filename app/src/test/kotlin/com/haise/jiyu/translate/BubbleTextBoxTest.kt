package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Japonská cesta dostává z detektoru rámeček celé bubliny; zbytek překladu potřebuje rámeček
 * písma - viz [textBoxInsideBubble].
 */
class BubbleTextBoxTest {
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF101010.toInt()

    private val w = 400
    private val h = 400

    /** Dva svislé sloupce "znaků" (krátké tahy s mezerami). */
    private fun isGlyph(x: Int, y: Int): Boolean {
        val column = x in 170..194 || x in 206..230
        return column && y in 130..269 && (y - 130) % 28 < 20 && ((x - 170) % 36 < 6 || (y - 130) % 28 < 5)
    }

    /** Hvězdicovitá bublina: bílý kruh, tlustý obrys a paprsky ven až za rámeček. */
    private fun burstBubble(paper: Int, ink: Int) = PixelSource { x, y ->
        val dx = x - 200
        val dy = y - 200
        val distance = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
        val angle = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())) + 180
        when {
            distance < 118 -> if (isGlyph(x, y)) ink else paper
            distance < 122 -> ink
            else -> if (angle % 6 < 3) ink else paper
        }
    }

    private val bubbleBox = DetectedBubbleBox(leftF = 0.18f, topF = 0.18f, rightF = 0.82f, bottomF = 0.82f, classId = 0, score = 0.9f)

    private fun assertTextBox(rect: PatchRect?) {
        assertNotNull(rect)
        assertEquals("left", 170f, rect!!.leftF * w, 3f)
        assertEquals("top", 130f, rect.topF * h, 3f)
        assertEquals("right", 231f, rect.rightF * w, 3f)
        assertTrue("bottom ${rect.bottomF * h}", abs(rect.bottomF * h - 270f) <= 12f)
    }

    @Test
    fun `the box shrinks from the whole bubble to the lettering`() {
        assertTextBox(textBoxInsideBubble(burstBubble(white, black), w, h, bubbleBox))
    }

    @Test
    fun `light lettering in a dark bubble works the same way`() {
        assertTextBox(textBoxInsideBubble(burstBubble(black, white), w, h, bubbleBox))
    }

    @Test
    fun `a box already tight around the lettering keeps every stroke`() {
        val tight = bubbleBox.copy(leftF = 170f / w, topF = 130f / h, rightF = 231f / w, bottomF = 270f / h)
        assertTextBox(textBoxInsideBubble(burstBubble(white, black), w, h, tight))
    }

    @Test
    fun `lettering drawn over artwork keeps the detector box`() {
        // Šikmé čáry kresby procházejí celým oknem i pod písmem.
        val art = PixelSource { x, y -> if (isGlyph(x, y) || (x + y) % 24 < 8) black else white }
        assertNull(textBoxInsideBubble(art, w, h, bubbleBox))
    }

    @Test
    fun `an empty bubble keeps the detector box`() {
        assertNull(textBoxInsideBubble(PixelSource { _, _ -> white }, w, h, bubbleBox))
    }

    @Test
    fun `erasing a bubble replaces the lettering and leaves the drawing around it alone`() {
        val source = burstBubble(white, black)
        val box = textBoxInsideBubble(source, w, h, bubbleBox)!!
        val left = (bubbleBox.leftF * w).toInt()
        val top = (bubbleBox.topF * h).toInt()
        val right = (bubbleBox.rightF * w).toInt()
        val bottom = (bubbleBox.bottomF * h).toInt()
        val patch = buildTextPatch(
            source = source, imageWidth = w, imageHeight = h,
            left = left, top = top, right = right, bottom = bottom,
            bgArgb = white,
            textLeft = (box.leftF * w).toInt(), textTop = (box.topF * h).toInt(),
            textRight = (box.rightF * w).toInt(), textBottom = (box.bottomF * h).toInt(),
        )
        val patchW = right - left
        for (y in top until bottom) for (x in left until right) {
            val expected = if (isGlyph(x, y)) white else source.colorAt(x, y)
            assertEquals("pixel $x,$y", expected, patch[(y - top) * patchW + x - left])
        }
    }
}
