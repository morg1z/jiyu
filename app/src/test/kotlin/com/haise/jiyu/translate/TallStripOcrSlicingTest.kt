package com.haise.jiyu.translate

import com.haise.jiyu.util.DeviceResourcePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Jednotkové testy slicování dlouhých webtoon pruhů pro ML Kit / invertované OCR a
 * rozměrově závislého paměťového omezení souběžnosti (audit OCR-13).
 */
class TallStripOcrSlicingTest {

    @Test
    fun `shouldSliceForOcr keeps normal manga pages single-pass and slices tall webtoon strips`() {
        assertFalse(shouldSliceForOcr(1600, 2400))
        assertFalse(shouldSliceForOcr(1200, 1800))
        assertFalse(shouldSliceForOcr(0, 20000))

        // Tall webtoon strips exceed aspect threshold and/or pixel cap
        assertTrue(shouldSliceForOcr(1600, 20000))
        assertTrue(shouldSliceForOcr(800, 4000))
        assertTrue(shouldSliceForOcr(2400, 8200)) // 19.7 MP > 8 MP and height > 8000
    }

    @Test
    fun `computeOcrSliceRegions covers full strip height with bounded tile height and overlap`() {
        val regions = computeOcrSliceRegions(widthPx = 1600, heightPx = 20000)
        assertTrue("Expected 3..4 slices for 1600x20000 strip, got ${regions.size}", regions.size in 3..4)
        assertEquals(0, regions.first().topPxIncl)
        assertEquals(20000, regions.last().bottomPxExcl)
        for (r in regions) {
            val h = r.bottomPxExcl - r.topPxIncl
            assertTrue("Each slice height ($h) must be <= $TALL_OCR_SLICE_MAX_HEIGHT_PX", h in 1..TALL_OCR_SLICE_MAX_HEIGHT_PX)
        }
        for (i in 0 until regions.lastIndex) {
            assertTrue(
                "Adjacent slices must overlap so seam lines are not lost",
                regions[i].bottomPxExcl > regions[i + 1].topPxIncl,
            )
        }
    }

    @Test
    fun `remapSliceRawBlocks maps tile fractions and nativeLineHeightF back to full strip coordinates`() {
        val region = SliceRegion(topPxIncl = 5000, bottomPxExcl = 8000) // height = 3000 on 20000 (scale = 0.15)
        val block = RawTextBlock(
            text = "HELLO",
            leftF = 0.1f,
            topF = 0.5f,
            rightF = 0.6f,
            bottomF = 0.6f,
            nativeLineHeightF = 0.1f,
            fromInvertedPass = true,
        )
        val mapped = remapSliceRawBlocks(listOf(block), region, fullImageHeightPx = 20000).single()
        // topPx = 5000 + 1500 = 6500 -> 0.325; bottomPx = 5000 + 1800 = 6800 -> 0.340
        assertEquals(0.1f, mapped.leftF, 0.0001f)
        assertEquals(0.325f, mapped.topF, 0.0001f)
        assertEquals(0.6f, mapped.rightF, 0.0001f)
        assertEquals(0.340f, mapped.bottomF, 0.0001f)
        assertEquals(0.015f, mapped.nativeLineHeightF, 0.0001f)
        assertTrue(mapped.fromInvertedPass)
    }

    @Test
    fun `deduplicateSliceRawBlocks prefers complete text when adjacent slices overlap`() {
        val clipped = RawTextBlock(text = "DRAMATIC", leftF = 0.10f, topF = 0.310f, rightF = 0.50f, bottomF = 0.320f)
        val full = RawTextBlock(text = "DRAMATIC MONOLOGUE", leftF = 0.10f, topF = 0.310f, rightF = 0.70f, bottomF = 0.321f)
        val separate = RawTextBlock(text = "OTHER LINE", leftF = 0.10f, topF = 0.800f, rightF = 0.55f, bottomF = 0.812f)

        val deduped = deduplicateSliceRawBlocks(listOf(clipped, full, separate))
        assertEquals(2, deduped.size)
        assertTrue(deduped.any { it.text == "DRAMATIC MONOLOGUE" })
        assertTrue(deduped.any { it.text == "OTHER LINE" })
    }

    @Test
    fun `DeviceResourcePolicy scales OCR concurrency down for tall 32MP strips`() {
        // 1600x20000 ARGB_8888 = 128 MB * 2.5 = 320 MB per worker
        val stripEstimate = DeviceResourcePolicy.estimatedPageOcrBytes(1600, 20000)
        assertEquals(320_000_000L, stripEstimate)
        assertTrue(DeviceResourcePolicy.isTallStripBitmap(1600, 20000))
        assertFalse(DeviceResourcePolicy.isTallStripBitmap(1600, 2400))

        // On 600 MB available RAM with 8 cores: normal pages get 6 workers, 1600x20000 strip gets 1.
        val avail = 600L * 1024 * 1024
        assertEquals(6, DeviceResourcePolicy.ocrConcurrencyForPage(avail, lowMemory = false, cpuCores = 8, widthPx = 1600, heightPx = 2400))
        assertEquals(1, DeviceResourcePolicy.ocrConcurrencyForPage(avail, lowMemory = false, cpuCores = 8, widthPx = 1600, heightPx = 20000))
    }
}
