package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Test

/** Testy stripu script-rezidua a kolapsu repetencí - evidence validace v68 (A1.6b). */
class CzechOutputSanitizerTest {

    // ---- stripScriptResidue ----

    @Test
    fun `trailing CJK residue is stripped and punctuation cleaned`() {
        // evidence M7b: „TOTO JE SMLOUVA だは"
        assertEquals("TOTO JE SMLOUVA", CzechOutputSanitizer.stripScriptResidue("TOTO JE SMLOUVA だは"))
    }

    @Test
    fun `leading residue is stripped`() {
        // evidence M7b: „なハデしち JAKÝ ÚHLEDNÝ…"
        assertEquals("JAKÝ ÚHLEDNÝ…", CzechOutputSanitizer.stripScriptResidue("なハデしち JAKÝ ÚHLEDNÝ…"))
    }

    @Test
    fun `middle residue collapses to single space`() {
        assertEquals("TO JE SMLOUVA", CzechOutputSanitizer.stripScriptResidue("TO JE だは SMLOUVA"))
    }

    @Test
    fun `hangul and katakana are stripped too`() {
        assertEquals("SMLOUVA", CzechOutputSanitizer.stripScriptResidue("SMLOUVA 가나다"))
        assertEquals("SMLOUVA", CzechOutputSanitizer.stripScriptResidue("SMLOUVA カタカナ"))
    }

    @Test
    fun `pure CJK output is left untouched for upstream echo detection`() {
        assertEquals("だはです", CzechOutputSanitizer.stripScriptResidue("だはです"))
    }

    @Test
    fun `text without residue is identity`() {
        assertEquals("PRÁCE NENÍ HOTOVA", CzechOutputSanitizer.stripScriptResidue("PRÁCE NENÍ HOTOVA"))
    }

    // ---- collapseRepetitions ----

    @Test
    fun `evidence doublet collapses - ZAMESTNANCE ZAMESTNANCE`() {
        // evidence C8
        assertEquals("ZAMĚSTNANCE", CzechOutputSanitizer.collapseRepetitions("ZAMĚSTNANCE ZAMĚSTNANCE"))
    }

    @Test
    fun `ellipsis-separated long token repeat collapses`() {
        // evidence N3: „vychutnával…vychutnával"
        assertEquals("vychutnával", CzechOutputSanitizer.collapseRepetitions("vychutnával…vychutnával"))
    }

    @Test
    fun `spaced rhetorical anadiplosis across ellipsis is preserved`() {
        // audit OCR-17: legitimni retoricke zopakovani s mezerou za vypustkou nesmi zmizet
        val sentence = "Byl to zázrak… zázrak přírody, jaký se vidí jednou za sto let."
        assertEquals(sentence, CzechOutputSanitizer.collapseRepetitions(sentence))
    }

    @Test
    fun `triple run collapses to single instance`() {
        assertEquals("ZAMĚSTNANCE", CzechOutputSanitizer.collapseRepetitions("ZAMĚSTNANCE ZAMĚSTNANCE ZAMĚSTNANCE"))
    }

    @Test
    fun `short interjections never collapse`() {
        assertEquals("no no no", CzechOutputSanitizer.collapseRepetitions("no no no"))
        assertEquals("ha ha ha", CzechOutputSanitizer.collapseRepetitions("ha ha ha"))
    }

    @Test
    fun `ngram repeat collapses`() {
        assertEquals(
            "JE TO ZAMĚSTNANCE PRACOVNÍKA FIRMY",
            CzechOutputSanitizer.collapseRepetitions("JE TO ZAMĚSTNANCE PRACOVNÍKA ZAMĚSTNANCE PRACOVNÍKA FIRMY"),
        )
    }

    @Test
    fun `case insensitive comparison keeps first instance`() {
        assertEquals("Zaměstnance", CzechOutputSanitizer.collapseRepetitions("Zaměstnance ZAMĚSTNANCE"))
    }

    @Test
    fun `repeat inside larger word does not collapse`() {
        // lookbehind: capture nesmi zacit uprostred slova - „VZAMĚSTNANCE XZAMĚSTNANCE"
        // nejsou stejne tokeny a mid-word zacatek je zakazany, zadny kolaps.
        assertEquals("VZAMĚSTNANCE XZAMĚSTNANCE", CzechOutputSanitizer.collapseRepetitions("VZAMĚSTNANCE XZAMĚSTNANCE"))
    }

    @Test
    fun `legitimate text is untouched`() {
        assertEquals("PRÁCE NENÍ HOTOVA MUSÍŠ TO UDĚLAT", CzechOutputSanitizer.collapseRepetitions("PRÁCE NENÍ HOTOVA MUSÍŠ TO UDĚLAT"))
    }

    @Test
    fun `non-adjacent repetition is untouched`() {
        // opakování přes větu je legitimní jev - kolaps je jen adjacent
        assertEquals(
            "ZAMĚSTNANCE PŘIŠEL A ZAMĚSTNANCE ODŠEL",
            CzechOutputSanitizer.collapseRepetitions("ZAMĚSTNANCE PŘIŠEL A ZAMĚSTNANCE ODŠEL"),
        )
    }
}
