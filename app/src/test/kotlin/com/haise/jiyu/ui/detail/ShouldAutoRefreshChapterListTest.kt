package com.haise.jiyu.ui.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testy [shouldAutoRefreshChapterList] - tichy stale-refresh seznamu kapitol pri
 * otevreni detailu (JIYU-23). Hlavni akceptacni body: titul s cerstvym seznamem se
 * zbytecne nerefreshuje (pretizeni zdroje), titul se zastaralym/nikdy nerefreshnutym
 * seznamem ano, bez internetu a bez kapitol v cache nikdy.
 */
class ShouldAutoRefreshChapterListTest {

    private val now = 10_000_000_000L

    @Test
    fun `stale chapter list refreshes on open`() {
        val staleAt = now - CHAPTER_LIST_STALE_MS - 1
        assertTrue(shouldAutoRefreshChapterList(staleAt, online = true, hasChapters = true, now = now))
    }

    @Test
    fun `never refreshed (timestamp 0) counts as stale`() {
        // lastChapterRefreshAt = 0 = zadny uspesny refresh - napr. titul z browse preview,
        // kde instant-open fetch spadl. Bez tahle vetve by titul zustal naveky zastaraly.
        assertTrue(shouldAutoRefreshChapterList(0L, online = true, hasChapters = true, now = now))
    }

    @Test
    fun `fresh chapter list does not refresh`() {
        val freshAt = now - CHAPTER_LIST_STALE_MS + 1
        assertFalse(shouldAutoRefreshChapterList(freshAt, online = true, hasChapters = true, now = now))
    }

    @Test
    fun `exactly at the boundary does not refresh`() {
        // Prah je striktni (now - at > STALE) - presne na hranici se nerefreshuje.
        // Deterministicky test bez flake: rozdil je konstantni, ne zalezi na casove nabehne.
        assertFalse(shouldAutoRefreshChapterList(now - CHAPTER_LIST_STALE_MS, online = true, hasChapters = true, now = now))
    }

    @Test
    fun `offline never refreshes`() {
        assertFalse(shouldAutoRefreshChapterList(0L, online = false, hasChapters = true, now = now))
    }

    @Test
    fun `empty chapter cache never refreshes here`() {
        // Prazdny stav resi instant-open blok (ten umi zobrazit chybu, protoze bez cache
        // neni co ukazat) - tichy refresh by se jinak spoustel dvakrat.
        assertFalse(shouldAutoRefreshChapterList(0L, online = true, hasChapters = false, now = now))
    }
}
