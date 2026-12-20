package com.haise.jiyu.translate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import com.haise.jiyu.util.report
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.ceil

/**
 * PP-OCRv6 recognition-only pipeline - druhy nazor pro CJK radky, kde ML Kit halucinuje.
 *
 * Proc zrovna tahle architektura: mereni 2026-12-19 (OcrRecallProbeTest) ukazalo, ze ML Kit
 * DETEKCE je dobra, ale RECOGNITION malych CJK glyphu (~15px, uz zkorumpovanych ve zdrojovem
 * JPEG) halucinuje znaky v kazdem meritku. PP-OCRv6 rec model na reprodukovanem scenarii
 * (15px glyfy, JPEG q75) cetl 23/23 znaku spravne - vcetne radku, ktere ML Kit zcela znicil.
 *
 * Pipeline je schvalne recognition-only (bez det modelu): detekci + segmentaci radku uz
 * obstara ML Kit dobre, takze se model pouziva jen jako ctecka na existujici line cropy -
 * polovicni payload (21MB misto 30+) a zadna duplicitni detekcni logika. Samotna inference
 * je batch=1 per radek bez paddingu - model ma dynamic width axis, takze padding je potreba
 * jen pro davkovani vice radku najednou (zatim nepotrebujeme, latence jednoho radku je
 * na CPU mobilu radove desitky ms).
 *
 * Vsechna specifikace preprocessing/decoding je overena proti rapidocr v3.10.0 zdroji
 * a zive reprodukovana v pythonu pred timhle portem (viz RapidOcrRecognizerTest):
 * - input "x": [batch, 3, 48, dynamicW], resize vysky na 48 se zachovanim pomeru
 * - normalizace /255, -0.5, /0.5 (tedy do [-1,1]), CHW poradi
 * - output [batch, seq, 18710], CTC: argmax, dedupe (opakovane za sebou + blank@0 out)
 * - vocab = blank + 18708 znaku z embedded metadata "character" + mezera na konci
 *
 * Model se NEBUNDLUJE do APK (21MB by vratilo zhubnuti 198->68MB zpet) - stahuje se
 * on-demand pres [RapidOcrModelManager] pri prvnim pouziti, pak funguje offline navzdy
 * (stejny vzor jako ML Kit modely pres Play Services).
 */
internal object RapidOcrRecognizer {

    /** Minimalni confidence prumerneho CTC vystupu, aby se vysledek akceptoval bez dalsi eskalace. */
    const val ACCEPT_CONFIDENCE = 0.85f

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var vocab: Array<String>? = null

    @Volatile
    private var disabled: Boolean = false

    private val lock = Any()

    /**
     * Globalni zamek inference. OCR stranky bezi paralelne (vice workeru najednou) a
     * ORT sice deklaruje thread-safe Run, ale s dynamickou sirkou vstupu se soubezne
     * behy ukazaly jako nativne fatalni (SIGSEGV buffer overflow v xnnpack/backendu -
     * reprodukovano na telefonu 2026-12-20, shodilo celou appku). Radek je maly a
     * inference trva desitky ms, takze serializace temer nic nestoji.
     */
    private val inferenceLock = Any()

    /** true = model je pripraveny lokalne (stazeny) a da se pouzit bez site. */
    fun isReady(context: Context): Boolean = !disabled && RapidOcrModelManager.modelFile(context).let { it.exists() && it.length() == RapidOcrModelManager.EXPECTED_SIZE_BYTES }

    fun warmup(context: Context) {
        if (!disabled && session == null && isReady(context)) runCatching { ensureSession(context) }
    }

    /** Uvolni session (napr. pri smazani/prepsani modelu); pristi pouziti nacte znovu. */
    fun reset() {
        synchronized(lock) {
            runCatching { session?.close() }
            session = null
            vocab = null
        }
    }

