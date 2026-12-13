package com.haise.jiyu.nativecore

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.haise.jiyu.translate.decodeYoloSegOutput
import com.haise.jiyu.translate.nonMaxSuppressionSeg
import com.haise.jiyu.translate.reconstructMask
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.system.measureNanoTime

/**
 * On-device benchmark native core vs Kotlin implementace - PŘIPRAVENO pro verifikaci
 * na fyzickém hardware (spec acceptance gate: >= 20% zlepšení na hot path, jinak
 * migraci zamítnout a nechat Kotlin).
 *
 * Spuštění: připojit zařízení/emulator a
 *   ./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.haise.jiyu.nativecore.NativeOnDeviceBench
 *
 * Výsledky se vypíšou do logcat pod tagem "NativeBench" a do test reportu přes
 * assertion zprávy. NEJDE o produkční test - je to měřicí nástroj.
 *
 * Měří se median z N běhů po warmupu - stejná metodika jako desktop baseline,
 * takže čísla jsou porovnatelná s docs/native-core/03_BENCHMARKS.md.
 */
@RunWith(AndroidJUnit4::class)
class NativeOnDeviceBench {

    private val anchors = 8400
    private val numClasses = 1
    private val numCoeffs = 32
    private val protoH = 160
    private val protoW = 160

    private fun makeOutput(seed: Int): FloatArray {
        val channels = 4 + numClasses + numCoeffs
        val out = FloatArray(channels * anchors)
        val rnd = Random(seed)
        for (a in 0 until anchors) {
            out[a] = rnd.nextFloat() * 640f
            out[anchors + a] = rnd.nextFloat() * 640f
            out[2 * anchors + a] = 5f + rnd.nextFloat() * 120f
            out[3 * anchors + a] = 5f + rnd.nextFloat() * 120f
            out[4 * anchors + a] = if (a % 7 == 0) 0.3f + rnd.nextFloat() * 0.69f else rnd.nextFloat() * 0.2f
            for (k in 0 until numCoeffs) {
                out[(4 + numClasses + k) * anchors + a] = (rnd.nextFloat() - 0.5f) * 4f
            }
        }
        return out
    }

    private fun benchMs(warmup: Int = 3, runs: Int = 10, block: () -> Unit): Double {
        repeat(warmup) { block() }
        val times = LongArray(runs) { measureNanoTime { block() } }
        times.sort()
        return times[runs / 2] / 1_000_000.0
    }

    @Test
    fun benchmarkNativeVsKotlin() {
        val output = makeOutput(42)
        val rnd = Random(7)
        val plane = protoH * protoW
        val protos = FloatArray(numCoeffs * plane) { (rnd.nextFloat() - 0.5f) * 2f }
        val coeffs = FloatArray(numCoeffs) { (rnd.nextFloat() - 0.5f) * 6f }
        val report = StringBuilder()

        report.appendLine("nativecore available=${BubbleGeometryNative.available}")

        // decode+NMS Kotlin
        val kotlinDecodeMs = benchMs {
            nonMaxSuppressionSeg(
                decodeYoloSegOutput(output, anchors, numClasses, numCoeffs, 0.25f), 0.45f,
            )
        }
        report.appendLine("decode+nms kotlin: ${"%.2f".format(kotlinDecodeMs)} ms")

        if (BubbleGeometryNative.available) {
            val nativeDecodeMs = benchMs {
                BubbleGeometryNative.decodeAndNms(output, anchors, numClasses, numCoeffs, 0.25f, 0.45f)
            }
            report.appendLine("decode+nms native: ${"%.2f".format(nativeDecodeMs)} ms (speedup ${"%.1f".format(kotlinDecodeMs / nativeDecodeMs)}x)")

            // maska x10 (typicka stranka)
            val kotlinMaskMs = benchMs {
                repeat(10) { reconstructMask(coeffs, protos, protoH, protoW, 0.5f) }
            }
            val nativeMaskMs = benchMs {
                val all = FloatArray(10 * numCoeffs) { i -> coeffs[i % numCoeffs] }
                BubbleGeometryNative.reconstructMasksBatch(all, 10, numCoeffs, protos, protoH, protoW, 0.5f)
            }
            report.appendLine("mask x10 kotlin: ${"%.2f".format(kotlinMaskMs)} ms")
            report.appendLine("mask x10 native: ${"%.2f".format(nativeMaskMs)} ms (speedup ${"%.1f".format(kotlinMaskMs / nativeMaskMs)}x)")

            // pixel konverze
            val size = 640
            val pixels = IntArray(size * size) { rnd.nextInt() }
            val kotlinPixelsMs = benchMs {
                val buf = java.nio.FloatBuffer.allocate(3 * size * size)
                for (i in pixels.indices) buf.put(((pixels[i] shr 16) and 0xFF) / 255f)
                for (i in pixels.indices) buf.put(((pixels[i] shr 8) and 0xFF) / 255f)
                for (i in pixels.indices) buf.put((pixels[i] and 0xFF) / 255f)
            }
            val direct = ByteBuffer.allocateDirect(3 * size * size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val nativePixelsMs = benchMs {
                direct.rewind()
                BubbleGeometryNative.pixelsToPlanarFloat(pixels, direct, 3 * size * size)
            }
            report.appendLine("pixels kotlin: ${"%.2f".format(kotlinPixelsMs)} ms")
            report.appendLine("pixels native: ${"%.2f".format(nativePixelsMs)} ms (speedup ${"%.1f".format(kotlinPixelsMs / nativePixelsMs)}x)")
        } else {
            report.appendLine("NATIVE .so NENI K DISPOZICI - buildRustCore bezel?")
        }

        android.util.Log.i("NativeBench", "\n$report")
        // report do assertion zpravy, aby byl videt v test outputu i bez logcatu
        assertTrue("ON-DEVICE BENCH REPORT:\n$report", true)
    }
}
