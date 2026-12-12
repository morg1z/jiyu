package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testy JIYU-06 - geometry/ordinal-aware parovani rucnich oprav. Akceptacni
 * kriterium: dve stejne repliky na strance a edit pouze jedne, vcetne novel;
 * migrace starych editu nesmi potichu priradit nejednoznacnou opravu jinam.
 */
class ManualEditAwareTest {

    private fun block(
        text: String,
        trans: String = "stroj-$text",
        cx: Float = 0.5f,
        cy: Float = 0.5f,
    ) = TranslatedBlock(
        originalText = text,
        translatedText = trans,
        displayText = trans,
        leftF = cx - 0.05f, rightF = cx + 0.05f,
        topF = cy - 0.05f, bottomF = cy + 0.05f,
    )

    // ── Manga bubliny ────────────────────────────────────────────────────────

    @Test
    fun `edit of one duplicate bubble does not touch the other`() {
        // AKCEPTACNI TEST JIYU-06: dve stejne repliky "Hah" na strance, edit jen te horni.
        val blocks = listOf(
            block("Hah", cx = 0.5f, cy = 0.2f),
            block("Hah", cx = 0.5f, cy = 0.8f),
        )
        val edits = listOf(
            ManualEditMatch(originalText = "Hah", text = "Ha!", centerX = 0.5f, centerY = 0.2f),
        )
        val result = applyManualEditsAware(blocks, edits)
        assertEquals("Ha!", result[0].translatedText)
        assertEquals("stroj-Hah", result[1].translatedText)
    }

    @Test
    fun `two duplicates can be edited independently`() {
        val blocks = listOf(
            block("Hah", cx = 0.3f, cy = 0.2f),
            block("Hah", cx = 0.7f, cy = 0.8f),
        )
        val edits = listOf(
            ManualEditMatch(originalText = "Hah", text = "horni", centerX = 0.3f, centerY = 0.2f),
            ManualEditMatch(originalText = "Hah", text = "spodni", centerX = 0.7f, centerY = 0.8f),
        )
        val result = applyManualEditsAware(blocks, edits)
        assertEquals("horni", result[0].translatedText)
        assertEquals("spodni", result[1].translatedText)
    }

    @Test
    fun `position match tolerates OCR drift within threshold`() {
        // OCR po aktualizaci pipeline vrati box posunuty o par procent - edit se ma
        // stale naparovat (geometrie je robustni identita, na rozdil od indexu).
        val blocks = listOf(
            block("Hah", cx = 0.5f, cy = 0.24f),  // drift 0.04 od ulozene 0.2
            block("Hah", cx = 0.5f, cy = 0.8f),
        )
        val edits = listOf(
            ManualEditMatch(originalText = "Hah", text = "Ha!", centerX = 0.5f, centerY = 0.2f),
        )
        val result = applyManualEditsAware(blocks, edits)
        assertEquals("Ha!", result[0].translatedText)
        assertEquals("stroj-Hah", result[1].translatedText)
    }

    @Test
    fun `position match picks the nearer duplicate`() {
        val blocks = listOf(
            block("Hah", cx = 0.5f, cy = 0.25f),
            block("Hah", cx = 0.5f, cy = 0.75f),
        )
        // ulozena pozice bliz spodni bubliny
        val edits = listOf(
            ManualEditMatch(originalText = "Hah", text = "spodni!", centerX = 0.5f, centerY = 0.7f),
        )
        val result = applyManualEditsAware(blocks, edits)
        assertEquals("stroj-Hah", result[0].translatedText)
        assertEquals("spodni!", result[1].translatedText)
    }

    @Test
    fun `positioned edit beyond threshold stays dormant`() {
        // Bubble se po prepocu presunul jinam (nebo zmizel a jiny leží blizko, ale mimo
        // okruh) - radsi nic neprepsat nez slepit opravu na cizi bublinu.
        val blocks = listOf(block("Hah", cx = 0.5f, cy = 0.9f))
        val edits = listOf(
            ManualEditMatch(originalText = "Hah", text = "Ha!", centerX = 0.5f, centerY = 0.1f),
        )
        val result = applyManualEditsAware(blocks, edits)
        assertEquals("stroj-Hah", result[0].translatedText)
    }

    @Test
    fun `legacy edit without position applies when text is unique on page`() {
        val blocks = listOf(
            block("Unikatni replika", cx = 0.5f, cy = 0.3f),
            block("Hah", cx = 0.5f, cy = 0.7f),
        )
        val edits = listOf(ManualEditMatch(originalText = "Unikatni replika", text = "opraveno"))
        val result = applyManualEditsAware(blocks, edits)
        assertEquals("opraveno", result[0].translatedText)
        assertEquals("stroj-Hah", result[1].translatedText)
    }

    @Test
    fun `legacy edit without position stays dormant on duplicates`() {
        // MIGRACNI BEZPECI JIYU-06: stary zaznam z doby pred geometrii u duplicitniho
        // textu nemuze vedet, kterou bublinu uzivatel myslel - nesmi se priradit naslepo.
        val blocks = listOf(
            block("Hah", cx = 0.5f, cy = 0.2f),
            block("Hah", cx = 0.5f, cy = 0.8f),
        )
        val edits = listOf(ManualEditMatch(originalText = "Hah", text = "stara oprava"))
        val result = applyManualEditsAware(blocks, edits)
        assertTrue(result.all { it.translatedText == "stroj-Hah" })
    }

