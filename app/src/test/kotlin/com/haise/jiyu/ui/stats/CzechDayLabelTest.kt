package com.haise.jiyu.ui.stats

import org.junit.Assert.assertEquals
import org.junit.Test

/** JIYU-22: cesky format datumu DD.MM. ve statistikach (drive chybne MM.DD). */
class CzechDayLabelTest {

    @Test
    fun `iso den se preformatuje na cesky DD MM s teckou`() {
        assertEquals("13.12.", czechDayLabel("2026-12-13"))
        assertEquals("01.01.", czechDayLabel("2026-01-01"))
        assertEquals("05.03.", czechDayLabel("2026-03-05"))
    }

    @Test
    fun `den a mesic nejsou prohozene - 12 je mesic, 3 je den`() {
        // 12. brezna musi vyjit 12.3., ne 3.12. (puvodni chyba MM.DD)
        assertEquals("12.03.", czechDayLabel("2026-03-12"))
    }

    @Test
    fun `nevalidni vstup projde beze zmeny`() {
        assertEquals("nezname", czechDayLabel("nezname"))
        assertEquals("", czechDayLabel(""))
    }
}
