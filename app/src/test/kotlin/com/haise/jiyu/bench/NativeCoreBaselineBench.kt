package com.haise.jiyu.bench

import com.haise.jiyu.translate.decodeYoloSegOutput
import com.haise.jiyu.translate.nonMaxSuppressionSeg
import com.haise.jiyu.translate.reconstructMask
import org.junit.Test
import kotlin.random.Random
import kotlin.system.measureNanoTime

/**
 * Baseline benchmarky současných Kotlin implementací numerických jader -
 * evidence pro rozhodnutí Rust migrace (docs/native-core/). DESKTOP JVM
 * (HotSpot) - NENÍ zařízení (ART se výrazně liší, obvykle hůř pro dense
 * numeriku). Reprezentativní velikosti z reálné pipeline:
 * - detekční výstup 640 input = 8400 anchorů, 1 třída + 32 mask coeffs
 * - prototypy 160x160 (1/4 vstupu), rekonstrukce masky na detekci
 * - typicky ~5-30 detekcí na stránku -> mask reconstruction je per-detekce
 */
class NativeCoreBaselineBench {

    private fun benchMs(label: String, warmup: Int = 3, reps: Int = 20, block: () -> Unit) {
        repeat(warmup) { block() }
        val times = LongArray(reps)
        for (i in 0 until reps) {
            times[i] = measureNanoTime { block() }
        }
        times.sort()
        val med = times[reps / 2] / 1e6
        val p90 = times[(reps * 9) / 10] / 1e6
        val min = times[0] / 1e6
        println("BENCH $label: median=${"%.2f".format(med)}ms p90=${"%.2f".format(p90)}ms min=${"%.2f".format(min)}ms")
    }

    @Test
    fun `baseline kotlin numeric kernels`() {
        val numAnchors = 8400
        val numClasses = 1
        val numCoeffs = 32
        val channels = 4 + numClasses + numCoeffs
        val rnd = Random(42)

        // realisticky detekcni vystup: par boxu nad prahem, zbytek sum
        val detOutput = FloatArray(channels * numAnchors) { rnd.nextFloat() * 0.3f }
        for (a in 0 until 20) {
            detOutput[0 * numAnchors + a] = 100f + a * 20  // cx
            detOutput[1 * numAnchors + a] = 100f + a * 15  // cy
            detOutput[2 * numAnchors + a] = 80f            // w
            detOutput[3 * numAnchors + a] = 100f           // h
            detOutput[4 * numAnchors + a] = 0.9f           // class score
        }

        benchMs("decodeYoloSegOutput(8400 anchors)") {
            val dets = decodeYoloSegOutput(detOutput, numAnchors, numClasses, numCoeffs, 0.25f)
            check(dets.isNotEmpty())
        }

        val dets = decodeYoloSegOutput(detOutput, numAnchors, numClasses, numCoeffs, 0.25f)
        benchMs("nonMaxSuppressionSeg(${dets.size} dets)") {
            val kept = nonMaxSuppressionSeg(dets, 0.45f)
            check(kept.isNotEmpty())
        }

        // mask reconstruction: 160x160 prototypy, 32 coeffs - per detekce
        val protoH = 160
        val protoW = 160
        val protos = FloatArray(numCoeffs * protoH * protoW) { rnd.nextFloat() * 2f - 1f }
        val coeffs = FloatArray(numCoeffs) { rnd.nextFloat() * 2f - 1f }

        benchMs("reconstructMask(160x160x32) x1 detection") {
            val mask = reconstructMask(coeffs, protos, protoH, protoW)
            check(mask.isNotEmpty())
        }

        // cela stranka: typicky 10 detekci potrebuje masku
        benchMs("reconstructMask x10 detections (typicka stranka)") {
            repeat(10) {
                val mask = reconstructMask(coeffs, protos, protoH, protoW)
                check(mask.isNotEmpty())
            }
        }

        // FEROVA kontrola: optimalizovana Kotlin varianta reconstructMask (cache-friendly
        // plane-outer poradi jako Rust) - audit nesmi srovnavat Rust jen s naivni implementaci
        benchMs("reconstructMask x10 OPTIMIZED kotlin (plane-outer)") {
            repeat(10) {
                val planeSize = protoH * protoW
                val sums = FloatArray(planeSize)
                for (k in 0 until numCoeffs) {
                    val coeff = coeffs[k]
                    val off = k * planeSize
                    for (p in 0 until planeSize) sums[p] += coeff * protos[off + p]
                }
                val mask = BooleanArray(planeSize) { i -> (1f / (1f + Math.exp(-sums[i].toDouble()))).toFloat() > 0.5f }
                check(mask.isNotEmpty())
            }
        }

        // ekvivalent pixel-konverze letterboxToFloatBuffer (640x640 RGBA->planar float)
        // - Bitmap cast je nativni Android, tady merime jen Kotlin konverzni smycky
        val size = 640
        val pixels = IntArray(size * size) { rnd.nextInt() }
        benchMs("letterbox pixel conversion 640x640 (3 planar loops)") {
            val buffer = java.nio.FloatBuffer.allocate(3 * size * size)
            for (i in pixels.indices) buffer.put(((pixels[i] shr 16) and 0xFF) / 255f)
            for (i in pixels.indices) buffer.put(((pixels[i] shr 8) and 0xFF) / 255f)
            for (i in pixels.indices) buffer.put((pixels[i] and 0xFF) / 255f)
            buffer.rewind()
        }
    }
}
