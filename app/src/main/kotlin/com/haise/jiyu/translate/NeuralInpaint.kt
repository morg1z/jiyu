package com.haise.jiyu.translate

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.util.report
import java.nio.ByteBuffer

/**
 * Neurální tier zakreslení (inpaintingu) přes MI-GAN ONNX pipeline - viz
 * assets/models/NOTICE.md. Řeší přesně tu třídu chyb, kde klasická kaskáda
 * (Voronoi/resample v [buildTextPatch]) nutně vyrábí rozmazané skvrny: textura
 * a kresba pod textem (podlaha panelu, šrafování, pozadí scény). Evaluace na
 * reálných capturech ukázala konzistentně přirozenější rekonstrukci.
 *
 * Pipeline ONNX přijímá uint8 RGB + uint8 masku (255 = známé, 0 = maskované)
 * libovolné velikosti - interní crop okolo masky, resize na 512, inference,
 * resize zpět a blending: NEMASKOVANÉ pixely zůstávají originální, takže kresba
 * mimo text zůstává ostrá (na rozdíl od celoplošné klasické náplně).
 *
 * Model je lenivě nahraný a po chvíli bez použití se zavře (viz [IdleReleased]); jakékoli selhání (chybějící soubor,
 * OOM, opkernel) znamená trvalé vypnutí do restartu appky - volající vždy padne
 * zpět na klasickou kaskádu, nic se nesmí shodit.
 */
internal object NeuralInpaint {

    private const val MODEL_ASSET_PATH = "models/migan_inpaint.onnx"
    private const val MODEL_FILE_NAME = "migan_inpaint.onnx"

    @Volatile
    private var disabled: Boolean = false

    @Volatile
    private var holder: IdleReleased<OrtSession>? = null

    private fun holder(context: Context): IdleReleased<OrtSession> = holder ?: synchronized(this) {
        holder ?: IdleReleased { createSession(context.applicationContext) }.also { holder = it }
    }

    /** True = model je připravený (nebo aspoň nezdiskvalifikovaný); false = nikdy nezatěžovat. */
    fun isAvailable(): Boolean = !disabled

    /** Re-enables neural inpainting after models are downloaded or cleared. */
    internal fun resetDisabled() {
        disabled = false
    }

    /**
     * Předehřeje session mimo kritickou cestu (první inference jinak nese i load).
     * Volá se z pre-warmu překladu; selhání tise znamená klasickou cestu.
     */
    fun warmup(context: Context) {
        if (!disabled) runCatching { holder(context).use { } }
    }

    private fun createSession(context: Context): OrtSession {
        val file = ensureModelFileFromAsset(context, MODEL_ASSET_PATH, MODEL_FILE_NAME)
        val opts = OrtSession.SessionOptions().withXnnpackIfAvailable()
        // NNAPI (Hexagon DSP na Snapdragonu) muze conv-heavy GAN zrychlit radove oproti
        // CPU; operace, co NNAPI nepodporuje, spadnou zpet na CPU/XNNPACK v ramci ORT.
        runCatching { opts.addNnapi() }
        return OrtEnvironment.getEnvironment().createSession(file.absolutePath, opts)
    }

    /**
     * Zrekonstruuje maskované pixely výřezu. [pixels] jsou ARGB (velikost w*h, alfa se ignoruje
     * - výřezy stránky jsou neprůhledné), [mask] true = text/k zaclonění. Vrací nové ARGB pole
     * stejné velikosti, kde nemaskované pixely zůstaly originální a maskované jsou neuronově
     * doplněné - nebo null při jakémkoli selhání (volající padá na klasickou kaskádu).
     *
     * Volá se z patch-loop vlákna synchronně - stejně jako samotné [buildTextPatch] je to
     * blokující CPU práce mimo hlavní vlákno. ONNX Runtime session je pro Run thread-safe.
     */
    fun inpaint(context: Context, pixels: IntArray, mask: BooleanArray, w: Int, h: Int): IntArray? {
        if (disabled || w <= 0 || h <= 0 || pixels.size != w * h || mask.size != w * h) return null
        return runCatching {
            holder(context).use { sess ->
                val env = OrtEnvironment.getEnvironment()

                // uint8 tensory - pipeline ONNX dela normalizaci sama v grafu.
                val imgBytes = ByteArray(3 * w * h)
                val maskBytes = ByteArray(w * h)
                for (i in 0 until w * h) {
                    val c = pixels[i]
                    imgBytes[i] = ((c shr 16) and 0xFF).toByte()
                    imgBytes[w * h + i] = ((c shr 8) and 0xFF).toByte()
                    imgBytes[2 * w * h + i] = (c and 0xFF).toByte()
                    maskBytes[i] = if (mask[i]) 0 else -1 // 0=maskovane, 255=zname
                }
                val imgTensor = OnnxTensor.createTensor(
                    env, ByteBuffer.wrap(imgBytes), longArrayOf(1, 3, h.toLong(), w.toLong()), OnnxJavaType.UINT8,
                )
                val maskTensor = OnnxTensor.createTensor(
                    env, ByteBuffer.wrap(maskBytes), longArrayOf(1, 1, h.toLong(), w.toLong()), OnnxJavaType.UINT8,
                )
                val t0 = System.nanoTime()
                val result = sess.run(mapOf("image" to imgTensor, "mask" to maskTensor))
                val dtMs = (System.nanoTime() - t0) / 1_000_000
                imgTensor.close(); maskTensor.close()
                val outTensor = result[0] as OnnxTensor
                val outBuf = outTensor.byteBuffer
                val out = IntArray(w * h)
                val px = w * h
                for (i in 0 until px) {
                    val r = outBuf.get(i).toInt() and 0xFF
                    val g = outBuf.get(px + i).toInt() and 0xFF
                    val b = outBuf.get(2 * px + i).toInt() and 0xFF
                    out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                result.close() // zavre i outTensor - samostatne close by byl double-close
                enforceGrayscaleIfMonochromeCrop(pixels, mask, out)
                if (BuildConfig.DEBUG) Log.d("NeuralInpaint", "${w}x${h} ${dtMs}ms")
                out
            }
        }.onFailure {
            // Zdiskvalifikuj jen strukturalni chyby (spatny model/op); OOM je transientni.
            if (it !is OutOfMemoryError) disabled = true
            it.report("translate:neuralInpaint")
        }.getOrNull()
    }

    /**
     * Prevents MI-GAN from injecting chromatic (e.g., orange/yellow) hallucinations
     * inside strictly grayscale manga panels. If >= 95% of unmasked reference pixels
     * are near-achromatic (channel spread <= 12), desaturate masked outputs to BT.601 luma.
     */
    internal fun enforceGrayscaleIfMonochromeCrop(sourcePixels: IntArray, mask: BooleanArray, outPixels: IntArray) {
        val len = minOf(sourcePixels.size, mask.size, outPixels.size)
        var unmasked = 0
        var nearGray = 0
        for (i in 0 until len) {
            if (mask[i]) continue
            unmasked++
            val c = sourcePixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            if (maxOf(r, g, b) - minOf(r, g, b) <= 12) nearGray++
        }
        if (unmasked < 16 || nearGray * 100 < unmasked * 95) return
        for (i in 0 until len) {
            if (!mask[i]) continue
            val c = outPixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = (77 * r + 150 * g + 29 * b) shr 8
            outPixels[i] = (c and (0xFF shl 24)) or (y shl 16) or (y shl 8) or y
        }
    }
}
