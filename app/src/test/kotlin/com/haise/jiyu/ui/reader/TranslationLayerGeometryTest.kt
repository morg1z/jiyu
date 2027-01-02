package com.haise.jiyu.ui.reader

import com.haise.jiyu.translate.PatchRect
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Čisté JVM invarianty geometrie překladové vrstvy. Nezatěžují Compose runtime - testují jen
 * vyňatou matematiku, která rozhoduje o ořezu záplaty a ukotvení textu na OCR otisk.
 */
class TranslationLayerGeometryTest {

    @Test
    fun `missing or identity patch source rect renders the whole patch`() {
        val target = PatchRect(leftF = 0.2f, topF = 0.3f, rightF = 0.6f, bottomF = 0.7f)

        val missing = computePatchSourceCrop(400, 200, sourceRect = null, targetRect = target)
        assertEquals(PatchSourceCrop(0, 0, 400, 200), missing)

        val identity = computePatchSourceCrop(400, 200, sourceRect = target, targetRect = target)
        assertEquals(PatchSourceCrop(0, 0, 400, 200), identity)
    }

    @Test
    fun `patch source crop follows the proportional post-overlap target rect`() {
        val source = PatchRect(leftF = 0.2f, topF = 0.3f, rightF = 0.6f, bottomF = 0.7f)
        val target = PatchRect(leftF = 0.3f, topF = 0.4f, rightF = 0.4f, bottomF = 0.5f)

        val crop = computePatchSourceCrop(400, 200, sourceRect = source, targetRect = target)

        // target je [25%,50%) zdrojového rozsahu v obou osách.
        assertEquals(PatchSourceCrop(100, 50, 100, 50), crop)
    }

    @Test
    fun `patch source crop clamps a target that sticks outside the original source rect`() {
        val source = PatchRect(leftF = 0.2f, topF = 0.3f, rightF = 0.6f, bottomF = 0.7f)
        val outside = PatchRect(leftF = 0.1f, topF = 0.2f, rightF = 0.7f, bottomF = 0.8f)

        val crop = computePatchSourceCrop(400, 200, sourceRect = source, targetRect = outside)

        assertEquals(PatchSourceCrop(0, 0, 400, 200), crop)
    }

    @Test
    fun `centered text offset is clamped symmetrically to thirty percent of the box`() {
        assertEquals(30f, clampedCenteredTextOffsetDp(40f, 100f), 0.001f)
        assertEquals(-30f, clampedCenteredTextOffsetDp(-40f, 100f), 0.001f)
        assertEquals(10f, clampedCenteredTextOffsetDp(10f, 100f), 0.001f)
    }

    @Test
    fun `shape center uses exactly the same clamped offset as the rendered text`() {
        assertEquals(0.6f, shapeCenterForClampedOffset(0.5f, 30f, 300f), 0.001f)
        assertEquals(0.5f, shapeCenterForClampedOffset(0.5f, 30f, 0f), 0.001f)
    }

    @Test
    fun `anchored OCR bounds preserve OCR height and leave downward room to the patch edge`() {
        val bounds = computeAnchoredOcrBounds(
            ocrLeftF = 0.20f,
            ocrTopF = 0.10f,
            ocrRightF = 0.40f,
            ocrBottomF = 0.14f,
            boxLeftF = 0.10f,
            boxTopF = 0.05f,
            boxRightF = 0.50f,
            imageWidthDp = 1000f,
            imageHeightDp = 2000f,
            outerWidthDp = 400f,
            contentMaxHeightDp = 300f,
            bleedYDp = 0f,
            verticalPaddingDp = 0f,
        )

        assertEquals(100f, bounds.topPadDp, 0.001f) // (0.10 - 0.05) * 2000
        assertEquals(200f, bounds.maxHeightDp, 0.001f) // zbylý prostor k okraji záplaty
        assertEquals(80f, bounds.minHeightDp, 0.001f) // (0.14 - 0.10) * 2000
        assertEquals(0f, bounds.offsetXDp, 0.001f)
        assertEquals(388f, bounds.widthDp, 0.001f) // 400 - 2 * 6dp horizontal padding
    }

    @Test
    fun `anchored OCR width shrinks symmetrically when the OCR center is offset`() {
        val bounds = computeAnchoredOcrBounds(
            ocrLeftF = 0.25f,
            ocrTopF = 0.10f,
            ocrRightF = 0.45f,
            ocrBottomF = 0.14f,
            boxLeftF = 0.10f,
            boxTopF = 0.05f,
            boxRightF = 0.50f,
            imageWidthDp = 1000f,
            imageHeightDp = 2000f,
            outerWidthDp = 400f,
            contentMaxHeightDp = 300f,
            bleedYDp = 0f,
            verticalPaddingDp = 0f,
        )

        assertEquals(50f, bounds.offsetXDp, 0.001f)
        assertEquals(288f, bounds.widthDp, 0.001f) // 388 - 2 * 50; nic nepřeteče z vnitřní šířky
    }
}
