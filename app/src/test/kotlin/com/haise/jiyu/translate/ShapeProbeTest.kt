package com.haise.jiyu.translate

import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Host-side probe detekce tvaru na realnych strankach: nacte .rgb stranku (predkonvertovanou
 * pythonem), pro diagnosticke OCR boxy spusti produkcni [BubbleShapeDetector.detectShape]
 * se stejnymi ringSeeds jako produkce a zmeri diskriminacni signaly pro rozliseni
 * "skutecna bublina" vs "flood-fill unikl do pozadi panelu":
 *
 *  - ratio: plocha obaloveho obdelniku tvaru / plocha OCR boxu (existujici cap 45x)
 *  - textCenterY: relativni poloha stredu textu ve tvaru (0.5 = centrovaný, bubblina;
 *    male cislo = text nalepen nahoru a tvar se rozrostl dolu - panel flood)
 *  - textFillH: vyska OCR boxu / vyska tvaru
 *  - lum: jas seed pozadi
 */
class ShapeProbeTest {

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

    private fun lum(c: Int): Float {
        val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b) / 255f
    }

    data class Job(val page: String, val tag: String, val l: Float, val t: Float, val r: Float, val b: Float)

    @Test
    fun probeShapes() {
        val jobs = listOf(
            // stranka 7 (index 6) - panel flood pripad + tri normalni bubliny teze stranky
            Job("manhua_p7", "p7-PANEL-FLOOD", 0.6993377f, 0.018867925f, 0.94569534f, 0.07906559f),
            Job("manhua_p7", "p7-normal-T", 0.5139073f, 0.36567834f, 0.78410596f, 0.40161726f),
            Job("manhua_p7", "p7-normal-ye", 0.029139074f, 0.6370171f, 0.18675497f, 0.68912846f),
            Job("manhua_p7", "p7-small-ju", 0.8662252f, 0.6262354f, 0.9880795f, 0.72057503f),
            // stranka 4 (index 3) - huste normalni bubliny
            Job("manhua_p4", "p4-flame", 0.044414535f, 0.37674418f, 0.2139973f, 0.40744185f),
            Job("manhua_p4", "p4-narr-tr", 0.52624494f, 0.004651163f, 0.95020187f, 0.101395346f),
            Job("manhua_p4", "p4-topleft", 0.2705249f, 0.014883721f, 0.4589502f, 0.1832558f),
            Job("manhua_p4", "p4-fox", 0.017496636f, 0.8725581f, 0.15343203f, 0.9944186f),
            Job("manhua_p4", "p4-smallr", 0.9004038f, 0.19813953f, 0.98654103f, 0.27348837f),
            Job("manhua_p4", "p4-dense", 0.5356662f, 0.69860464f, 0.897712f, 0.7972093f),
        )
        val out = StringBuilder()
        for (job in jobs) {
            val path = "/tmp/sh/${job.page}.rgb"
            if (!File(path).exists()) { out.appendLine("${job.tag}: MISSING"); continue }
            val (px, w, h) = loadRgb(path)
            val source = PixelSource { x, y -> px[y * w + x] }
            val seeds = ringSeeds(job.l, job.t, job.r, job.b, w, h)
            // bg aproximace: primer seed pixelu (produkce pouziva sampleBackgroundColor;
            // pro flood referenci staci - detektor ji pouziva jen jako referencni barvu)
            var rS = 0L; var gS = 0L; var bS = 0L
            for ((sx, sy) in seeds) {
                val c = px[sy * w + sx]
                rS += (c shr 16) and 0xFF; gS += (c shr 8) and 0xFF; bS += c and 0xFF
            }
            val n = seeds.size.coerceAtLeast(1)
            val bg = (0xFF shl 24) or ((rS / n).toInt() shl 16) or ((gS / n).toInt() shl 8) or (bS / n).toInt()
            val textPx = (((job.r - job.l) * w).toLong() * ((job.b - job.t) * h).toLong()).coerceAtLeast(1)
            var measuredRatio = -1.0
            val shape = BubbleShapeDetector.detectShape(
                source = source, width = w, height = h,
                seeds = seeds, bgColorArgb = bg, textAreaPx = textPx,
                onRatioMeasured = { ratio, _ -> measuredRatio = ratio },
            )
            if (shape == null) {
                out.appendLine("${job.tag}: shape=null ratio=$measuredRatio bgLum=${"%.2f".format(lum(bg))}")
                continue
            }
            val sTop = shape.minOf { it.yF }
            val sBottom = shape.maxOf { it.yF }
            val sLeft = shape.minOf { it.leftF }
            val sRight = shape.maxOf { it.rightF }
            val sH = (sBottom - sTop).coerceAtLeast(0.0001f)
            val ocrCY = (job.t + job.b) / 2f
            val textCenterY = (ocrCY - sTop) / sH
            val textFillH = (job.b - job.t) / sH
            val textFillW = (job.r - job.l) / (sRight - sLeft).coerceAtLeast(0.0001f)
            out.appendLine(
                "${job.tag}: shape=y${"%.3f".format(sTop)}..${"%.3f".format(sBottom)} " +
                    "ratio=${"%.1f".format(measuredRatio)} centerY=${"%.2f".format(textCenterY)} " +
                    "fillH=${"%.2f".format(textFillH)} fillW=${"%.2f".format(textFillW)} bgLum=${"%.2f".format(lum(bg))}"
            )
        }
        File("/tmp/shape_probe.txt").writeText(out.toString())
        println(out.toString())
    }
}
