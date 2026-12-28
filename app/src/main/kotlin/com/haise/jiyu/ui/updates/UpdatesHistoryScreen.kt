package com.haise.jiyu.ui.updates

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.haise.jiyu.R
import com.haise.jiyu.settings.StylePages
import com.haise.jiyu.ui.history.HistoryScreen
import com.haise.jiyu.ui.theme.GlassSegments
import com.haise.jiyu.ui.theme.JiyuMotion
import com.haise.jiyu.ui.theme.ScreenTitleRow
import com.haise.jiyu.ui.theme.StyleTogglePencil
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.useGlassStyle
import compose.icons.TablerIcons
import compose.icons.tablericons.Bell
import compose.icons.tablericons.History

/**
 * Sloučená obrazovka Novinky + Historie se segmentovým přepínačem nahoře.
 * Každá záložka si drží vlastní pozici seznamu i filtr a při přepnutí plynule
 * přejíždí ve směru liquid kapky.
 */
@Composable
fun UpdatesHistoryScreen(
    onOpenChapter: (chapterId: String) -> Unit,
    onOpenManga: (mangaId: String) -> Unit,
    initialSegment: Int = 0,
) {
    var segment by rememberSaveable { mutableIntStateOf(initialSegment) }
    val savedState = rememberSaveableStateHolder()
    val move = JiyuMotion.allowMovement()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .screenCanvas()
            .statusBarsPadding(),
    ) {
        if (useGlassStyle) {
            ScreenTitleRow(
                stringResource(R.string.activity_heading),
                Modifier.padding(horizontal = 16.dp),
            ) {
                StyleTogglePencil(StylePages.UPDATES)
            }
            GlassSegments(
                stringResource(R.string.main_screen_tab_updates), stringResource(R.string.main_screen_tab_history),
                segment == 1, { segment = if (it) 1 else 0 }, Modifier.padding(horizontal = 14.dp),
                TablerIcons.Bell, TablerIcons.History,
            )
        } else {
            ScreenTitleRow(
                stringResource(R.string.activity_heading),
                Modifier.padding(horizontal = 16.dp),
            ) {
                StyleTogglePencil(StylePages.UPDATES, tint = TextSecondary)
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
            ) {
                GlassSegments(
                    stringResource(R.string.main_screen_tab_updates),
                    stringResource(R.string.main_screen_tab_history),
                    segment == 1, { segment = if (it) 1 else 0 },
                    Modifier.weight(1f),
                    TablerIcons.Bell, TablerIcons.History,
                )
            }
        }

        AnimatedContent(
            targetState = segment,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            transitionSpec = {
                if (!move) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    val dir = if (targetState > initialState) 1 else -1
                    (slideInHorizontally(JiyuMotion.screenEnterOffset) { (it * 0.08f * dir).toInt() } +
                        fadeIn(JiyuMotion.screenEnterFloat)) togetherWith
                        (slideOutHorizontally(JiyuMotion.screenExitOffset) { -(it * 0.06f * dir).toInt() } +
                            fadeOut(JiyuMotion.screenExitFloat))
                }
            },
            label = "updates_history_segment",
        ) { activeSegment ->
            savedState.SaveableStateProvider(activeSegment) {
                when (activeSegment) {
                    0 -> UpdatesScreen(
                        onOpenChapter = onOpenChapter,
                        onOpenManga = onOpenManga,
                        embedded = true,
                    )
                    else -> HistoryScreen(
                        onResumeReading = onOpenChapter,
                        onOpenManga = onOpenManga,
                        embedded = true,
                    )
                }
            }
        }
    }
}
