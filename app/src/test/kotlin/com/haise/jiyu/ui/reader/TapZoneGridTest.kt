package com.haise.jiyu.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TapZoneGridTest {

    @Test
    fun `extended tap zone actions round-trip through serialize and deserialize`() {
        val grid = TapZoneGrid()
            .withAction(0, 0, TapZoneAction.TOGGLE_TRANSLATE)
            .withAction(0, 2, TapZoneAction.TOGGLE_BOOKMARK)
            .withAction(2, 1, TapZoneAction.TOGGLE_AUTO_SCROLL)

        val restored = TapZoneGrid.deserialize(grid.serialize())
        assertEquals(TapZoneAction.TOGGLE_TRANSLATE, restored[0, 0])
        assertEquals(TapZoneAction.TOGGLE_BOOKMARK, restored[0, 2])
        assertEquals(TapZoneAction.TOGGLE_AUTO_SCROLL, restored[2, 1])
    }

    @Test
    fun `default long-tap grid leaves every cell NONE and preserves fallback`() {
        val longTap = TapZoneGrid.deserialize("", TapZoneGrid.DEFAULT_LONG_TAP_GRID)
        assertTrue(longTap.grid.all { it == TapZoneAction.NONE })

        val badLongTap = TapZoneGrid.deserialize("BROKEN,DATA", TapZoneGrid.DEFAULT_LONG_TAP_GRID)
        assertTrue(badLongTap.grid.all { it == TapZoneAction.NONE })
    }
}
