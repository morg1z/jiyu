package com.haise.jiyu.ui.reader

import androidx.compose.ui.input.key.Key

enum class ReaderKeyAction {
    PREV_PAGE,
    NEXT_PAGE,
    SCROLL_UP,
    SCROLL_DOWN,
    PREV_CHAPTER,
    NEXT_CHAPTER,
    ZOOM_IN,
    ZOOM_OUT,
    ZOOM_RESET,
    TOGGLE_BOOKMARK,
    TOGGLE_TRANSLATE,
    TOGGLE_AUTO_SCROLL,
    TOGGLE_INCOGNITO,
    TOGGLE_PANEL,
}

/**
 * Pure hardware-keyboard shortcut mapper shared by paged and webtoon readers.
 */
fun resolveReaderKeyAction(
    key: Key,
    isShiftPressed: Boolean,
    reverseLayout: Boolean,
    volumeKeysNav: Boolean,
    isWebtoon: Boolean,
): ReaderKeyAction? = when (key) {
    Key.DirectionLeft, Key.A ->
        if (isWebtoon) null else if (reverseLayout) ReaderKeyAction.NEXT_PAGE else ReaderKeyAction.PREV_PAGE
    Key.DirectionRight, Key.D ->
        if (isWebtoon) null else if (reverseLayout) ReaderKeyAction.PREV_PAGE else ReaderKeyAction.NEXT_PAGE
    Key.DirectionUp, Key.W, Key.K ->
        if (isWebtoon) ReaderKeyAction.SCROLL_UP else ReaderKeyAction.PREV_PAGE
    Key.DirectionDown, Key.J ->
        if (isWebtoon) ReaderKeyAction.SCROLL_DOWN else ReaderKeyAction.NEXT_PAGE
    Key.Spacebar ->
        if (isWebtoon) {
            if (isShiftPressed) ReaderKeyAction.SCROLL_UP else ReaderKeyAction.SCROLL_DOWN
        } else {
            if (isShiftPressed) ReaderKeyAction.PREV_PAGE else ReaderKeyAction.NEXT_PAGE
        }
    Key.PageUp -> if (isWebtoon) ReaderKeyAction.SCROLL_UP else ReaderKeyAction.PREV_PAGE
    Key.PageDown -> if (isWebtoon) ReaderKeyAction.SCROLL_DOWN else ReaderKeyAction.NEXT_PAGE
    Key.VolumeUp -> if (!volumeKeysNav) null else if (isWebtoon) ReaderKeyAction.SCROLL_UP else ReaderKeyAction.PREV_PAGE
    Key.VolumeDown -> if (!volumeKeysNav) null else if (isWebtoon) ReaderKeyAction.SCROLL_DOWN else ReaderKeyAction.NEXT_PAGE
    Key.LeftBracket -> ReaderKeyAction.PREV_CHAPTER
    Key.RightBracket -> ReaderKeyAction.NEXT_CHAPTER
    Key.Plus, Key.Equals, Key.NumPadAdd -> ReaderKeyAction.ZOOM_IN
    Key.Minus, Key.NumPadSubtract -> ReaderKeyAction.ZOOM_OUT
    Key.Zero, Key.NumPad0 -> ReaderKeyAction.ZOOM_RESET
    Key.B -> ReaderKeyAction.TOGGLE_BOOKMARK
    Key.T -> ReaderKeyAction.TOGGLE_TRANSLATE
    Key.S -> ReaderKeyAction.TOGGLE_AUTO_SCROLL
    Key.I -> ReaderKeyAction.TOGGLE_INCOGNITO
    Key.M, Key.F -> ReaderKeyAction.TOGGLE_PANEL
    else -> null
}
