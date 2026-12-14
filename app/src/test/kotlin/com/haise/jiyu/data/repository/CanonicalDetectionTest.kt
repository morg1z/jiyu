package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.entity.MangaEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JIYU-33: vice-signálová detekce aliasů. Čistá logika bez DB.
 */
class CanonicalDetectionTest {

    private fun manga(
        id: String,
        title: String,
        author: String? = null,
        year: Int? = null,
        contentType: String = "MANGA",
        malId: Int? = null,
        kitsuId: String? = null,
        mangaUpdatesId: Long? = null,
        alternateTitles: String = "",
    ) = MangaEntity(
        id = id, sourceId = "src-$id", url = "https://x/$id", title = title,
        coverUrl = null, description = null, status = null,
        author = author, year = year, contentType = contentType,
        malId = malId, kitsuId = kitsuId, mangaUpdatesId = mangaUpdatesId,
        alternateTitles = alternateTitles,
    )

    private fun altsJson(vararg titles: String) = titles.joinToString("\", \"", prefix = "[\"", postfix = "\"]")

    @Test
    fun `hard link sdilene MAL id grupuje CERTAIN`() {
        val a = manga("a", "One Piece", malId = 13)
        val b = manga("b", "ONE PIECE", malId = 13)
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertEquals(1, groups.size)
        assertEquals(CanonicalDetection.Confidence.CERTAIN, groups[0].confidence)
        assertTrue(groups[0].evidence.any { "MAL" in it })
    }

    @Test
    fun `stejny nazev a autor grupuje LIKELY`() {
        val a = manga("a", "Solo Leveling", author = "Chugong")
        val b = manga("b", "Solo Leveling", author = "Chugong")
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertEquals(1, groups.size)
        assertEquals(CanonicalDetection.Confidence.LIKELY, groups[0].confidence)
    }

    @Test
    fun `stejny nazev bez autora grupuje LIKELY`() {
        val a = manga("a", "Berserk")
        val b = manga("b", "Berserk")
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertEquals(1, groups.size)
        assertEquals(CanonicalDetection.Confidence.LIKELY, groups[0].confidence)
    }

    @Test
    fun `stejnojmenna dila ruznych autoru bez dalsiho signalu se negrupuji`() {
        // creator-splitting: dva "Demon Devourer" ruznych autoru nejsou duplicit
        val a = manga("a", "Demon Devourer", author = "Autor A")
        val b = manga("b", "Demon Devourer", author = "Autor B")
        assertTrue(CanonicalDetection.detectGroups(listOf(a, b)).isEmpty())
    }

    @Test
    fun `alt crosslink s creator konfliktem grupuje UNCERTAIN`() {
        // silny signal (alt nazev) grupuje, ale konflikt tvurce degraduje confidence
        val a = manga("a", "Oshi no Ko", author = "Akasaka")
        val b = manga("b", "My Star", author = "NekdoJiny", alternateTitles = altsJson("Oshi no Ko"))
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertEquals(1, groups.size)
        assertEquals(CanonicalDetection.Confidence.UNCERTAIN, groups[0].confidence)
        assertTrue(groups[0].evidence.any { "tvůrci" in it })
    }

    @Test
    fun `rok vzdaleny o 3plus degraduje na UNCERTAIN s remake poznamkou`() {
        val a = manga("a", "Hunter x Hunter", author = "Togashi", year = 1998)
        val b = manga("b", "Hunter x Hunter", author = "Togashi", year = 2011)
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertEquals(1, groups.size)
        assertEquals(CanonicalDetection.Confidence.UNCERTAIN, groups[0].confidence)
        assertTrue(groups[0].evidence.any { "remake" in it })
    }

    @Test
    fun `novelova adaptace se negrupuje s mangou`() {
        val a = manga("a", "Solo Leveling", contentType = "MANGA")
        val b = manga("b", "Solo Leveling", contentType = "NOVEL")
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertTrue(groups.isEmpty())
    }

    @Test
    fun `alt title crosslink grupuje`() {
        val a = manga("a", "Oshi no Ko")
        val b = manga("b", "My Star", alternateTitles = altsJson("Oshi no Ko", "Their Idol's Children"))
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertEquals(1, groups.size)
        assertTrue(groups[0].evidence.any { "alternativním názvem" in it })
    }

    @Test
    fun `substring containment nikdy negrupuje - spin off neni duplicit`() {
        val a = manga("a", "Solo Leveling")
        val b = manga("b", "Solo Leveling: Ragnarok")
        assertTrue(CanonicalDetection.detectGroups(listOf(a, b)).isEmpty())
    }

    @Test
    fun `bez signalu zadne grupy`() {
        val a = manga("a", "Naruto")
        val b = manga("b", "Bleach")
        val c = manga("c", "One Piece")
        assertTrue(CanonicalDetection.detectGroups(listOf(a, b, c)).isEmpty())
    }

    @Test
    fun `tranzitivni grupovani pres ruzne signaly`() {
        val a = manga("a", "Attack on Titan", malId = 100)
        val b = manga("b", "Attack on Titan", malId = 100)
        val c = manga("c", "Shingeki no Kyojin", alternateTitles = altsJson("Attack on Titan"))
        // a-b pres MAL, a-c pres alt crosslink => jedna grupa 3
        val groups = CanonicalDetection.detectGroups(listOf(a, b, c))
        assertEquals(1, groups.size)
        assertEquals(3, groups[0].members.size)
    }

    @Test
    fun `diakritika a case v nazvu se normalizuje`() {
        val a = manga("a", "Réquiem of the Rose King")
        val b = manga("b", "Requiem of the Rose King")
        assertEquals(1, CanonicalDetection.detectGroups(listOf(a, b)).size)
    }

    @Test
    fun `hard link prebiji creator konflikt - grupuje UNCERTAIN`() {
        // spatne prepsana metadata autora jsou castejsi nez kolize; MAL id je silnejsi
        val a = manga("a", "One Piece", author = "Oda", malId = 13)
        val b = manga("b", "One Piece", author = "OdaE", malId = 13)
        val groups = CanonicalDetection.detectGroups(listOf(a, b))
        assertEquals(1, groups.size)
        assertEquals(CanonicalDetection.Confidence.UNCERTAIN, groups[0].confidence)
    }
}
