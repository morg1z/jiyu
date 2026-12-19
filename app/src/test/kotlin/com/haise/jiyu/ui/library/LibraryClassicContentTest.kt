package com.haise.jiyu.ui.library

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.settings.ThemeOption
import com.haise.jiyu.ui.theme.JiyuTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * UI testy klasického (pre-redesign) layoutu Knihovny ([LibraryClassicContent]).
 * Ověřují věrné chování všech sekcí, nullable loading (JIYU-105), gesta dlouhého
 * stisku, zachování fokusu vyhledávání a odolnost vůči duplicitním klíčům i škálování.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "cs-w384dp-h832dp-xhdpi")
class LibraryClassicContentTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val firstBook = MangaEntity("a", "s", "u1", "First Hero", null, null, null, contentType = "MANHUA")
    private val secondBook = MangaEntity("b", "s", "u2", "Second Shelf", null, null, null, contentType = "COMIC")
    private val addedBook = MangaEntity("c", "s", "u3", "Fresh Added", null, null, null, contentType = "MANGA")
    private val doneBook = MangaEntity("d", "s", "u4", "Finished Tale", null, null, null, contentType = "NOVEL")

    private val hero = ContinueReadingItem(firstBook, "Chapter 9", 9f, false, 4, 10)
    private val second = ContinueReadingItem(secondBook, "Chapter 23", 23f, false, 2, 10)

    private val events = mutableListOf<String>()
    private var query by mutableStateOf("")
    private var searchResults by mutableStateOf<List<MangaEntity>?>(emptyList())

    private fun text(id: Int) = ui.activity.getString(id)

    private fun scrollGridTo(key: String) {
        ui.onAllNodes(hasScrollAction()).onFirst().performScrollToKey(key)
    }

    private fun render(
        continueReading: List<ContinueReadingItem>? = listOf(hero, second),
        recentlyAdded: List<MangaEntity>? = listOf(addedBook),
        completed: List<MangaEntity>? = listOf(doneBook),
        libraryCount: Int? = 4,
        favoriteCount: Int? = 2,
        todayMinutes: Int = 15,
        mode: String = ThemeOption.DARK,
        fontScale: Float = 1f,
    ) {
        ui.setContent {
            JiyuTheme(mode = mode, fontScale = fontScale) {
                LibraryClassicContent(
                    continueReading = continueReading,
                    recentlyAdded = recentlyAdded,
                    completed = completed,
                    chapterCounts = null,
                    libraryCount = libraryCount,
                    favoriteCount = favoriteCount,
                    todayReadingMinutes = todayMinutes,
                    searchQuery = query,
                    searchResults = searchResults,
                    onSearchQuery = { query = it },
                    onOpenManga = { events += "detail:$it" },
                    onResume = { events += "resume:${it.id}" },
                    onOpenBrowse = { events += "browse" },
                    onOpenSettings = { events += "settings" },
                    onOpenStats = { events += "stats" },
                    onOpenSection = { events += "section:${it.name}" },
                    onFavorite = { events += "favorite:${it.id}" },
                    onRemove = { events += "remove:${it.id}" },
                )
            }
        }
    }

    @Test
    fun `nullable loading state shows spinner and never flashes empty library`() {
        render(continueReading = null, recentlyAdded = null, completed = null, libraryCount = null, favoriteCount = null)
        ui.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        ui.onNodeWithText(text(R.string.library_empty_title)).assertDoesNotExist()
        ui.onNodeWithText(text(R.string.library_browse_manga_button)).assertDoesNotExist()
    }

    @Test
    fun `confirmed empty library shows classic empty state and browse CTA`() {
        render(continueReading = emptyList(), recentlyAdded = emptyList(), completed = emptyList(), libraryCount = 0, favoriteCount = 0)
        ui.onNodeWithText(text(R.string.library_empty_title)).assertIsDisplayed()
        ui.onNodeWithText(text(R.string.library_browse_manga_button)).performClick()
        assertEquals(listOf("browse"), events)
    }

    @Test
    fun `hero, stats, carousels, section links and settings route to the expected callbacks`() {
        render()
        // Ozubené kolo nastavení bylo z hlavičky nahrazeno tužkou stylu (nastavení
        // žije v docku) - proto test routuje přímo přes pokračování.
        ui.onNodeWithText(text(R.string.detail_continue_short)).performClick()
        ui.onNodeWithContentDescription(text(R.string.detail_add_favorite)).performClick()
        scrollGridTo("classic_stats")
        ui.onNodeWithText(text(R.string.library_stats_books)).performClick()
        scrollGridTo("classic_carousel_continue")
        ui.onNodeWithText("Second Shelf").performClick()
        ui.onAllNodesWithText(text(R.string.library_show_all)).onFirst().performClick()
        scrollGridTo("classic_carousel_added")
        ui.onNodeWithText("Fresh Added").performClick()
        scrollGridTo("classic_carousel_completed")
        ui.onNodeWithText("Finished Tale").performClick()

        assertEquals(
            listOf(
                "resume:a",
                "favorite:a",
                "stats",
                "detail:b",
                "section:CONTINUE_READING",
                "detail:c",
                "detail:d",
            ),
            events,
        )
    }

    @Test
    fun `long press on carousel cards and search results asks for removal without navigating`() {
        render()
        scrollGridTo("classic_carousel_continue")
        ui.onNodeWithText("Second Shelf").performTouchInput { longClick() }
        scrollGridTo("classic_carousel_added")
        ui.onNodeWithText("Fresh Added").performTouchInput { longClick() }
        assertEquals(listOf("remove:b", "remove:c"), events)

        events.clear()
        searchResults = listOf(addedBook)
        query = "Fresh"
        ui.waitForIdle()
        ui.onNodeWithText("Fresh Added").performTouchInput { longClick() }
        assertEquals(listOf("remove:c"), events)
    }

    @Test
    fun `search loading, empty results and clearing keep the same focused input`() {
        searchResults = null
        render()
        val input = ui.onNode(hasSetTextAction())
        input.performClick().performTextInput("x")
        // JIYU-105: při null výsledcích zobrazí spinner místo falešného "Nic nenalezeno"
        ui.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        ui.onNodeWithText(text(R.string.library_nothing_found)).assertDoesNotExist()
        input.assertIsFocused()

        searchResults = emptyList()
        ui.waitForIdle()
        ui.onNodeWithText(text(R.string.library_nothing_found)).assertIsDisplayed()
        input.assertIsFocused().performTextInput("y")
        assertEquals("xy", query)

        ui.onNodeWithContentDescription(text(R.string.common_clear)).performClick()
        input.assertIsFocused()
        ui.onNodeWithText(text(R.string.library_search_placeholder)).assertIsDisplayed()
    }

    @Test
    fun `duplicate ids in carousels or search results do not crash Lazy containers`() {
        render(
            continueReading = listOf(hero, hero),
            recentlyAdded = listOf(addedBook, addedBook),
            completed = listOf(doneBook, doneBook),
        )
        scrollGridTo("classic_carousel_added")
        ui.onNodeWithText("Fresh Added").assertIsDisplayed()
        scrollGridTo("classic_carousel_completed")
        ui.onNodeWithText("Finished Tale").assertIsDisplayed()

        searchResults = listOf(addedBook, addedBook)
        query = "Fresh"
        ui.waitForIdle()
        ui.onNodeWithText("Fresh Added").assertIsDisplayed()
    }

    @Test
    fun `continue reading card play button resumes directly and supports long-press removal`() {
        render()
        scrollGridTo("classic_carousel_continue")
        val playButtons = ui.onAllNodesWithContentDescription(text(R.string.action_continue_reading))
        playButtons[1].performClick()
        playButtons[1].performTouchInput { longClick() }
        assertEquals(listOf("resume:b", "remove:b"), events)
    }

    @Test
    @Config(qualifiers = "cs-w320dp-h700dp-xhdpi")
    fun `large text on narrow display keeps hero continue and favorite reachable in light theme`() {
        render(mode = ThemeOption.LIGHT, fontScale = 1.4f)
        ui.onNodeWithText(text(R.string.detail_continue_short)).performScrollTo().assertIsDisplayed().performClick()
        ui.onNodeWithContentDescription(text(R.string.detail_add_favorite)).performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("resume:a", "favorite:a"), events)
    }
}
