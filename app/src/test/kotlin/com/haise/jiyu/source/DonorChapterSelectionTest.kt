package com.haise.jiyu.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JIYU-26/JIYU-40: vyber donor kapitoly musi dodrzovat sdilenou EN jazykovou
 * politiku - nikdy automaticky nesmichat cizojazycnou variantu do EN cteni.
 * Drive se brala prvni kapitola se stejnym cislem bez ohledu na jazyk/scanlaci.
 */
class DonorChapterSelectionTest {

    private fun ch(num: Float, lang: String? = null, group: String? = null) = SChapter(
        sourceId = "donor", mangaUrl = "/m", url = "/ch$num-$lang",
        name = "Chapter $num", chapterNumber = num, dateUpload = 0L,
        scanlationGroup = group, language = lang,
    )

    @Test
    fun `explicitne cizojazycna varianta se nikdy nevybere`() {
        val donors = listOf(ch(5f, "fr"), ch(5f, "pt-br"), ch(5f, "id"))
        assertNull(selectDonorChapter(donors, 5f, null))
    }

    @Test
    fun `EN varianta ma prednost pred neznamym jazykem`() {
        val unknown = ch(5f, null)
        val en = ch(5f, "en")
        val picked = selectDonorChapter(listOf(unknown, en), 5f, null)
        assertEquals(en.url, picked?.url)
    }

    @Test
    fun `neznamy jazyk projde - bezne zdroje jazyk nehlasi`() {
        val unknown = ch(5f, null)
        val picked = selectDonorChapter(listOf(unknown), 5f, null)
        assertEquals(unknown.url, picked?.url)
    }

    @Test
    fun `cizi jazyk se preskoci i kdyz je v seznamu prvni`() {
        val fr = ch(5f, "fr")
        val en = ch(5f, "en")
        val picked = selectDonorChapter(listOf(fr, en), 5f, null)
        assertEquals(en.url, picked?.url)
    }

    @Test
    fun `scanlacion skupina hosta ma prednost pri stejnem jazyku`() {
        val other = ch(5f, "en", group = "other-team")
        val matching = ch(5f, "en", group = "asura-scans")
        val picked = selectDonorChapter(listOf(other, matching), 5f, "Asura Scans")
        assertEquals(matching.url, picked?.url)
    }

    @Test
    fun `jazyk vazi vic nez scanlacion shoda`() {
        val foreignMatching = ch(5f, "fr", group = "asura-scans")
        val enOther = ch(5f, "en", group = "other")
        val picked = selectDonorChapter(listOf(foreignMatching, enOther), 5f, "Asura Scans")
        assertEquals(enOther.url, picked?.url)
    }

    @Test
    fun `zadna shoda cisla - zadny donor`() {
        assertNull(selectDonorChapter(listOf(ch(4f, "en"), ch(6f, "en")), 5f, null))
    }

    @Test
    fun `tolerance cisla kapitoly jako dosud - 5 vs 5 dot zero`() {
        val picked = selectDonorChapter(listOf(ch(5.0f, "en")), 5f, null)
        assertTrue(picked != null)
    }

    @Test
    fun `en-us spada do EN rodiny`() {
        val picked = selectDonorChapter(listOf(ch(5f, "en-us")), 5f, null)
        assertTrue(picked != null)
    }
}
