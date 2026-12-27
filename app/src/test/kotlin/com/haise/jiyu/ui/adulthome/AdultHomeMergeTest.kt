package com.haise.jiyu.ui.adulthome

import com.haise.jiyu.source.SManga
import org.junit.Assert.assertEquals
import org.junit.Test

class AdultHomeMergeTest {

    private fun manga(sourceId: String, title: String, coverUrl: String? = "https://example.com/$sourceId.jpg") =
        SManga(sourceId = sourceId, url = "/$sourceId/$title", title = title, coverUrl = coverUrl, contentType = "MANHWA")

    @Test
    fun `deduplicates identical titles across 18+ sources and tracks source count`() {
        val merged = mergeAdultEntries(
            listOf(
                listOf(manga("toongod", "Secret Class") to 0),
                listOf(manga("hentai20", "Secret Class!") to 1),
            ),
        )

        assertEquals(1, merged.size)
        assertEquals(2, merged[0].sourceCount)
        assertEquals(listOf("toongod", "hentai20"), merged[0].sourceNames)
        assertEquals("toongod", merged[0].representative.sourceId)
    }

    @Test
    fun `prefers copy with cover over higher-ranked copy without cover`() {
        val merged = mergeAdultEntries(
            listOf(
                listOf(manga("no-cover", "Queen Bee", coverUrl = null) to 0),
                listOf(manga("with-cover", "Queen Bee", coverUrl = "https://img.example/cover.jpg") to 5),
            ),
        )

        assertEquals(1, merged.size)
        assertEquals("with-cover", merged[0].representative.sourceId)
    }
}
