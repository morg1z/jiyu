package com.haise.jiyu.nativecore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random

/**
 * Parity testy Kotlin implementace vs Rust nativecore (native/jiyu-core).
 *
 * Testy běží na desktop JVM a načítají HOST build .so (cargo build --release bez
 * --target). Když .so neexistuje, lokálně se testy PŘESKOČÍ (Assume). V CI se knihovna
 * sestavuje před testy, takže její absence je tam chyba - jinak by shoda tiše přestala platit.
 *
 * Standard parity:
 * - decode + NMS: BIT-EXACT (čistá aritmetika bez transcendentálních funkcí -
 *   jakákoli odchylka je bug)
 * - pixel konverze: BIT-EXACT (čisté int->float dělení)
 * - rekonstrukce masky: akumulace floatů v identickém pořádí (bit-exact sumy), ale
 *   sigmoid používá v Kotlinu f64-exp a v Rustu f32-exp - na psech jejichž suma
 *   leží v ulp-okolí prahu se bit může překlopit. Standard: >= 99.99% bitová shoda
 *   pixelů a počet zapnutých pixelů v toleranci 0.1% - empiricky ověřeno, že
 *   rozdíl je 0 na realistických vstupech (viz docs/native-core/).
 */
class NativeParityTest {

    companion object {
        private var loaded = false

        @BeforeClass
        @JvmStatic
        fun loadNative() {
            // unit testy jedou s working dir = app/ modul
            val candidates = listOf(
                File("../native/jiyu-core/target/release/libjiyu_core.so"),
                File("native/jiyu-core/target/release/libjiyu_core.so"),
            )
            val so = candidates.firstOrNull { it.exists() }
            if (so != null) {
                System.load(so.absolutePath)
                loaded = true
            }
            check(loaded || System.getenv("CI") != "true") { "V CI musí být host libjiyu_core.so sestavená (cargo build --release)" }
        }
    }

    private fun assumeNative() = assumeTrue("host libjiyu_core.so neni zkompilovan - cargo build --release v native/jiyu-core", loaded)

    /** Deterministický generátor YOLOv8-seg výstupu: channel-major [channels][anchors]. */
    private fun makeDetectionOutput(
        anchors: Int,
        numClasses: Int,
        numCoeffs: Int,
        seed: Int,
        plantEvery: Int = 7,
    ): FloatArray {
        val channels = 4 + numClasses + numCoeffs
        val out = FloatArray(channels * anchors)
        val rnd = Random(seed)
        for (a in 0 until anchors) {
            out[0 * anchors + a] = rnd.nextFloat() * 640f // cx
            out[1 * anchors + a] = rnd.nextFloat() * 640f // cy
            out[2 * anchors + a] = 5f + rnd.nextFloat() * 120f // w
            out[3 * anchors + a] = 5f + rnd.nextFloat() * 120f // h
            for (c in 0 until numClasses) {
                // jen kazdy plantEvery-ty anchor ma vysokou conf - realisticky sparse vystup
                out[(4 + c) * anchors + a] =
                    if (a % plantEvery == 0) 0.3f + rnd.nextFloat() * 0.69f else rnd.nextFloat() * 0.2f
            }
            for (k in 0 until numCoeffs) {
                out[(4 + numClasses + k) * anchors + a] = (rnd.nextFloat() - 0.5f) * 4f
            }
        }
        return out
    }

    @Test
    fun `decode a NMS - bit-exact parita na realistickem tenzoru`() {
        assumeNative()
        val anchors = 8400
        val numClasses = 1
        val numCoeffs = 32
        val output = makeDetectionOutput(anchors, numClasses, numCoeffs, seed = 42)

        val kotlinKept = com.haise.jiyu.translate.nonMaxSuppressionSeg(
            com.haise.jiyu.translate.decodeYoloSegOutput(output, anchors, numClasses, numCoeffs, 0.25f),
            0.45f,
        )

        val flat = BubbleGeometryNative.decodeAndNms(output, anchors, numClasses, numCoeffs, 0.25f, 0.45f)
        assertNotNull("native decodeAndNms vratilo null", flat)
        flat!!
        val rowLen = 6 + numCoeffs
        assertEquals("delka vystupu musi byt nasobek radku", 0, flat.size % rowLen)
        val nativeCount = flat.size / rowLen

        assertEquals("pocet detekci po NMS", kotlinKept.size, nativeCount)
        for (i in kotlinKept.indices) {
            val base = i * rowLen
            val kd = kotlinKept[i]
            assertEquals("detekce $i left", kd.box.leftPx, flat[base], 0f)
            assertEquals("detekce $i top", kd.box.topPx, flat[base + 1], 0f)
            assertEquals("detekce $i right", kd.box.rightPx, flat[base + 2], 0f)
            assertEquals("detekce $i bottom", kd.box.bottomPx, flat[base + 3], 0f)
            assertEquals("detekce $i classId", kd.box.classId, flat[base + 4].toInt())
            assertEquals("detekce $i score", kd.box.score, flat[base + 5], 0f)
            for (k in 0 until numCoeffs) {
                assertEquals("detekce $i coeff $k", kd.maskCoeffs[k], flat[base + 6 + k], 0f)
            }
        }
    }

