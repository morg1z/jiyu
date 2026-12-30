package com.haise.jiyu.ui.components

import android.graphics.Bitmap
import coil.size.Size
import coil.transform.Transformation

/**
 * Pure JVM separable box-blur over an ARGB pixel array (no RenderEffect / GPU shaders).
 * Produces a smooth backdrop blur while avoiding Vulkan shader compilation failures on Android 17 Adreno.
 */
internal fun boxBlurArgb(pixels: IntArray, width: Int, height: Int, radius: Int, passes: Int = 3) {
    if (width <= 1 || height <= 1 || radius <= 0 || passes <= 0 || pixels.size < width * height) return
    val scratch = IntArray(width * height)
    repeat(passes) {
        boxBlurHorizontal(pixels, scratch, width, height, radius)
        boxBlurVertical(scratch, pixels, width, height, radius)
    }
}

private fun boxBlurHorizontal(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val window = radius * 2 + 1
    for (y in 0 until height) {
        val row = y * width
        var sumA = 0
        var sumR = 0
        var sumG = 0
        var sumB = 0
        for (i in -radius..radius) {
            val c = src[row + i.coerceIn(0, width - 1)]
            sumA += (c ushr 24) and 0xFF
            sumR += (c ushr 16) and 0xFF
            sumG += (c ushr 8) and 0xFF
            sumB += c and 0xFF
        }
        for (x in 0 until width) {
            dst[row + x] = ((sumA / window) shl 24) or
                ((sumR / window) shl 16) or
                ((sumG / window) shl 8) or
                (sumB / window)
            val removeC = src[row + (x - radius).coerceIn(0, width - 1)]
            val addC = src[row + (x + radius + 1).coerceIn(0, width - 1)]
            sumA += ((addC ushr 24) and 0xFF) - ((removeC ushr 24) and 0xFF)
            sumR += ((addC ushr 16) and 0xFF) - ((removeC ushr 16) and 0xFF)
            sumG += ((addC ushr 8) and 0xFF) - ((removeC ushr 8) and 0xFF)
            sumB += (addC and 0xFF) - (removeC and 0xFF)
        }
    }
}

private fun boxBlurVertical(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
    val window = radius * 2 + 1
    for (x in 0 until width) {
        var sumA = 0
        var sumR = 0
        var sumG = 0
        var sumB = 0
        for (i in -radius..radius) {
            val c = src[i.coerceIn(0, height - 1) * width + x]
            sumA += (c ushr 24) and 0xFF
            sumR += (c ushr 16) and 0xFF
            sumG += (c ushr 8) and 0xFF
            sumB += c and 0xFF
        }
        for (y in 0 until height) {
            dst[y * width + x] = ((sumA / window) shl 24) or
                ((sumR / window) shl 16) or
                ((sumG / window) shl 8) or
                (sumB / window)
            val removeC = src[(y - radius).coerceIn(0, height - 1) * width + x]
            val addC = src[(y + radius + 1).coerceIn(0, height - 1) * width + x]
            sumA += ((addC ushr 24) and 0xFF) - ((removeC ushr 24) and 0xFF)
            sumR += ((addC ushr 16) and 0xFF) - ((removeC ushr 16) and 0xFF)
            sumG += ((addC ushr 8) and 0xFF) - ((removeC ushr 8) and 0xFF)
            sumB += (addC and 0xFF) - (removeC and 0xFF)
        }
    }
}

/**
 * Cached Coil [Transformation] that blurs downsampled detail backdrops once on CPU
 * instead of invoking per-frame GPU `Modifier.blur(...)` (RenderEffect).
 */
class BackdropBlurTransformation(
    private val radius: Int = 6,
    private val passes: Int = 3,
) : Transformation {

    override val cacheKey: String = "backdrop_blur_v1_r${radius}_p$passes"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val w = input.width
        val h = input.height
        if (w <= 1 || h <= 1) return input
        val out = input.copy(Bitmap.Config.ARGB_8888, true) ?: return input
        val pixels = IntArray(w * h)
        out.getPixels(pixels, 0, w, 0, 0, w, h)
        boxBlurArgb(pixels, w, h, radius = radius, passes = passes)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }
}
