package com.haise.jiyu.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Karty reagovaly jen na dotyk - pro TalkBack nebyly tlačítkem a nešly otevřít (audit UI-08). */
@RunWith(RobolectricTestRunner::class)
class PlainClickableTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `card can be opened and long pressed without touch`() {
        val events = mutableListOf<String>()
        composeRule.setContent {
            Box(Modifier.size(80.dp).plainCombinedClickable(onLongClick = { events += "long" }) { events += "tap" }) { Text("Card") }
        }

        val card = composeRule.onNodeWithText("Card").assertHasClickAction()
        card.performSemanticsAction(SemanticsActions.OnClick)
        card.performSemanticsAction(SemanticsActions.OnLongClick)

        assertEquals(listOf("tap", "long"), events)
    }

    @Test
    fun `plain control is announced as clickable`() {
        var clicks = 0
        composeRule.setContent { Box(Modifier.size(80.dp).plainClickable { clicks++ }) { Text("Filter") } }

        composeRule.onNodeWithText("Filter").assertHasClickAction().performSemanticsAction(SemanticsActions.OnClick)

        assertEquals(1, clicks)
    }
}