    @Test
    fun `rekonstrukce masky - parita s dokumentovanou ulp toleranci`() {
        assumeNative()
        val numCoeffs = 32
        val protoH = 160
        val protoW = 160
        val plane = protoH * protoW
        val rnd = Random(7)
        val protos = FloatArray(numCoeffs * plane) { (rnd.nextFloat() - 0.5f) * 2f }
        // realisticka magnituda koeficientu z YOLOv8-seg (jidlo pro boundary pixely)
        val coeffs = FloatArray(numCoeffs) { (rnd.nextFloat() - 0.5f) * 6f }

        val kotlinMask = com.haise.jiyu.translate.reconstructMask(coeffs, protos, protoH, protoW, 0.5f)

        val packed = BubbleGeometryNative.reconstructMasksBatch(coeffs, 1, numCoeffs, protos, protoH, protoW, 0.5f)
        assertNotNull("native reconstructMasksBatch vratilo null", packed)
        packed!!
        assertEquals((plane + 7) / 8, packed.size)

        var mismatches = 0
        var kotlinOn = 0
        var nativeOn = 0
        for (p in 0 until plane) {
            val nativeBit = (packed[p / 8].toInt() shr (p % 8)) and 1 != 0
            if (kotlinMask[p]) kotlinOn++
            if (nativeBit) nativeOn++
            if (nativeBit != kotlinMask[p]) mismatches++
        }
        val mismatchRate = mismatches.toDouble() / plane
        assertTrue(
            "mismatch rate $mismatchRate ($mismatches/$plane) nad toleranci 0.01% - " +
                "sigmoid exp implementace se lisi v ulp; vice je bug v akumulacnim poradi",
            mismatchRate < 0.0001,
        )
        val onDiff = abs(kotlinOn - nativeOn).toDouble() / maxOf(1, kotlinOn)
        assertTrue("pocty zapnutych pixelu se lisi o ${onDiff * 100}% (kotlin=$kotlinOn native=$nativeOn)", onDiff < 0.001)
    }

    @Test
    fun `batch rekonstrukce vice detekci - offsety bitpacku`() {
        assumeNative()
        val numCoeffs = 32
        val protoH = 32
        val protoW = 32
        val plane = protoH * protoW
        val rnd = Random(11)
        val protos = FloatArray(numCoeffs * plane) { (rnd.nextFloat() - 0.5f) * 2f }
        val detections = 5
        val allCoeffs = FloatArray(detections * numCoeffs) { (rnd.nextFloat() - 0.5f) * 6f }

        val packed = BubbleGeometryNative.reconstructMasksBatch(allCoeffs, detections, numCoeffs, protos, protoH, protoW, 0.5f)
        assertNotNull(packed)
        packed!!
        val bytesPerMask = (plane + 7) / 8
        assertEquals(detections * bytesPerMask, packed.size)

        // kazda detekce musi odpovidat samostatne Kotlin rekonstrukci
        for (d in 0 until detections) {
            val coeffs = allCoeffs.copyOfRange(d * numCoeffs, (d + 1) * numCoeffs)
            val kotlinMask = com.haise.jiyu.translate.reconstructMask(coeffs, protos, protoH, protoW, 0.5f)
            var mismatches = 0
            for (p in 0 until plane) {
                val bitIndex = d * plane + p
                // POZOR: bitpack je per-detekce zarovnany na bytesPerMask, ne continuous bit stream
                val byteIndex = d * bytesPerMask + p / 8
                val nativeBit = (packed[byteIndex].toInt() shr (p % 8)) and 1 != 0
                if (nativeBit != kotlinMask[p]) mismatches++
            }
            assertTrue("detekce $d mismatch $mismatches/$plane", mismatches < plane * 0.0001 + 1)
        }
    }

    @Test
    fun `pixel konverze - bit-exact planar layout v direct bufferu`() {
        assumeNative()
        val size = 640
        val rnd = Random(13)
        val pixels = IntArray(size * size) { rnd.nextInt() }

        // Kotlin reference - identicka semantika jako YoloPreprocessing smycky
        val expected = FloatArray(3 * size * size)
        val plane = size * size
        for (i in pixels.indices) expected[i] = ((pixels[i] shr 16) and 0xFF) / 255f
        for (i in pixels.indices) expected[plane + i] = ((pixels[i] shr 8) and 0xFF) / 255f
        for (i in pixels.indices) expected[2 * plane + i] = (pixels[i] and 0xFF) / 255f

        val direct = ByteBuffer.allocateDirect(3 * plane * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val ok = BubbleGeometryNative.pixelsToPlanarFloat(pixels, direct, 3 * size * size)
        assertTrue("native pixel konverze vratila false", ok)

        for (i in expected.indices) {
            assertEquals("pixel plane index $i", expected[i], direct.get(i), 0f)
        }
    }

    @Test
    fun `robustnost - malformed vstupy vraci null false misto crashu`() {
        assumeNative()
        // prilis kratky output -> panic v Rustu by se nesmel propagovat, null misto crashu
        val shortOutput = FloatArray(10)
        val res = BubbleGeometryNative.decodeAndNms(shortOutput, 8400, 1, 32, 0.25f, 0.45f)
        assertTrue("kratky vstup musi dat null (fallback), ne crash", res == null)

        // nulove rozmery prototypu
        val res2 = BubbleGeometryNative.reconstructMasksBatch(FloatArray(32), 1, 32, FloatArray(10), 0, 0, 0.5f)
        assertTrue("nulove rozmery musi dat null", res2 == null)

        // maly direct buffer - nedostatecna kapacita
        val tiny = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val okPixels = BubbleGeometryNative.pixelsToPlanarFloat(IntArray(100), tiny, 4)
        assertTrue("maly buffer musi vratit false", !okPixels)

        // heap buffer (ne direct) - GetDirectBufferAddress selze
        val heap = java.nio.FloatBuffer.allocate(300)
        val okHeap = BubbleGeometryNative.pixelsToPlanarFloat(IntArray(100), heap, 300)
        assertTrue("heap buffer musi vratit false", !okHeap)
    }
}
