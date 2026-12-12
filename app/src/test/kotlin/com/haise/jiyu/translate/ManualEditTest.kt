package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Testy párování ručních oprav na bubliny po přepočtu překladu.
 *
 * Proč to stojí za testy: ruční oprava je jediná věc na stránce, kterou stroj nevyrobí, takže
 * chyba v párování se buď projeví jako ztráta práce (oprava se nenaparuje), nebo - mnohem hůř -
 * jako přepsání CIZÍ bubliny cizím textem, čehož si nikdo hned nevšimne.
 */
class ManualEditTest {

    private fun block(original: String, translated: String = "strojový") = TranslatedBlock(
        originalText = original,
        translatedText = translated,
        displayText = translated,
        leftF = 0.1f, topF = 0.1f, rightF = 0.4f, bottomF = 0.2f,
    )

    @Test
    fun `an edit is applied to the block with the same original text`() {
        val result = applyManualEditsAware(
            listOf(block("HELLO THERE")),
            listOf(ManualEditMatch(originalText = "HELLO THERE", text = "AHOJ TAM")),
        )
        assertEquals("AHOJ TAM", result.single().translatedText)
        assertEquals("AHOJ TAM", result.single().displayText)
    }

    @Test
    fun `line breaks from OCR do not break the match`() {
        // JADRO PROBLEMU: dvouradkova bublina se pri jednom pruchodu precte jako "AB\nCD",
        // pri dalsim jako "AB CD". O jinou bublinu ale nejde.
        val result = applyManualEditsAware(
            listOf(block("MOUNTAIN BEASTS\nOF ALL THINGS")),
            listOf(ManualEditMatch(originalText = "MOUNTAIN BEASTS OF ALL THINGS", text = "HORSKÁ MONSTRA")),
        )
        assertEquals("HORSKÁ MONSTRA", result.single().translatedText)
    }

    @Test
    fun `an edit with no matching block changes nothing`() {
        // Kdyz OCR precte stranku jinak, oprava se nesmi naparovat na "nejblizsi" bublinu.
        val blocks = listOf(block("HELLO"), block("GOODBYE"))
        val result = applyManualEditsAware(blocks, listOf(ManualEditMatch(originalText = "SOMETHING ELSE", text = "NĚCO JINÉHO")))
        assertEquals(blocks, result)
    }

    @Test
    fun `only the matching block is touched`() {
        val result = applyManualEditsAware(
            listOf(block("HELLO"), block("GOODBYE", "sbohem")),
            listOf(ManualEditMatch(originalText = "HELLO", text = "AHOJ")),
        )
        assertEquals("AHOJ", result[0].translatedText)
        assertEquals("sbohem", result[1].translatedText)
    }

    @Test
    fun `case is part of the identity - two bubbles can differ only in case`() {
        val result = applyManualEditsAware(
            listOf(block("NE."), block("ne.")),
            listOf(ManualEditMatch(originalText = "NE.", text = "NO.")),
        )
        assertEquals("NO.", result[0].translatedText)
        assertEquals("strojový", result[1].translatedText)
    }

    @Test
    fun `an edited block is no longer considered untranslated`() {
        // Neprelozena bublina se vubec nekresli (viz BubbleOverlayLayer) - kdyby priznak zustal,
        // rucni oprava by se ulozila, ale nikdy neobjevila na obrazovce.
        val blocks = listOf(block("???").copy(isUntranslated = true))
        val result = applyManualEditsAware(blocks, listOf(ManualEditMatch(originalText = "???", text = "TADY NĚCO JE")))
        assertEquals(false, result.single().isUntranslated)
    }

    @Test
    fun `no edits means the list comes back untouched`() {
        val blocks = listOf(block("HELLO"))
        assertEquals(blocks, applyManualEditsAware(blocks, emptyList()))
    }

    @Test
    fun `the id keeps chapter and page apart`() {
        assertNotEquals(
            manualEditId("ch1", 0, "Czech", "HELLO"),
            manualEditId("ch1", 1, "Czech", "HELLO"),
        )
        assertNotEquals(
            manualEditId("ch1", 0, "Czech", "HELLO"),
            manualEditId("ch2", 0, "Czech", "HELLO"),
        )
    }

