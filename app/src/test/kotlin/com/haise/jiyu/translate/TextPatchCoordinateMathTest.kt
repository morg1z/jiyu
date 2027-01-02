package com.haise.jiyu.translate

import com.haise.jiyu.ui.reader.CropFractions
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Přímé jednotkové testy souřadnicové matematiky [TextPatchProvider] (audit OCR-16).
 */
class TextPatchCoordinateMathTest {

    @Test
    fun `cropToOriginal maps cropped coordinates back to original image space`() {
        assertEquals(0.25f, cropToOriginalX(0.25f, null), 0.0001f)
        assertEquals(0.75f, cropToOriginalY(0.75f, null), 0.0001f)

        val crop = CropFractions(leftF = 0.10f, topF = 0.05f, rightF = 0.20f, bottomF = 0.15f)
        // spanX = 0.70, spanY = 0.80
        assertEquals(0.10f, cropToOriginalX(0f, crop), 0.0001f)
        assertEquals(0.80f, cropToOriginalX(1f, crop), 0.0001f)
        assertEquals(0.45f, cropToOriginalX(0.5f, crop), 0.0001f)
        assertEquals(0.05f, cropToOriginalY(0f, crop), 0.0001f)
        assertEquals(0.85f, cropToOriginalY(1f, crop), 0.0001f)
        assertEquals(0.45f, cropToOriginalY(0.5f, crop), 0.0001f)

        // Degenerate crop (sum >= 1) clamps span to 0.01f without NaN/negative inversion.
        val extreme = CropFractions(leftF = 0.6f, topF = 0.6f, rightF = 0.6f, bottomF = 0.6f)
        assertEquals(0.605f, cropToOriginalX(0.5f, extreme), 0.0001f)
        assertEquals(0.605f, cropToOriginalY(0.5f, extreme), 0.0001f)
    }

    @Test
    fun `computeEffectivePatchRect uses recovered shape directly in original space and remaps plan rect when cropped`() {
        val crop = CropFractions(leftF = 0.10f, topF = 0.10f, rightF = 0.10f, bottomF = 0.10f)
        val planRect = PatchRect(leftF = 0.25f, topF = 0.50f, rightF = 0.75f, bottomF = 0.75f)

        val remapped = computeEffectivePatchRect(planRect, recoveredShape = null, crop = crop)
        // 0.10 + f * 0.80
        assertEquals(0.30f, remapped.leftF, 0.0001f)
        assertEquals(0.50f, remapped.topF, 0.0001f)
        assertEquals(0.70f, remapped.rightF, 0.0001f)
        assertEquals(0.70f, remapped.bottomF, 0.0001f)

        // Recovered shape is already in original bitmap space — must NOT be crop-remapped again.
        val shape = listOf(
            BubbleShapePoint(yF = 0.15f, leftF = 0.22f, rightF = 0.40f),
            BubbleShapePoint(yF = 0.20f, leftF = 0.18f, rightF = 0.48f),
            BubbleShapePoint(yF = 0.30f, leftF = 0.25f, rightF = 0.42f),
        )
        val fromShape = computeEffectivePatchRect(planRect, recoveredShape = shape, crop = crop)
        assertEquals(0.18f, fromShape.leftF, 0.0001f)
        assertEquals(0.15f, fromShape.topF, 0.0001f)
        assertEquals(0.48f, fromShape.rightF, 0.0001f)
        assertEquals(0.30f, fromShape.bottomF, 0.0001f)
    }

    @Test
    fun `computeNativePatchSample picks smallest power of two under pixel cap and caps at 16`() {
        val cap = 4_000_000L
        assertEquals(1, computeNativePatchSample(1000, 1000, cap)) // 1 MP <= 4 MP
        assertEquals(2, computeNativePatchSample(2500, 2500, cap)) // 6.25 MP -> /4 = 1.56 MP
        assertEquals(4, computeNativePatchSample(6000, 6000, cap)) // 36 MP -> /16 = 2.25 MP
        assertEquals(16, computeNativePatchSample(100_000, 100_000, cap)) // capped at 16
    }

    @Test
    fun `mapTextBoxToNativeTile projects cropped block coordinates relative to clipped tile origin and sample`() {
        val crop = CropFractions(leftF = 0.125f, topF = 0.0f, rightF = 0.125f, bottomF = 0.0f) // spanX = 0.75 (exact)
        val block = TranslatedBlock(
            originalText = "Hello",
            translatedText = "Ahoj",
            leftF = 0.25f,   // origX = 0.125 + 0.25 * 0.75 = 0.3125 -> 500 px on width=1600
            topF = 0.25f,    // origY = 0.25 -> 1000 px on height=4000
            rightF = 0.50f,  // origX = 0.125 + 0.50 * 0.75 = 0.50 -> 800 px
            bottomF = 0.50f, // origY = 0.50 -> 2000 px
        )

        val tileRect = mapTextBoxToNativeTile(
            block = block,
            crop = crop,
            sessionWidth = 1600,
            sessionHeight = 4000,
            clipLeft = 400,
            clipTop = 600,
            sample = 2,
        )

        assertEquals(50, tileRect.left)    // (500 - 400) / 2
        assertEquals(200, tileRect.top)    // (1000 - 600) / 2
        assertEquals(200, tileRect.right)  // (800 - 400) / 2
        assertEquals(700, tileRect.bottom) // (2000 - 600) / 2
    }
    @Test
    fun `blockInOriginalSpace remaps only geometry and preserves the rest of the block`() {
        val crop = CropFractions(leftF = 0.10f, topF = 0.05f, rightF = 0.20f, bottomF = 0.15f)
        val block = TranslatedBlock(
            originalText = "Hello",
            translatedText = "Ahoj",
            leftF = 0.25f, topF = 0.25f, rightF = 0.50f, bottomF = 0.50f,
            bgUniform = false,
            nativeLineHeightF = 0.02f,
        )

        val original = blockInOriginalSpace(block, crop)

        // spanX = 0.70, spanY = 0.80
        assertEquals(0.275f, original.leftF, 0.0001f)
        assertEquals(0.25f, original.topF, 0.0001f)
        assertEquals(0.45f, original.rightF, 0.0001f)
        assertEquals(0.45f, original.bottomF, 0.0001f)
        assertEquals(block.translatedText, original.translatedText)
        assertEquals(block.bgUniform, original.bgUniform)
        assertEquals(block.nativeLineHeightF, original.nativeLineHeightF, 0.0001f)
        assertEquals(block, blockInOriginalSpace(block, null))
    }

}