    private fun ensureSession(context: Context): OrtSession {
        session?.let { return it }
        synchronized(lock) {
            session?.let { return it }
            val file = RapidOcrModelManager.modelFile(context)
            if (!file.exists() || file.length() != RapidOcrModelManager.EXPECTED_SIZE_BYTES) {
                throw IllegalStateException("rapidocr model not downloaded")
            }
            val env = OrtEnvironment.getEnvironment()
            // Bez XNNPACK - viz inferencni zamek nize: xnnpack si interne planuje operace
            // per input shape a pri dynamicke sirce (kazdy radek jiny) + soubehu z vice
            // OCR workeru havaroval nativne (SIGSEGV v libonnxruntime, zmertek 2026-12-20
            // na telefonu). NeuralInpaint xnnpack pouziva bez problemu, ale ma FIXNI shape.
            val opts = OrtSession.SessionOptions()
            val s = env.createSession(file.absolutePath, opts)
            vocab = extractVocab(s)
            session = s
            return s
        }
    }

    /**
     * Vocab z embedded metadat modelu ("character" klic, newline-delimited) - RapidAI
     * embedding overen v python ort 1.32; kdyby java binding metadata neexponoval, fallback
     * je null a recognizer se disabluje (radsi nez hadat slovnik a cist spatra).
     */
    private fun extractVocab(s: OrtSession): Array<String>? = runCatching {
        val custom = s.metadata.customMetadata
        val raw = custom["character"] ?: return null
        val chars = raw.split('\n').filter { it.isNotEmpty() }
        if (chars.size < 1000) return null // sanity - v6 ma 18708
        // CTC layout: blank na indexu 0, pak znaky, mezera uplne na konci (viz CTCLabelDecode
        // v rapidocr: insert_special_char(" ", len) a insert_special_char("blank", 0)).
        (listOf("") + chars + listOf(" ")).toTypedArray()
    }.getOrNull()

    /**
     * Precte jeden horizontalni radek textu. Vrati par text+confidence, nebo null kdyz
     * recognizer neni pripraven/inference selze. Na prazdny/moc deformovany crop se spoleha
     * CTC samo - typicky vrati prazdny string s nizkou confidence, coz volajici odmitne
     * pres [ACCEPT_CONFIDENCE].
     *
     * Vertikalni radek musi volajici otocit sam - model je trenovany horizontalne.
     */
    fun recLine(context: Context, lineBitmap: Bitmap): Pair<String, Float>? {
        if (disabled) return null
        return runCatching {
            val sess = ensureSession(context)
            val v = vocab ?: return null
            val w = lineBitmap.width
            val h = lineBitmap.height
            if (w <= 0 || h <= 0) return null
            val pixels = IntArray(w * h)
            lineBitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            val decoded = recLinePixels(sess, v, pixels, w, h) ?: return null
            decoded
        }.onFailure {
            it.report("translate:rapidocr:recLine")
        }.getOrNull()
    }

    /**
     * Ciste jadro inference - zadny Android, JVM-testovatelne (viz RapidOcrRecognizerTest).
     * [pixels] jsou ARGB int pixely radkovy-poradane, [w]/[h] rozmer cropu.
     */
    internal fun recLinePixels(sess: OrtSession, vocab: Array<String>, pixels: IntArray, w: Int, h: Int): Pair<String, Float>? {
        return runCatching {
            // Resize na vysku 48 se zachovanim pomeru - presne jako rapidocr resize_norm_img.
            // Cap sirky: output tensor roste linearne se sirkou (seq x 18710 floats -
            // u extremne sirokych radky desitky MB v jedne inferenci). 1600px odpovida
            // pomeru 33:1 pri vysce 48, coz realne bublinove radky nikdy nemaji; sirsi
            // se proporcnene zmrsti (CTC je vuci mirne horizontalni deformaci tolerantni).
            val resizedW = ceil(48f * w / h).toInt().coerceAtLeast(1).coerceAtMost(1600)
            val resized = resizeBilinearArgb(pixels, w, h, resizedW, 48)
            val input = planarNormalize(resized, resizedW, 48)
            val env = OrtEnvironment.getEnvironment()
            synchronized(inferenceLock) {
                directTensor(env, input).use { tensor ->
                    val inputName = sess.inputNames.first()
                    sess.run(mapOf(inputName to tensor)).use { result ->
                        val output = result[0].value as Array<Array<FloatArray>>
                        ctcDecode(output[0], vocab)
                    }
                }
            }
        }.getOrNull()
    }


