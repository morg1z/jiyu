package com.haise.jiyu.ui.theme

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JIYU-122: validace struktury a parsovani jmena SAF-importovanych fontu.
 * Fixtures jsou skutecne bundlovane fonty z res/font - test tak overuje parser
 * proti realite, ne proti syntetickym bajtum.
 */
class ImportedFontStoreTest {

    private fun loadFixture(name: String): ByteArray {
        // testy se spousti z app/ moduloveho adresare - res/font je soucasti repa
        val candidates = listOf(
            "src/main/res/font/$name",
            "../app/src/main/res/font/$name",
        )
        for (path in candidates) {
            val f = File(path)
            if (f.exists()) return f.readBytes()
        }
        error("fixture $name nenalezen")
    }

    // ── Validace struktury ──────────────────────────────────────────────────

    @Test
    fun `bundled ttf fonts pass validation`() {
        for (fixture in listOf("inter_variable.ttf", "doto_variable.ttf", "manrope_variable.ttf", "atkinson_regular.ttf")) {
            val result = ImportedFontStore.validateFontStructure(loadFixture(fixture))
            assertNull("$fixture ma projit validaci: $result", result)
        }
    }

    @Test
    fun `html page renamed to ttf is rejected`() {
        val html = "<html><head><title>404</title></head><body>not a font</body></html>".toByteArray()
        assertNotNull(ImportedFontStore.validateFontStructure(html))
    }

    @Test
    fun `random garbage is rejected`() {
        assertNotNull(ImportedFontStore.validateFontStructure(ByteArray(500) { it.toByte() }))
    }

    @Test
    fun `empty and tiny files are rejected`() {
        assertNotNull(ImportedFontStore.validateFontStructure(ByteArray(0)))
        assertNotNull(ImportedFontStore.validateFontStructure(ByteArray(8)))
    }

    @Test
    fun `truncated real font is rejected`() {
        val real = loadFixture("inter_variable.ttf")
        // magie zustane, ale tabulky presahuji konec souboru
        assertNotNull(ImportedFontStore.validateFontStructure(real.copyOf(200)))
    }

    @Test
    fun `ttc collection is rejected with clear message`() {
        // synteticka ttcf hlavicka
        val bytes = ByteArray(64).also { arr ->
            arr[0] = 't'.code.toByte(); arr[1] = 't'.code.toByte()
            arr[2] = 'c'.code.toByte(); arr[3] = 'f'.code.toByte()
        }
        val result = ImportedFontStore.validateFontStructure(bytes)
        assertNotNull(result)
        assertTrue(result!!.contains("ttc") || result.contains("kolekce"))
    }

    // ── Parsovani family jmena ──────────────────────────────────────────────

    @Test
    fun `family name parsed from real fonts`() {
        val expectations = mapOf(
            "inter_variable.ttf" to "Inter",
            "doto_variable.ttf" to "Doto",
            "manrope_variable.ttf" to "Manrope",
        )
        for ((fixture, expectedSubstring) in expectations) {
            val name = ImportedFontStore.parseFontFamilyName(loadFixture(fixture))
            assertNotNull("$fixture ma dat family jmeno", name)
            assertTrue(
                "$fixture: jmeno '$name' ma obsahovat '$expectedSubstring'",
                name!!.contains(expectedSubstring, ignoreCase = true),
            )
        }
    }

    @Test
    fun `family name is null for invalid font`() {
        assertNull(ImportedFontStore.parseFontFamilyName(ByteArray(500) { it.toByte() }))
    }

    // ── Metadata round-trip ─────────────────────────────────────────────────

    @Test
    fun `metadata serialization round-trip`() {
        val list = listOf(
            ImportedFontMeta("abc123", "Můj font žž", "imported_abc123.ttf", 12345L),
            ImportedFontMeta("def456", "Other", "imported_def456.ttf", 678L),
        )
        val parsed = ImportedFontStore.parseMetadata(ImportedFontStore.serializeMetadata(list))
        assertEquals(list, parsed)
    }

    @Test
    fun `corrupt metadata json yields empty list`() {
        assertEquals(emptyList<ImportedFontMeta>(), ImportedFontStore.parseMetadata("{not json"))
        assertEquals(emptyList<ImportedFontMeta>(), ImportedFontStore.parseMetadata(""))
    }

    @Test
    fun `imported key format`() {
        assertEquals("imported:abc123", ImportedFontMeta("abc123", "X", "imported_abc123.ttf", 1L).key)
    }
}
