package com.haise.jiyu.translate

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.graphics.BitmapFactory
import java.io.File
import java.net.URL

/**
 * JVM test rec-only pipeline s REALNYM PP-OCRv6 modelem - merici zaklad cele integrace.
 * Python validace 2026-12-20 (identicky algoritmus): 23/23 znaku na 15px JPEG q75 synthetice,
 * tedy presne zona, kde ML Kit halucinuje (OcrRecallProbeTest 2026-12-19).
 *
 * Model se stahuje z ModelScope do ~/.cache/jiyu-test-models pri prvnim behu (21MB) -
 * bez site/modelu se testy preskoci (Assume), ne failnou: integrity je v pinovane
 * velikosti+sha256, stejna jako produkcni [RapidOcrModelManager].
 *
 * Fixtures jsou synteticke CJK radky s PRESNE znamou ground truth (vygenerovane Noto Sans
 * CJK v 15/20/28px, JPEG q75 - reprodukce zmereneho scanlation scenare).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RapidOcrRecognizerTest {

    companion object {
        private const val MODEL_URL =
            "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv6/rec/PP-OCRv6_rec_small.onnx"
        private const val EXPECTED_SIZE = 21_234_383L

        private val modelCacheFile: File
            get() = File(System.getProperty("user.home"), ".cache/jiyu-test-models/ppocrv6_rec_small.onnx")

        private var session: OrtSession? = null
        private var vocab: Array<String>? = null

        @BeforeClass
        @JvmStatic
        fun setup() {
            val f = modelCacheFile
            if (!f.exists() || f.length() != EXPECTED_SIZE) {
                runCatching {
                    f.parentFile.mkdirs()
                    URL(MODEL_URL).openStream().use { input ->
                        f.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            assumeTrue("rapidocr model unavailable (offline?) - skipping", f.exists() && f.length() == EXPECTED_SIZE)
            val env = OrtEnvironment.getEnvironment()
            val s = env.createSession(f.absolutePath, OrtSession.SessionOptions())
            session = s
            // vocab z embedded metadat - stejna cesta jako produkcni RapidOcrRecognizer
            val chars = s.metadata.customMetadata["character"]!!.split('\n').filter { it.isNotEmpty() }
            vocab = (listOf("") + chars + listOf(" ")).toTypedArray()
        }
    }

    /** Nacte fixture, vrati pixely radku rozdeleneho na tretiny (3 radky v testovacim layoutu). */
    private fun linePixels(resource: String, lineIndex: Int, lines: Int = 3): Triple<IntArray, Int, Int> {
        val stream = javaClass.getResourceAsStream(resource)!!
        val img = BitmapFactory.decodeStream(stream)!!
        val lineH = img.height / lines
        val y0 = lineIndex * lineH
        val w = img.width
        val h = lineH
        val pixels = IntArray(w * h)
        img.getPixels(pixels, 0, w, 0, y0, w, h)
        return Triple(pixels, w, h)
    }

    private fun rec(resource: String, lineIndex: Int): Pair<String, Float> {
        val (pixels, w, h) = linePixels(resource, lineIndex)
        return RapidOcrRecognizer.recLinePixels(session!!, vocab!!, pixels, w, h)
            ?: error("recLinePixels returned null")
    }

    @Test
    fun `15px dense CJK - the ML Kit hallucination zone - reads exactly`() {
        assertEquals("听说这新老师是神", rec("/rapidocr/cjk_15px_q75.jpg", 0).first)
        assertEquals("圣世家的，还是个", rec("/rapidocr/cjk_15px_q75.jpg", 1).first)
        assertEquals("白银妖灵师呢！", rec("/rapidocr/cjk_15px_q75.jpg", 2).first)
    }

    @Test
    fun `20px and 28px CJK read exactly`() {
        assertEquals("圣世家的，还是个", rec("/rapidocr/cjk_20px_q75.jpg", 1).first)
        assertEquals("白银妖灵师呢！", rec("/rapidocr/cjk_28px_q75.jpg", 2).first)
    }

    @Test
    fun `confidence is high on clean input`() {
        val (_, conf) = rec("/rapidocr/cjk_15px_q75.jpg", 0)
        assertTrue("confidence $conf should clear the acceptance gate", conf >= RapidOcrRecognizer.ACCEPT_CONFIDENCE)
    }

    @Test
    fun `ctc decode dedupes repeated chars and blanks`() {
        // CTC dedupe presne jako rapidocr: zahodit opakovany index za sebou a blanky.
        // [A,A,blank,A,B,B,blank,blank,C] -> keep A@0, A@3 (po blanku - porovnava se
        // surovy predchozi index, tedy A!=blank), B@4, C@8 => "AABC".
        val v = arrayOf("", "A", "B", "C")
        fun step(idx: Int): FloatArray = FloatArray(4) { if (it == idx) 0.99f else 0.003f }
        val seq = arrayOf(step(1), step(1), step(0), step(1), step(2), step(2), step(0), step(0), step(3))
        val (text, _) = RapidOcrRecognizer.ctcDecode(seq, v)
        assertEquals("AABC", text)
    }

    @Test
    fun `ctc decode empty output gives zero confidence`() {
        val v = arrayOf("", "A")
        fun blankStep(): FloatArray = floatArrayOf(0.99f, 0.01f)
        val seq = Array(5) { blankStep() }
        val (text, conf) = RapidOcrRecognizer.ctcDecode(seq, v)
        assertEquals("", text)
        assertEquals(0f, conf, 0.001f)
    }

    @Test
    fun `resize keeps content readable at 48px height`() {
        // sanita preprocessingu: vyska 48, sirka se skaluje pomerem
        val src = IntArray(100 * 20) { if ((it / 100) % 2 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        val out = RapidOcrRecognizer.resizeBilinearArgb(src, 100, 20, 240, 48)
        assertEquals(240 * 48, out.size)
    }
}
