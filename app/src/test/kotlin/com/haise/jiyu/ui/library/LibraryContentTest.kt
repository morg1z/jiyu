package com.haise.jiyu.ui.library

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.settings.ThemeOption
import com.haise.jiyu.ui.navigation.MainDock
import com.haise.jiyu.ui.navigation.Routes
import com.haise.jiyu.ui.navigation.mainTabs
import com.haise.jiyu.ui.theme.JiyuTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "cs-w384dp-h832dp-xhdpi")
class LibraryContentTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val book = MangaEntity("a", "s", "u", "First", null, null, null, contentType = "MANHUA")
    private val current = ContinueReadingItem(book, "Chapter 9", 9f, false, 4, 10)
    private val comic = current.copy(manga = book.copy(id = "b", title = "Second", contentType = "COMIC"), lastChapterNumber = 23f)
    private val events = mutableListOf<String>()
    private var type by mutableStateOf("ALL")
    private var query by mutableStateOf("")

    private fun text(id: Int) = ui.activity.getString(id)

    private fun render(fontScale: Float = 1f) {
        ui.setContent {
            JiyuTheme(mode = ThemeOption.DARK, fontScale = fontScale) {
                val rows = listOf(current, comic).filter { type == "ALL" || it.manga.contentType == type }
                LibraryContent(
                    dashboard = LibraryDashboard(current, 2, 0, 0, LibraryShelves(type, rows, emptyList(), emptyList())),
                    chapterCounts = null,
                    type = type, onType = { type = it },
                    query = query, onQuery = { query = it }, results = emptyList(),
                    onOpenManga = { events += "detail:$it" },
                    onResume = { events += "resume:${it.id}" },
                    onFavorite = { events += "favorite:${it.id}" },
                    onRemove = { events += "remove:${it.id}" },
                    onOpenSection = { section, filter -> events += "$section:$filter" },
                    onOpenStats = {}, onOpenBrowse = {}, onOpenSettings = {},
                )
            }
        }
    }

    @Test
    fun `resume and bookmark are independent of the card beneath them`() {
        render()
        ui.onNodeWithText(text(R.string.detail_continue_short)).performClick()
        ui.onNodeWithContentDescription(text(R.string.detail_add_favorite)).performClick()
        ui.onNodeWithText(ui.activity.getString(R.string.common_chapter_number, "9")).performClick()
        ui.onNodeWithText("23").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Second").performClick()
        assertEquals(listOf("resume:a", "favorite:a", "detail:a", "resume:b", "detail:b"), events)
    }

    @Test
    fun `holding either the cover or its chapter asks for removal without navigating`() {
        render()
        ui.onNodeWithContentDescription("Second").performScrollTo().performTouchInput { longClick() }
        ui.onNodeWithText("23").performTouchInput { longClick() }
        assertEquals(listOf("remove:b", "remove:b"), events)
    }

    @Test
    fun `a scrolled filter is kept in show all but does not replace the hero`() {
        render()
        val filter = ui.onNodeWithText(text(R.string.mylist_content_comic))
        filter.performScrollTo().performClick()
        filter.assertIsSelected()
        ui.onNodeWithText(text(R.string.library_show_all)).performScrollTo().performClick()
        ui.onNodeWithText(text(R.string.detail_continue_short)).performScrollTo().performClick()
        assertEquals(listOf("CONTINUE_READING:COMIC", "resume:a"), events)
    }

    @Test
    fun `no matches for one type is not an empty library`() {
        render()
        ui.onNodeWithText(text(R.string.mylist_content_novel)).performScrollTo().performClick()
        ui.onNodeWithText(text(R.string.library_type_empty)).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(text(R.string.library_browse_manga_button)).assertDoesNotExist()
        ui.onNodeWithText(text(R.string.common_all)).performScrollTo().performClick()
        ui.onNodeWithContentDescription("Second").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `no search results and clearing the query do not detach the input`() {
        render()
        val input = ui.onNode(hasSetTextAction())
        input.performClick().performTextInput("x")
        ui.onNodeWithText(text(R.string.library_nothing_found)).assertIsDisplayed()
        input.assertIsFocused().performTextInput("y")
        assertEquals("xy", query)
        ui.onNodeWithContentDescription(text(R.string.common_clear)).performClick()
        input.assertIsFocused()
        ui.onNodeWithText(text(R.string.library_search_placeholder)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "cs-w320dp-h700dp-xhdpi")
    fun `large text on a narrow display keeps both hero actions reachable`() {
        render(fontScale = 1.4f)
        val resume = ui.onNodeWithText(text(R.string.detail_continue_short)).performScrollTo().assertIsDisplayed()
        val bookmark = ui.onNodeWithContentDescription(text(R.string.detail_add_favorite)).assertIsDisplayed()
        val first = resume.getUnclippedBoundsInRoot()
        val second = bookmark.getUnclippedBoundsInRoot()
        assertTrue(first.right <= second.left)
        assertTrue(first.bottom - first.top >= 44.dp && second.bottom - second.top >= 44.dp)
        assertTrue(second.right - second.left >= 44.dp)
    }

    @Test
    fun `holding browse does not also switch tabs on release`() {
        ui.setContent {
            JiyuTheme(mode = ThemeOption.DARK) {
                MainDock(
                    tabs = mainTabs(AppMode.SOURCES), selectedRoute = Routes.LIBRARY,
                    newChaptersCount = 123,
                    onBrowseLongClick = { events += "modes" }, onSelect = { events += it },
                )
            }
        }
        ui.onNodeWithText("99+").assertIsDisplayed()
        val browse = ui.onNodeWithText(text(R.string.main_screen_tab_browse))
        browse.performTouchInput { longClick() }
        ui.onNodeWithText(text(R.string.main_screen_tab_library)).assertIsSelected()
        browse.performClick()
        assertEquals(listOf("modes", Routes.BROWSE), events)
    }
}
