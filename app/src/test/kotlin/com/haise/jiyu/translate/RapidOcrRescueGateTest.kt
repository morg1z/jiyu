package com.haise.jiyu.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM testy rescue gate [shouldAttemptRapidOcrRescue] - produkční díra z auditu
 * yaoshenji ch.2 str.7: ML Kit malou bublinu 杜泽…… přečetl jako `(t.` a gate
 * na cjkRatio výstupu znamenal, že rescue nikdy nezkusil - kruhová závislost
 * na rozbitém výstupu (čím hůř ML Kit selhal, tím méně pravděpodobné rescue).
 */
class RapidOcrRescueGateTest {

    // ── produkční reprodukce ──

    @Test
    fun `production duze case - punctuation garbage output IS rescued`() {
        // Přesné produkční hodnoty: ML Kit box 68x24,9px, výstup "(t." místo 杜泽……
        assertTrue(shouldAttemptRapidOcrRescue(lineWidthPx = 68f, lineHeightPx = 24.9f, text = "(t."))
    }

    // ── cjk výstupy - beze změny oproti původnímu gate ──

    @Test
    fun `cjk-heavy output is rescued as before`() {
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "杜泽"))
    }

    @Test
    fun `mixed cjk output above half is rescued`() {
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "前世杜泽a"))
    }

    // ── latinková diskriminace ──

    @Test
    fun `letter-dense latin output is NOT rescued - real small latin reads fine`() {
        assertFalse(shouldAttemptRapidOcrRescue(60f, 18f, "BOOM"))
        assertFalse(shouldAttemptRapidOcrRescue(60f, 18f, "OK"))
    }

    @Test
    fun `punctuation-heavy garbage IS rescued`() {
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "|.."))
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "..."))
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "(|)"))
    }

    @Test
    fun `blank output over inked line is degenerate - rescued`() {
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "  "))
    }

    // ── geometrie ──

    @Test
    fun `vertical lines are never rescued`() {
        assertFalse(shouldAttemptRapidOcrRescue(15f, 40f, "(t."))
    }

    @Test
    fun `lines at or above size threshold are never rescued`() {
        assertFalse(shouldAttemptRapidOcrRescue(80f, 27f, "(t."))
        assertFalse(shouldAttemptRapidOcrRescue(80f, 30f, "(t."))
    }

    @Test
    fun `lines just below the raised threshold are in scope`() {
        // Hranice 27px (dřív 24) - produkční 杜泽 řádek měl 24,9px a unikal.
        assertTrue(shouldAttemptRapidOcrRescue(80f, 26.9f, "(t."))
    }

    @Test
    fun `degenerate zero height never crashes nor rescues`() {
        assertFalse(shouldAttemptRapidOcrRescue(60f, 0f, "(t."))
        assertFalse(shouldAttemptRapidOcrRescue(60f, -3f, "(t."))
    }

    // ── F3: uniformity-aware hranice pro art-strip text ──
    //
    // Produkční evidence yaoshenji ch.2: bílý/stylizovaný text na art pozadí halucinuje
    // i při glyfech 35-50px (řádky 36-45px) - zdůvodnění capu 27px ("velké glyfy ML Kit
    // čte dobře") platí jen pro UNIFORMNÍ pozadí. Na nonuniformním art pozadí je druhý
    // názor PP-OCRv6 cenný do mnohem větší velikosti; accept-confidence chrání správná
    // čtení, takže cena je jen CPU.

    @Test
    fun `large line on uniform background stays out of scope - mlkit trusted there`() {
        assertFalse(shouldAttemptRapidOcrRescue(200f, 40f, "但是前世杜泽", bgUniform = true))
    }

    @Test
    fun `large cjk line on nonuniform art background IS rescued - production art strip zone`() {
        // produkční art strip řádky: 36-45px na nerovném podkladu
        assertTrue(shouldAttemptRapidOcrRescue(200f, 40f, "但是前世杜泽", bgUniform = false))
    }

    @Test
    fun `nonuniform cap has its own ceiling - huge display lettering stays out`() {
        assertFalse(shouldAttemptRapidOcrRescue(300f, 65f, "但是前世杜泽", bgUniform = false))
    }

    @Test
    fun `inverted-provenance line is rescued even on uniform dark panel`() {
        // bílý text na uniformním tmavém panelu - provenance sama je důkaz rizika,
        // rovnoměrnost pozadí tu ML Kit nezachrání (čte invertované glyfy špatně)
        assertTrue(shouldAttemptRapidOcrRescue(200f, 40f, "但是前世杜泽", bgUniform = true, fromInvertedPass = true))
    }

    @Test
    fun `small lines unchanged regardless of uniformity`() {
        // pod 27px se chování nemění - uniformní i nonuniformní spadá do původního scope
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "杜泽", bgUniform = true))
        assertTrue(shouldAttemptRapidOcrRescue(60f, 18f, "杜泽", bgUniform = false))
    }

    @Test
    fun `large latin on nonuniform background not rescued - cjk gate still applies`() {
        // uniformity-aware cap rozšiřuje jen velikost, ne jazykový/content scope:
        // hustý latinkový výstup zůstává venku (ML Kit latin zvládá)
        assertFalse(shouldAttemptRapidOcrRescue(200f, 40f, "SOMEBODY SAID SOMETHING", bgUniform = false))
    }

    @Test
    fun `large punctuation garbage on nonuniform background IS rescued`() {
        assertTrue(shouldAttemptRapidOcrRescue(200f, 40f, "(t. ..|", bgUniform = false))
    }
}
