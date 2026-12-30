package com.haise.jiyu.ui.reader

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix

/**
 * Pure render-only color filter configuration for the reader canvas.
 * Never affects OCR, bubble detection/segmentation, translation, or cached/downloaded files.
 */
data class ReaderColorFilterConfig(
    val enabled: Boolean = false,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val invert: Boolean = false,
    val grayscale: Boolean = false,
    val warmTint: Float = 0f,
) {
    fun normalized(): ReaderColorFilterConfig = copy(
        brightness = brightness.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS),
        contrast = contrast.coerceIn(MIN_CONTRAST, MAX_CONTRAST),
        warmTint = warmTint.coerceIn(0f, 1f),
    )

    fun isIdentity(): Boolean {
        if (!enabled) return true
        val n = normalized()
        return !n.invert &&
            !n.grayscale &&
            kotlin.math.abs(n.brightness) < 0.001f &&
            kotlin.math.abs(n.contrast - 1f) < 0.001f &&
            n.warmTint < 0.001f
    }

    /**
     * Composes a 4x5 row-major ColorMatrix (20 floats) combining BT.709 grayscale,
     * warm paper tint, contrast, brightness, and inversion.
     */
    fun toColorMatrix(): FloatArray {
        val n = normalized()
        var m = identityMatrix()
        if (!n.enabled) return m

        if (n.grayscale) {
            m = multiplyMatrices(
                floatArrayOf(
                    0.2126f, 0.7152f, 0.0722f, 0f, 0f,
                    0.2126f, 0.7152f, 0.0722f, 0f, 0f,
                    0.2126f, 0.7152f, 0.0722f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
                m,
            )
        }
        if (n.warmTint > 0f) {
            val t = n.warmTint
            val rScale = 1f
            val gScale = 1f - 0.08f * t
            val bScale = 1f - 0.28f * t
            m = multiplyMatrices(
                floatArrayOf(
                    rScale, 0f, 0f, 0f, 8f * t,
                    0f, gScale, 0f, 0f, 2f * t,
                    0f, 0f, bScale, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f,
                ),
                m,
            )
        }
        if (kotlin.math.abs(n.contrast - 1f) >= 0.001f || kotlin.math.abs(n.brightness) >= 0.001f) {
            val c = n.contrast
            val translate = (0.5f * (1f - c) + n.brightness) * 255f
            m = multiplyMatrices(
                floatArrayOf(
                    c, 0f, 0f, 0f, translate,
                    0f, c, 0f, 0f, translate,
                    0f, 0f, c, 0f, translate,
                    0f, 0f, 0f, 1f, 0f,
                ),
                m,
            )
        }
        if (n.invert) {
            m = multiplyMatrices(
                floatArrayOf(
                    -1f, 0f, 0f, 0f, 255f,
                    0f, -1f, 0f, 0f, 255f,
                    0f, 0f, -1f, 0f, 255f,
                    0f, 0f, 0f, 1f, 0f,
                ),
                m,
            )
        }
        return m
    }

    /** Returns `null` when identity so Compose skips offscreen GPU color-matrix work. */
    fun toComposeColorFilter(): ColorFilter? =
        if (isIdentity()) null else ColorFilter.colorMatrix(ColorMatrix(toColorMatrix()))

    fun serialize(): String {
        val n = normalized()
        return "e=${if (n.enabled) 1 else 0};b=${n.brightness};c=${n.contrast};i=${if (n.invert) 1 else 0};g=${if (n.grayscale) 1 else 0};w=${n.warmTint}"
    }

    companion object {
        const val MIN_BRIGHTNESS = -0.5f
        const val MAX_BRIGHTNESS = 0.5f
        const val MIN_CONTRAST = 0.5f
        const val MAX_CONTRAST = 1.8f

        val DEFAULT = ReaderColorFilterConfig()
        val WARM_BOOK = ReaderColorFilterConfig(enabled = true, brightness = -0.02f, contrast = 0.96f, warmTint = 0.65f)
        val GRAYSCALE = ReaderColorFilterConfig(enabled = true, grayscale = true)
        val INVERT = ReaderColorFilterConfig(enabled = true, invert = true)

        fun deserialize(raw: String): ReaderColorFilterConfig {
            if (raw.isBlank()) return DEFAULT
            return runCatching {
                val map = raw.split(';')
                    .mapNotNull { part ->
                        val kv = part.split('=', limit = 2)
                        if (kv.size == 2) kv[0].trim() to kv[1].trim() else null
                    }
                    .toMap()
                ReaderColorFilterConfig(
                    enabled = map["e"] == "1",
                    brightness = map["b"]?.toFloatOrNull() ?: 0f,
                    contrast = map["c"]?.toFloatOrNull() ?: 1f,
                    invert = map["i"] == "1",
                    grayscale = map["g"] == "1",
                    warmTint = map["w"]?.toFloatOrNull() ?: 0f,
                ).normalized()
            }.getOrDefault(DEFAULT)
        }

        private fun identityMatrix(): FloatArray = floatArrayOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )

        private fun multiplyMatrices(a: FloatArray, b: FloatArray): FloatArray {
            val out = FloatArray(20)
            for (row in 0 until 4) {
                val r = row * 5
                for (col in 0 until 4) {
                    out[r + col] =
                        a[r] * b[col] +
                        a[r + 1] * b[5 + col] +
                        a[r + 2] * b[10 + col] +
                        a[r + 3] * b[15 + col]
                }
                out[r + 4] =
                    a[r] * b[4] +
                    a[r + 1] * b[9] +
                    a[r + 2] * b[14] +
                    a[r + 3] * b[19] +
                    a[r + 4]
            }
            return out
        }
    }
}
