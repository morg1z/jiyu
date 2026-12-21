package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresní sonda k produkční katastrofě yaoshenji ch.2 str.6 (audit 2026-12-21):
 * nepřeložený watermark fragment `|浸画` na SPODNÍM okraji stránky se absorboval
 * do devítiřádkové bubliny v LEVÉM HORNÍM rohu a union jeho rectu s jejím tvarem
 * vyrobil plnovysoký strip [0.001, 0.009, 0.280, 0.997]. Záplata pak vymazala
 * celý levý pruh stránky včetně kresby a překlad se vysázel doprostřed něj.
 *
 * Mechanismus: [mergeUntranslatedSiblingBlocks] má vedle overlap+gap cesty ještě
 * zkratkovitou cestu `centerInsideShapeRow` - "leží střed fragmentu uvnitř řádkového
 * profilu tvaru". Ta hledala NEJBLIŽŠÍ řádek tvaru bez ohledu na svislou vzdálenost,
 * takže fragment 0,7 stránky pod bublinou (ale vodorovně zarovnaný) prošel bez
 * gap kontroly. Union pak nafoukla text rect i tvar KONZISTENTNĚ - čímž oslepl
 * i leak-guard [isDegenerateShapeForText] (area ratio 1,08 << 4, decentrování ~0).
 *
 * Sonda je sestavená z přesných produkčních geometrií (diagnostics jsonl +
 * capture meta stránky 1-c5pl/6.jpg). Před fixem všechny testy failují.
 */
class SiblingAbsorptionLeakProbeTest {

    /** Kompaktní oválný profil bubliny b0 - flood-fill řádky o chlup širší než text [0.034-0.263]x[0.022-0.242]. */
    private fun compactBubbleShape(): List<BubbleShapePoint> {
        // Ovál: nahoře/uprostřed/dole široký, u kraju se zužuje. Rozsah y 0.009-0.252,
        // x přibližně 0.012-0.280 (padding okolo textu) - odpovídá produkčnímu tvaru.
        return listOf(
            BubbleShapePoint(yF = 0.009f, leftF = 0.06f, rightF = 0.24f),
            BubbleShapePoint(yF = 0.04f, leftF = 0.02f, rightF = 0.275f),
            BubbleShapePoint(yF = 0.10f, leftF = 0.012f, rightF = 0.280f),
            BubbleShapePoint(yF = 0.16f, leftF = 0.012f, rightF = 0.280f),
            BubbleShapePoint(yF = 0.21f, leftF = 0.02f, rightF = 0.275f),
            BubbleShapePoint(yF = 0.252f, leftF = 0.06f, rightF = 0.24f),
        )
    }

    /** Produkční b0: devítiřádká expozice vlevo nahoře, přeložená, s kompaktním tvarem. */
    private fun productionB0() = TranslatedBlock(
        originalText = "你们这三十六个人 有平民子弟，也有 世家子弟",
        translatedText = "Mezi vás šestatřicet lidí patří děti z prostých lidí",
        leftF = 0.034f, topF = 0.022f, rightF = 0.263f, bottomF = 0.242f,
        lineCount = 9,
        shape = compactBubbleShape(),
        nativeLineHeightF = 0.0192f,
    )

    /** Produkční b3: nepřeložený watermark fragment `|浸画` přilepený na spodní okraj vlevo. */
    private fun productionB3() = TranslatedBlock(
        originalText = "|浸画",
        translatedText = "|浸画",
        leftF = 0.001f, topF = 0.938f, rightF = 0.259f, bottomF = 0.997f,
        lineCount = 1,
        isUntranslated = true,
    )

    /** Obyčejná přeložená bublina bez tvaru - výplň stránky (b1/b2 z produkce). */
    private fun filler(l: Float, t: Float, r: Float, b: Float) = TranslatedBlock(
        originalText = "平民永远是平民",
        translatedText = "Prostí lidé zůstanou prostými",
        leftF = l, topF = t, rightF = r, bottomF = b,
        lineCount = 4,
    )

    @Test
    fun `production page 6 - distant watermark fragment must NOT absorb into top bubble`() {
        val blocks = listOf(
            productionB0(),
            filler(0.428f, 0.387f, 0.591f, 0.494f),
            filler(0.022f, 0.697f, 0.195f, 0.888f),
            productionB3(),
        )
        val merged = mergeUntranslatedSiblingBlocks(blocks)
        val b0 = merged[0]
        assertEquals(
            "absorpce fragmentu 0,7 stránky pod bublinou nesmí natáhnout text rect ke dnu",
            0.242f, b0.bottomF, 0.001f,
        )
        val shapeBottom = b0.shape?.last()?.yF ?: 0f
        assertTrue(
            "tvar bubliny nesmí po absorpci sahat ke dnu stránky (bylo ${shapeBottom})",
            shapeBottom < 0.3f,
        )
    }

