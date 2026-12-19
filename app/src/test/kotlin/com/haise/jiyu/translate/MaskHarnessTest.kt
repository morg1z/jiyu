package com.haise.jiyu.translate

import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Host-side diagnostika masky: nacte before-crop z device capture (predkonvertovany do .rgb
 * pythonem - awt/imageio nejsou na test classpath), spusti produkcni buildTextPatch s maskOut
 * a dumpne .rgb trojky (orig | maska cervene | vysledek) pro PIL prevod do PNG.
 * Umoznuje iterovat logiku masky bez telefonu.
 */
class MaskHarnessTest {

    private fun loadRgb(path: String): Triple<IntArray, Int, Int> {
        val raw = File(path).readBytes()
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
        val w = buf.int; val h = buf.int
        val px = IntArray(w * h)
        for (i in px.indices) {
            val r = buf.get().toInt() and 0xFF
            val g = buf.get().toInt() and 0xFF
            val b = buf.get().toInt() and 0xFF
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Triple(px, w, h)
    }

    private fun saveRgb(path: String, px: IntArray, w: Int, h: Int) {
        File(path).parentFile?.mkdirs()
        FileOutputStream(path).use { out ->
            val hdr = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
            hdr.putInt(w); hdr.putInt(h)
            out.write(hdr.array())
            val row = ByteArray(w * 3)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val c = px[y * w + x]
                    row[x * 3] = ((c shr 16) and 0xFF).toByte()
                    row[x * 3 + 1] = ((c shr 8) and 0xFF).toByte()
                    row[x * 3 + 2] = (c and 0xFF).toByte()
                }
                out.write(row)
            }
        }
    }

    @Test
    fun diagnoseMasks() {
        val jobs = System.getProperty("maskharness.jobs") ?: "/tmp/mh/credits.rgb,credits"
        val report = StringBuilder()
        for (entry in jobs.split(";")) {
            val (path, tag) = entry.split(",").let { it[0] to it.getOrElse(1) { "crop" } }
            val f = File(path)
            if (!f.exists()) { report.appendLine("$tag: MISSING $path"); continue }
            val (px, w, h) = loadRgb(path)
            val source = PixelSource { x, y -> px[y * w + x] }
            val maskOut = BooleanArray(w * h)
            // text region = crop minus rezerva (aproximace OCR boxu - pro diagnostiku
            // tahu/interieru postacuje; presny box capture neuklada)
            val inset = (minOf(w, h) * 0.06f).toInt().coerceAtLeast(2)
            val out = buildTextPatch(
                source = source, imageWidth = w, imageHeight = h,
                left = 0, top = 0, right = w, bottom = h,
                bgArgb = 0xFF808080.toInt(),
                textLeft = inset, textTop = inset, textRight = w - inset, textBottom = h - inset,
                maskOut = maskOut,
            )
            val overlay = px.copyOf()
            var masked = 0
            for (i in overlay.indices) {
                if (maskOut[i]) {
                    masked++
                    val r = (overlay[i] shr 16) and 0xFF
                    val g = (overlay[i] shr 8) and 0xFF
                    val b = overlay[i] and 0xFF
                    overlay[i] = (0xFF shl 24) or (minOf(255, r + 150) shl 16) or ((g / 3) shl 8) or (b / 3)
                }
            }
            saveRgb("build/outputs/maskharness/${tag}_1orig.rgb", px, w, h)
            saveRgb("build/outputs/maskharness/${tag}_2mask.rgb", overlay, w, h)
            if (out.isNotEmpty()) saveRgb("build/outputs/maskharness/${tag}_3fill.rgb", out, w, h)
            report.appendLine("$tag: ${w}x$h masked=$masked/${w * h} (${100 * masked / (w * h)}%)")
        }
        println(report.toString())
    }
}
