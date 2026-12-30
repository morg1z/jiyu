package com.haise.jiyu.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubsamplingZoomMathTest {

    @Test
    fun `returns null at or below 1_5x zoom`() {
        assertNull(computeZoomSourceRegion(3000, 4200, 1080f, 2400f, ZoomContentScaleType.FIT_SCREEN, 1.0f, 0f, 0f))
        assertNull(computeZoomSourceRegion(3000, 4200, 1080f, 2400f, ZoomContentScaleType.FIT_SCREEN, 1.5f, 0f, 0f))
    }

    @Test
    fun `computes bounded source crop and power-of-2 sample size for 4K page`() {
        val spec = computeZoomSourceRegion(
            intrinsicWidth = 4000,
            intrinsicHeight = 6000,
            containerWidth = 1080f,
            containerHeight = 2400f,
            contentScaleType = ZoomContentScaleType.FIT_SCREEN,
            scale = 2.0f,
            panX = 0f,
            panY = 0f,
            maxTileSidePx = 2048,
        )
        assertNotNull(spec)
        spec!!
        // Container 1080x2400, FIT_SCREEN of 4000x6000 => base rect 1080x1620 centered at y=390..2010.
        // At 2x centered zoom: visible container 0..1080 maps to local 270..810 (srcX 1000..3000),
        // container 0..2400 maps to local 600..1800 => (600-390)/1620*6000 = 777..5223.
        assertEquals(1000, spec.srcLeft)
        assertEquals(3000, spec.srcRight)
        assertTrue("srcTop=${spec.srcTop}", spec.srcTop in 770..785)
        assertTrue("srcBottom=${spec.srcBottom}", spec.srcBottom in 5215..5230)
        assertEquals(4, spec.inSampleSize)
        assertTrue((spec.srcRight - spec.srcLeft) / spec.inSampleSize <= 2048)
        assertTrue((spec.srcBottom - spec.srcTop) / spec.inSampleSize <= 2048)
    }

    @Test
    fun `pan shifts source crop left or right within image bounds`() {
        val center = computeZoomSourceRegion(4000, 4000, 1000f, 1000f, ZoomContentScaleType.FIT_SCREEN, 2f, 0f, 0f)!!
        val pannedRight = computeZoomSourceRegion(4000, 4000, 1000f, 1000f, ZoomContentScaleType.FIT_SCREEN, 2f, 500f, 0f)!!
        assertTrue("Positive pan reveals left edge of source", pannedRight.srcLeft < center.srcLeft)
        assertEquals(0, pannedRight.srcLeft)
        assertTrue(pannedRight.srcRight < center.srcRight)
    }
}
