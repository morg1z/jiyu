package com.haise.jiyu.translate

import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Per-stage probe huste CJK sazby: kde pipeline ztraci tenke tahy.
 * Vstup: nativni crop z produkcniho capture (p3b1 = 112x183, text region ~ inset 6%).
 * Pro kazdou fazi meri podil skutecneho inkoustu (lum<110), ktery maska pokryva.
 */
class DenseCjkMaskProbeTest {

    private fun loadRgb(path: String): Triple<IntArray, Int, Int>? {
        val f = File(path)
        if (!f.exists()) return null
        val raw = f.readBytes()
        val buf = ByteBuffer.wrap(raw)
        val w = buf.int; val h = buf.int
        val pixels = IntArray(w * h)
        for (i in pixels.indices) {
            val r = buf.get().toInt() and 0xFF
            val g = buf.get().toInt() and 0xFF
            val b = buf.get().toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Triple(pixels, w, h)
    }

    private fun inkCoverage(mask: BooleanArray, lum: IntArray): Pair<Int, Int> {
        var ink = 0; var covered = 0
        for (i in mask.indices) {
            if (lum[i] < 110) { ink++; if (mask[i]) covered++ }
        }
        return covered to ink
    }

    private fun maskedCount(mask: BooleanArray): Int = mask.count { it }

    @Test
    fun probeDenseCjkStages() {
        val loaded = loadRgb("/tmp/mh/p3b1.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi /tmp/mh/p3b1.rgb"); return }
        val (pixels, w, h) = loaded
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }

        // Text region: inset 6% jako harness (box == patch rect v capture metu)
        val ix = (w * 0.06f).toInt(); val iy = (h * 0.06f).toInt()
        val textLeft = ix; val textTop = iy
        val textRight = w - ix; val textBottom = h - iy
        val pad = textRegionPadding(textBottom - textTop)
        val rl = textLeft - pad; val rt = textTop - pad
        val rr = textRight + pad; val rb = textBottom + pad

        fun report(stage: String, mask: BooleanArray) {
            val (cov, ink) = inkCoverage(mask, luminance)
            val tot = maskedCount(mask)
            println("PROBE $stage: inkoust ${cov}/${ink}=${if (ink>0) 100*cov/ink else 0}% maska celkem $tot/${w*h}=${100*tot/(w*h)}%")
        }

        // 1) markTextPixels
        val m1 = markTextPixels(luminance, w, h)
        report("markTextPixels", m1)

        // 2) restrict
        restrictToTextRegion(m1, w, h, rl, rt, rr, rb, true)
        report("restrict", m1)

        // 3) suppressTextureNoise
        suppressTextureNoise(m1, luminance, w, h, rl, rt, rr, rb, true)
        report("suppressTextureNoise", m1)

        // 4) dilate + restrict
        dilate(m1, w, h, 2) // MASK_DILATION=2 (private const)
        restrictToTextRegion(m1, w, h, rl, rt, rr, rb, true)
        report("dilate+restrict", m1)

