package com.haise.jiyu.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testy eskalačního scoreru [VisionOcrEscalation] - čistá funkce, žádný Android.
 * Hranice vychází z měření 2026-12-19: ~15px CJK glyfy ML Kit halucinuje, 20px+ čte čistě.
 */
class VisionOcrEscalationTest {

    // ── Malé CJK glyfy ──────────────────────────────────────────────────────

    @Test
    fun `small CJK glyphs escalate - measured hallucination zone`() {
        // 3 řádky v 45px boxu = 15px/řádek - přesně zkorumpovaná zóna z yaoshenji.
        assertTrue(
            VisionOcrEscalation.shouldEscalate(
                text = "烈焰妖狐属于黄金级",
                blockHeightPx = 45f,
                lineCount = 3,
                isVertical = false,
            ),
        )
    }

    @Test
    fun `large CJK glyphs do not escalate`() {
        // 2 řádky v 60px = 30px/řádek - ML Kit čte skoro bezchybně.
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "烈焰妖狐属于黄金级",
                blockHeightPx = 60f,
                lineCount = 2,
                isVertical = false,
            ),
        )
    }

    @Test
    fun `small latin-only text does not escalate on size`() {
        // Stejná velikost, ale latin - ML Kit jednoduché tvary zvládá líp, eskalace jen na CJK.
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "What did you say?",
                blockHeightPx = 45f,
                lineCount = 3,
                isVertical = false,
            ),
        )
    }

    @Test
    fun `vertical text never escalates on glyph size`() {
        // U svislé sazby je šířka sloupce z boxu neznámá - size trigger je vypnutý.
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "烈焰妖狐",
                blockHeightPx = 30f,
                lineCount = 4,
                isVertical = true,
            ),
        )
    }

    @Test
    fun `blank text never escalates - blank rescue handles it`() {
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "",
                blockHeightPx = 20f,
                lineCount = 1,
                isVertical = false,
            ),
        )
    }

    // ── Zkomolená drama sazba ────────────────────────────────────────────────

    /** Testovací "slovník" - produkce předává en_wordlist_full z assets (76k tvarů). */
    private val testDictionary = setOf("pathetic", "what", "did", "you", "say", "haah")
    private val isKnown: (String) -> Boolean = { it in testDictionary }

    @Test
    fun `scrambled uppercase latin token escalates - ONENMELMING pattern`() {
        // Versálkový token mimo slovník - přesný vzorec z produkční analýzy drama sazby.
        assertTrue(
            VisionOcrEscalation.shouldEscalate(
                text = "ONENMELMING",
                blockHeightPx = 100f,
                lineCount = 1,
                isVertical = false,
                isKnownLatinWord = isKnown,
            ),
        )
    }

    @Test
    fun `uppercase token with trailing digit escalates - AINTOHH2 pattern`() {
        // Číslice ve versálkovém tokeni je sama o sobě podezřelá i bez slovníku.
        assertTrue(
            VisionOcrEscalation.shouldEscalate(
                text = "AINTOHH2",
                blockHeightPx = 100f,
                lineCount = 1,
                isVertical = false,
                isKnownLatinWord = isKnown,
            ),
        )
    }

    @Test
    fun `legitimate uppercase shout does not escalate`() {
        // PATHETIC je slovníkové slovo - caps-lock lettering mangy zůstává v klidu.
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "PATHETIC!",
                blockHeightPx = 100f,
                lineCount = 1,
                isVertical = false,
                isKnownLatinWord = isKnown,
            ),
        )
    }

    @Test
    fun `default no-dictionary mode never escalates on latin text`() {
        // Bez slovníku (výchozí parametr) je textový trigger vypnutý - jen geometrie.
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "ONENMELMING",
                blockHeightPx = 100f,
                lineCount = 1,
                isVertical = false,
            ),
        )
    }

    @Test
    fun `short uppercase tokens do not trigger scrambled rule`() {
        // HAAH je krátké - pod 6 písmen se nehodnotí (SFX zůstávají v klidu).
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "HAAH",
                blockHeightPx = 100f,
                lineCount = 1,
                isVertical = false,
            ),
        )
    }

    // ── cjkRatio / pomocné signály ───────────────────────────────────────────

    @Test
    fun `cjkRatio measures script mix`() {
        assertTrue(VisionOcrEscalation.cjkRatio("烈焰妖狐") == 1f)
        assertTrue(VisionOcrEscalation.cjkRatio("hello") == 0f)
        // Půl na půl - 4 CJK + 4 latin písmena.
        val mixed = VisionOcrEscalation.cjkRatio("烈焰妖狐abcd")
        assertTrue(mixed in 0.49f..0.51f)
    }
}
