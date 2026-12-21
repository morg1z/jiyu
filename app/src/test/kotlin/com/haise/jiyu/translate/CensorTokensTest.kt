package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Extrakce cenzurovaných tokenů - viz [CensorTokens] pro mechaniku a filtry.
 */
class CensorTokensTest {

    @Test
    fun `letter plus asterisks is extracted`() {
        assertEquals(listOf("B****"), CensorTokens.extract("THAT SLIMY SON OF A B****"))
    }

    @Test
    fun `pure asterisk run is extracted`() {
        assertEquals(listOf("****"), CensorTokens.extract("YOU **** TRAITOR"))
    }

    @Test
    fun `split-letter censorship is extracted`() {
        assertEquals(listOf("F**K"), CensorTokens.extract("WHAT THE F**K"))
    }

    @Test
    fun `distinct tokens in order of first appearance`() {
        assertEquals(
            listOf("S***", "B****"),
            CensorTokens.extract("S*** AND B**** THEN S*** AGAIN"),
        )
    }

    @Test
    fun `single asterisk is not censorship`() {
        // emphasis/footnote/markdown singles - nedotčeno
        assertTrue(CensorTokens.extract("*SLOWLY* SHE SAID").isEmpty())
        assertTrue(CensorTokens.extract("2*3 plus 4*5").isEmpty())
    }

    @Test
    fun `markdown emphasis double asterisk is rejected`() {
        // "**bold**" je obalený normální text - jeho písmena potřebují překlad,
        // substituce by obsah ukradla (viz filtr v CensorTokens).
        assertTrue(CensorTokens.extract("**bold** statement").isEmpty())
    }

    @Test
    fun `asterisk wrapped without letters is still censorship`() {
        // "***" samotné písmena nemá - nic se neukradne a v cenzuře jde o běžný tvar.
        assertEquals(listOf("***"), CensorTokens.extract("SAID *** TWICE"))
    }

    @Test
    fun `normal text yields nothing`() {
        assertTrue(CensorTokens.extract("I WILL PROTECT THIS CITY").isEmpty())
        assertTrue(CensorTokens.extract("").isEmpty())
        // číslice nejsou součást tokenu - zkomolené letteringové O->0 opravuje jiná vrstva
        assertTrue(CensorTokens.extract("CHAPTER 4002").isEmpty())
    }

    @Test
    fun `extractAll unifies across texts`() {
        val tokens = CensorTokens.extractAll(
            listOf("SON OF A B****", "S***", "MORE B****"),
        )
        assertEquals(listOf("B****", "S***"), tokens)
    }

    // --- Integrace s placeholder infrastrukturou (identity záznamy) ---

    @Test
    fun `identity roundtrip through placeholder infrastructure`() {
        val input = "THAT SLIMY SON OF A B****"
        val tokens = CensorTokens.extractAll(listOf(input))
        val entries = MtGlossaryPlaceholders.prepare(tokens.associateWith { it })

        val substituted = MtGlossaryPlaceholders.substitute(input, entries)
        // do MT neodchází žádné hvězdičky - věta pro GT je intaktní angličtina
        assertTrue('*' !in substituted)
        assertTrue(substituted.startsWith("THAT SLIMY SON OF A"))

        // simulace GT výstupu včetně produkčních mutací tokenu (lowercase + mezera)
        val gtOutput = substituted.replace("__G0__", "__g 0__").replace("THAT SLIMY SON OF A", "TEN ŠTÍHLÝ SYN")
        val restored = MtGlossaryPlaceholders.restore(gtOutput, entries)
        assertEquals("TEN ŠTÍHLÝ SYN B****", restored)
    }

    @Test
    fun `longer token wins over nested shorter one`() {
        // "B****" obsahuje "****" jako podslovo - length-descending substituce musí
        // zpracovat delší dřív, jinak by kratší rozbil delší na "B" + placeholder.
        val input = "B**** AND ****"
        val tokens = CensorTokens.extractAll(listOf(input))
        val entries = MtGlossaryPlaceholders.prepare(tokens.associateWith { it })
        val substituted = MtGlossaryPlaceholders.substitute(input, entries)
        assertTrue('*' !in substituted)
        assertTrue("B" !in substituted.replace("AND", "")) // žádný osiřelý zbytek
        val restored = MtGlossaryPlaceholders.restore(substituted, entries)
        assertEquals(input, restored)
    }

    @Test
    fun `censor entries coexist with real glossary entries`() {
        val glossary = mapOf("Pochita" to "Počita") + CensorTokens.extract("A B**** HERO").let { tokens ->
            tokens.associateWith { it }
        }
        val entries = MtGlossaryPlaceholders.prepare(glossary)
        val input = "POCHITA IS A B**** HERO"
        val substituted = MtGlossaryPlaceholders.substitute(input, entries)
        assertTrue('*' !in substituted)
        assertTrue("POCHITA" !in substituted.uppercase().replace("__G", "X"))
        val restored = MtGlossaryPlaceholders.restore(
            substituted.replace("IS A", "JE").replace("HERO", "HRDINA"),
            entries,
        )
        assertEquals("Počita JE B**** HRDINA", restored)
    }
}
