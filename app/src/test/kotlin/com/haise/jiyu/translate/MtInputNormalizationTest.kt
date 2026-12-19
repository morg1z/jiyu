package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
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
}
