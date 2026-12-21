package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Viz [normalizeMtInput] - normalizace vstupu pro strojovy preklad.
 */
class MtInputNormalizationTest {

    private val enWords = setOf(
        "pathetic", "kidnapped", "wellknown".filter { false }, // wellknown neni slovo
        "hello", "cat", "no", "what", "wait", "spiderman",
    ).filter { it.isNotEmpty() }.toSet()

    @Test
    fun `stretched letters collapse to single`() {
        assertEquals("PAThETIC".replace("h", "h"), "PAThETIC") // sanity
        assertEquals("patetic".length > 0, true)
        assertEquals("PATHETIC", normalizeMtInput("PAAATHETIC", enWords))
        assertEquals("NO", normalizeMtInput("NOOO", enWords))
        assertEquals("NO", normalizeMtInput("NOOOOOOO", enWords))
    }

    @Test
    fun `legitimate double letters survive`() {
        assertEquals("HELLO", normalizeMtInput("HELLO", enWords))
        assertEquals("BETTER", normalizeMtInput("BETTER", enWords))
    }

    @Test
    fun `stretch collapse inside sentence`() {
        assertEquals(
            "A CAT? PATHETIC.",
            normalizeMtInput("A CAT? PAAATHETIC.", enWords),
        )
    }

    @Test
    fun `hyphenated linebreak artifact joins when joined form is a word`() {
        assertEquals("KIDNAPPED", normalizeMtInput("KID-NAPPED", enWords))
    }

    @Test
    fun `real hyphen survives when joined form is not a word`() {
        // "well-known" -> "wellknown" neni ve slovniku -> pomlcka zustava
        assertEquals("WELL-KNOWN", normalizeMtInput("WELL-KNOWN", enWords))
    }

    @Test
    fun `hyphen inside sentence joins`() {
        assertEquals(
            "HE WAS KIDNAPPED",
            normalizeMtInput("HE WAS KID-NAPPED", enWords),
        )
    }

    @Test
    fun `non-latin text untouched`() {
        assertEquals("これはテスト", normalizeMtInput("これはテスト", enWords))
    }

    @Test
    fun `empty dictionary keeps hyphens`() {
        assertEquals("KID-NAPPED", normalizeMtInput("KID-NAPPED", emptySet()))
    }

    @Test
    fun `mixed case preserved in output casing`() {
        // normalizace nemeni casing - to dela az normalizeCasing v GT klientu
        // spojeni zachova puvodni pismena obou polovin ("Kid"+"Napped") -
        // finalni casing stejne resi normalizeCasing v GT klientu
        val out = normalizeMtInput("Kid-Napped", enWords)
        assertEquals("KidNapped", out)
    }

    @Test
    fun `digit zero in uppercase word becomes letter O`() {
        // Evidence comics OCR (Invincible #144): ML Kit cte comics lettering a zamenuje
        // O za 0 - "D0", "G0", "B0T" pro GT neprelozitelne tokeny.
        assertEquals("DO", normalizeMtInput("D0", enWords))
        assertEquals("GO SAVE THE UNIVERSE", normalizeMtInput("G0 SAVE THE UNIVERSE", enWords))
        assertEquals("BOT", normalizeMtInput("B0T", enWords))
        assertEquals("NOT", normalizeMtInput("N0T", enWords))
        assertEquals("WOW", normalizeMtInput("W0W", enWords))
    }

    @Test
    fun `pure numbers and ordinals survive digit fix`() {
        assertEquals("100", normalizeMtInput("100", enWords))
        assertEquals("10TH", normalizeMtInput("10TH", enWords))
        assertEquals("HE WAS 10 YEARS OLD", normalizeMtInput("HE WAS 10 YEARS OLD", enWords))
    }

    @Test
    fun `digit-heavy tokens survive digit fix`() {
        // T800: 1 pismeno vs 2+ nuly - terminatori zustanou
        assertEquals("T800", normalizeMtInput("T800", enWords))
    }