    @Test
    fun `production page 6 - positioned box stays compact after full layout`() {
        val blocks = listOf(
            productionB0(),
            filler(0.428f, 0.387f, 0.591f, 0.494f),
            filler(0.022f, 0.697f, 0.195f, 0.888f),
            productionB3(),
        )
        val positioned = layoutTranslationBlocks(blocks)
        val p0 = positioned.first { it.block.originalText.startsWith("你们") }
        val height = p0.maxBottomF - p0.minTopF
        assertTrue(
            "vykreslený box musí zůstat kompaktní bublina (výška $height, produkčně 0,988)",
            height < 0.35f,
        )
    }

    @Test
    fun `legit sibling inside the bubble still absorbs (Vagabond MATA-HACHI case)`() {
        // Fragment přímo uvnitř výškového rozsahu tvaru - to je legitimní cesta,
        // pro kterou centerInsideShapeRow existuje. Nesmí se fixem rozbít.
        val target = TranslatedBlock(
            originalText = "PTÁM SE TĚ.", translatedText = "PTÁM SE TĚ.",
            leftF = 0.3f, topF = 0.30f, rightF = 0.6f, bottomF = 0.34f,
            lineCount = 1,
            shape = listOf(
                BubbleShapePoint(yF = 0.19f, leftF = 0.32f, rightF = 0.58f),
                BubbleShapePoint(yF = 0.26f, leftF = 0.28f, rightF = 0.62f),
                BubbleShapePoint(yF = 0.33f, leftF = 0.28f, rightF = 0.62f),
                BubbleShapePoint(yF = 0.38f, leftF = 0.32f, rightF = 0.58f),
            ),
        )
        val fragment = TranslatedBlock(
            originalText = "MATA-HACHI'S BEEN", translatedText = "MATA-HACHI'S BEEN",
            leftF = 0.33f, topF = 0.20f, rightF = 0.57f, bottomF = 0.24f,
            lineCount = 1,
            isUntranslated = true,
        )
        val merged = mergeUntranslatedSiblingBlocks(listOf(target, fragment))
        assertTrue(
            "fragment uvnitř bubliny se má absorbovat - topF se posune nahoru nad fragment",
            merged[0].topF <= 0.20f + 0.001f,
        )
    }

    @Test
    fun `sibling just below the bubble within gap tolerance still absorbs via overlap path`() {
        // Overlap cesta s gap kontrolou: fragment těsně pod bublinou (do 1,5 řádku)
        // se má absorbovat - ta cesta fungovala správně už před fixem a musí zůstat.
        val target = TranslatedBlock(
            originalText = "ANSWER ME", translatedText = "ODPOVĚZ MI",
            leftF = 0.3f, topF = 0.3f, rightF = 0.6f, bottomF = 0.34f,
            lineCount = 1,
            shape = listOf(
                BubbleShapePoint(yF = 0.29f, leftF = 0.28f, rightF = 0.62f),
                BubbleShapePoint(yF = 0.35f, leftF = 0.28f, rightF = 0.62f),
            ),
        )
        val fragment = TranslatedBlock(
            originalText = "YOU", translatedText = "YOU",
            leftF = 0.35f, topF = 0.35f, rightF = 0.55f, bottomF = 0.38f,
            lineCount = 1,
            isUntranslated = true,
        )
        val merged = mergeUntranslatedSiblingBlocks(listOf(target, fragment))
        assertTrue(
            "fragment v gap toleranci pod bublinou se má absorbovat",
            merged[0].bottomF >= 0.38f - 0.001f,
        )
    }

    @Test
    fun `merged strip geometry blinds the leak guard - documents why guard alone cannot help`() {
        // Dokumentace mechanismu oslepení: kdyby k absorpci došlo, guard porovnává tvar
        // s UŽ nafouknutým text rectem - area ratio ~1 a decentrování ~0, takže leak
        // pravidlo vůbec neaktivuje. Proto musí být oprava V ABSORPCI, ne v guardu.
        val inflatedText = TranslatedBlock(
            originalText = "x", translatedText = "x",
            leftF = 0.001f, topF = 0.022f, rightF = 0.263f, bottomF = 0.997f,
            lineCount = 9,
        )
        val stripShape = listOf(
            BubbleShapePoint(yF = 0.009f, leftF = 0.012f, rightF = 0.28f),
            BubbleShapePoint(yF = 0.5f, leftF = 0.001f, rightF = 0.27f),
            BubbleShapePoint(yF = 0.997f, leftF = 0.001f, rightF = 0.259f),
        )
        // S nafouknutým textem: shape/text area ratio ~1.1 << 4 → guard NEREAGUJE.
        assertTrue(!isDegenerateShapeForText(stripShape, inflatedText))
        // Ale stejný tvar proti PŮVODNÍmu (nenafouknutému) textu je degenerate:
        val originalText = TranslatedBlock(
            originalText = "x", translatedText = "x",
            leftF = 0.034f, topF = 0.022f, rightF = 0.263f, bottomF = 0.242f,
            lineCount = 9,
        )
        assertTrue(isDegenerateShapeForText(stripShape, originalText))
    }
}