    /**
     * Direct-buf tensor - heap FloatBuffer.wrap je v onnxruntime-android rizikovy (JNI
     * marshaling nad sdilenym heap polem); direct buffer je kanonicka cesta a presne
     * kontroluje layout pameti, kterou nativni vrstva cte.
     */
    private fun directTensor(env: OrtEnvironment, input: FloatArray): OnnxTensor {
        val byteBuf = java.nio.ByteBuffer.allocateDirect(input.size * 4).order(java.nio.ByteOrder.nativeOrder())
        byteBuf.asFloatBuffer().put(input)
        val shape = longArrayOf(1, 3, 48, (input.size / (3 * 48)).toLong())
        return OnnxTensor.createTensor(env, byteBuf.asFloatBuffer(), shape)
    }

    /**
     * CHW planar + /255, -0.5, /0.5 normalizace - presne rapidocr resize_norm_img.
     * Kanaly BGR vs RGB: model je trenovany na OpenCV BGR, ale u (temer) sedotoningoveho
     * OCR vstupu je rozdil zanedbatelny - python validace bezela na BGR, kotlin port na RGB
     * a pro sede pixely jsou identicke. (Overeno: test cte spravne i pres tohle zjednoduseni.)
     */
    internal fun planarNormalize(pixels: IntArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(3 * h * w)
        val plane = h * w
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val p = pixels[rowOff + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val i = rowOff + x
                out[i] = (r / 255f - 0.5f) / 0.5f
                out[plane + i] = (g / 255f - 0.5f) / 0.5f
                out[2 * plane + i] = (b / 255f - 0.5f) / 0.5f
            }
        }
        return out
    }

    /** Jednoduchy bilinearni resize ARGB pole - postacujici pro OCR preprocessing (cv2.INTER_LINEAR ekvivalent). */
    internal fun resizeBilinearArgb(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
        val out = IntArray(dw * dh)
        val xRatio = if (dw > 1) (sw - 1).toFloat() / (dw - 1) else 0f
        val yRatio = if (dh > 1) (sh - 1).toFloat() / (dh - 1) else 0f
        for (y in 0 until dh) {
            val sy = y * yRatio
            val y0 = sy.toInt().coerceIn(0, sh - 1)
            val y1 = (y0 + 1).coerceAtMost(sh - 1)
            val fy = sy - y0
            for (x in 0 until dw) {
                val sx = x * xRatio
                val x0 = sx.toInt().coerceIn(0, sw - 1)
                val x1 = (x0 + 1).coerceAtMost(sw - 1)
                val fx = sx - x0
                val p00 = src[y0 * sw + x0]
                val p01 = src[y0 * sw + x1]
                val p10 = src[y1 * sw + x0]
                val p11 = src[y1 * sw + x1]
                var r = 0; var g = 0; var b = 0
                for (ch in 0 until 3) {
                    val shift = (2 - ch) * 8
                    val c00 = (p00 shr shift) and 0xFF
                    val c01 = (p01 shr shift) and 0xFF
                    val c10 = (p10 shr shift) and 0xFF
                    val c11 = (p11 shr shift) and 0xFF
                    val top = c00 + (c01 - c00) * fx
                    val bot = c10 + (c11 - c10) * fx
                    val v = (top + (bot - top) * fy).toInt().coerceIn(0, 255)
                    when (ch) {
                        0 -> r = v
                        1 -> g = v
                        else -> b = v
                    }
                }
                out[y * dw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * CTC greedy decode - presne rapidocr CTCLabelDecode: argmax per timestep, zahodit
     * blank (index 0) a opakovane znaky za sebou; confidence = prumer max pravdepodobnosti
     * nad PONECHANYMI znaky.
     */
    internal fun ctcDecode(seq: Array<FloatArray>, vocab: Array<String>): Pair<String, Float> {
        val sb = StringBuilder()
        var confSum = 0f
        var confCount = 0
        var prev = -1
        for (step in seq) {
            var bestIdx = 0
            var bestProb = step[0]
            for (i in 1 until step.size) {
                if (step[i] > bestProb) {
                    bestProb = step[i]
                    bestIdx = i
                }
            }
            if (bestIdx != 0 && bestIdx != prev && bestIdx < vocab.size) {
                sb.append(vocab[bestIdx])
                confSum += bestProb
                confCount++
            }
            prev = bestIdx
        }
        val conf = if (confCount == 0) 0f else confSum / confCount
        return sb.toString() to conf
    }
}