    @Test
    fun `lowercase tokens are not touched by digit fix`() {
        // konzervativne jen velka pismena (comics lettering) - lowercase mix nechame
        assertEquals("g0", normalizeMtInput("g0", enWords))
    }
    @Test
    fun `edge pipes from border misreads are stripped before translation`() {
        // Zive nalezy: OCR cte tenky tah obrysu bubliny jako '|' nalepeny na okraj textu
        // ('|烈焰妖狐' v manhua, '|FLAMMENDAMONENFUCHS' pak v prekladu), podobne lomitko
        // z obrisku ('T还有她/'). Znak zustane v originale pro flip, ale do prekladace
        // nema co posilat - GT se nad nim zasekava nebo ho kopiruje do vysledku.
        assertEquals("烈焰妖狐", normalizeMtInput("|烈焰妖狐", enWords))
        assertEquals("FLAME FOX", normalizeMtInput("|FLAME FOX", enWords))
        assertEquals("烈焰妖狐", normalizeMtInput("烈焰妖狐|", enWords))
        assertEquals("哇", normalizeMtInput("||哇|", enWords))
        // Lomitko jen na okraji CJK bloku - uvnitr latinkoveho textu ("AND/OR", "1/2") zustava.
        assertEquals("这是哪儿", normalizeMtInput("这是哪儿/", enWords))
        // Zivy nalez (yaoshenji str. 11): OCR cte levy obrys bubliny jako lomitko nalepene
        // NA ZACATEK radku ('/若不是光辉之城破灭') a GT ho kopiruje do prekladu
        // ('/Wenn die Stadt der Herrlichkeit...'). Predni lomitko v CJK kontextu nikdy
        // neni legitimni - stejne jako zadni.
        assertEquals("若不是光辉之城破灭", normalizeMtInput("/若不是光辉之城破灭", enWords))
        assertEquals("AND/OR", normalizeMtInput("AND/OR", enWords))
        assertEquals("1/2", normalizeMtInput("1/2", enWords))
        // Samotna interpunkce bez pismen se nestrinha - neni co prekladat, ale tvar zustane.
        assertEquals("|", normalizeMtInput("|", enWords))
    }

    @Test
    fun `backslash noise inside CJK text is stripped`() {
        // Zivy nalez (yaoshenji str. 7): OCR cte tahy kresby jako zpetna lomitka uvnitr
        // CJK textu ('我居然回! 到了过去 \\!不是梦 吧?') a GT je kopiruje do prekladu
        // ('ZURUCKGEKEHRT \! ES IST KEIN TRAUM'). Zpetne lomitko v bezne CJK mozne
        // vubec neexistuje - v latince ho stripovat nesmime (cesty/regex v systemovych
        // mangach), proto scope jen na texty s han znaky.
        assertEquals("我居然回! 到了过去 !不是梦 吧?", normalizeMtInput("我居然回! 到了过去 \\!不是梦 吧?", enWords))
        assertEquals("这是哪儿", normalizeMtInput("这\\是哪儿", enWords))
        // Latinka zustava netknuta.
        assertEquals("C:\\TEMP", normalizeMtInput("C:\\TEMP", enWords))
    }

}

class MtVerbatimEchoTest {

    @Test
    fun `short cjk echo is verbatim at any length`() {
        // GT na velmi kratke CJK fragmenty obcas odpovi echem - v latinkovem cili nikdy
        // neexistuje legitimni preklad obsahujici hanzi, takze delkovy floor 4 neplati.
        assertTrue(isMtVerbatimEcho("哇", "哇"))
        assertTrue(isMtVerbatimEcho("好厉害", "好厉害"))
        assertTrue(isMtVerbatimEcho("黄金", "黄金"))
    }

    @Test
    fun `cjk input with real translation is not echo`() {
        assertFalse(isMtVerbatimEcho("好厉害", "úžasné"))
        assertFalse(isMtVerbatimEcho("哇", "páni"))
    }

    @Test
    fun `latin echo keeps the length floor - short ok tokens stay legit`() {
        assertFalse(isMtVerbatimEcho("OK", "OK"))
        assertTrue(isMtVerbatimEcho("STOP", "STOP"))
    }

    @Test
    fun `blank or letterless input is never echo`() {
        assertFalse(isMtVerbatimEcho("...", "..."))
        assertFalse(isMtVerbatimEcho("123", "123"))
    }


}
