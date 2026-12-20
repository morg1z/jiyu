package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cross-page detekce rohových watermarků zdrojového webu (audit yaoshenji ch.2,
 * twmanga/baozimh): watermark `最新免费漫画 www.baozimh.com` je vypálený do rohu
 * každé stránky, OCR ho čte pokaždé jinak zkomolený (`長画台`, `|浸画`, `漫画`,
 * `學最新免费漫画令 「ww.ba0ZImh.co`) a osud byl loterie skipů - na str. 4 se
 * přeložil jako "DLOUHÝ KRESLÍCÍ STŮL" a vysázel na stránku, na str. 10 "KOMIKSY".
 *
 * Žádný jednotlivý výskyt nepoznáš spolehlivě (velké glyfy, žádná čitelná doména,
 * jeden za stránku - dlaždicová detekce [BubbleClassifier.detectTiledWatermarkIndices]
 * nemá co shlukovat). Poznávací znamení je napříč KAPITOLOU: stejné pozice přilepené
 * na okraj + textová podobnost i přes zkomoleniny.
 */
class CrossPageWatermarkDetectorTest {

    private fun raw(
        text: String,
        l: Float, t: Float, r: Float, b: Float,
        shape: List<BubbleShapePoint>? = null,
    ) = RawTextBlock(text = text, leftF = l, topF = t, rightF = r, bottomF = b, shape = shape)

    private fun classified(raw: RawTextBlock, isSfx: Boolean = false) = ClassifiedBubble(
        raw = raw,
        sizeTag = SizeTag.MEDIUM,
        bubbleType = BubbleType.SPEECH,
        isSfx = isSfx,
        lineCount = 1,
        sfxKind = if (isSfx) SfxKind.SOUND_EFFECT else SfxKind.NONE,
    )

    private fun pagesOf(vararg pages: List<ClassifiedBubble>): Map<Int, List<ClassifiedBubble>> =
        pages.mapIndexed { i, list -> i to list }.toMap()

    /** Produkční výskyty watermarku yaoshenji ch.2 - přesné texty i geometrie z diagnostics jsonl. */
    private fun productionWatermarkBlocks(): Map<Int, Pair<String, List<Float>>> = mapOf(
        1 to ("學最新免费漫画令 「ww.ba0ZImh.co" to listOf(0.561f, 0.908f, 0.976f, 0.974f)), // str.2 vpravo
        3 to ("長画台" to listOf(0.018f, 0.94f, 0.242f, 0.99f)),   // str.4 vlevo -> "DLOUHÝ KRESLÍCÍ STŮL"
        4 to ("最新刻最画 Vwwwxbaoh.cd" to listOf(0.598f, 0.913f, 0.96f, 0.978f)), // str.5 vpravo
        5 to ("|浸画" to listOf(0.001f, 0.938f, 0.259f, 0.997f)),  // str.6 vlevo
        9 to ("漫画" to listOf(0.0f, 0.942f, 0.186f, 0.991f)),     // str.10 vlevo -> "KOMIKSY"
    )

    private fun productionChapter(): Map<Int, List<ClassifiedBubble>> {
        val dialogue = classified(raw("聂离…他还挺有趣的。", 0.3f, 0.3f, 0.7f, 0.36f))
        return productionWatermarkBlocks().mapValues { (page, v) ->
            val (text, box) = v
            // Produkční fidelity: 4 z 5 výskytů MĚLY detekovaný tvar (watermark sedí na
            // bílém okraji, flood-fill uspěje) - jen |浸画 na str.6 tvar nemělo.
            val shape = if (page == 5) null else listOf(
                BubbleShapePoint(yF = box[1], leftF = box[0], rightF = box[2]),
                BubbleShapePoint(yF = box[3], leftF = box[0], rightF = box[2]),
            )
            listOf(dialogue, classified(raw(text, box[0], box[1], box[2], box[3], shape = shape)))
        }
    }

    @Test
    fun `production chapter - all five garbled watermark readings are detected across corners`() {
        val result = detectCrossPageCornerWatermarks(productionChapter())
        // Každá ze 5 stran má watermark na indexu 1 (za dialogem).
        for (page in listOf(1, 3, 4, 5, 9)) {
            assertTrue(
                "stránka $page: watermark musí být označený (detekováno $result)",
                result[page]?.contains(1) == true,
            )
        }
    }

    @Test
    fun `production chapter - dialogue blocks are never marked`() {
        val result = detectCrossPageCornerWatermarks(productionChapter())
        for ((_, indices) in result) {
            assertTrue("dialog (index 0) nesmí být nikdy označen", !indices.contains(0))
        }
    }

    @Test
    fun `two pages only is below the cluster threshold`() {
        val chapter = pagesOf(
            listOf(classified(raw("長画台", 0.018f, 0.94f, 0.242f, 0.99f))),
            listOf(classified(raw("漫画", 0.0f, 0.942f, 0.186f, 0.991f))),
        )
        assertTrue(detectCrossPageCornerWatermarks(chapter).isEmpty())
    }

