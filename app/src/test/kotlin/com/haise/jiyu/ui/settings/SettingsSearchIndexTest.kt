package com.haise.jiyu.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSearchIndexTest {

    private val items = listOf(
        ResolvedSettingsSearchItem("Zámek aplikace", "PIN kód a biometrie", "Soukromí", "pin lock zamek", SettingsDestination.PRIVACY),
        ResolvedSettingsSearchItem("Čtečka", "Režim a vzhled čtení", "Čtečka", "reader webtoon", SettingsDestination.READER),
        ResolvedSettingsSearchItem("Dotykové zóny", "Nastavení mřížky 3x3", "Dotykové zóny", "tap zone long press", SettingsDestination.TAP_ZONES),
        ResolvedSettingsSearchItem("Export do CBZ", "Ukládat kapitoly jako archiv", "Stahování", "cbz zip", SettingsDestination.DOWNLOADS),
        ResolvedSettingsSearchItem("Automatická záloha", "Denní kopie knihovny", "Záloha", "backup restore", SettingsDestination.BACKUP),
    )

    @Test
    fun `matches ignoring diacritics and case`() {
        val result = searchSettingsIndex("zamek", items)
        assertEquals(listOf(SettingsDestination.PRIVACY), result.map { it.destination })
        assertEquals(SettingsDestination.DOWNLOADS, searchSettingsIndex("CBZ", items).first().destination)
        assertEquals(SettingsDestination.BACKUP, searchSettingsIndex("zaloha", items).first().destination)
    }

    @Test
    fun `ranks title prefix ahead of keyword match`() {
        val extra = items + ResolvedSettingsSearchItem("PIN nastavení", "Obecné", "Soukromí", "", SettingsDestination.PRIVACY)
        val matches = searchSettingsIndex("pin", extra)
        assertEquals("PIN nastavení", matches.first().title)
    }

    @Test
    fun `index covers all key destinations`() {
        val destinations = ALL_SETTINGS_SEARCH_SPECS.map { it.destination }.toSet()
        SettingsDestination.entries.forEach { dest ->
            assertTrue("Missing settings search destination: $dest", dest in destinations)
        }
    }
}
