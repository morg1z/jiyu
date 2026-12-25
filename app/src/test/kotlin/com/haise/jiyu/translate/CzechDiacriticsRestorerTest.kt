package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Testy restaurace celovětní ztráty diakritiky - logika nad kontrolovanými
 * mini-slovníky + evidence z validace v68 nad produkčním cs_core slovníkem.
 */
class CzechDiacriticsRestorerTest {

    /** Mini-slovník pokrývající testovací věty - unikátní cíle restaurace. */
    private val mini = setOf(
        "práce", "není", "hotová", "musíš", "udělat", "sám", "jde", "jít", "tam",
        // ambiguity fixture: "jeste" se nerestauruje (ještě/jestě obojí v indexu)
        "ještě", "jestě",
    )

    // ---- gate ----

    @Test
    fun `stripped sentence with restorable tokens passes the gate`() {
        assertTrue(CzechDiacriticsRestorer.needsRestoration("PRACE NENI HOTOVA MUSIS TO UDELAT SAM", mini))
    }

    @Test
    fun `correct czech sentence with diacritics fails the gate`() {
        assertFalse(CzechDiacriticsRestorer.needsRestoration("Práce není hotová, musíš to udělat sám.", mini))
    }

    @Test
    fun `short interjections never pass the gate`() {
        assertFalse(CzechDiacriticsRestorer.needsRestoration("JO", mini))
        assertFalse(CzechDiacriticsRestorer.needsRestoration("NE JDE TO", mini))
    }

    @Test
    fun `foreign ascii text without czech hits fails the gate`() {
        // Anglická věta - zadny token nema unikatni ceskou restauraci.
        assertFalse(CzechDiacriticsRestorer.needsRestoration("WE ARE THE CHAMPIONS OF THE WORLD", mini))
    }

    @Test
    fun `ascii czech without anything restorable fails the gate`() {
        // Validni ASCII ceska slova bez diakritickych protejšku - neni co restaurovat.
        assertFalse(CzechDiacriticsRestorer.needsRestoration("TAM TO PROSTE BYLO A HOTOTO TAK", mini))
    }

    @Test
    fun `single restorable token is not enough for the gate`() {
        // Jen "prace" je restaurovatelne - bariera dvou tokenů.
        assertFalse(CzechDiacriticsRestorer.needsRestoration("TAKOVA PRACE ZA TO NESTALA VUBEC NIC", mini))
    }

    // ---- restore ----

    @Test
    fun `restore fixes unambiguous tokens and mirrors all-caps`() {
        val out = CzechDiacriticsRestorer.restore("PRACE NENI HOTOVA MUSIS TO UDELAT SAM", mini)
        assertEquals("PRÁCE NENÍ HOTOVÁ MUSÍŠ TO UDĚLAT SÁM", out)
    }

    @Test
    fun `restore mirrors lowercase and title case`() {
        assertEquals("práce", CzechDiacriticsRestorer.restore("prace", mini))
        assertEquals("Práce", CzechDiacriticsRestorer.restore("Prace", mini))
    }

    @Test
    fun `ambiguous tokens stay stripped`() {
        // jeste -> ještě/jestě (oba ve slovníku) = zadna restaurace, vyznam se nehada.
        assertEquals("jeste", CzechDiacriticsRestorer.restore("jeste", mini))
    }

    @Test
    fun `tokens already carrying diacritics or unknown pass through untouched`() {
        assertEquals("přesně tak", CzechDiacriticsRestorer.restore("přesně tak", mini))
        assertEquals("xyzqw", CzechDiacriticsRestorer.restore("xyzqw", mini))
    }

    @Test
    fun `punctuation and spacing are preserved exactly`() {
        val out = CzechDiacriticsRestorer.restore("PRACE, NENI HOTOVA!", mini)
        assertEquals("PRÁCE, NENÍ HOTOVÁ!", out)
    }

    @Test
    fun `restore is idempotent`() {
        val once = CzechDiacriticsRestorer.restore("PRACE NENI HOTOVA MUSIS TO UDELAT SAM", mini)
        assertFalse(CzechDiacriticsRestorer.needsRestoration(once, mini))
        assertEquals(once, CzechDiacriticsRestorer.restore(once, mini))
    }