    @Test
    fun `positional repetition without text similarity is not enough`() {
        // Bloky na stejném rohu napříč stránkami, ale textově nesouvisející - obsah
        // se nesmí označit jen podle pozice (dialog se na stránkách náhodou ocitne
        // u kraje opakovaně častěji, než by bylo bezpečné).
        val chapter = pagesOf(
            listOf(classified(raw("是啊", 0.01f, 0.94f, 0.2f, 0.99f))),
            listOf(classified(raw("什么", 0.01f, 0.94f, 0.2f, 0.99f))),
            listOf(classified(raw("好的", 0.01f, 0.94f, 0.2f, 0.99f))),
        )
        assertTrue(detectCrossPageCornerWatermarks(chapter).isEmpty())
    }

    @Test
    fun `blocks with a detected shape ARE still candidates - watermark sits on white margin`() {
        // Produkční realita yaoshenji ch.2: 4 ze 5 výskytů watermarku měly detekovaný
        // tvar, protože watermark sedí na bílém okraji stránky, kde flood-fill uniformní
        // pozadí najde. Shape filtr by zabil recall skoro celého watermarku.
        val shape = listOf(
            BubbleShapePoint(yF = 0.93f, leftF = 0.01f, rightF = 0.25f),
            BubbleShapePoint(yF = 0.99f, leftF = 0.01f, rightF = 0.25f),
        )
        val chapter = pagesOf(
            listOf(classified(raw("漫画台", 0.018f, 0.94f, 0.242f, 0.99f, shape = shape))),
            listOf(classified(raw("漫画台", 0.018f, 0.94f, 0.242f, 0.99f, shape = shape))),
            listOf(classified(raw("漫画台", 0.018f, 0.94f, 0.242f, 0.99f, shape = shape))),
        )
        val result = detectCrossPageCornerWatermarks(chapter)
        assertEquals(3, result.size)
    }

    @Test
    fun `blocks not hugging the page edge are not candidates`() {
        // Stejný text, ale boxy NEpřilepené na okraj stránky - obsah uprostřed spodní
        // části stránky (narrační box bez obrysu apod.) se nesmí chytit.
        val chapter = pagesOf(
            listOf(classified(raw("漫画台", 0.2f, 0.94f, 0.4f, 0.99f))),
            listOf(classified(raw("漫画台", 0.2f, 0.94f, 0.4f, 0.99f))),
            listOf(classified(raw("漫画台", 0.2f, 0.94f, 0.4f, 0.99f))),
        )
        assertTrue(detectCrossPageCornerWatermarks(chapter).isEmpty())
    }

    @Test
    fun `blocks above the bottom band are not candidates`() {
        val chapter = pagesOf(
            listOf(classified(raw("漫画台", 0.01f, 0.80f, 0.24f, 0.85f))),
            listOf(classified(raw("漫画台", 0.01f, 0.80f, 0.24f, 0.85f))),
            listOf(classified(raw("漫画台", 0.01f, 0.80f, 0.24f, 0.85f))),
        )
        assertTrue(detectCrossPageCornerWatermarks(chapter).isEmpty())
    }

    @Test
    fun `identical text repeated across pages marks only with edge hugging position`() {
        // Pozitivní kontrola: i čistý (nezkažený) opakovaný watermark se chytne.
        val chapter = pagesOf(
            listOf(classified(raw("MANGAHOST.COM", 0.6f, 0.94f, 0.98f, 0.99f))),
            listOf(classified(raw("MANGAHOST.COM", 0.6f, 0.94f, 0.98f, 0.99f))),
            listOf(classified(raw("MANGAHOST.COM", 0.6f, 0.94f, 0.98f, 0.99f))),
        )
        val result = detectCrossPageCornerWatermarks(chapter)
        assertEquals(3, result.size)
    }

    @Test
    fun `sfx blocks participate in clustering evidence`() {
        // Dva výskyty už byly náhodou skipnuté jako sfx (produkce str.2/5) - přesto
        // jejich text pomáhá shlukovat zbylé neoznačené výskyty.
        val chapter = pagesOf(
            listOf(classified(raw("學最新免费漫画令 ww.ba0ZImh.co", 0.561f, 0.908f, 0.976f, 0.974f), isSfx = true)),
            listOf(classified(raw("長画台", 0.018f, 0.94f, 0.242f, 0.99f))),
            listOf(classified(raw("漫画", 0.0f, 0.942f, 0.186f, 0.991f))),
        )
        val result = detectCrossPageCornerWatermarks(chapter)
        assertTrue("str.4 výskyt musí být označen", result[1]?.contains(0) == true)
        assertTrue("str.10 výskyt musí být označen", result[2]?.contains(0) == true)
    }
}
