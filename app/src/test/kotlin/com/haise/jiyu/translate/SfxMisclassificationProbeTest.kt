package com.haise.jiyu.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresní test auditové misklasifikace z yaoshenji ch.2 str.5 (jsonl pageIndex 4, b1):
 * 7řádkový/120znakový CJK expoziční odstavec příběhu byl na zařízení klasifikován jako
 * SFX (DECORATIVE_NOISE) a nikdy se nepřeložil - čtenář ztratil klíčový výklad děje.
 *
 * Root cause odhalený reprodukcí: pravidlo "CJK interpunkce uvnitř latinského bloku"
 * střelilo, protože text obsahoval jediný latin znak "F" (OCR zkomolenina znaku 几)
 * a zároveň legitimní čínskou interpunkci (。、，). Strukturálně identické bloky b0/b2
 * (NARRATION, 110-121 znaků) sfx neměly - neměly v sobě žádné latin písmeno.
 *
 * Fix je dvojvrstvý: (1) pravidlo vyžaduje DOMINANCI latinky, ne jediný znak,
 * (2) strukturální brána - nic s 25+ písmeny nikdy není zvukový efekt. Testy drží
 * produkční vstupy i hranice obou oprav (vertikální watermark po písmenkách branou
 * projít musí - písmen má málo a šumem skutečně je).
 */
class SfxMisclassificationProbeTest {

    private val productionText = "光辉之城是唯一一个经历了黑暗时代 保留下来的城市我们是仅存的人类 " +
        "光辉之城有两种强大的存在,武者和妖 灵师,而千甚至几万的武者里面才有 可能诞生一个强大的妖灵师。妖灵师是 " +
        "最高贵的存在现在光辉之城也只有 F位妖灵师。我们是光辉之城的守护者!"

    private fun productionBlock(text: String = productionText) = RawTextBlock(
        text = text,
        leftF = 0.175f, topF = 0.389f, rightF = 0.64f, bottomF = 0.5694f,
        lineCount = 7,
        shape = listOf(BubbleShapePoint(yF = 0.4f, leftF = 0.2f, rightF = 0.6f)),
        bgUniform = false,
        nativeLineHeightF = 0.0226f,
    )

    @Test
    fun `production 7-line CJK exposition block must not be classified as sfx`() {
        val result = BubbleClassifier.classify(productionBlock(), lineCount = 7)
        assertFalse("sfxKind=${result.sfxKind}", result.isSfx)
    }

    @Test
    fun `same text without spaces must not be sfx either`() {
        val noSpaces = productionText.replace(" ", "")
        val result = BubbleClassifier.classify(productionBlock(noSpaces), lineCount = 7)
        assertFalse("sfxKind=${result.sfxKind}", result.isSfx)
    }

    @Test
    fun `individual lines of the exposition must not be sfx`() {
        // Kdyby se klasifikace vyhodnotila nad nesloucenymi fragmenty (jiné vetveni
        // pipeline), zadna z radku nesmi byt sfx - jinak je mechanizmus v merge dedeictvi.
        for (line in productionText.split(" ")) {
            val result = BubbleClassifier.classify(productionBlock(line), lineCount = 1)
            assertFalse("line='$line' sfxKind=${result.sfxKind}", result.isSfx)
        }
    }

    @Test
    fun `page-level classification of the production set must not mark the exposition`() {
        // Cela produkcni sada bloku stranky (b0-b3) - pokud tiled watermark detekce
        // shlukne expozici s watermark fragmenty transitivity, vypadne to tady.
        val b0 = RawTextBlock(
            text = "接下来的这两年时间，你们都是我的学生 虽然院长说过圣兰学院的所有学生都是平等 的,但是我不得不告诉你们一个残酷的现实,",
            leftF = 0.375f, topF = 0.0265f, rightF = 0.8825f, bottomF = 0.176f,
            lineCount = 6, shape = listOf(BubbleShapePoint(0.1f, 0.4f, 0.8f)),
            bgUniform = false, nativeLineHeightF = 0.0194f,
        )
        val b2 = RawTextBlock(
            text = "武者和妖灵师分为青铜、 白银、黄金、黑金和传奇 五个级别，等级越高，实 力越强大。家族中诞生一个 黄金妖灵师，才能成为贵",
            leftF = 0.04f, topF = 0.7162f, rightF = 0.3225f, bottomF = 0.9469f,
            lineCount = 10, shape = listOf(BubbleShapePoint(0.8f, 0.1f, 0.3f)),
            bgUniform = true, nativeLineHeightF = 0.0167f,
        )
        val b3 = RawTextBlock(
            text = "最新刻最画 Vwwwxbaoh.cd",
            leftF = 0.5975f, topF = 0.9134f, rightF = 0.96f, bottomF = 0.9779f,
            lineCount = 2, shape = listOf(BubbleShapePoint(0.94f, 0.6f, 0.9f)),
            bgUniform = false, nativeLineHeightF = 0.0314f,
        )
        val blocks = listOf(b0, productionBlock(), b2, b3)
        val result = BubbleClassifier.classifyPage(blocks, englishWords = emptySet())
        assertFalse("b1 sfxKind=${result[1].sfxKind}", result[1].isSfx)
    }

    // ── Ratio fix: krátký CJK obsah pod prahem délky, kde funguje jen dominance ──

    @Test
    fun `short cjk dialogue with one stray latin ocr letter is not sfx`() {
        // Delkova brana (25 pismen) tahle nechyta - jedina ochrana je dominance
        // v ratio fixe: 1 latin znak z OCR šumu proti ~10 cjk nesmi stacit k tomu,
        // aby se blok cistil za "latinku znecistenou cjk interpunkci".
        val result = BubbleClassifier.classify(productionBlock("你去过血月沼泽。F"), lineCount = 1)
        assertFalse("sfxKind=${result.sfxKind}", result.isSfx)
    }

    @Test
    fun `latin noise with cjk punctuation inside stays decorative noise`() {
        // Puvodni ucel pravidla: skutecne latinsky OCR šum s cjk interpunkci uvnitr
        // ("LIR..、R" z auditu Vagabondu) - latinka dominuje, takze pravidlo porad pali.
        listOf("LIR..、R.", "GO。KA", "TH、UD").forEach { text ->
            val result = BubbleClassifier.classify(productionBlock(text), lineCount = 1)
            assertTrue("expected sfx for '$text'", result.isSfx)
        }
    }

    @Test
    fun `half-cjk half-latin mixed content is not latin noise`() {
        // Vyvazena smes (3 latin / 3 cjk, tecka uprostred aby prezila edge trim) -
        // latinka nedominiu (strict majority), takze pravidlo nepali; asymetrie spravne
        // na strane zachovani obsahu (znehodnoceni cele bubliny je horsi nez obcasny
        // unik sumu).
        val result = BubbleClassifier.classify(productionBlock("ABC。好坏是"), lineCount = 1)
        assertFalse("sfxKind=${result.sfxKind}", result.isSfx)
    }

    @Test
    fun `legit long sfx lettering cluster under the letter ceiling is still sfx`() {
        // "GULP GULP GULP" - 12 pismen, pod stropem 25, zname zvuky - brana ho nesmi zabit.
        val result = BubbleClassifier.classify(productionBlock("GULP GULP GULP"), lineCount = 1)
        assertTrue(result.isSfx)
    }
}
