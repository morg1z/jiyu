package com.haise.jiyu.source

import com.haise.jiyu.settings.AdultSourceMode
import com.haise.jiyu.settings.AppMode
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class SourceManagerHiddenSourcesTest {

    private fun fakeSource(id: String, adult: Boolean = false, broken: Boolean = false): MangaSource =
        mockk(relaxed = true) {
            every { this@mockk.id } returns id
            every { this@mockk.isAdult } returns adult
            every { this@mockk.isBroken } returns broken
        }

    @Test
    fun `filterVisibleSources applies hiddenIds, adultMode, appMode, and broken flags`() {
        val all = listOf(
            fakeSource("mangadex"),
            fakeSource("comix"),
            fakeSource("comick"),
            fakeSource("nhentai", adult = true),
            fakeSource("dead", broken = true),
        )

        assertEquals(
            listOf("comix"),
            filterVisibleSources(all, AdultSourceMode.HIDE, AppMode.SOURCES, setOf("mangadex")).map { it.id },
        )
        assertEquals(
            listOf("comix", "nhentai"),
            filterVisibleSources(all, AdultSourceMode.MIX, AppMode.SOURCES, setOf("mangadex")).map { it.id },
        )
        assertEquals(
            listOf("nhentai"),
            filterVisibleSources(all, AdultSourceMode.ONLY, AppMode.SOURCES, setOf("mangadex")).map { it.id },
        )
        assertEquals(
            listOf("comix", "comick"),
            filterVisibleSources(all, AdultSourceMode.HIDE, AppMode.COMICK, setOf("mangadex")).map { it.id },
        )
        assertEquals(
            listOf("comix"),
            filterVisibleSources(all, AdultSourceMode.HIDE, AppMode.COMICK, setOf("mangadex", "comick")).map { it.id },
        )
    }
}