    @Test
    fun `TR-5 - the id keeps target languages apart`() {
        // Ceska oprava bubliny nesmi prepisovat anglicky prepocet te same stranky.
        assertNotEquals(
            manualEditId("ch1", 0, "Czech", "HELLO"),
            manualEditId("ch1", 0, "English", "HELLO"),
        )
    }

    @Test
    fun `the id ignores whitespace differences, same as the matching does`() {
        assertEquals(
            manualEditId("ch1", 0, "Czech", "AB\nCD"),
            manualEditId("ch1", 0, "Czech", "  AB   CD  "),
        )
    }

    // ── applyManualEditsToNovelParagraphsAware (rucni oprava odstavce novely) ──

    @Test
    fun `a novel edit replaces the paragraph at the matching position`() {
        val result = applyManualEditsToNovelParagraphsAware(
            translatedParagraphs = listOf("Ahoj tam.", "Druhý odstavec."),
            originalParagraphs = listOf("Hello there.", "Second paragraph."),
            edits = listOf(ManualEditMatch(originalText = "Hello there.", text = "Nazdar!")),
        )
        assertEquals(listOf("Nazdar!", "Druhý odstavec."), result)
    }

    @Test
    fun `a mismatched paragraph count changes nothing`() {
        // Pipeline mezitim rozdelila text jinak - indexy uz bezpecne nesedi, radsi
        // nic neprepisovat naslepo (stejny princip jako u bublin).
        val translated = listOf("Ahoj tam.", "Druhý odstavec.")
        val result = applyManualEditsToNovelParagraphsAware(
            translatedParagraphs = translated,
            originalParagraphs = listOf("Hello there."),
            edits = listOf(ManualEditMatch(originalText = "Hello there.", text = "Nazdar!")),
        )
        assertEquals(translated, result)
    }

    @Test
    fun `no edits means the novel paragraphs come back untouched`() {
        val translated = listOf("Ahoj tam.")
        assertEquals(translated, applyManualEditsToNovelParagraphsAware(translated, listOf("Hello there."), emptyList()))
    }

    // ── rucni posuny pozice (jednotny aware pruchod, JIYU-06) ──

    @Test
    fun `a position offset is applied to the block with the same original text`() {
        val result = applyManualEditsAware(
            listOf(block("HELLO THERE")),
            listOf(ManualEditMatch(originalText = "HELLO THERE", text = "strojový", offsetXDp = 12f, offsetYDp = -6f)),
        )
        assertEquals(12f, result.single().offsetXDp, 0.001f)
        assertEquals(-6f, result.single().offsetYDp, 0.001f)
    }

    @Test
    fun `only the matching block gets an offset, others stay at zero`() {
        val result = applyManualEditsAware(
            listOf(block("HELLO"), block("GOODBYE")),
            listOf(ManualEditMatch(originalText = "HELLO", text = "strojový", offsetXDp = 10f, offsetYDp = 5f)),
        )
        assertEquals(10f, result[0].offsetXDp, 0.001f)
        assertEquals(5f, result[0].offsetYDp, 0.001f)
        assertEquals(0f, result[1].offsetXDp, 0.001f)
        assertEquals(0f, result[1].offsetYDp, 0.001f)
    }

    @Test
    fun `no offsets means the list comes back untouched`() {
        val blocks = listOf(block("HELLO"))
        assertEquals(blocks, applyManualEditsAware(blocks, emptyList()))
    }

    @Test
    fun `an offset with no matching block changes nothing`() {
        val blocks = listOf(block("HELLO"))
        val result = applyManualEditsAware(blocks, listOf(ManualEditMatch(originalText = "SOMETHING ELSE", text = "x", offsetXDp = 5f, offsetYDp = 5f)))
        assertEquals(blocks, result)
    }

    @Test
    fun `position offsets and text edits are independent - one does not require the other`() {
        // V jednotnem pruchodu nese jeden zaznam text i posun najednou (v produkci je
        // to jedna editace v dialogu) - nezavislost znamena, ze posun lze ulozit i bez
        // zmeny textu (text = strojovy preklad) a naopak.
        val result = applyManualEditsAware(
            listOf(block("HELLO")),
            listOf(ManualEditMatch(originalText = "HELLO", text = "AHOJ", offsetXDp = 8f, offsetYDp = 3f)),
        )
        assertEquals("AHOJ", result.single().translatedText)
        assertEquals(8f, result.single().offsetXDp, 0.001f)
        assertEquals(3f, result.single().offsetYDp, 0.001f)
    }
}
