package com.haise.jiyu.ui.browse

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JIYU-64: radio-semantika pickeru u zdroju bez multi-select podpory - UI nesmi
 * slibovat kombinaci rozmeru, kterou backend s `genres.firstOrNull()` tiše zahodi.
 */
class CycleTagSelectionTest {

    // genres kind=null, tags kind="tag" - dva rozmery
    private fun dim(id: String): String? = when {
        id.startsWith("g") -> null
        else -> "tag"
    }

    @Test
    fun `multi-select zdroj - vybirani stejneho rozmeru se pridava`() {
        val (sel, _) = cycleTagSelection(setOf("g1"), emptySet(), "g2", ::dim, canExclude = false, multiSelect = true)
        assertEquals(setOf("g1", "g2"), sel)
    }

    @Test
    fun `single-select zdroj - nova polozka stejneho rozmeru nahradi predchozi`() {
        val (sel, _) = cycleTagSelection(setOf("g1"), emptySet(), "g2", ::dim, canExclude = false, multiSelect = false)
        assertEquals("g1 musi byt vyradena - zdroj aplikuje jen prvni polozku", setOf("g2"), sel)
    }

    @Test
    fun `single-select zdroj - polozka jineho rozmeru se nahrazovani netyka`() {
        // zanr + tag jsou ruzne rozmery - kombinace napric rozmery je legitimni (AND na serveru)
        val (sel, _) = cycleTagSelection(setOf("g1"), emptySet(), "t1", ::dim, canExclude = false, multiSelect = false)
        assertEquals(setOf("g1", "t1"), sel)
    }

    @Test
    fun `single-select zdroj - opetovny klik na aktivni polozku ji zrusi`() {
        val (sel, _) = cycleTagSelection(setOf("g1"), emptySet(), "g1", ::dim, canExclude = false, multiSelect = false)
        assertEquals(emptySet<String>(), sel)
    }

    @Test
    fun `exclude zdroj - 3-stavovy cyklus zahrnout vyloucit off`() {
        var sel = emptySet<String>()
        var exc = emptySet<String>()
        val r1 = cycleTagSelection(sel, exc, "g1", ::dim, canExclude = true, multiSelect = true)
        sel = r1.first; exc = r1.second
        assertEquals(setOf("g1"), sel); assertEquals(emptySet<String>(), exc)
        val r2 = cycleTagSelection(sel, exc, "g1", ::dim, canExclude = true, multiSelect = true)
        sel = r2.first; exc = r2.second
        assertEquals(emptySet<String>(), sel); assertEquals(setOf("g1"), exc)
        val r3 = cycleTagSelection(sel, exc, "g1", ::dim, canExclude = true, multiSelect = true)
        assertEquals(emptySet<String>(), r3.first); assertEquals(emptySet<String>(), r3.second)
    }

    @Test
    fun `exclude zdroj - multi vybirani se pridava bez nahrazovani`() {
        val (sel, _) = cycleTagSelection(setOf("g1"), emptySet(), "g2", ::dim, canExclude = true, multiSelect = true)
        assertEquals(setOf("g1", "g2"), sel)
    }
}
