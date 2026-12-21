package com.haise.jiyu.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Čistý JVM test detektoru hustých "seznamových" stránek ([isDenseTextPage]) -
 * audit Vagabondu: TOC stránka vyprodukovala ~10+ drobných OCR bloků bez bublin,
 * model na nich vyrobil gibberish a šedé patche překryly původní sazbu. Stránka
 * se má poznat a přeskočit, ne překládat.
 */
class PageDensityGuardTest {

    private fun bubble(
        text: String,
        leftF: Float,
        topF: Float,
        rightF: Float,
        bottomF: Float,
        isSfx: Boolean = false,
        shape: List<BubbleShapePoint>? = null,
    ) = ClassifiedBubble(
        raw = RawTextBlock(text = text, leftF = leftF, topF = topF, rightF = rightF, bottomF = bottomF, shape = shape),
        sizeTag = SizeTag.MEDIUM,
        bubbleType = if (isSfx) BubbleType.SFX else BubbleType.SPEECH,
        isSfx = isSfx,
        lineCount = 1,
    )

    @Test
    fun `a page-wide grid of many short list items is dense`() {
        // TOC: 12 krátkých položek posetých přes celou stránku, žádný nalezený tvar.
        val items = (0..11).map { i ->
            bubble(
                "Chapter ${i + 1}",
                leftF = 0.1f + (i % 3) * 0.3f,
                topF = 0.05f + (i / 3) * 0.2f,
                rightF = 0.35f + (i % 3) * 0.3f,
                bottomF = 0.07f + (i / 3) * 0.2f,
            )
        }
        assertTrue(isDenseTextPage(items))
    }

    @Test
    fun `a normal dialogue page is never dense`() {
        val blocks = listOf(
            bubble("WE'RE STILL ALIVE.", .1f, .1f, .5f, .2f),
            bubble("AND WE INTEND TO KEEP IT THAT WAY.", .1f, .3f, .6f, .4f),
            bubble("RIGHT.", .55f, .5f, .8f, .56f),
        )
        assertFalse(isDenseTextPage(blocks))
    }

    @Test
    fun `many blocks with long sentences are not a list`() {
        // 10 bloků, ale každý je dlouhá věta - medián délky přes práh -> není seznam
        // (a zároveň nejsou "drobné" - výška 6 % stránky).
        val items = (0..9).map { i ->
            bubble(
                "A FAIRLY LONG SENTENCE ABOUT THE WAR OF THE ROSES NUMBER $i.",
                leftF = 0.05f, topF = i * 0.09f, rightF = 0.9f, bottomF = i * 0.09f + 0.06f,
            )
        }
        assertFalse(isDenseTextPage(items))
    }

    @Test
    fun `shaped bubbles rule out a list page`() {
        // Mnoho krátkých bloků, ale třetina má nalezený obrys bubliny -> dialog, ne seznam.
        val shape = listOf(BubbleShapePoint(0.5f, 0.1f, 0.4f))
        val items = (0..11).map { i ->
            bubble(
                "HI $i",
                leftF = 0.1f + (i % 3) * 0.3f,
                topF = 0.05f + (i / 3) * 0.2f,
                rightF = 0.3f + (i % 3) * 0.3f,
                bottomF = 0.07f + (i / 3) * 0.2f,
                shape = if (i < 4) shape else null,
            )
        }
        assertFalse(isDenseTextPage(items))
    }

    @Test
    fun `a tight cluster of short text is not a page-wide list`() {
        // 10 krátkých bloků natěsno pohromadě (malé rozpětí) -> ne seznam pokrývající stránku.
        val items = (0..9).map { i ->
            bubble("NO $i", leftF = 0.4f, topF = 0.4f + i * 0.01f, rightF = 0.55f, bottomF = 0.41f + i * 0.01f)
        }
        assertFalse(isDenseTextPage(items))
    }

