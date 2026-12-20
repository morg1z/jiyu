package com.haise.jiyu.translate

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sonda mechanismu zbytkoveho inkoustu na elipsoidni bubline (taxuedongman str.10 b1,
 * residualInkRatio 0.508): interier bubliny je uniformne bily, ale obdelnikovy region
 * uniformity zahrnuje tmave rohy mimo elipsu -> isUniformBackground=false ->
 * komponentni filtr zabiji tenke tahy -> flat-fill je nechytni (neni v masce).
 *
 * Vstupy: /tmp/mh/newest_b01.rgb (before crop 238x365) + /tmp/mh/b01_polygon.bin
 * (parametricka elipsa interieru).
 */
class PolygonUniformityProbeTest {

    /**
     * Nahrani produkcniho cropu bubliny: primarne z test resources (raw .rgb stream,
     * funguje i v CI - javax.imageio v android JVM testech neni), fallback na /tmp
     * zaznam (lokalni iterace s capture cropy, ktere v repu nejsou). Resource existuje
     * vzdy - regresni testy tak v CI realne bezi.
     */
    private fun loadRgb(path: String): Triple<IntArray, Int, Int>? {
        val stream = if (path.contains("newest_b01")) {
            javaClass.getResourceAsStream("/patch_b01_ellipse.rgb")
                ?: File(path).takeIf { it.exists() }?.inputStream()
        } else {
            File(path).takeIf { it.exists() }?.inputStream()
        } ?: return null
        val raw = stream.use { it.readBytes() }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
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

    /** Polygon elipsy interiéru b01 - test resource (raw binarni bitmapa, 1 byte/pixel). */
    private fun loadPolygon(path: String): BooleanArray? {
        val res = javaClass.getResourceAsStream("/patch_b01_polygon.bin") ?: return null
        val raw = res.use { it.readBytes() }
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val w = buf.int; val h = buf.int
        val poly = BooleanArray(w * h)
        for (i in poly.indices) poly[i] = buf.get().toInt() != 0
        return poly
    }

    @Test
    fun ellipseInteriorIsUniformButRectRegionIsNot() {
        val loaded = loadRgb("/tmp/mh/newest_b01.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi crop"); return }
        val poly = loadPolygon("/tmp/mh/b01_polygon.bin")
        if (poly == null) { println("PROBE-SKIP chybi polygon"); return }
        val (pixels, w, h) = loaded
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }

        // text region odhad z analyzy radku: text x30-215 y75-335, pad 12
        val rl = 18; val rt = 63; val rr = 227; val rb = 347

        val rectUniform = isUniformBackground(luminance, w, h, rl, rt, rr, rb)
        println("PROBE-UNI obdelnikovy region uniformBg=$rectUniform (produkce meta: false)")

