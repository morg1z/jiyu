package com.haise.jiyu.ui.updates

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.settings.ThemeOption
import com.haise.jiyu.ui.history.HistoryGroup
import com.haise.jiyu.ui.history.HistoryScreen
import com.haise.jiyu.ui.history.HistoryViewModel
import com.haise.jiyu.ui.theme.JiyuTheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "cs-w320dp-h720dp-xhdpi")
class HistoryStyleTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `both sessions of the same chapter stay visible and actionable across style changes`() {
        val first = ReadHistoryEntity(1, "chapter", "book", "Title", null, "Chapter 1", 60_000)
        val repeat = first.copy(id = 2, readAt = 120_000)
        val vm = mockk<HistoryViewModel>()
        every { vm.groups } returns MutableStateFlow(listOf(HistoryGroup("Today", listOf(repeat, first))))
        every { vm.searchQuery } returns MutableStateFlow("")
        val glass = mutableStateOf(true)
        val opened = mutableListOf<String>()
        ui.setContent {
            JiyuTheme(mode = ThemeOption.DARK, glassStyle = glass.value) {
                HistoryScreen(onResumeReading = { opened += it }, viewModel = vm, embedded = true)
            }
        }
        for (style in listOf(true, false)) {
            ui.runOnIdle { glass.value = style }
            ui.onNodeWithText("Today").assertIsDisplayed()
            val events = ui.onAllNodesWithText(first.chapterName)
            events.assertCountEquals(2)
            events[0].assertIsDisplayed().performClick()
            events[1].assertIsDisplayed().performClick()
        }
        ui.runOnIdle { assertEquals(List(4) { first.chapterId }, opened) }
    }
}