    @Test
    fun `noise candidates with non-czech accents are excluded from the index`() {
        // "mùžu" je korpusový šum (grave čeština nezná) - nesmí se stát cílem
        // restaurace ani vytvářet ambiguitu. "muzu" pak mapuje unikátně na "můžu".
        val noisy = setOf("můžu", "mùžu")
        val idx = CzechDiacriticsRestorer.buildReverseIndex(noisy)
        assertEquals("můžu", idx["muzu"])
    }

    // ---- produkční slovník: evidence z validace v68 ----

    private fun loadCore(): Set<String> {
        val candidates = listOf(
            File("src/main/assets/cs_core_words.txt"),
            File("app/src/main/assets/cs_core_words.txt"),
            File("../app/src/main/assets/cs_core_words.txt"),
        )
        val file = candidates.firstOrNull { it.exists() } ?: error("cs_core_words.txt nenalezen")
        return file.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    @Test
    fun `validation evidence restores with the production dictionary`() {
        val core = loadCore()
        // comics str.46: celovětní strip - PRACE za práce, ZAMESTNANCE za zaměstnance.
        assertTrue(CzechDiacriticsRestorer.needsRestoration("PRACE ZAMESTNANCE NENI HOTOVA MUSIS TO UDELAT SAM", core))
        val out = CzechDiacriticsRestorer.restore("PRACE ZAMESTNANCE", core)
        assertTrue("práce se restaurovalo: $out", out.contains("PRÁCE"))
        assertTrue("zaměstnance se restaurovalo: $out", out.contains("ZAMĚSTNANCE"))
    }

    @Test
    fun `production gate does not fire on ordinary correct czech`() {
        val core = loadCore()
        assertFalse(CzechDiacriticsRestorer.needsRestoration(
            "Práce zaměstnance není hotová, musíš to udělat sám. Přišel jsem pozdě, ale jsem tady.", core))
    }

    // ---- OCR-10: platná slova bez diakritiky se nesmí přepisovat ----

    @Test
    fun `common words that are valid without diacritics are never rewritten`() {
        val core = loadCore()
        val valid = "je za na moc co tak nic podle pokud akci titulu a i o u s z si ti mi"
        assertEquals(valid, CzechDiacriticsRestorer.restore(valid, core))
    }

    @Test
    fun `stripped sentences keep function words and still repair the unambiguous ones`() {
        val core = loadCore()
        val cases = mapOf(
            "TOHLE JE PRESNE TO, CO JSEM CHTEL!" to listOf("JE", "CO"),
            "MOC DOBRE VIS, ZE TO NENI PRAVDA" to listOf("MOC", "NENÍ"),
            "MUSIME ZA NIM JIT HNED TED" to listOf("ZA", "MUSÍME", "JÍT"),
        )
        for ((stripped, expected) in cases) {
            val words = CzechDiacriticsRestorer.restore(stripped, core).split(Regex("[^\\p{L}]+"))
            for (word in expected) assertTrue("$word chybí v $words", word in words)
        }
    }

    @Test
    fun `correct czech that happens to have no diacritics is left alone`() {
        val core = loadCore()
        for (text in listOf("Vyber akci pro tuto oblast obrazovky", "Vyber kategorii pro widget")) {
            assertEquals(text, CzechDiacriticsRestorer.restore(text, core))
        }
    }

    @Test
    fun `ascii form wins unless the accented form is far more frequent`() {
        // Pořadí = četnost. "dat" je 2. a "dát" 1. - blízko, nehádá se.
        assertTrue("dat" !in CzechDiacriticsRestorer.buildReverseIndex(linkedSetOf("dát", "dat")))
        // "není" 1., "neni" až daleko v ocásku - internetový tvar bez diakritiky.
        val tail = linkedSetOf("není") + (1..60).map { "slovo" + "a".repeat(it) } + "neni"
        assertEquals("není", CzechDiacriticsRestorer.buildReverseIndex(tail)["neni"])
    }
}
