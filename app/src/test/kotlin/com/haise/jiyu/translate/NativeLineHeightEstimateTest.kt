package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Test

/** Čisté JVM invarianty odhadu nativního modulu písma pro celobublinovou manga-ocr cestu. */
class NativeLineHeightEstimateTest {

    private fun box() = DetectedBubbleBox(
        leftF = 0.10f, topF = 0.10f, rightF = 0.50f, bottomF = 0.60f,
        classId = 0, score = 0.9f,
    )

    private fun line(left: Float, top: Float, right: Float, bottom: Float, vertical: Boolean) = RawTextBlock(
        text = "あ", leftF = left, topF = top, rightF = right, bottomF = bottom, isVertical = vertical,
    )

    @Test
    fun `vertical MLKit line width becomes native module after aspect conversion`() {
        val estimate = estimateMangaNativeLineHeightF(
            mlKitLines = listOf(line(0.20f, 0.20f, 0.24f, 0.50f, vertical = true)),
            box = box(),
            textLeftF = 0.20f, textTopF = 0.20f, textRightF = 0.30f, textBottomF = 0.50f,
            lineCount = 2,
            pageAspectRatio = 0.5f,
        )
        assertEquals(0.04f * 0.5f, estimate, 0.0001f)
    }

    @Test
    fun `horizontal MLKit line height is used directly`() {
        val estimate = estimateMangaNativeLineHeightF(
            mlKitLines = listOf(line(0.15f, 0.20f, 0.45f, 0.24f, vertical = false)),
            box = box(),
            textLeftF = 0.15f, textTopF = 0.20f, textRightF = 0.45f, textBottomF = 0.24f,
            lineCount = 1,
            pageAspectRatio = 0.5f,
        )
        assertEquals(0.04f, estimate, 0.0001f)
    }

    @Test
    fun `vertical fallback divides imprint width by column count`() {
        val estimate = estimateMangaNativeLineHeightF(
            mlKitLines = emptyList(),
            box = box(),
            textLeftF = 0.20f, textTopF = 0.20f, textRightF = 0.30f, textBottomF = 0.50f,
            lineCount = 2,
            pageAspectRatio = 0.5f,
        )
        assertEquals((0.10f * 0.5f) / 2f, estimate, 0.0001f)
    }

    @Test
    fun `horizontal fallback divides imprint height by line count`() {
        val estimate = estimateMangaNativeLineHeightF(
            mlKitLines = emptyList(),
            box = box(),
            textLeftF = 0.10f, textTopF = 0.20f, textRightF = 0.45f, textBottomF = 0.28f,
            lineCount = 2,
            pageAspectRatio = 0.5f,
        )
        assertEquals(0.08f / 2f, estimate, 0.0001f)
    }

    @Test
    fun `invalid fallback geometry returns zero instead of a bogus cap`() {
        val estimate = estimateMangaNativeLineHeightF(
            mlKitLines = emptyList(),
            box = box(),
            textLeftF = 0.30f, textTopF = 0.20f, textRightF = 0.30f, textBottomF = 0.50f,
            lineCount = 1,
            pageAspectRatio = 0.5f,
        )
        assertEquals(0f, estimate, 0.0001f)
    }
}
