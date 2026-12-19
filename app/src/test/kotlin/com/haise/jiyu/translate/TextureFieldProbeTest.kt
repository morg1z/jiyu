package com.haise.jiyu.translate

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Merici sonda pro texture_field filtr (TextBlockValidator): produkce v59 na yaoshenji
 * str. 10 zamitla DVA skutecne texty (bila bublina dole, caption strip uprostred) jako
 * "texture_field coverage=69%", protoze husta cinska sazba legitimitne syti 62-85 %
 * (logcat rescue zaznamy), zatimco prah je 60 %. Samotne coverage tedy nediskriminuje -
 * tahle sonda meri DALSI strukturalni statistiky (pocet komponent, velikost nejvetsi
 * komponenty, elongated) na realnych cropach skutecneho textu vs textury, jestli vubec
 * existuje rozmer, podle ktereho se da prah opravit bez otevreni dveri halucinacim
 * (audit Vagabond p17: patch pres kresbu).
 *
 * Vystup je jen do stdout - sonda sama nic netvrdi, rozhodnuti se dela z cisel.
 */
class TextureFieldProbeTest {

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

    data class Case(val tag: String, val page: String, val box: FloatArray, val expectText: Boolean)

    @Test
    fun `strukturalni statistiky realny text vs textura`() {
        val cases = listOf(
            // zamitnute SKUTECNE texty z produkce (yaoshenji str. 10 = p11.jpg)
            Case("real_bublina_dole", "p11", floatArrayOf(0.195f, 0.858f, 0.478f, 0.951f), true),
            Case("real_caption_strip", "p11", floatArrayOf(0.043f, 0.634f, 0.886f, 0.658f), true),
            // zachranene skutecne texty (YOLO rescue) - kontrola, ze sedi do stejne tridy
            Case("real_caption_nahore", "p11", floatArrayOf(0.27f, 0.352f, 0.93f, 0.443f), true),
            Case("real_bublina_p12_top", "p12", floatArrayOf(0.02f, 0.005f, 0.42f, 0.14f), true),
            Case("real_narration_mid", "p11", floatArrayOf(0.02f, 0.61f, 0.35f, 0.645f), true),
            // texturove regiony bez textu (zame, listi, hriva, mec) - z p11 rucne
            Case("texture_hriva", "p11", floatArrayOf(0.58f, 0.17f, 0.85f, 0.30f), false),
            Case("texture_listi", "p11", floatArrayOf(0.65f, 0.42f, 0.98f, 0.60f), false),
            Case("texture_mec_havana", "p11", floatArrayOf(0.22f, 0.02f, 0.45f, 0.20f), false),
            Case("texture_saty", "p11", floatArrayOf(0.28f, 0.45f, 0.60f, 0.60f), false),
            // synteticke adversarial textury (celey obrazek je jeden box 400x120)
            Case("syn_hatching_sparse", "hatching_sparse", floatArrayOf(0f, 0f, 1f, 1f), false),
            Case("syn_hatching_dense", "hatching_dense", floatArrayOf(0f, 0f, 1f, 1f), false),
            Case("syn_hatching_xdense", "hatching_xdense", floatArrayOf(0f, 0f, 1f, 1f), false),
            Case("syn_crosshatch", "crosshatch", floatArrayOf(0f, 0f, 1f, 1f), false),
            Case("syn_halftone", "halftone", floatArrayOf(0f, 0f, 1f, 1f), false),
            Case("syn_foliage", "foliage", floatArrayOf(0f, 0f, 1f, 1f), false),
            Case("syn_dark_hatch", "dark_hatch", floatArrayOf(0f, 0f, 1f, 1f), false),
        )
        val rows = mutableListOf<String>()
        for (c in cases) {
            val file = File("/tmp/textureprobe/${c.page}.rgb")
            if (!file.exists()) { println("${c.tag}: chybi ${file}"); continue }
            val (px, w, h) = loadRgb(file.absolutePath)
            val source = PixelSource { x, y -> px[y * w + x] }
            var stats: TextBlockStats? = null
            var reason: String? = null
            val plausible = isPlausibleTextBlock(
                source, w, h, c.box[0], c.box[1], c.box[2], c.box[3],
                onReject = { reason = it },
                onStats = { stats = it },
            )
            val st = stats
            rows += "%-22s expect=%-5s plausible=%-5s cov=%3d comps=%4d largest=%3d%% elong=%3d%% en=%2d reject=%s".format(
                c.tag, c.expectText, plausible,
                st?.coveragePct ?: -1, st?.componentCount ?: -1, st?.largestComponentPct ?: -1,
                st?.elongatedPct ?: -1, st?.elongatedCount ?: -1, reason ?: "-",
            )
        }
        println("=== TextureFieldProbe ===")
        rows.forEach { println(it) }
        // Merici sonda, ne regresni test: bez nahranych stranek (/tmp/textureprobe,
        // stahne se z produkcniho capture) se preskoci - rozhodujici data uz jsou
        // zaznamenana v komentari TextBlockValidatoru a regression pokryti drzi
        // TextBlockValidatorTest.
        assertTrue("probe probehl", true)
    }
}
