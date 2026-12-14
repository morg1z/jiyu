package com.haise.jiyu.ui.library

import com.haise.jiyu.data.db.entity.MangaEntity
import org.junit.Assert.assertEquals
import org.junit.Test

/** JIYU-35: dedupeCanonicalLibrary - reprezentant kanonicke grupy v knihovnim gridu. */
class DedupeCanonicalLibraryTest {

    private fun manga(
        id: String,
        canonicalId: String = "",
        addedAt: Long = 1_000L,
        lastReadAt: Long = 0L,
    ) = MangaEntity(
        id = id, sourceId = "src", url = "/$id", title = "T-$id", coverUrl = null,
        description = null, status = null, inLibrary = true, addedAt = addedAt,
        canonicalId = canonicalId, lastReadAt = lastReadAt,
    )

    @Test
    fun `ctena edice je reprezentant`() {
        val list = listOf(
            manga("ed-a", canonicalId = "ct-1", addedAt = 1_000L, lastReadAt = 0L),
            manga("ed-b", canonicalId = "ct-1", addedAt = 2_000L, lastReadAt = 5_000L),
        )
        val out = dedupeCanonicalLibrary(list)
        assertEquals(1, out.size)
        assertEquals("ed-b", out[0].id)
    }

    @Test
    fun `bez cteni vyhrava nejdrive pridana edice`() {
        val list = listOf(
            manga("ed-b", canonicalId = "ct-1", addedAt = 2_000L),
            manga("ed-a", canonicalId = "ct-1", addedAt = 1_000L),
        )
        assertEquals("ed-a", dedupeCanonicalLibrary(list)[0].id)
    }

    @Test
    fun `nejnovejsi ctena edice vyhrava nad starsi ctenou`() {
        val list = listOf(
            manga("ed-a", canonicalId = "ct-1", addedAt = 1_000L, lastReadAt = 3_000L),
            manga("ed-b", canonicalId = "ct-1", addedAt = 2_000L, lastReadAt = 9_000L),
        )
        assertEquals("ed-b", dedupeCanonicalLibrary(list)[0].id)
    }

    @Test
    fun `tituly bez grupy prochazi beze zmeny`() {
        val list = listOf(manga("m1"), manga("m2"), manga("m3"))
        assertEquals(3, dedupeCanonicalLibrary(list).size)
    }

    @Test
    fun `prazdne canonicalId se neslipne do jedne grupy`() {
        // dva ruzne tituly OBE s canonicalId="" - kazdy je samostatne dilo
        val list = listOf(manga("m1", canonicalId = ""), manga("m2", canonicalId = ""))
        assertEquals(2, dedupeCanonicalLibrary(list).size)
    }

    @Test
    fun `smisena knihovna - grupa i solo tituly`() {
        val list = listOf(
            manga("ed-a", canonicalId = "ct-1", addedAt = 1_000L),
            manga("ed-b", canonicalId = "ct-1", addedAt = 2_000L),
            manga("solo", addedAt = 1_500L),
        )
        val out = dedupeCanonicalLibrary(list)
        assertEquals(2, out.size)
        assertEquals(setOf("ed-a", "solo"), out.map { it.id }.toSet())
    }

    @Test
    fun `tri edice jedne grupy - jeden reprezentant`() {
        val list = listOf(
            manga("ed-a", canonicalId = "ct-1", addedAt = 1_000L),
            manga("ed-b", canonicalId = "ct-1", addedAt = 2_000L),
            manga("ed-c", canonicalId = "ct-1", addedAt = 3_000L, lastReadAt = 100L),
        )
        val out = dedupeCanonicalLibrary(list)
        assertEquals(1, out.size)
        assertEquals("ed-c", out[0].id)
    }

    @Test
    fun `jednoprvkovy seznam bez alokaci`() {
        val list = listOf(manga("m1"))
        assertEquals(1, dedupeCanonicalLibrary(list).size)
    }
}
