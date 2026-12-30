package com.haise.jiyu.util

import com.haise.jiyu.source.SManga
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nahlášený bug: tituly evidované různými zdroji s drobně jiným přepisem (diakritika)
 * nebo v původním písmu (CJK) se přes [normalizeMangaTitle] nikdy nespárovaly.
 */
class MangaTitleUtilsTest {

    @Test
    fun `diacritics are stripped so accented and plain spellings match`() {
        assertEquals(normalizeMangaTitle("cafe"), normalizeMangaTitle("café"))
        assertEquals(normalizeMangaTitle("Pokemon"), normalizeMangaTitle("Pokémon"))
    }

    @Test
    fun `CJK characters survive normalization instead of being stripped`() {
        val japanese = normalizeMangaTitle("ソロレベリング")
        assertEquals("ソロレベリング", japanese)
        val chinese = normalizeMangaTitle("我独自升级")
        assertEquals("我独自升级", chinese)
        val korean = normalizeMangaTitle("나 혼자만 레벨업")
        assertNotEquals("", korean)
    }

    @Test
    fun `two different CJK titles still normalize to different strings`() {
        assertNotEquals(normalizeMangaTitle("我独自升级"), normalizeMangaTitle("ソロレベリング"))
    }

    @Test
    fun `case, punctuation and extra whitespace are still normalized as before`() {
        assertEquals("solo leveling", normalizeMangaTitle("  Solo   Leveling!! "))
        assertEquals(normalizeMangaTitle("Solo Leveling"), normalizeMangaTitle("SOLO LEVELING"))
    }

    @Test
    fun `cyrillic titles are preserved as before`() {
        assertEquals(normalizeMangaTitle("соло левелинг"), normalizeMangaTitle("Соло Левелинг"))
    }

    @Test
    fun `titleMatchesQuery accepts real hits and rejects fallback listing noise`() {
        // Skutecne shody prochazeji
        org.junit.Assert.assertTrue(titleMatchesQuery("Absolute Batman", "batman"))
        org.junit.Assert.assertTrue(titleMatchesQuery("It's Symbie", "symbie"))
        org.junit.Assert.assertTrue(titleMatchesQuery("Batman", "absolute batman"))
        // Fallback vypisy zdroju, co query ignoruji, se zahodi
        org.junit.Assert.assertFalse(titleMatchesQuery("IDW Sonic The Hedgehog", "symbie"))
        org.junit.Assert.assertFalse(titleMatchesQuery("The Flash Issue 37", "batman"))
        org.junit.Assert.assertFalse(titleMatchesQuery("For Laughing Out Loud 14", "absolute batman"))
    }

    @Test
    fun `titleMatchesQuery does not over-filter edge cases`() {
        // Dotaz ze samych kratkych slov nefiltruje nic
        org.junit.Assert.assertTrue(titleMatchesQuery("Anything", "x y"))
        // Prazdny dotaz projde vsechno
        org.junit.Assert.assertTrue(titleMatchesQuery("Anything", "  "))
        // Prazdny nazev je vzdy sum
        org.junit.Assert.assertFalse(titleMatchesQuery("", "batman"))
        // Jednotokenovy fuzzy hit - token dotazu je podretezec nazvu
        org.junit.Assert.assertTrue(titleMatchesQuery("Solo Leveling: Ragnarok", "solo"))
    }

    @Test
    fun `titleMatchesQuery requires a majority of tokens for multi-token queries`() {
        // AGG-1: jeden sdileny token ("ragnarok", "the", "god") nesmi propustit nesouvisly
        // titul z fallback listingu zdroje, ktery dotaz ignoruje.
        org.junit.Assert.assertFalse(titleMatchesQuery("Ragnarok Online", "solo leveling ragnarok"))
        org.junit.Assert.assertFalse(titleMatchesQuery("Leveling Up Alone", "solo leveling ragnarok"))
        org.junit.Assert.assertFalse(titleMatchesQuery("The God Chronicles", "god of war ragnarok"))
        // Vetsina tokenu trefena - porad projde (titul se shoduje jen castecne).
        org.junit.Assert.assertTrue(titleMatchesQuery("Solo Ragnarok Story", "solo leveling ragnarok"))
        // Dvoutokenovy dotaz se chova jako driv - jeden hit staci (50 % = any).
        org.junit.Assert.assertTrue(titleMatchesQuery("Batman Beyond", "absolute batman"))
        // Kontainment obema smery porad projde.
        org.junit.Assert.assertTrue(titleMatchesQuery("Solo Leveling", "solo leveling ragnarok"))
    }

    @Test
    fun `isExplicitAdultEntry catches bracketed markers and adult genres without false positives`() {
        fun entry(title: String, genres: List<String> = emptyList()) =
            SManga(sourceId = "s", url = "u", title = title, coverUrl = null, genres = genres)

        assertTrue(isExplicitAdultEntry(entry("[18] Secret Novel")))
        assertTrue(isExplicitAdultEntry(entry("Secret Novel (18+)")))
        assertTrue(isExplicitAdultEntry(entry("Secret Novel [R-18]")))
        assertTrue(isExplicitAdultEntry(entry("Normal Title", genres = listOf("Fantasy", "Smut"))))
        assertTrue(isExplicitAdultEntry(entry("Normal Title", genres = listOf("Hentai"))))

        assertFalse(isExplicitAdultEntry(entry("18 Years Old Hero")))
        assertFalse(isExplicitAdultEntry(entry("Chapter 18 Chronicles")))
        assertFalse(isExplicitAdultEntry(entry("Nine Star Hegemon Body Art", genres = listOf("Action", "Xianxia"))))
    }

    @Test
    fun `stripMediaFormatSuffixes removes format tags but keeps release years`() {
        assertEquals(
            "Reincarnation Of The Strongest Sword God",
            stripMediaFormatSuffixes("Reincarnation Of The Strongest Sword God (Web Novel)"),
        )
        assertEquals("Solo Leveling", stripMediaFormatSuffixes("Solo Leveling [LN] (Completed)"))
        assertEquals("Batman (2016)", stripMediaFormatSuffixes("Batman (2016)"))
        assertEquals("(Web Novel)", stripMediaFormatSuffixes("(Web Novel)"))
    }
}
