package com.haise.jiyu.translate

import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutHeuristicTest {

    @Test
    fun `heuristic box does not expand beyond 3x the OCR width for a uniform bubble`() {
        val block = TranslatedBlock(
            originalText = "...",
            translatedText = "ABYCH SI VYTVORIL JMÉNO",
            leftF = 0.55f,
            topF = 0.72f,
            rightF = 0.75f,
            bottomF = 0.78f,
            bgUniform = true,
            lineCount = 1,
        )

        val positioned = layoutTranslationBlocks(listOf(block)).single()

        val ownWidth = block.rightF - block.leftF
        val actualWidth = positioned.rightF - positioned.leftF

        assertTrue(
            "width $actualWidth exceeds 3x ownWidth ${3 * ownWidth}",
            actualWidth <= 3 * ownWidth + 0.001f,
        )
    }

    @Test
    fun `heuristic box does not expand beyond 3x the OCR width for a bubble near the right edge`() {
        val block = TranslatedBlock(
            originalText = "...",
            translatedText = "ODPUST MI",
            leftF = 0.78f,
            topF = 0.72f,
            rightF = 0.88f,
            bottomF = 0.78f,
            bgUniform = true,
            lineCount = 1,
        )

        val positioned = layoutTranslationBlocks(listOf(block)).single()

        val ownWidth = block.rightF - block.leftF
        val actualWidth = positioned.rightF - positioned.leftF

        assertTrue(
            "width $actualWidth exceeds 3x ownWidth ${3 * ownWidth}",
            actualWidth <= 3 * ownWidth + 0.001f,
        )
    }

    @Test
    fun `heuristic box does not expand beyond 1_15x for non-uniform background`() {
        val block = TranslatedBlock(
            originalText = "...",
            translatedText = "Překlad",
            leftF = 0.45f,
            topF = 0.45f,
            rightF = 0.55f,
            bottomF = 0.50f,
            bgUniform = false,
            lineCount = 1,
        )

        val positioned = layoutTranslationBlocks(listOf(block)).single()

        val ownWidth = block.rightF - block.leftF
        val actualWidth = positioned.rightF - positioned.leftF

        assertTrue(
            "width $actualWidth exceeds 1.15x ownWidth ${1.15f * ownWidth}",
            actualWidth <= 1.15f * ownWidth + 0.001f,
        )
    }

    @Test
    fun `art text on non-uniform bg does not expand vertically toward distant neighbor`() {
        // Produkcni pripad yaoshenji str. 7: text-na-kresbe ('陆飘......杜泽......他们都没有死!')
        // v hornim panelu - shapeless + bgUniform=false. Pod nim v prekryvnem pasu dalsi
        // bublina az na 0.366 stranky. Expanze k ni roztahla render box z vysky 6% na 36%
        // stranky a zaplata premalovala cely panel jednolitou sedou.
        val artText = TranslatedBlock(
            originalText = "陆飘社译 色合部没有死",
            translatedText = "Lu Piao... Du Ze... všichni jsou naživu!",
            leftF = 0.699f,
            topF = 0.019f,
            rightF = 0.946f,
            bottomF = 0.079f,
            bgUniform = false,
            lineCount = 2,
        )
        val neighborBelow = TranslatedBlock(
            originalText = "T还有她/",
            translatedText = "A také ona",
            leftF = 0.514f,
            topF = 0.366f,
            rightF = 0.784f,
            bottomF = 0.402f,
            bgUniform = true,
            lineCount = 1,
        )

        val positioned = layoutTranslationBlocks(listOf(artText, neighborBelow))
        val art = positioned.single { it.block.originalText == artText.originalText }

        val lineH = (artText.bottomF - artText.topF) / artText.lineCount
        val cap = artText.bottomF + lineH * 0.5f
        assertTrue(
            "art text bottom ${art.maxBottomF} exceeds small-reserve cap $cap (inflace pres panel)",
            art.maxBottomF <= cap + 0.001f,
        )
    }

    @Test
    fun `uniform bubble still expands vertically toward neighbor below`() {
        // Protipovedni test: uniformni bubliny bez detekovaneho tvaru stale dostavaji
        // vetsi svislou expanzi k sousedovi nez text na kresbe (0,5x lineH), ale drzi se
        // v novem bezpecnostnim stropu 1,8x prumerne vysky jednoho radku, aby nepretekaly
        // pres panelovou caru.
        val bubble = TranslatedBlock(
            originalText = "uni-src",
            translatedText = "dlouhý český překlad, co potřebuje místo",
            leftF = 0.699f,
            topF = 0.019f,
            rightF = 0.946f,
            bottomF = 0.079f,
            bgUniform = true,
            lineCount = 2,
        )
        val neighborBelow = TranslatedBlock(
            originalText = "nbr-src",
            translatedText = "soused",
            leftF = 0.514f,
            topF = 0.366f,
            rightF = 0.784f,
            bottomF = 0.402f,
            bgUniform = true,
            lineCount = 1,
        )

        val positioned = layoutTranslationBlocks(listOf(bubble, neighborBelow))
        val uni = positioned.single { it.block.originalText == bubble.originalText }

        val lineH = (bubble.bottomF - bubble.topF) / bubble.lineCount
        assertTrue(
            "uniform bubble bottom ${uni.maxBottomF} did not expand meaningfully more than non-uniform art text (expected > ${bubble.bottomF + lineH * 1.5f})",
            uni.maxBottomF > bubble.bottomF + lineH * 1.5f,
        )
        assertTrue(
            "uniform bubble bottom ${uni.maxBottomF} exceeded 1.8x line-height neighbor cap ${bubble.bottomF + lineH * 1.8f}",
            uni.maxBottomF <= bubble.bottomF + lineH * 1.8f + 0.001f,
        )
    }
}
