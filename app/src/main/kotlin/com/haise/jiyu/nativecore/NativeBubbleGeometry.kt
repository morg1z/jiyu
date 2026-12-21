package com.haise.jiyu.nativecore


/**
 * Integrační bod native bubble geometry (EXPERIMENTAL, defaultně vypnuto - viz
 * [BubbleGeometryNative.enabled]). Vzor: native cesta se zkusí jen když je aktivní,
 * jakékoli selhání (null, výjimka, špatná délka výstupu) padá zpátky na Kotlin
 * implementaci, která zůstává kanonickou referencí. Fail-closed: native se nikdy
 * nesmí projevit jinými výsledky než Kotlin - parity testy vynucují shodu.
 */
object NativeBubbleGeometry {

    /**
     * Rekonstrukce binární masky jedné detekce - native batch(nd=1) s bitunpackem,
     * fallback na čistou Kotlin [reconstructMask].
     */
    fun reconstructMask(
        maskCoeffs: FloatArray,
        prototypes: FloatArray,
        protoH: Int,
        protoW: Int,
        threshold: Float = 0.5f,
    ): BooleanArray {
        if (BubbleGeometryNative.active()) {
            try {
                val packed = BubbleGeometryNative.reconstructMasksBatch(
                    coeffs = maskCoeffs,
                    numDetections = 1,
                    numCoeffs = maskCoeffs.size,
                    prototypes = prototypes,
                    protoH = protoH,
                    protoW = protoW,
                    threshold = threshold,
                )
                val planeSize = protoH * protoW
                val expectedBytes = (planeSize + 7) / 8
                if (packed != null && packed.size == expectedBytes) {
                    return unpackBits(packed, planeSize)
                }
            } catch (_: Throwable) {
                // fallback níže - native chyba nesmí shodit překlad stránky
            }
        }
        return com.haise.jiyu.translate.reconstructMask(maskCoeffs, prototypes, protoH, protoW, threshold)
    }

    /** Bitpack (bit p = pixel p, LSB-first v bajtu) -> BooleanArray, inverze Rust packeru. */
    private fun unpackBits(packed: ByteArray, planeSize: Int): BooleanArray {
        val out = BooleanArray(planeSize)
        for (p in 0 until planeSize) {
            out[p] = (packed[p / 8].toInt() shr (p % 8)) and 1 != 0
        }
        return out
    }
}
