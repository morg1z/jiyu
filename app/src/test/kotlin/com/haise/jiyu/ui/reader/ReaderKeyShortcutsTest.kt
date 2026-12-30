package com.haise.jiyu.ui.reader

import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReaderKeyShortcutsTest {

    @Test
    fun `horizontal arrows respect LTR and RTL in paged mode`() {
        assertEquals(ReaderKeyAction.PREV_PAGE, resolveReaderKeyAction(Key.DirectionLeft, false, false, true, false))
        assertEquals(ReaderKeyAction.NEXT_PAGE, resolveReaderKeyAction(Key.DirectionRight, false, false, true, false))
        assertEquals(ReaderKeyAction.NEXT_PAGE, resolveReaderKeyAction(Key.DirectionLeft, false, true, true, false))
        assertEquals(ReaderKeyAction.PREV_PAGE, resolveReaderKeyAction(Key.DirectionRight, false, true, true, false))
    }

    @Test
    fun `webtoon mode maps vertical keys and ignores horizontal arrows`() {
        assertNull(resolveReaderKeyAction(Key.DirectionLeft, false, false, true, true))
        assertNull(resolveReaderKeyAction(Key.DirectionRight, false, false, true, true))
        assertEquals(ReaderKeyAction.SCROLL_DOWN, resolveReaderKeyAction(Key.Spacebar, false, false, true, true))
        assertEquals(ReaderKeyAction.SCROLL_UP, resolveReaderKeyAction(Key.Spacebar, true, false, true, true))
        assertEquals(ReaderKeyAction.SCROLL_DOWN, resolveReaderKeyAction(Key.J, false, false, true, true))
        assertEquals(ReaderKeyAction.SCROLL_UP, resolveReaderKeyAction(Key.K, false, false, true, true))
    }

    @Test
    fun `utility, chapter, zoom, and volume shortcuts resolve cleanly`() {
        assertEquals(ReaderKeyAction.PREV_CHAPTER, resolveReaderKeyAction(Key.LeftBracket, false, false, true, false))
        assertEquals(ReaderKeyAction.NEXT_CHAPTER, resolveReaderKeyAction(Key.RightBracket, false, false, true, false))
        assertEquals(ReaderKeyAction.ZOOM_IN, resolveReaderKeyAction(Key.Plus, false, false, true, false))
        assertEquals(ReaderKeyAction.ZOOM_OUT, resolveReaderKeyAction(Key.Minus, false, false, true, false))
        assertEquals(ReaderKeyAction.ZOOM_RESET, resolveReaderKeyAction(Key.Zero, false, false, true, false))
        assertEquals(ReaderKeyAction.TOGGLE_BOOKMARK, resolveReaderKeyAction(Key.B, false, false, true, false))
        assertEquals(ReaderKeyAction.TOGGLE_TRANSLATE, resolveReaderKeyAction(Key.T, false, false, true, false))
        assertEquals(ReaderKeyAction.TOGGLE_AUTO_SCROLL, resolveReaderKeyAction(Key.S, false, false, true, false))
        assertEquals(ReaderKeyAction.TOGGLE_INCOGNITO, resolveReaderKeyAction(Key.I, false, false, true, false))
        assertEquals(ReaderKeyAction.TOGGLE_PANEL, resolveReaderKeyAction(Key.M, false, false, true, false))

        assertNull(resolveReaderKeyAction(Key.VolumeDown, false, false, volumeKeysNav = false, isWebtoon = false))
        assertEquals(ReaderKeyAction.NEXT_PAGE, resolveReaderKeyAction(Key.VolumeDown, false, false, volumeKeysNav = true, isWebtoon = false))
    }
}
