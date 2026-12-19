package com.haise.jiyu.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NaturalSortTest {

    @Test
    fun `nepadded cisla se radi ciselne ne lexikalne`() {
        assertEquals(
            listOf("1.jpg", "2.jpg", "10.jpg", "20.jpg"),
            listOf("10.jpg", "2.jpg", "1.jpg", "20.jpg").sortedNatural(),
        )
    }

    @Test
    fun `mixed padded a nepadded se radi podle ciselne hodnoty`() {
        val sorted = listOf("10.jpg", "002.jpg", "1.jpg", "02.jpg").sortedNatural()
        // 1 < 2 (oba tvary dvojky jsou ciselne stejne, kratsi driv) < 10
        assertEquals("1.jpg", sorted[0])
        assertEquals("10.jpg", sorted.last())
        assertTrue(sorted.indexOf("1.jpg") < sorted.indexOf("002.jpg"))
    }

    @Test
    fun `textove prefixy se radi znakove`() {
        assertEquals(
            listOf("page1.png", "page2.png", "page10.png"),
            listOf("page10.png", "page1.png", "page2.png").sortedNatural(),
        )
    }

    @Test
    fun `velke cisla pretekajici Int se neporovnaji modulem`() {
        // 20 cislic - preteklo by Long bez delkoveho porovnani
        val big1 = "99999999999999999999.jpg"
        val big2 = "100000000000000000000.jpg"
        assertTrue(NaturalSortComparator.compare(big1, big2) < 0)
    }

    @Test
    fun `vysledek je deterministicky i pro case varianty`() {
        val sorted = listOf("B.jpg", "a.jpg", "A.jpg", "b.jpg").sortedNatural()
        // case-insensitive hlavni klic, case-sensitive tie-break - deterministicky vysledek
        assertEquals(sorted, sorted.sortedWith(NaturalSortComparator))
    }

    @Test
    fun `prazdne a neciselne nazvy se nerouzbiji`() {
        val sorted = listOf("xyz", "abc.jpg", ".hidden").sortedNatural()
        assertEquals(listOf(".hidden", "abc.jpg", "xyz"), sorted)
    }

    @Test
    fun `stabilni tie-break duplikatnich nazvu`() {
        assertEquals(
            listOf("5.jpg", "5.jpg", "5.jpg"),
            listOf("5.jpg", "5.jpg", "5.jpg").sortedNatural(),
        )
    }
}
