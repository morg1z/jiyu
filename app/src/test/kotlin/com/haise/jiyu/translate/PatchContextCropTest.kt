package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Čisté invarianty kontextového řezu pro inpainting a finální registraci záplaty. */
class PatchContextCropTest {

    @Test
    fun `interior target gains proportional context and keeps exact output offset`() {
        val crop = computePatchContextCrop(
            targetLeft = 100,
            targetTop = 50,
            targetRight = 200,
            targetBottom = 110,
            imageWidth = 300,
            imageHeight = 200,
        )
        // 100x60 cíl + 22 % na stranu: 22px vodorovně, 13px svisle.
        assertEquals(78, crop.sourceLeft)
        assertEquals(37, crop.sourceTop)
        assertEquals(222, crop.sourceRight)
        assertEquals(123, crop.sourceBottom)
        assertEquals(22, crop.outputX)
        assertEquals(13, crop.outputY)
        assertEquals(100, crop.outputWidth)
        assertEquals(60, crop.outputHeight)
    }

    @Test
    fun `small target still gets a useful minimum context`() {
        val crop = computePatchContextCrop(
            targetLeft = 20,
            targetTop = 20,
            targetRight = 40,
            targetBottom = 30,
            imageWidth = 100,
            imageHeight = 100,
        )
        assertEquals(12, crop.sourceLeft)
        assertEquals(12, crop.sourceTop)
        assertEquals(48, crop.sourceRight)
        assertEquals(38, crop.sourceBottom)
        assertEquals(8, crop.outputX)
        assertEquals(8, crop.outputY)
    }

    @Test
    fun `page edge clips context but preserves the visible target exactly`() {
        val crop = computePatchContextCrop(
            targetLeft = -10,
            targetTop = 5,
            targetRight = 30,
            targetBottom = 25,
            imageWidth = 100,
            imageHeight = 100,
        )
        assertEquals(0, crop.sourceLeft)
        assertEquals(0, crop.outputX)
        assertEquals(30, crop.outputWidth)
        assertTrue(crop.sourceRight > crop.outputWidth)
    }

    @Test
    fun `argb crop extracts the exact registered center`() {
        val srcW = 5
        val srcH = 4
        val src = IntArray(srcW * srcH) { it }
        val out = cropArgbRegionReplicatingEdges(src, srcW, srcH, x = 1, y = 1, width = 3, height = 2)
        assertEquals(listOf(6, 7, 8, 11, 12, 13), out.toList())
    }

    @Test
    fun `argb crop replicates only one-pixel sampling overrun at the edge`() {
        val srcW = 2
        val srcH = 2
        val src = intArrayOf(1, 2, 3, 4)
        val out = cropArgbRegionReplicatingEdges(src, srcW, srcH, x = 1, y = 1, width = 2, height = 2)
        assertEquals(listOf(4, 4, 4, 4), out.toList())
    }

    @Test
    fun `mask crop treats sampling overrun as unmasked rather than duplicating text`() {
        val srcW = 2
        val srcH = 2
        val mask = BooleanArray(srcW * srcH) { true }
        val out = cropMaskRegion(mask, srcW, srcH, x = 1, y = 1, width = 2, height = 2)
        assertTrue(out[0])
        assertFalse(out[1])
        assertFalse(out[2])
        assertFalse(out[3])
    }
}
