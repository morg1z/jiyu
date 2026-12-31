package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Test

class NeuralInpaintGrayscaleTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b

    @Test
    fun `monochrome crop desaturates orange hallucination in masked pixels`() {
        val w = 6
        val h = 6
        val n = w * h
        val src = IntArray(n) { argb(240, 240, 240) }
        val mask = BooleanArray(n) { it in 0..3 }
        val out = src.copyOf()
        val orange = argb(240, 120, 20)
        for (i in 0..3) out[i] = orange

        NeuralInpaint.enforceGrayscaleIfMonochromeCrop(src, mask, out)

        for (i in 0..3) {
            val c = out[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            assertEquals(r, g)
            assertEquals(g, b)
        }
    }

    @Test
    fun `color crop preserves RGB output in masked pixels`() {
        val w = 6
        val h = 6
        val n = w * h
        val src = IntArray(n) { argb(20, 120, 230) }
        val mask = BooleanArray(n) { it in 0..3 }
        val out = src.copyOf()
        val orange = argb(240, 120, 20)
        for (i in 0..3) out[i] = orange

        NeuralInpaint.enforceGrayscaleIfMonochromeCrop(src, mask, out)

        for (i in 0..3) {
            assertEquals(orange, out[i])
        }
    }
}
