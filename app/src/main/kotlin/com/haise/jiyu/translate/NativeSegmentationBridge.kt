package com.haise.jiyu.translate

import com.haise.jiyu.nativecore.BubbleGeometryNative

/**
 * Interní most mezi segmentačním pipeline a Rust nativecore (EXPERIMENTAL -
 * větev experimental/rust-native-core, defaultně VYPNUTÝ přes
 * [BubbleGeometryNative.enabled]; viz docs/native-core/).
 *
 * Vzor použití: když je native aktivní, zkusí se native cesta; jakékoli selhání
 * (null, výjimka, nekonzistentní výstup) se tiše odloží jako fallback na Kotlin
 * implementaci, která zůstává kanonickou referencí. Native cesta nesmí změnit
 * uživatelsky viditelné výsledky - vynuceno parity testy (NativeParityTest).
 */
internal object NativeSegmentationBridge {

    /**
     * Decode + NMS buď native (jedno coarse JNI volání) nebo Kotlin referencí.
     * Výstup je vždy stejný typ jako Kotlin cesta - volající se o původ nemusí starat.
     */
    fun decodeAndNms(
        flatDet: FloatArray,
        numAnchors: Int,
        numClasses: Int,
        numMaskCoeffs: Int,
        confThreshold: Float,
        iouThreshold: Float,
    ): List<RawSegDetection> {
        if (BubbleGeometryNative.active()) {
            try {
                val flat = BubbleGeometryNative.decodeAndNms(
                    flatDet, numAnchors, numClasses, numMaskCoeffs, confThreshold, iouThreshold,
                )
                if (flat != null) {
                    val rowLen = 6 + numMaskCoeffs
                    if (flat.size % rowLen == 0) {
                        return (0 until flat.size / rowLen).map { i ->
                            val base = i * rowLen
                            RawSegDetection(
                                box = RawBoxDetection(
                                    leftPx = flat[base],
                                    topPx = flat[base + 1],
                                    rightPx = flat[base + 2],
                                    bottomPx = flat[base + 3],
                                    classId = flat[base + 4].toInt(),
                                    score = flat[base + 5],
                                ),
                                maskCoeffs = flat.copyOfRange(base + 6, base + rowLen),
                            )
                        }
                    }
                }
            } catch (_: Throwable) {
                // fallback níže - native chyba nesmí shodit stránku
            }
        }
        return nonMaxSuppressionSeg(
            decodeYoloSegOutput(flatDet, numAnchors, numClasses, numMaskCoeffs, confThreshold),
            iouThreshold,
        )
    }
}
