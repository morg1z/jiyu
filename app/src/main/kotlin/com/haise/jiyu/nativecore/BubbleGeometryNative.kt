package com.haise.jiyu.nativecore

import java.nio.FloatBuffer

/**
 * Kotlin adapter nad Rust nativecore (native/jiyu-core). EXPERIMENTAL - větev
 * experimental/rust-native-core, defaultně VYPNUTÉ ([enabled] = false), zapnutí
 * přes dev nastavení až po on-device verifikaci (docs/native-core/).
 *
 * Bezpečnostní pozice:
 * - knihovna se nenačte/nespustí -> [available] false a volající použije Kotlin
 *   implementaci (ta zůstává v kódu jako fallback cesta)
 * - native null/false návrat = explicitní selhání -> fallback. Nikdy se tiše
 *   nemění výsledky - parity testy vynucují bit-exact shodu (tolerance 1e-6)
 * - žádné DB/schema změny, žádná persistence - čisté výpočetní kernely
 */
object BubbleGeometryNative {

    /**
     * Master switch - default false (neověřené na zařízení). Runtime přepínač
     * pro experimentální validaci; produkční zapnutí až s benchmarky na hw.
     */
    @Volatile
    var enabled: Boolean = false

    /** True, když se podařilo nahrát libjiyu_core.so - jinak všechno fallbackuje. */
    val available: Boolean by lazy {
        try {
            System.loadLibrary("jiyu_core")
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Zkratka pro volající: použít native cestu? */
    fun active(): Boolean = enabled && available

    /**
     * Batch rekonstrukce masek všech detekcí stránky v jednom JNI volání.
     * Výstup bitpackován (8x menší transfer): maska detekce d začíná na bit offsetu
     * d*planeSize, bit p = pixel p (řádky po sloupcích jako Kotlin BooleanArray).
     * Null = chyba -> Kotlin fallback.
     */
    external fun reconstructMasksBatch(
        coeffs: FloatArray,
        numDetections: Int,
        numCoeffs: Int,
        prototypes: FloatArray,
        protoH: Int,
        protoW: Int,
        threshold: Float,
    ): ByteArray?

    /**
     * Decode + NMS v jednom volání. Výstup flat per detekce:
     * [left,top,right,bottom,classId,score,coeff0..coeffK-1], počet = len/(6+numMaskCoeffs).
     * Null = chyba -> Kotlin fallback.
     */
    external fun decodeAndNms(
        output: FloatArray,
        numAnchors: Int,
        numClasses: Int,
        numMaskCoeffs: Int,
        confThreshold: Float,
        iouThreshold: Float,
    ): FloatArray?

    /**
     * ARGB pixely -> planar float přímo do DIRECT FloatBufferu (předává se ONNX
     * tensoru bez dalších kopií). Kapacita se předává explicitně ve floatech -
     * JNI-reported kapacita view bufferů není mezi JVM/ART přenositelná.
     * False = chyba -> Kotlin fallback.
     */
    external fun pixelsToPlanarFloat(pixels: IntArray, outBuffer: FloatBuffer, outCapacityFloats: Int): Boolean
}
