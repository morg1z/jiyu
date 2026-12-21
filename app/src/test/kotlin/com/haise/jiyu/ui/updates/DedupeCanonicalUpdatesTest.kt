package com.haise.jiyu.ui.updates

import com.haise.jiyu.data.db.UpdateItem
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JIYU-35: dedupeCanonicalUpdates - logicka kapitola objevena ve vice edicich
 * kanonicke grupy se ve feedu ukaze jednou.
 */
class DedupeCanonicalUpdatesTest {

    private fun item(
        chapterId: String,
        mangaId: String,
        number: Float,
        canonicalId: String = "",
    ) = UpdateItem(
        chapterId = chapterId, chapterName = "Ch $number", chapterNumber = number,
        dateUpload = 0L, mangaId = mangaId, mangaTitle = "T-$mangaId", coverUrl = null,
        sourceId = "src", read = false, canonicalId = canonicalId,
    )

    @Test
    fun `stejna logicka kapitola ve dvou edicich se ukaze jednou`() {
        val rows = listOf(
            item("b-24", "ed-b", 24f, canonicalId = "ct-1"),
            item("a-24", "ed-a", 24f, canonicalId = "ct-1"),
        )
        val out = dedupeCanonicalUpdates(rows)
        assertEquals(1, out.size)
        // prvni v poradi (nejnoveji objevena, vstup je discoveredAt DESC) je reprezentant
        assertEquals("b-24", out[0].chapterId)
    }

    @Test
    fun `kapitola existujici jen v edici B projde`() {
        val rows = listOf(
            item("a-23", "ed-a", 23f, canonicalId = "ct-1"),
            item("b-24", "ed-b", 24f, canonicalId = "ct-1"),
        )
        assertEquals(2, dedupeCanonicalUpdates(rows).size)
    }

    @Test
    fun `ruzne kanonicke grupy se neslucuji`() {
        val rows = listOf(
            item("x-5", "manga-x", 5f, canonicalId = "ct-1"),
            item("y-5", "manga-y", 5f, canonicalId = "ct-2"),
        )
        assertEquals(2, dedupeCanonicalUpdates(rows).size)
    }

    @Test
    fun `radky bez canonicalId se neslucuji ani pri stejnem cisle`() {
        val rows = listOf(
            item("x-5", "manga-x", 5f),
            item("y-5", "manga-y", 5f),
        )
        assertEquals(2, dedupeCanonicalUpdates(rows).size)
    }

    @Test
    fun `bezciselne kapitoly se neslucuji`() {
        val rows = listOf(
            item("a-x", "ed-a", 0f, canonicalId = "ct-1"),
            item("b-x", "ed-b", 0f, canonicalId = "ct-1"),
        )
        assertEquals(2, dedupeCanonicalUpdates(rows).size)
    }

    @Test
    fun `skupinove dedup uvnitr edice zustava v SQL - tady se cisla slucuji cross-edition`() {
        // tri radky: kap 23 v A, kap 23 v B, kap 23 v C - jedna logicka
        val rows = listOf(
            item("a-23", "ed-a", 23f, canonicalId = "ct-1"),
            item("b-23", "ed-b", 23f, canonicalId = "ct-1"),
            item("c-23", "ed-c", 23f, canonicalId = "ct-1"),
        )
        assertEquals(1, dedupeCanonicalUpdates(rows).size)
    }

    @Test
    fun `desetinne dilly se dedupuji presne`() {
        val rows = listOf(
            item("a-861", "ed-a", 86.1f, canonicalId = "ct-1"),
            item("b-861", "ed-b", 86.1f, canonicalId = "ct-1"),
            item("b-862", "ed-b", 86.2f, canonicalId = "ct-1"),
        )
        assertEquals(2, dedupeCanonicalUpdates(rows).size)
    }
}
