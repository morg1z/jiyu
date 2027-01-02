package com.haise.jiyu.translate

import kotlin.math.roundToInt

/**
 * Rozšířený vstupní řez pro inpainting plus pozice finálního výstupu uvnitř něj.
 *
 * Záplata se vykresluje zpátky jen přes cílový render box. Inpainting ale potřebuje vidět
 * okolní kresbu/texturu i mimo ten box - bez kontextu MI-GAN u masky dotýkající se okraje
 * extrapoluje z jediné strany a na hranici vzniká viditelný šev. Provider proto zpracuje
 * širší řez a z výsledku teprve vyřízne původní cílovou oblast.
 */
internal data class PatchContextCrop(
    val sourceLeft: Int,
    val sourceTop: Int,
    val sourceRight: Int,
    val sourceBottom: Int,
    val outputX: Int,
    val outputY: Int,
    val outputWidth: Int,
    val outputHeight: Int,
) {
    val sourceWidth: Int get() = sourceRight - sourceLeft
    val sourceHeight: Int get() = sourceBottom - sourceTop
}

/** Podíl cílového rozměru přidaný jako kontext na KAŽDÉ straně řezu. */
private const val PATCH_CONTEXT_MARGIN_FRACTION = 0.22f

/** Minimální kontext i u malých captionů; na downscaled base bitmapě jinak nestačí ani na jeden periodický motiv. */
private const val MIN_PATCH_CONTEXT_MARGIN_PX = 8

/**
 * Spočítá kontextový řez kolem cílového boxu v pixelech zdroje. Cílový box se nejdřív
 * ořízne na bitmapu - finální bitmapa patch loopu odpovídá právě téhle viditelné části.
 */
internal fun computePatchContextCrop(
    targetLeft: Int,
    targetTop: Int,
    targetRight: Int,
    targetBottom: Int,
    imageWidth: Int,
    imageHeight: Int,
): PatchContextCrop {
    val clippedLeft = targetLeft.coerceIn(0, imageWidth)
    val clippedTop = targetTop.coerceIn(0, imageHeight)
    val clippedRight = targetRight.coerceIn(0, imageWidth)
    val clippedBottom = targetBottom.coerceIn(0, imageHeight)
    val targetW = clippedRight - clippedLeft
    val targetH = clippedBottom - clippedTop
    if (targetW <= 0 || targetH <= 0) {
        return PatchContextCrop(clippedLeft, clippedTop, clippedLeft, clippedTop, 0, 0, 0, 0)
    }
    val padX = maxOf(MIN_PATCH_CONTEXT_MARGIN_PX, (targetW * PATCH_CONTEXT_MARGIN_FRACTION).roundToInt())
    val padY = maxOf(MIN_PATCH_CONTEXT_MARGIN_PX, (targetH * PATCH_CONTEXT_MARGIN_FRACTION).roundToInt())
    val sourceLeft = (clippedLeft - padX).coerceAtLeast(0)
    val sourceTop = (clippedTop - padY).coerceAtLeast(0)
    val sourceRight = (clippedRight + padX).coerceAtMost(imageWidth)
    val sourceBottom = (clippedBottom + padY).coerceAtMost(imageHeight)
    return PatchContextCrop(
        sourceLeft = sourceLeft,
        sourceTop = sourceTop,
        sourceRight = sourceRight,
        sourceBottom = sourceBottom,
        outputX = clippedLeft - sourceLeft,
        outputY = clippedTop - sourceTop,
        outputWidth = targetW,
        outputHeight = targetH,
    )
}

/**
 * Vyřízne obdélník z lineárního ARGB pole. Kvůli subpixelovému zaokrouhlení u region-decode
 * může žádaný okraj přečnívat o pixel; okrajové pixely se v tom případě replikují, aby
 * výstup měl přesně požadované rozměry a zůstal registrovaný na render box.
 */
internal fun cropArgbRegionReplicatingEdges(
    source: IntArray,
    sourceWidth: Int,
    sourceHeight: Int,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
): IntArray {
    if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0 || height <= 0 || source.size < sourceWidth * sourceHeight) return IntArray(0)
    val out = IntArray(width * height)
    for (yy in 0 until height) {
        val sy = (y + yy).coerceIn(0, sourceHeight - 1)
        for (xx in 0 until width) {
            val sx = (x + xx).coerceIn(0, sourceWidth - 1)
            out[yy * width + xx] = source[sy * sourceWidth + sx]
        }
    }
    return out
}

/** Stejný ořez pro masku; pixely mimo zdroj jsou konzervativně nemaskované. */
internal fun cropMaskRegion(
    source: BooleanArray,
    sourceWidth: Int,
    sourceHeight: Int,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
): BooleanArray {
    if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0 || height <= 0 || source.size < sourceWidth * sourceHeight) return BooleanArray(0)
    val out = BooleanArray(width * height)
    for (yy in 0 until height) {
        val sy = y + yy
        if (sy !in 0 until sourceHeight) continue
        for (xx in 0 until width) {
            val sx = x + xx
            if (sx in 0 until sourceWidth) out[yy * width + xx] = source[sy * sourceWidth + sx]
        }
    }
    return out
}