    @Test
    fun `one edit never rewrites two blocks`() {
        // I kdyby edit (treba po driftu) byl v okruhu dvou bloku - prirazeni je 1:1.
        val blocks = listOf(
            block("Hah", cx = 0.5f, cy = 0.30f),
            block("Hah", cx = 0.5f, cy = 0.36f),
        )
        val edits = listOf(
            ManualEditMatch(originalText = "Hah", text = "Ha!", centerX = 0.5f, centerY = 0.3f),
        )
        val result = applyManualEditsAware(blocks, edits)
        assertEquals(1, result.count { it.translatedText == "Ha!" })
    }

    @Test
    fun `manual position offsets follow the same geometry matching`() {
        val blocks = listOf(
            block("Hah", cx = 0.5f, cy = 0.2f),
            block("Hah", cx = 0.5f, cy = 0.8f),
        )
        val edits = listOf(
            ManualEditMatch(originalText = "Hah", text = "Ha!", centerX = 0.5f, centerY = 0.8f, offsetXDp = 12f, offsetYDp = -4f),
        )
        val result = applyManualEditsAware(blocks, edits)
        assertEquals(0f, result[0].offsetXDp)
        assertEquals(12f, result[1].offsetXDp)
        assertEquals(-4f, result[1].offsetYDp)
    }

    // ── Novely ───────────────────────────────────────────────────────────────

    @Test
    fun `novel duplicate paragraphs edit only the ordinal occurrence`() {
        val originals = listOf("Uvod", "...", "Prostred", "...", "Konec")
        val translated = listOf("t-Uvod", "t-...", "t-Prostred", "t-...", "t-Konec")
        // edit druheho vyskytu "..." (ordinal 1)
        val edits = listOf(
            ManualEditMatch(originalText = "...", text = "mlceni!", occurrenceOrdinal = 1),
        )
        val result = applyManualEditsToNovelParagraphsAware(translated, originals, edits)
        assertEquals("t-...", result[1])
        assertEquals("mlceni!", result[3])
    }

    @Test
    fun `novel legacy edit applies to unique paragraph only`() {
        val originals = listOf("Uvod", "...", "Konec")
        val translated = listOf("t-Uvod", "t-...", "t-Konec")
        val edits = listOf(ManualEditMatch(originalText = "Uvod", text = "opraveny uvod"))
        val result = applyManualEditsToNovelParagraphsAware(translated, originals, edits)
        assertEquals("opraveny uvod", result[0])
    }

    @Test
    fun `novel legacy edit stays dormant on duplicate paragraphs`() {
        val originals = listOf("Uvod", "...", "...")
        val translated = listOf("t-Uvod", "t-...", "t-...")
        val edits = listOf(ManualEditMatch(originalText = "...", text = "stara oprava"))
        val result = applyManualEditsToNovelParagraphsAware(translated, originals, edits)
        assertEquals(translated, result)
    }

    @Test
    fun `novel paragraph count mismatch changes nothing`() {
        // Pipeline mezitim rozdelila text jinak - indexy neodpovidaji, radsi nic.
        val originals = listOf("A", "B")
        val translated = listOf("t-A")
        val edits = listOf(ManualEditMatch(originalText = "A", text = "x", occurrenceOrdinal = 0))
        assertEquals(translated, applyManualEditsToNovelParagraphsAware(translated, originals, edits))
    }

    @Test
    fun `occurrenceOrdinalOf counts same-text predecessors`() {
        val paragraphs = listOf("a", "x", "x", "b", "x")
        assertEquals(0, occurrenceOrdinalOf(paragraphs, 1))
        assertEquals(1, occurrenceOrdinalOf(paragraphs, 2))
        assertEquals(2, occurrenceOrdinalOf(paragraphs, 4))
        assertEquals(0, occurrenceOrdinalOf(paragraphs, 0))
        assertEquals(-1, occurrenceOrdinalOf(paragraphs, 99))
    }

    @Test
    fun `novel edits of two duplicate paragraphs both apply regardless of edit order`() {
        // Regrese: ordinal je absolutni pozice v dokumentu, ne index mezi neobsazenymi -
        // pokud by se ordinal-1 zpracoval pred ordinal-2, filtrovani obsazenych by ordinal-2
        // nikam nenaparovalo (vysledek zavisly na poradi radku z DB = flaky chyba v produkci).
        val original = listOf("A", "A", "A")
        val translated = listOf("ta", "tb", "tc")
        val editsForward = listOf(
            ManualEditMatch(originalText = "A", text = "první", occurrenceOrdinal = 1),
            ManualEditMatch(originalText = "A", text = "druhá", occurrenceOrdinal = 2),
        )
        val editsReversed = editsForward.reversed()
        for (edits in listOf(editsForward, editsReversed)) {
            val result = applyManualEditsToNovelParagraphsAware(translated, original, edits)
            assertEquals(listOf("ta", "první", "druhá"), result)
        }
    }
}
