package com.haise.jiyu.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveLayoutTest {

    @Test
    fun `computeWidthClass matches Material breakpoints`() {
        assertEquals(AppWidthClass.COMPACT, computeWidthClass(360))
        assertEquals(AppWidthClass.COMPACT, computeWidthClass(599))
        assertEquals(AppWidthClass.MEDIUM, computeWidthClass(600))
        assertEquals(AppWidthClass.MEDIUM, computeWidthClass(839))
        assertEquals(AppWidthClass.EXPANDED, computeWidthClass(840))
        assertEquals(AppWidthClass.EXPANDED, computeWidthClass(1280))
    }

    @Test
    fun `computeFoldPosture detects book and tabletop states with hinge dp`() {
        val book = computeFoldPosture(
            isSeparating = true,
            isVerticalOrientation = true,
            isBookOrFlatState = true,
            boundsWidthPx = 48,
            density = 2f,
        )
        assertTrue(book.isUnfoldedBook)
        assertEquals(24, book.hingeWidthDp)
        assertFalse(book.isTabletop)

        val tabletop = computeFoldPosture(
            isSeparating = true,
            isVerticalOrientation = false,
            isBookOrFlatState = true,
            boundsWidthPx = 0,
            density = 2f,
        )
        assertFalse(tabletop.isUnfoldedBook)
        assertTrue(tabletop.isTabletop)
    }

    @Test
    fun `shouldUseAutoDoublePage enables automatically on unfolded book and expanded landscape`() {
        val book = FoldPosture(isUnfoldedBook = true, hingeWidthDp = 24)
        val flat = FoldPosture()

        assertTrue(shouldUseAutoDoublePage(userDoublePageSetting = false, isLandscape = false, foldPosture = book, widthClass = AppWidthClass.MEDIUM))
        assertFalse(shouldUseAutoDoublePage(userDoublePageSetting = false, isLandscape = true, foldPosture = flat, widthClass = AppWidthClass.EXPANDED))
        assertTrue(shouldUseAutoDoublePage(userDoublePageSetting = true, isLandscape = false, foldPosture = flat, widthClass = AppWidthClass.EXPANDED))
        assertTrue(shouldUseAutoDoublePage(userDoublePageSetting = true, isLandscape = true, foldPosture = flat, widthClass = AppWidthClass.COMPACT))
        assertFalse(shouldUseAutoDoublePage(userDoublePageSetting = true, isLandscape = false, foldPosture = flat, widthClass = AppWidthClass.COMPACT))
    }

    @Test
    fun `AdaptiveLayoutState toggles rail and two-pane properly`() {
        val compact = AdaptiveLayoutState(AppWidthClass.COMPACT, FoldPosture())
        assertFalse(compact.useNavigationRail)
        assertFalse(compact.useTwoPane)

        val mediumBook = AdaptiveLayoutState(AppWidthClass.MEDIUM, FoldPosture(isUnfoldedBook = true))
        assertTrue(mediumBook.useNavigationRail)
        assertTrue(mediumBook.useTwoPane)

        val expanded = AdaptiveLayoutState(AppWidthClass.EXPANDED, FoldPosture())
        assertTrue(expanded.useNavigationRail)
        assertTrue(expanded.useTwoPane)
    }
}
