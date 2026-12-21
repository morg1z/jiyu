package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Korekční slovník recurring typo-patternů - viz [CzechTypoCorrections].
 * Tvary a evidence z validace v68 (comics str.26-27, 50, 55-56).
 */
class CzechTypoCorrectionsTest {

    @Test
    fun `drizet family corrected in all cases`() {
        assertEquals("držet", CzechTypoCorrections.correct("dřížet"))
        assertEquals("DRŽET", CzechTypoCorrections.correct("DŘÍŽET"))
        assertEquals("Držet", CzechTypoCorrections.correct("Dřížet"))
    }

    @Test
    fun `driren participle corrected - unstable stem from production`() {
        // validační evidence str.55-56: kmen dříř (ne dříž) - GT halucinuje nestabilně
        assertEquals("DRŽEN", CzechTypoCorrections.correct("DŘÍŘEN"))
        assertEquals("držena", CzechTypoCorrections.correct("dřířena"))
        assertEquals("držen", CzechTypoCorrections.correct("dřížen"))
    }

    @Test
    fun `lowec family corrected`() {
        assertEquals("lovec", CzechTypoCorrections.correct("lowec"))
        assertEquals("LOVEC", CzechTypoCorrections.correct("LOWEC"))
        assertEquals("lovců", CzechTypoCorrections.correct("lowců"))
        assertEquals("LOVCŮ", CzechTypoCorrections.correct("LOWCŮ"))
    }

    @Test
    fun `validation sentence shapes`() {
        assertEquals(
            "MUSÍŠ TO DRŽET PEVNĚ",
            CzechTypoCorrections.correct("MUSÍŠ TO DŘÍŽET PEVNĚ"),
        )
        assertEquals(
            "Lovec lovců nepřežije",
            CzechTypoCorrections.correct("Lowec lowců nepřežije"),
        )
    }

    @Test
    fun `legitimate czech text is untouched`() {
        // invariant: koreguje se jen nečeský tvar - validní výstup je identity
        assertEquals("držet", CzechTypoCorrections.correct("držet"))
        assertEquals("držím", CzechTypoCorrections.correct("držím"))
        assertEquals("lovec", CzechTypoCorrections.correct("lovec"))
        val sentence = "Musíš to držet pevně, lovce čeká práce."
        assertEquals(sentence, CzechTypoCorrections.correct(sentence))
    }

    @Test
    fun `driv family is NOT touched`() {
        // kmenová kolize-hygiena: „dřív/dříve" (earlier) je legitimní čeština
        assertEquals("dříve", CzechTypoCorrections.correct("dříve"))
        assertEquals("dřív", CzechTypoCorrections.correct("dřív"))
        assertEquals("PŘIŠEL DŘÍV", CzechTypoCorrections.correct("PŘIŠEL DŘÍV"))
    }

    @Test
    fun `word boundaries respected`() {
        // token uvnitř delšího slova se nekoreguje (hygiena - žádné takové české
        // slovo neexistuje, ale hranice musí platit)
        assertEquals("xdřížetx", CzechTypoCorrections.correct("xdřížetx"))
    }

    @Test
    fun `longest match wins for overlapping stems`() {
        // „dříže" je prefix „dřížen"/„dřížet" - lookahead vynutí delší tvar
        assertEquals("držet", CzechTypoCorrections.correct("dřížet"))
        assertEquals("drže", CzechTypoCorrections.correct("dříže"))
    }

    @Test
    fun `empty and punctuation pass through`() {
        assertEquals("", CzechTypoCorrections.correct(""))
        assertEquals("...", CzechTypoCorrections.correct("..."))
    }
}
