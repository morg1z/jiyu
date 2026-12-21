package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.entity.ChapterEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationEvidenceTest {

    private fun chapter(
        mangaId: String = "m1",
        number: Float = 10f,
        language: String? = "en",
        url: String = "https://x/$mangaId/$number/$language",
    ) = ChapterEntity(
        id = "$mangaId-$number-$language-${url.hashCode()}",
        mangaId = mangaId,
        sourceId = "src",
        url = url,
        name = "ch",
        chapterNumber = number,
        dateUpload = 0L,
        language = language,
    )

    @Test
    fun `reupload stejne dvojice cislo-jazyk je evidence - zadna duplicitni notifikace`() {
        val original = chapter(url = "https://scan1/ch10")
        val reupload = chapter(url = "https://scan2/ch10-reupload")
        val events = listOf(NotificationEvidence.toEvent(original, 1000L))
        assertTrue(NotificationEvidence.isDelivered(reupload, events))
    }

    @Test
    fun `EN varianta a non-EN varianta jsou oddelene evidence`() {
        val en = chapter(language = "en")
        val pt = chapter(language = "pt-br")
        val events = listOf(NotificationEvidence.toEvent(en, 1000L))
        assertTrue(NotificationEvidence.isDelivered(en, events))
        assertFalse(NotificationEvidence.isDelivered(pt, events))
    }

    @Test
    fun `jazykova rodina se normalizuje - en-us evidence kryje en kapitolu`() {
        val enUs = chapter(language = "en-us")
        val en = chapter(language = "EN")
        val events = listOf(NotificationEvidence.toEvent(enUs, 1000L))
        assertTrue(NotificationEvidence.isDelivered(en, events))
    }

    @Test
    fun `bezciselne kapitoly se klici podle url - ruzne specialy jsou oddelene`() {
        val special1 = chapter(number = 0f, url = "https://x/special-1")
        val special2 = chapter(number = 0f, url = "https://x/special-2")
        val events = listOf(NotificationEvidence.toEvent(special1, 1000L))
        assertTrue(NotificationEvidence.isDelivered(special1, events))
        assertFalse(NotificationEvidence.isDelivered(special2, events))
    }

    @Test
    fun `undelivered filtruje jen evidovane - zbytek projde`() {
        val delivered = chapter(number = 10f)
        val fresh = chapter(number = 11f)
        val events = listOf(NotificationEvidence.toEvent(delivered, 1000L))
        val result = NotificationEvidence.undelivered(listOf(delivered, fresh), events)
        assertEquals(listOf(fresh), result)
    }

    @Test
    fun `null jazyk a prazdna evidence - vsechno projde`() {
        val ch = chapter(language = null)
        assertFalse(NotificationEvidence.isDelivered(ch, emptyList()))
        assertEquals(listOf(ch), NotificationEvidence.undelivered(listOf(ch), emptyList()))
    }

    @Test
    fun `planDelivery eviduje vsechny varianty ale notifikuje jen jednu - zadne cyklicke re-notifikace`() {
        // EN i non-EN varianta tehoz cisla dorazi v jednom behu: notifikace je jedna
        // (EN vitezi), ale evidence se zapise za OBE - non-EN varianta nesmi pristi
        // beh znovu vyskocit jako kandidat.
        val en = chapter(number = 10f, language = "en", url = "https://x/10/en")
        val pt = chapter(number = 10f, language = "pt-br", url = "https://x/10/pt")
        val plan = NotificationEvidence.planDelivery(listOf(en, pt), emptyList())
        assertEquals(1, plan.uniqueForNotify.size)
        assertEquals("en", plan.uniqueForNotify[0].language)
        assertEquals(2, plan.allForEvidence.size)
        // pristi beh: evidence zapsana za obe -> zadny kandidat nezbyva
        val events = plan.allForEvidence.map { NotificationEvidence.toEvent(it, 1000L) }
        val nextPlan = NotificationEvidence.planDelivery(listOf(en, pt), events)
        assertTrue(nextPlan.uniqueForNotify.isEmpty())
        assertTrue(nextPlan.allForEvidence.isEmpty())
    }

    @Test
    fun `bezciselne kapitoly se v planDelivery neslouci - kazdy special zvlast`() {
        val s1 = chapter(number = 0f, url = "https://x/sp1")
        val s2 = chapter(number = 0f, url = "https://x/sp2")
        val plan = NotificationEvidence.planDelivery(listOf(s1, s2), emptyList())
        assertEquals(2, plan.uniqueForNotify.size)
    }

    @Test
    fun `EN varianta dorazena pozdeji nez non-EN je stale novinka - vlastni evidencni klic`() {
        val pt = chapter(number = 10f, language = "pt-br", url = "https://x/10/pt")
        val en = chapter(number = 10f, language = "en", url = "https://x/10/en")
        // beh 1: jen non-EN
        val plan1 = NotificationEvidence.planDelivery(listOf(pt), emptyList())
        assertEquals(1, plan1.uniqueForNotify.size)
        val events = plan1.allForEvidence.map { NotificationEvidence.toEvent(it, 1000L) }
        // beh 2: dorazila EN varianta tehoz cisla - MUSI se notifikovat (JIYU-112)
        val plan2 = NotificationEvidence.planDelivery(listOf(pt, en), events)
        assertEquals(1, plan2.uniqueForNotify.size)
        assertEquals("en", plan2.uniqueForNotify[0].language)
    }
}
