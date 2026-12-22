package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Zamyká dávkovací logiku překladu (E4 coverage gap - novela). Chunkování je
 * kvalitně-kritické: špatně posekaná dávka = useknutá LLM odpověď v půlce JSON
 * (audit Vagabond ch.1), rozseknutá věta = zničený kontext překladu, a chybné
 * continuation flagy = odstavce se poskládají špatnými oddělovači (mezera vs newline).
 * Pure funkce bez Androidu - JVM testy.
 */
class TranslationChunkingTest {

    private fun bubble(text: String): ClassifiedBubble = ClassifiedBubble(
        raw = RawTextBlock(text = text, leftF = 0f, topF = 0f, rightF = 0.1f, bottomF = 0.1f),
        sizeTag = SizeTag.MEDIUM,
        bubbleType = BubbleType.SPEECH,
        isSfx = false,
        lineCount = 1,
    )

    // ── chunkPages ──────────────────────────────────────────────────────────

    @Test
    fun `chunkPages keeps every page atomic - never splits one page across chunks`() {
        // jedna strana sama o sobe presahujici oba limity musi zustat v jednom chunku
        val huge = (1..TranslateRepository.CHAPTER_CHUNK_BUBBLE_LIMIT + 5).map { bubble("x".repeat(50)) }
        val chunks = chunkPages(listOf(0), mapOf(0 to huge))
        assertEquals(1, chunks.size)
        assertEquals(listOf(0), chunks[0])
    }

    @Test
    fun `chunkPages starts a new chunk when the char limit would overflow`() {
        val len = TranslateRepository.CHAPTER_CHUNK_CHAR_LIMIT
        // dve stranky, kazda 60% limitu - zvlast se vejdou, spolu ne
        val pageBubbles = listOf(bubble("a".repeat((len * 0.6).toInt())))
        val chunks = chunkPages(listOf(0, 1), mapOf(0 to pageBubbles, 1 to pageBubbles))
        assertEquals(2, chunks.size)
    }

    @Test
    fun `chunkPages starts a new chunk when the bubble count limit would overflow`() {
        val limit = TranslateRepository.CHAPTER_CHUNK_BUBBLE_LIMIT
        // stranky s malo znaky ale hodně bublinami - SFX-heavy pripad z auditu
        val pageBubbles = (1..limit / 2 + 1).map { bubble("HUF") }
        val chunks = chunkPages(listOf(0, 1), mapOf(0 to pageBubbles, 1 to pageBubbles))
        assertEquals(2, chunks.size)
    }

    @Test
    fun `chunkPages packs small pages together up to the limit`() {
        val small = listOf(bubble("krátký text"))
        val chunks = chunkPages(listOf(0, 1, 2), mapOf(0 to small, 1 to small, 2 to small))
        assertEquals(1, chunks.size)
        assertEquals(listOf(0, 1, 2), chunks[0])
    }

    @Test
    fun `chunkPages preserves page order across the whole chunking`() {
        val medium = listOf(bubble("a".repeat(TranslateRepository.CHAPTER_CHUNK_CHAR_LIMIT / 2)))
        val pages = (0..5).toList()
        val chunks = chunkPages(pages, pages.associateWith { medium })
        assertEquals(pages, chunks.flatten())
    }

    // ── toTranslationUnits ─────────────────────────────────────────────────

    @Test
    fun `short paragraph stays a single non-continuation unit`() {
        val units = toTranslationUnits(listOf("Krátký odstavec."))
        assertEquals(1, units.size)
        assertFalse(units[0].isContinuation)
    }

    @Test
    fun `oversized paragraph splits into continuation units`() {
        val limit = TranslateRepository.NOVEL_CHUNK_CHAR_LIMIT
        // odstavec delsi nez limit slozeny z vet - musi se rozsekat
        val sentence = "Tohle je rozummá věta plná obsahu. "
        val long = sentence.repeat(limit / sentence.length + 2)
        val units = toTranslationUnits(listOf(long))
        assertTrue("predimenzovany odstavec se musi rozsekat", units.size > 1)
        assertFalse("prvni unit zahajuje odstavec", units[0].isContinuation)
        assertTrue("dalsi unity jsou continuation", units.drop(1).all { it.isContinuation })
    }

    @Test
    fun `each paragraph starts a fresh non-continuation unit`() {
        val units = toTranslationUnits(listOf("První odstavec.", "Druhý odstavec."))
        assertEquals(2, units.size)
        assertTrue(units.none { it.isContinuation })
    }

    // ── splitAtSentenceBoundaries ──────────────────────────────────────────

    @Test
    fun `sentences are never cut in the middle`() {
        val text = "První celá věta! Druhá celá věta? Třetí celá věta."
        val pieces = splitAtSentenceBoundaries(text, limit = 40)
        assertTrue(pieces.size > 1)
        // kazdy kus konci koncem vety (nebo je to posledni kus)
        pieces.dropLast(1).forEach { piece ->
            assertTrue("kus '$piece' konci vetsinou interpunkci", piece.trimEnd().let { it.endsWith(".") || it.endsWith("!") || it.endsWith("?") })
        }
        // zadne slovo neni rozriznute: spojeni kusu musi dat zpet vsechna slova
        val rejoined = pieces.joinToString(" ")
        assertEquals(text.split(" ").toSet(), rejoined.split(" ").filter { it.isNotBlank() }.toSet())
    }

    @Test
    fun `a single oversized sentence without punctuation stays whole rather than cut mid-sentence`() {
        val monster = "slovo".repeat(200) // zadna interpunkce, pres jakykoliv limit
        val pieces = splitAtSentenceBoundaries(monster, limit = 50)
        assertEquals(1, pieces.size)
        assertEquals(monster, pieces[0])
    }

    @Test
    fun `pieces pack greedily under the limit`() {
        val text = "Aaa bbb. Ccc ddd. Eee fff."
        val pieces = splitAtSentenceBoundaries(text, limit = 22)
        // vsechny kusy az na pripadny single-sentence overflow musi byt pod limit
        pieces.forEach { piece ->
            assertTrue("kus '$piece' (${piece.length}) <= 22", piece.length <= 22)
        }
    }

    // ── chunkUnits ─────────────────────────────────────────────────────────

    @Test
    fun `chunkUnits keeps continuation units with their paragraph start when they fit`() {
        // rozseknuty odstavec nesmi byt roztrhan do ruznych chunku, kdyz se vejde -
        // jinak by model prekladal casti odstavce bez kontextu (dokumentovany invariant:
        // odstavce se nedeli NAPRÍČ dávkami, vyjimka jen predimenzovany samotny)
        val limit = TranslateRepository.NOVEL_CHUNK_CHAR_LIMIT
        val pieceLen = (limit * 0.4).toInt()
        val units = listOf(
            TranslationUnit("a".repeat(pieceLen), isContinuation = false),
            TranslationUnit("b".repeat(pieceLen), isContinuation = true),
        )
        val chunks = chunkUnits(units)
        assertEquals(1, chunks.size)
    }

    @Test
    fun `chunkUnits overflow boundary does not lose any unit`() {
        val limit = TranslateRepository.NOVEL_CHUNK_CHAR_LIMIT
        val units = (1..10).map { TranslationUnit("x".repeat(limit / 3), isContinuation = false) }
        val chunks = chunkUnits(units)
        assertEquals(units.size, chunks.flatten().size)
        // zadny chunk neprekrokuje limit souctem (krom atomickeho prekroceni jednoho unitu)
        chunks.forEach { chunk ->
            if (chunk.size > 1) {
                assertTrue(chunk.sumOf { it.text.length } <= limit)
            }
        }
    }
}