    @Test
    fun `sfx and letter-less blocks do not count toward density`() {
        // 4 obsahové krátké + 6 SFX - jen 4 obsahové, pod minimem -> false.
        val items = (0..3).map { i -> bubble("HI $i", .1f, i * 0.2f, .3f, i * 0.2f + 0.02f) } +
            (0..5).map { i -> bubble("BOOM", .5f, i * 0.15f, .6f, i * 0.15f + 0.02f, isSfx = true) }
        assertFalse(isDenseTextPage(items))
    }
}

/**
 * Viz [isOversizedTextDump] - per-block pojistka proti obřím sloučeninám drobného textu
 * (credits/letters stránky comicsu). Evidence: comichubfree Invincible #144 - sloučenina
 * 27 řádků pokrývající 35 % stránky dostala masku přes půl stránky a překlad byl guláš
 * jmen ("RAROBERT KIRK MAN... SPISOVATEL TUŽKA"). Legitimní dialog v celém záznamu
 * nepřesáhl 2,4 % plochy, zatímco všechny destruktivní bloby měly 9 %+ a 13+ řádků.
 */
class OversizedTextDumpTest {

    private fun block(
        text: String,
        leftF: Float,
        topF: Float,
        rightF: Float,
        bottomF: Float,
        lineCount: Int,
    ) = ClassifiedBubble(
        raw = RawTextBlock(text = text, leftF = leftF, topF = topF, rightF = rightF, bottomF = bottomF, lineCount = lineCount),
        sizeTag = SizeTag.MEDIUM,
        bubbleType = BubbleType.NARRATION,
        isSfx = false,
        lineCount = lineCount,
    )

    @Test
    fun `credits merger covering third of page with 27 lines is a text dump`() {
        // Invincible #144 s001 - skutečná geometrie z diagnostiky.
        val credits = block("ROBERT KIRKMAN RYAN OTTLEY ... PENCILER INKER", .2f, .2f, .77f, .81f, lineCount = 27)
        assertTrue(isOversizedTextDump(credits))
    }

    @Test
    fun `letters column blob is a text dump`() {
        // Invincible #144 s049 - fan mail sloupec, 54 řádků, 36 % stránky.
        val letters = block("And there you have it, the end of INVINCIBLE...", .3f, .1f, .75f, .91f, lineCount = 54)
        assertTrue(isOversizedTextDump(letters))
        // nejmenší destruktivní v evidenci: 13 řádků, 9,2 % plochy
        val small = block("people on to your awesome book.", .3f, .1f, .74f, .31f, lineCount = 13)
        assertTrue(isOversizedTextDump(small))
    }

    @Test
    fun `normal dialogue bubble is never a text dump`() {
        // největší legitimní v evidenci: 15 řádků ale jen 2,4 % plochy (chain-merge ballonů)
        val chained = block("I'M SO EXCITED! ONCE I'VE COMPLETED", .1f, .1f, .28f, .23f, lineCount = 15)
        assertFalse(isOversizedTextDump(chained))
        // běžná bublina
        val normal = block("WE'RE STILL ALIVE.", .1f, .1f, .5f, .2f, lineCount = 3)
        assertFalse(isOversizedTextDump(normal))
    }

    @Test
    fun `big splash shout with few lines is not a text dump`() {
        // velká křiková bublina přes splash stránku - plocha velká, ale řádky málo
        // (velké písmo) - tohle se překládat má.
        val shout = block("I'LL NEVER FORGIVE YOU!", .1f, .3f, .9f, .5f, lineCount = 4)
        assertFalse(isOversizedTextDump(shout))
    }

    @Test
    fun `manga recap block stays translatable`() {
        // rekapitulace na titulní stránce kapitoly - půlstránkový box, ale ~8 řádků
        val recap = block("Příběh dosud: hrdina se vydal na cestu...", .25f, .1f, .75f, .45f, lineCount = 8)
        assertFalse(isOversizedTextDump(recap))
    }
}