        // mereni jen uvnitr polygonu - rucni replika navrhovaneho chovani
        val hist = IntArray(256)
        var count = 0
        val l = rl.coerceIn(0, w); val t = rt.coerceIn(0, h)
        val r = rr.coerceIn(l, w); val b = rb.coerceIn(t, h)
        for (y in t until b) for (x in l until r) {
            val i = y * w + x
            if (!poly[i]) continue
            hist[luminance[i]]++; count++
        }
        var acc = 0; var median = 0
        val half = count / 2
        while (median < 255 && acc + hist[median] <= half) { acc += hist[median]; median++ }
        var near = 0; var coh = 0; var cohBase = 0
        for (y in t until b) for (x in l until r) {
            val i = y * w + x
            if (!poly[i]) continue
            val isNear = kotlin.math.abs(luminance[i] - median) <= 25
            if (isNear) near++
            if (x + 1 < r && y + 1 < b && isNear && poly[i + 1] && poly[i + w]) {
                cohBase++
                if (kotlin.math.abs(luminance[i + 1] - median) <= 25 &&
                    kotlin.math.abs(luminance[i + w] - median) <= 25
                ) coh++
            }
        }
        println(
            "PROBE-UNI uvnitr polygonu: median=$median near=${100 * near / count}% " +
                "koherence=${if (cohBase > 0) 100 * coh / cohBase else 0}% " +
                "-> uniform=${near * 100 >= count * 40 && coh * 100 >= cohBase * 50}",
        )
    }

    /**
     * End-to-end reprodukce b01: buildTextPatch na produkcnim cropu s text regionem
     * z OCR boxu (x36-220 y91-278 v crop koordinatach, prepocitano z diag).
     * Meri pokryti inkoustu finalni maskou a dumpne masku + zaplatu jako PNG pro
     * vizualni kontrolu (/tmp/probe_b01_mask.png, /tmp/probe_b01_patch.png).
     */
    @Test
    fun endToEndB01PatchCoverage() {
        val loaded = loadRgb("/tmp/mh/newest_b01.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi crop"); return }
        val (pixels, w, h) = loaded
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }
        val source = PixelSource { x, y -> pixels[y * w + x] }
        val maskOut = BooleanArray(w * h)
        val out = buildTextPatch(
            source = source, imageWidth = w, imageHeight = h,
            left = 0, top = 0, right = w, bottom = h,
            bgArgb = 0xFF808080.toInt(),
            textLeft = 36, textTop = 91, textRight = 220, textBottom = 278,
            maskOut = maskOut,
        )
        // pokryti inkoustu - ale jen inkoust UVNITR textove zony (tmave pozadi mimo
        // elipsu neni inkoust, tam maska byt NEMA)
        var ink = 0; var covered = 0
        for (y in 91 until 278) {
            for (x in 36 until 220) {
                val i = y * w + x
                if (luminance[i] < 110) { ink++; if (maskOut[i]) covered++ }
            }
        }
        val pct = if (ink > 0) 100 * covered / ink else 100
        println("PROBE-E2E-B01 inkoust v textove zone pokryt maskou: $covered/$ink=$pct%")
        println("PROBE-E2E-B01 patch out size=${out.size}")
        // dump masky pro vizualni kontrolu
        dumpMaskPng(maskOut, w, h, "/tmp/probe_b01_mask.png")
        if (out.isNotEmpty()) dumpArgbPng(out, w, h, "/tmp/probe_b01_patch.png")
    }

    /**
     * Stejna reprodukce, ale na DOWNSCALED cropu v produkcnim rozliseni zaplaty
     * (156x239, pomer 0.655) - hypoteza: v mensim rozliseni jsou tahy CJK tensi a
     * mene kontrastni, takze je pipeline ztrati. Text region se prepocita stejnym
     * pomerem.
     */
    @Test
    fun endToEndB01SmallScaleCoverage() {
        val loaded = loadRgb("/tmp/mh/b01_small.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi small crop"); return }
        val (pixels, w, h) = loaded
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }
        val source = PixelSource { x, y -> pixels[y * w + x] }
        val maskOut = BooleanArray(w * h)
        val scale = 156f / 238f
        val tl = (36 * scale).toInt(); val tt = (91 * scale).toInt()
        val tr = (220 * scale).toInt(); val tb = (278 * scale).toInt()
        val out = buildTextPatch(
            source = source, imageWidth = w, imageHeight = h,
            left = 0, top = 0, right = w, bottom = h,
            bgArgb = 0xFF808080.toInt(),
            textLeft = tl, textTop = tt, textRight = tr, textBottom = tb,
            maskOut = maskOut,
        )
        var ink = 0; var covered = 0
        for (y in tt until tb) {
            for (x in tl until tr) {
                val i = y * w + x
                if (luminance[i] < 110) { ink++; if (maskOut[i]) covered++ }
            }
        }
        val pct = if (ink > 0) 100 * covered / ink else 100
        println("PROBE-E2E-SMALL inkoust v textove zone pokryt maskou: $covered/$ink=$pct% (region x$tl-$tr y$tt-$tb)")
        dumpMaskPng(maskOut, w, h, "/tmp/probe_b01_small_mask.png")
        if (out.isNotEmpty()) dumpArgbPng(out, w, h, "/tmp/probe_b01_small_patch.png")
    }

    /**
     * Per-stage sonda b01: ve ktere fazi maska vyrobi horizontalni pruhy pres tmave
     * pozadi (reprodukce produkce - bile rezy v zaplate). Meri maskovane pixely
     * v pozadi MIMO textovou zonu po kazde stage.
     */
    @Test
    fun perStageB01Stripes() {
        val loaded = loadRgb("/tmp/mh/newest_b01.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi crop"); return }
        val (pixels, w, h) = loaded
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }
        val tl = 36; val tt = 91; val tr = 220; val tb = 278
        val pad = textRegionPadding(tb - tt)
        val rl = tl - pad; val rt = tt - pad
        val rr = tr + pad; val rb = tb + pad

        // pocitadlo masky v pozadi: uvnitr regionu, ale MIMO centralni textovou zonu
        // (x36-220) - tam je jen tmave pozadi elipsy/kresby
        fun bgMasked(mask: BooleanArray): Int {
            var n = 0
            val cl = rl.coerceIn(0, w); val ct = rt.coerceIn(0, h)
            val cr = rr.coerceIn(0, w); val cb = rb.coerceIn(0, h)
            for (y in ct until cb) {
                for (x in cl until cr) {
                    if (x in tl until tr) continue // textova zona
                    if (mask[y * w + x]) n++
                }
            }
            return n
        }

        val uni = isUniformBackground(luminance, w, h, rl, rt, rr, rb)
        println("PROBE-STAGES uniformBg=$uni pad=$pad")

        val m = markTextPixels(luminance, w, h)
        println("PROBE-STAGES markText: pozadi maskovano=${bgMasked(m)} celkem=${m.count{it}}")
        dumpMaskPng(m, w, h, "/tmp/stage1_mark.rgb")

        restrictToTextRegion(m, w, h, rl, rt, rr, rb, true)
        println("PROBE-STAGES restrict: pozadi=${bgMasked(m)} celkem=${m.count{it}}")

        suppressTextureNoise(m, luminance, w, h, rl, rt, rr, rb, true, uniformBackground = uni)
        println("PROBE-STAGES suppress(uni=$uni): pozadi=${bgMasked(m)} celkem=${m.count{it}}")
        dumpMaskPng(m, w, h, "/tmp/stage2_suppress.rgb")

        dilate(m, w, h, 2)
        restrictToTextRegion(m, w, h, rl, rt, rr, rb, true)
        println("PROBE-STAGES dilate+restrict: pozadi=${bgMasked(m)} celkem=${m.count{it}}")

        sealEnclosedHoles(m, w, h, rl, rt, rr, rb, true)
        println("PROBE-STAGES seal1: pozadi=${bgMasked(m)} celkem=${m.count{it}}")
        dumpMaskPng(m, w, h, "/tmp/stage3_seal.rgb")
    }

    /**
     * REGRESNÍ TEST mechanismu b01: s insidePolygon (elipsa interiéru bubliny) nesmí
     * záplata změnit pixely POZADÍ mimo polygon - bile pruhy pres tmavou kresbu
     * jsou produkční katastrofa (taxuedongman str.10). Mimo polygon není inkoust
     * bubliny nikdy - glyphy jsou uvnitř - takže maska se tam nemá co objevit.
     * Aktuálně selže: ink-flood z šumových seedů zaplaví pozadí v horizontálních
     * pruzích a Voronoi ho přemaluje bílými donory z elipsy.
     */
    @Test
    fun patchMustNotRepaintBackgroundOutsidePolygon() {
        val loaded = loadRgb("/tmp/mh/newest_b01.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi crop"); return }
        val poly = loadPolygon("/tmp/mh/b01_polygon.bin")
        if (poly == null) { println("PROBE-SKIP chybi polygon"); return }
        val (pixels, w, h) = loaded
        val source = PixelSource { x, y -> pixels[y * w + x] }
        val maskOut = BooleanArray(w * h)
        val out = buildTextPatch(
            source = source, imageWidth = w, imageHeight = h,
            left = 0, top = 0, right = w, bottom = h,
            bgArgb = 0xFF808080.toInt(),
            textLeft = 36, textTop = 91, textRight = 220, textBottom = 278,
            insidePolygon = poly,
            maskOut = maskOut,
        )
        assertTrue("patch se musí postavit", out.isNotEmpty())
        // kontaminace pozadí: pixely MIMO polygon, jejichž výstupní barva se liší od
        // originálu víc než o šumovou toleranci - fill tam nemá co dělat
        var repainted = 0
        var outsideTotal = 0
        for (i in 0 until w * h) {
            if (poly[i]) continue
            outsideTotal++
            val o = pixels[i]; val n = out[i]
            val dr = kotlin.math.abs(((o shr 16) and 0xFF) - ((n shr 16) and 0xFF))
            val dg = kotlin.math.abs(((o shr 8) and 0xFF) - ((n shr 8) and 0xFF))
            val db = kotlin.math.abs((o and 0xFF) - (n and 0xFF))
            if (dr + dg + db > 60) repainted++
        }
        val pct = 100 * repainted / outsideTotal
        println("PROBE-CONTAM pozadi mimo polygon premalovano: $repainted/$outsideTotal=$pct%")
        dumpArgbPng(out, w, h, "/tmp/probe_b01_gated_patch.png")
        assertTrue(
            "záplata nemá co přemalovávat pozadí mimo bublinu - přemalováno $pct% pixelů mimo polygon",
            pct < 5,
        )
    }

    /**
     * Interiér polygonu musí zůstat kompletně vyčištěný i po zavedení gatingu -
     * pojistka proti příliš agresivnímu ořezu masky: inkoust v textové zóně uvnitř
     * elipsy musí zůstat maskován a vyplněn.
     */
    @Test
    fun patchStillCleansInkInsidePolygon() {
        val loaded = loadRgb("/tmp/mh/newest_b01.rgb")
        if (loaded == null) { println("PROBE-SKIP chybi crop"); return }
        val poly = loadPolygon("/tmp/mh/b01_polygon.bin")
        if (poly == null) { println("PROBE-SKIP chybi polygon"); return }
        val (pixels, w, h) = loaded
        val luminance = IntArray(w * h) { luminanceOf(pixels[it]) }
        val source = PixelSource { x, y -> pixels[y * w + x] }
        val maskOut = BooleanArray(w * h)
        val out = buildTextPatch(
            source = source, imageWidth = w, imageHeight = h,
            left = 0, top = 0, right = w, bottom = h,
            bgArgb = 0xFF808080.toInt(),
            textLeft = 36, textTop = 91, textRight = 220, textBottom = 278,
            insidePolygon = poly,
            maskOut = maskOut,
        )
        assertTrue("patch se musí postavit", out.isNotEmpty())
        // zbylý inkoust v textové zóně: pixely lum<110 v originále musí být ve výstupu světlé
        var inkTotal = 0
        var inkSurvived = 0
        for (y in 91 until 278) {
            for (x in 36 until 220) {
                val i = y * w + x
                if (!poly[i]) continue
                if (luminance[i] < 110) {
                    inkTotal++
                    val nl = luminanceOf(out[i])
                    if (nl < 110) inkSurvived++
                }
            }
        }
        val pct = if (inkTotal > 0) 100 * inkSurvived / inkTotal else 0
        println("PROBE-CLEAN inkoust prezil v zaplate: $inkSurvived/$inkTotal=$pct%")
        assertTrue(
            "inkoust uvnitř bubliny musí být vyčištěn - přežilo $pct%",
            pct < 5,
        )
    }

    private fun dumpMaskPng(mask: BooleanArray, w: Int, h: Int, path: String) {
        val px = IntArray(w * h) { i -> if (mask[i]) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        dumpArgbPng(px, w, h, path)
    }

    private fun dumpArgbPng(px: IntArray, w: Int, h: Int, path: String) {
        // minimalni PNG encoder pres java ImageIO neni v JVM testu - pouzit raw dump,
        // konverze na PNG pythonem
        val f = File(path.replace(".png", ".rgb"))
        f.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(w).putInt(h).array() +
            ByteBuffer.allocate(px.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply { px.forEach { putInt(it) } }.array())
        println("PROBE-DUMP $path.rgb")
    }
}
