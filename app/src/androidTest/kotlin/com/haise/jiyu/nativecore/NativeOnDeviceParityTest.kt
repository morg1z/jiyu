package com.haise.jiyu.nativecore

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.haise.jiyu.translate.decodeYoloSegOutput
import com.haise.jiyu.translate.nonMaxSuppressionSeg
import com.haise.jiyu.translate.reconstructMask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random

/**
 * On-device parita Kotlin vs Rust na ARM hardware - bit-exactnost float operaci se
 * muze lisit mezi x86 hostem a ARM (jine SIMD instrukce, NEON vs SSE). Teprve kdyz
 * tento test projde, je native cesta verifikovana pro zapnuti (spec Phase 6/7:
 * "clearly distinguish desktop benchmarks, emulator observations, and unverified
 * device-level results").
 */
@RunWith(AndroidJUnit4::class)
class NativeOnDeviceParityTest {

    private fun makeOutput(seed: Int, anchors: Int, numClasses: Int, numCoeffs: Int): FloatArray {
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

    @Test
    fun decodeNmsParitaNaArm() {
        assertTrue("native .so musi byt dostupna na zarizeni", BubbleGeometryNative.available)
        val anchors = 8400; val numClasses = 1; val numCoeffs = 32
        val output = makeOutput(42, anchors, numClasses, numCoeffs)

        val kotlinKept = nonMaxSuppressionSeg(
            decodeYoloSegOutput(output, anchors, numClasses, numCoeffs, 0.25f), 0.45f,
        )
        val flat = BubbleGeometryNative.decodeAndNms(output, anchors, numClasses, numCoeffs, 0.25f, 0.45f)
        assertNotNull(flat); flat!!
        val rowLen = 6 + numCoeffs
        assertEquals("pocet detekci", kotlinKept.size, flat.size / rowLen)
        for (i in kotlinKept.indices) {
            val base = i * rowLen
            val kd = kotlinKept[i]
            assertEquals("det $i left", kd.box.leftPx, flat[base], 0f)
            assertEquals("det $i top", kd.box.topPx, flat[base + 1], 0f)
            assertEquals("det $i right", kd.box.rightPx, flat[base + 2], 0f)
            assertEquals("det $i bottom", kd.box.bottomPx, flat[base + 3], 0f)
            assertEquals("det $i score", kd.box.score, flat[base + 5], 0f)
            for (k in 0 until numCoeffs) {
                assertEquals("det $i coeff $k", kd.maskCoeffs[k], flat[base + 6 + k], 0f)
            }
        }
    }

    @Test
    fun maskaParitaNaArm() {
        assertTrue(BubbleGeometryNative.available)
        val numCoeffs = 32; val protoH = 160; val protoW = 160; val plane = protoH * protoW
        val rnd = Random(7)
        val protos = FloatArray(numCoeffs * plane) { (rnd.nextFloat() - 0.5f) * 2f }
        val coeffs = FloatArray(numCoeffs) { (rnd.nextFloat() - 0.5f) * 6f }

        val kotlinMask = reconstructMask(coeffs, protos, protoH, protoW, 0.5f)
        val packed = BubbleGeometryNative.reconstructMasksBatch(coeffs, 1, numCoeffs, protos, protoH, protoW, 0.5f)
        assertNotNull(packed); packed!!

        var mismatches = 0; var kotlinOn = 0; var nativeOn = 0
        for (p in 0 until plane) {
            val nativeBit = (packed[p / 8].toInt() shr (p % 8)) and 1 != 0
            if (kotlinMask[p]) kotlinOn++
            if (nativeBit) nativeOn++
            if (nativeBit != kotlinMask[p]) mismatches++
        }
        android.util.Log.i("NativeParity", "ARM maska: mismatches=$mismatches/$plane kotlinOn=$kotlinOn nativeOn=$nativeOn")
        assertTrue("ARM maska mismatch $mismatches/$plane nad 0.01%", mismatches < plane * 0.0001 + 1)
        assertTrue("pocty se lisi kotlin=$kotlinOn native=$nativeOn", abs(kotlinOn - nativeOn) < kotlinOn * 0.001 + 1)
    }

    @Test
    fun pixelyParitaNaArm() {
        assertTrue(BubbleGeometryNative.available)
        val size = 640
        val rnd = Random(13)
        val pixels = IntArray(size * size) { rnd.nextInt() }
        val plane = size * size

        val expected = FloatArray(3 * plane)
        for (i in pixels.indices) expected[i] = ((pixels[i] shr 16) and 0xFF) / 255f
        for (i in pixels.indices) expected[plane + i] = ((pixels[i] shr 8) and 0xFF) / 255f
        for (i in pixels.indices) expected[2 * plane + i] = (pixels[i] and 0xFF) / 255f

        val direct = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        assertTrue(BubbleGeometryNative.pixelsToPlanarFloat(pixels, direct, 3 * plane))
        for (i in expected.indices) {
            assertEquals("pixel $i", expected[i], direct.get(i), 0f)
        }
    }
}
