package com.haise.jiyu.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackdropBlurTest {

    @Test
    fun `boxBlurArgb preserves dimensions and smooths a sharp impulse`() {
        val w = 15
        val h = 15
        val pixels = IntArray(w * h) { 0xFF000000.toInt() }
        val center = (h / 2) * w + (w / 2)
        pixels[center] = 0xFFFFFFFF.toInt()

        boxBlurArgb(pixels, w, h, radius = 3, passes = 2)

        assertEquals(w * h, pixels.size)
        val centerR = (pixels[center] ushr 16) and 0xFF
        val neighborR = (pixels[center + 1] ushr 16) and 0xFF
        assertTrue("Impulse center should dim below 255, was $centerR", centerR in 1..200)
        assertTrue("Neighbor pixel should receive blurred energy, was $neighborR", neighborR > 0)
        assertTrue("Center should remain at least as bright as neighbor", centerR >= neighborR)
    }

    @Test
    fun `boxBlurArgb keeps uniform image unchanged`() {
        val w = 8
        val h = 6
        val color = 0xFF336699.toInt()
        val pixels = IntArray(w * h) { color }

        boxBlurArgb(pixels, w, h, radius = 4, passes = 3)

        assertTrue(pixels.all { it == color })
    }

    @Test
    fun `boxBlurArgb safely handles tiny and zero-radius inputs`() {
        val single = intArrayOf(0xFF123456.toInt())
        boxBlurArgb(single, 1, 1, radius = 6, passes = 3)
        assertEquals(0xFF123456.toInt(), single[0])

        val pair = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        boxBlurArgb(pair, 2, 1, radius = 0, passes = 3)
        assertEquals(0xFF000000.toInt(), pair[0])
        assertEquals(0xFFFFFFFF.toInt(), pair[1])
    }
}
