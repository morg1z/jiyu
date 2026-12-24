package com.haise.jiyu.ui.components

import android.graphics.Bitmap
import coil.size.Size
import coil.transform.Transformation

/**
 * Coil transformace, která ořízne průhledné okraje bitmapy na obsahový bounding box.
 *
 * Proč: favicony zdrojů se stahují z veřejných služeb tak, jak je web má nasazené -
 * a řada webů (typicky Madara child-themes) používá jako favicon rovnou export
 * loga, kde glyph sedí jen v části čtvercového canvasu (cocomic: obsah zabírá
 * x 148-363 / y 0-251 z 512x512 - logo tak v ikonie vypadá posunuté nahoru).
 * Po oříznutí na obsah ho ContentScale.Fit v ikonie vycentruje automaticky.
 *
 * Crop zároveň normalizuje vizuální váhu ikon: glyph s velkým záměrným paddingem
 * se po crop+fit zvětší na plnou velikosti ikony stejně jako full-bleed loga.
 *
 * No-op pro bitmapy bez smysluplných průhledných okrajů (full-bleed loga, opaque
 * pozadí) i pro plně průhledné/nesmyslné vstupy. Alpha threshold 8 (z 255) -
 * antialiased hrany glypu nechávají na okrajích řídký průsvit, který nemá
 * ovlivnit vypočtený bbox.
 */
class AlphaTrimTransformation : Transformation {

    override val cacheKey: String = "AlphaTrimTransformation.v1"

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val w = input.width
        val h = input.height
        if (w < 4 || h < 4 || !input.hasAlpha()) return input

        val pixels = IntArray(w * h)
        input.getPixels(pixels, 0, w, 0, 0, w, h)

        val bbox = contentBounds(pixels, w, h) ?: return input
        val cropW = bbox.right - bbox.left + 1
        val cropH = bbox.bottom - bbox.top + 1
        // Obsah saha (skoro) k okrajum - neni co centrovat.
        if (cropW >= w - 1 && cropH >= h - 1) return input

        return Bitmap.createBitmap(input, bbox.left, bbox.top, cropW, cropH)
    }

    /** Obsahovy bounding box - cista funkcionalita oddelena od Bitmapu kvuli JVM testum. */
    data class ContentBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    companion object {
        const val ALPHA_THRESHOLD = 8

        /**
         * Bbox pixelu s alpha > [ALPHA_THRESHOLD] v row-major poli [pixels] (ARGB_8888).
         * null = plne pruhledny vstup (bez obsahu).
         */
        fun contentBounds(pixels: IntArray, w: Int, h: Int): ContentBounds? {
            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if ((pixels[row + x] ushr 24) > ALPHA_THRESHOLD) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            return if (maxX < 0) null else ContentBounds(minX, minY, maxX, maxY)
        }
    }
}
