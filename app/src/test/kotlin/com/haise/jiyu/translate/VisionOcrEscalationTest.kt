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

    // ── F3: bílý/stylizovaný text na art pozadí (inverted-pass provenance) ──
    //
    // Produkční evidence yaoshenji ch.2: bílý text na tmavých dramatických panelech
    // (str.7 oba prostřední panely) ML Kit zhalucinuje i při glyfech 35-50px - kalibrace
    // "20px+ čte bezchybně" platí jen pro uniformní bubliny, ne pro art pozadí. Bloky
    // z invertovaného průchodu jsou white-on-dark Z KONSTRUKCE, takže eskalujeme do
    // mnohem větší velikosti glyfů.

    @Test
    fun `inverted-pass CJK block at moderate glyph size escalates - production pg6 case`() {
        // Produkce yaoshenji ch.2 str.7: 6 řádků v 301px = 50px pitch, výstup
        // "国不海) 但是前世杜泽非常 物…之カ成 师。" - přitom uniformní kalibrace
        // by na 50px nikdy neeskalovala.
        assertTrue(
            VisionOcrEscalation.shouldEscalate(
                text = "但是前世杜泽非常有意族的詩",
                blockHeightPx = 301f,
                lineCount = 6,
                isVertical = false,
                fromInvertedPass = true,
            ),
        )
    }

    @Test
    fun `same block without inverted provenance does NOT escalate - uniform calibration unchanged`() {
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "但是前世杜泽非常有意族的詩",
                blockHeightPx = 301f,
                lineCount = 6,
                isVertical = false,
                fromInvertedPass = false,
            ),
        )
    }

    @Test
    fun `inverted-pass huge display glyphs do not escalate - cap protects large clean reads`() {
        // 2 řádky v 130px = 65px pitch - nad zdokumentovaným produkčním maximem 50px.
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "但是前世杜泽",
                blockHeightPx = 130f,
                lineCount = 2,
                isVertical = false,
                fromInvertedPass = true,
            ),
        )
    }

    @Test
    fun `inverted-pass latin text does not escalate on cjk rule`() {
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "SOMEONE IS THERE",
                blockHeightPx = 100f,
                lineCount = 3,
                isVertical = false,
                fromInvertedPass = true,
            ),
        )
    }

    // ── F3: kana v nejaponském textu = důkaz halucinace ──
    //
    // Produkce yaoshenji ch.2 str.7: "赋凭借一己之カ成 师。" - katakana カ uprostřed
    // čínské věty. Legitimní čínština/korejština kanu NIKDY neobsahuje; pro japonštinu
    // je kana+kanji normální, takže tam trigger nesmí stát.

    @Test
    fun `kana inside chinese text escalates - production pg6 katakana case`() {
        assertTrue(
            VisionOcrEscalation.shouldEscalate(
                text = "赋凭借一己之カ成师",
                blockHeightPx = 200f,
                lineCount = 4,
                isVertical = false,
                kanaExpected = false,
            ),
        )
    }

    @Test
    fun `kana in japanese text does NOT escalate - kana is legitimate there`() {
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "これはペンです",
                blockHeightPx = 200f,
                lineCount = 4,
                isVertical = false,
                kanaExpected = true,
            ),
        )
    }

    @Test
    fun `pure chinese without kana does not escalate on kana rule`() {
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "接下来的这两年时间你们都是我的学生",
                blockHeightPx = 200f,
                lineCount = 4,
                isVertical = false,
                kanaExpected = false,
            ),
        )
    }
}
