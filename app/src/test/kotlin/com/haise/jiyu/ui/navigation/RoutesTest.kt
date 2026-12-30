package com.haise.jiyu.ui.navigation

import com.haise.jiyu.settings.AppMode
import org.junit.Assert.assertEquals
import org.junit.Test

class RoutesTest {

    @Test
    fun `browseRoute returns the all-sources picker in Classic mode`() {
        assertEquals(Routes.BROWSE, Routes.browseRoute(AppMode.SOURCES))
    }

    @Test
    fun `browseRoute returns the ComicK home feed in ComicK mode`() {
        assertEquals(Routes.COMICK_HOME, Routes.browseRoute(AppMode.COMICK))
    }

    @Test
    fun `browseRoute returns dedicated homes for Novel, Comic, and 18+ modes`() {
        assertEquals(Routes.NOVEL_HOME, Routes.browseRoute(AppMode.NOVEL))
        assertEquals(Routes.COMIC_HOME, Routes.browseRoute(AppMode.COMIC))
        assertEquals(Routes.ADULT_HOME, Routes.browseRoute(AppMode.ADULT))
    }

    @Test
    fun `novel and comic resolver routes support optional origin parameters`() {
        assertEquals(
            "novel_resolver/{title}?sourceId={sourceId}&url={url}&coverUrl={coverUrl}",
            Routes.NOVEL_RESOLVER,
        )
        assertEquals(
            "comic_resolver/{title}?sourceId={sourceId}&url={url}&coverUrl={coverUrl}",
            Routes.COMIC_RESOLVER,
        )
    }
}
