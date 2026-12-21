package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MtGlossaryPlaceholders] - sdílená substituce/obnova glosářových pojmů pro MT lanes.
 * Testovací dvojice jsou převzaté z produkční validace v68 (U1): POPOCHITA/BOCHITĚ,
 * DEDENJI, TRAUMEREI→"traumatizující", LIGHT BEARER→"lehký bobr". Všechny vznikly tak,
 * že case-sensitive substituce nikdy nevstřelila pro all-caps lettering.
 */
class MtGlossaryPlaceholdersTest {

    private fun entriesOf(vararg pairs: Pair<String, String>) =
        MtGlossaryPlaceholders.prepare(pairs.toMap())

    // --- substitute: core bug (case-insensitive shoda) ---

    @Test
    fun `all-caps bubble is substituted despite mixed-case glossary term`() {
        val entries = entriesOf("Pochita" to "Pochita")
        assertEquals(
            "__G0__, LET'S GO!",
            MtGlossaryPlaceholders.substitute("POCHITA, LET'S GO!", entries),
        )
    }

    @Test
    fun `lowercase input after normalizeCasing is substituted`() {
        // normalizeCasing lowercasuje all-caps vstup PŘED substitucí - glosářový pojem
        // v normálním casingu musí chytit i lowercase podobu.
        val entries = entriesOf("Pochita" to "Pochita")
        assertEquals(
            "__G0__, let's go!",
            MtGlossaryPlaceholders.substitute("pochita, let's go!", entries),
        )
    }

    @Test
    fun `validation pair TRAUMEREI is protected in all-caps bubble`() {
        val entries = entriesOf("Traumerei" to "Traumerei")
        val substituted = MtGlossaryPlaceholders.substitute("TRAUMEREI IS CALLING FOR YOU", entries)
        assertTrue(substituted.contains("__G0__"))
        assertFalse(substituted.contains("TRAUMEREI"))
    }

    @Test
    fun `validation pair LIGHT BEARER multi-word is protected`() {
        val entries = entriesOf("Light Bearer" to "Nosič světla")
        val substituted = MtGlossaryPlaceholders.substitute("THE LIGHT BEARER HAS AWAKENED", entries)
        assertEquals("THE __G0__ HAS AWAKENED", substituted)
    }

    @Test
    fun `longest-first ordering protects longer term before its prefix`() {
        // Kdyby se nahrazovalo "Denji" dřív, delší "Denji the Chainsaw Man" by se nikdy
        // nechytlo jako celek a zůstala by zkomolenina token+suffix.
        val entries = entriesOf("Denji" to "Denji", "Denji the Chainsaw Man" to "Denji, motorvý muž")
        val substituted = MtGlossaryPlaceholders.substitute("DENJI THE CHAINSAW MAN IS HERE", entries)
        // delší pojem má index 0 (sortedByDescending length)
        assertEquals("__G0__ IS HERE", substituted)
    }

    @Test
    fun `CJK term substitution is unaffected by case handling`() {
        val entries = entriesOf("聂离" to "Nie Li")
        assertEquals(
            "主角__G0__登场",
            MtGlossaryPlaceholders.substitute("主角聂离登场", entries),
        )
    }

    @Test
    fun `empty glossary is identity`() {
        assertEquals("POCHITA!", MtGlossaryPlaceholders.substitute("POCHITA!", emptyList()))
    }

    // --- restore: tolerance na MT mutace tokenu ---

    @Test
    fun `canonical token restores to target`() {
        val entries = entriesOf("Pochita" to "Pochita")
        assertEquals(
            "Pochita, pojďme!",
            MtGlossaryPlaceholders.restore("__G0__, pojďme!", entries),
        )
    }

    @Test
    fun `case-mangled token restores`() {
        // Produkčně pozorovaná mutace: MT engine lowercasuje token.
        val entries = entriesOf("Pochita" to "Pochita")
        assertEquals(
            "Pochita, pojďme!",
            MtGlossaryPlaceholders.restore("__g0__, pojďme!", entries),
        )
    }

    @Test
    fun `space-mangled token restores`() {
        // Produkčně pozorovaná mutace: MT vloží mezeru do tokenu.
        val entries = entriesOf("Pochita" to "Pochita")
        assertEquals(
            "Pochita, pojďme!",
            MtGlossaryPlaceholders.restore("__G 0__, pojďme!", entries),
        )
        assertEquals(
            "Pochita, pojďme!",
            MtGlossaryPlaceholders.restore("__ G0 __, pojďme!", entries),
        )
    }

    @Test
    fun `token with out-of-range index is left untouched`() {
        val entries = entriesOf("Pochita" to "Pochita")
        assertEquals(
            "něco __G7__ něco",
            MtGlossaryPlaceholders.restore("něco __G7__ něco", entries),
        )
    }

    @Test
    fun `natural text without tokens is untouched`() {
        val entries = entriesOf("Pochita" to "Pochita")
        val natural = "G0 je označení a podtržítko_je_běžné"
        assertEquals(natural, MtGlossaryPlaceholders.restore(natural, entries))
    }

    // --- end-to-end simulace obou lanes ---

    @Test
    fun `end-to-end all-caps manga bubble survives pipeline with exact term`() {
        // Simulace GT lane: all-caps vstup → normalizeCasing → substitute → (GT) → restore.
        val entries = entriesOf("Pochita" to "Pochita")
        val input = "POCHITA, LET'S GO!"
        val lowercased = input.lowercase() // co udělá normalizeCasing
        val prepared = MtGlossaryPlaceholders.substitute(lowercased, entries)
        // substituce vkládá kanonický tvar tokenu bez ohledu na case vstupu
        assertEquals("__G0__, let's go!", prepared)
        // simulovaná GT odpověď: přeložená věta, token přežil
        val fakeGtOutput = "__G0__, pojďme!"
        val restored = MtGlossaryPlaceholders.restore(fakeGtOutput, entries)
        assertEquals("Pochita, pojďme!", restored)
    }

    @Test
    fun `multiple occurrences in one bubble all substituted`() {
        val entries = entriesOf("Pochita" to "Pochita")
        val substituted = MtGlossaryPlaceholders.substitute("POCHITA! POCHITA, COME HERE!", entries)
        assertEquals("__G0__! __G0__, COME HERE!", substituted)
    }
}