        // 5) seal
        sealEnclosedHoles(m1, w, h, rl, rt, rr, rb, true)
        report("sealEnclosedHoles(=conservative)", m1)
    }

    /**
     * End-to-end: husta CJK sazba na uniformnim bilem interieru bubliny.
     * Finalni maska musi pokryt prakticky vsechny tahy - duchove pod prekladem
     * jsou nemaskovany originalni inkoust (device capture b01: tahy lum 2-10
     * prezily nedotcene). Uniformita pozadi se meri BEZ inkoustu, jinak husty
     * text sam znici mereni a rollback vrati texture-suppress poskozenou masku.
     */
    @Test
    fun denseCjkOnUniformInteriorMasksAllStrokes() {
        val loaded = loadRgb("/tmp/mh/p3b1.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi /tmp/mh/p3b1.rgb"); return }
        val (pixels, w, h) = loaded
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }
        val source = PixelSource { x, y -> pixels[y * w + x] }
        val maskOut = BooleanArray(w * h)
        val inset = (minOf(w, h) * 0.06f).toInt().coerceAtLeast(2)
        buildTextPatch(
            source = source, imageWidth = w, imageHeight = h,
            left = 0, top = 0, right = w, bottom = h,
            bgArgb = 0xFF808080.toInt(),
            textLeft = inset, textTop = inset, textRight = w - inset, textBottom = h - inset,
            maskOut = maskOut,
        )
        var ink = 0; var covered = 0
        for (i in maskOut.indices) {
            if (luminance[i] < 110) { ink++; if (maskOut[i]) covered++ }
        }
        val pct = if (ink > 0) 100 * covered / ink else 100
        println("PROBE-E2E inkoust pokryt finalni maskou: $covered/$ink=$pct%")
        org.junit.Assert.assertTrue(
            "husta CJK sazba: finalni maska kryje jen $pct% inkoustu - tahy preziji jako duchove",
            pct >= 95,
        )
    }

    @Test
    fun probeSensitivityCheck() {
        // Overeni senzitivity syntetickeho vstupu: stejne disjunktni tahy jako v
        // TextPatchTest, jednou s uniformBackground=true/false - rozdil ukazuje,
        // kolik inkoustu komponentni filtr zahodi.
        val w = 80; val h = 60
        val rl = 6; val rt = 6; val rr = w - 6; val rb = h - 6
        fun buildInput(): Pair<IntArray, BooleanArray> {
            val lum = IntArray(w * h) { 250 }
            val mask = BooleanArray(w * h)
            for (gx in listOf(10, 24, 38, 52)) {
                for (gy in listOf(8, 26)) {
                    for (dx in 0..1) for (dy in 0..8) {
                        val x = gx + dx; val y = gy + dy
                        mask[y * w + x] = true; lum[y * w + x] = 10
                    }
                    for (dx in 4..9) for (dy in 3..4) {
                        val x = gx + dx; val y = gy + dy
                        mask[y * w + x] = true; lum[y * w + x] = 10
                    }
                    for (dx in 8..9) for (dy in 7..12) {
                        val x = gx + dx; val y = gy + dy
                        if (x < w && y < h) { mask[y * w + x] = true; lum[y * w + x] = 10 }
                    }
                }
            }
            return lum to mask
        }
        val (lumA, maskA) = buildInput()
        val before = maskA.count { it }
        suppressTextureNoise(maskA, lumA, w, h, rl, rt, rr, rb, true, uniformBackground = true)
        val afterUniform = maskA.count { it }
        val (lumB, maskB) = buildInput()
        suppressTextureNoise(maskB, lumB, w, h, rl, rt, rr, rb, true, uniformBackground = false)
        val afterNonUniform = maskB.count { it }
        println("PROBE-SENS vstup=$before uniform=true zbylo=$afterUniform uniform=false zbylo=$afterNonUniform")
    }

    @Test
    fun probeCheckerboard() {
        // Diagnostika regrese: 12x12 checkerboard - meri se uniformBg a prubeh masky.
        val w = 12; val h = 12
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            pixels[y * w + x] = if ((x + y) % 2 == 0) (0xFF shl 24) else (0xFF shl 24) or 0xFFFFFF
        }
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }
        // text region = cele platno (jako v regresnim testu)
        val pad = textRegionPadding(h)
        val rl = 0 - pad; val rt = 0 - pad; val rr = w + pad; val rb = h + pad
        val uni = isUniformBackground(luminance, w, h, rl, rt, rr, rb)
        println("PROBE-CHECKER uniformBg=$uni pad=$pad")
        val m = markTextPixels(luminance, w, h)
        println("PROBE-CHECKER markText maskovano=${m.count{it}}/${w*h}")
        restrictToTextRegion(m, w, h, rl, rt, rr, rb, true)
        suppressTextureNoise(m, luminance, w, h, rl, rt, rr, rb, true, uniformBackground = uni)
        println("PROBE-CHECKER po suppress maskovano=${m.count{it}}")
    }

    @Test
    fun probeArtStripComponents() {
        // Komponentni statistika huste CJK sazby na art pozadi (pergamen strip,
        // capture yaoshenji str.8 b5/b7 - pokryti jen 41-48%). Meri se distribuce
        // ploch a rozmeru komponent masky PRED texture-filtrem, aby se diskriminator
        // dal navrhnout z dat misto odhadu.
        for ((file, tag) in listOf("/tmp/mh/p8b7.rgb" to "b7", "/tmp/mh/p8b5.rgb" to "b5")) {
            val loaded = loadRgb(file) ?: continue
            val (pixels, w, h) = loaded
            val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }
            val inset = (minOf(w, h) * 0.06f).toInt().coerceAtLeast(2)
            val pad = textRegionPadding(h - 2 * inset)
            val rl = inset - pad; val rt = inset - pad
            val rr = w - inset + pad; val rb = h - inset + pad
            val m = markTextPixels(luminance, w, h)
            restrictToTextRegion(m, w, h, rl, rt, rr, rb, true)
            val uni = isUniformBackground(luminance, w, h, rl, rt, rr, rb)
            // label komponenty (replika suppressTextureNoise bod 3)
            val compId = IntArray(w * h) { -1 }
            var compCount = 0
            val stats = ArrayList<Triple<Int, Int, Int>>() // area, minDim, maxDim
            val stack = IntArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x
                    if (!m[i] || compId[i] >= 0) continue
                    var sp = 0
                    stack[sp++] = i
                    compId[i] = compCount
                    var area = 0
                    var minX = x; var maxX = x; var minY = y; var maxY = y
                    while (sp > 0) {
                        val j = stack[--sp]
                        area++
                        val jx = j % w; val jy = j / w
                        if (jx < minX) minX = jx
                        if (jx > maxX) maxX = jx
                        if (jy < minY) minY = jy
                        if (jy > maxY) maxY = jy
                        for ((nx, ny) in listOf(jx-1 to jy, jx+1 to jy, jx to jy-1, jx to jy+1)) {
                            if (nx in 0 until w && ny in 0 until h) {
                                val n = ny * w + nx
                                if (m[n] && compId[n] < 0) { compId[n] = compCount; stack[sp++] = n }
                            }
                        }
                    }
                    stats.add(Triple(area, minOf(maxX-minX+1, maxY-minY+1), maxOf(maxX-minX+1, maxY-minY+1)))
                    compCount++
                }
            }
            println("PROBE-ART $tag: uniformBg=$uni komponent=$compCount")
            val areas = stats.map { it.first }.sorted()
            val small = stats.count { it.first < 64 }
            val thinLong = stats.count { it.second <= 2 && it.third >= 8 }
            println("PROBE-ART $tag: area<64: $small/${stats.size}, thinLong(2x8): $thinLong/${stats.size}")
            println("PROBE-ART $tag: area percentily p10=${areas.getOrElse(areas.size/10){0}} p50=${areas.getOrElse(areas.size/2){0}} p90=${areas.getOrElse(9*areas.size/10){0}} max=${areas.lastOrNull()}")
            val lenHist = stats.map { it.third }.groupBy { it / 5 * 5 }.toSortedMap()
            println("PROBE-ART $tag: maxDim histogram: ${lenHist.entries.take(12).joinToString(" ") { "${it.key}:${it.value}" }}")
        }
    }
}
