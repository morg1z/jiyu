package com.haise.jiyu.ui.updates

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.ui.history.HistoryScreen
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.StyleTogglePencil
import com.haise.jiyu.ui.theme.GlassHeading
import com.haise.jiyu.ui.theme.ScreenTitleRow
import com.haise.jiyu.ui.theme.GlassSegments
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.settings.StylePages
import compose.icons.TablerIcons
import compose.icons.tablericons.Bell
import compose.icons.tablericons.History

/**
 * Sloučená obrazovka Novinky + Historie se segmentovým přepínačem nahoře.
 * Vznikla z uživatelského požadavku: dock má omezený počet slotů, Nastavení
 * je častější cíl než Historie — historie proto žije jako druhý segment
 * v oznámeních. Deep link na Routes.HISTORY sem naviguje s initialSegment = 1.
 *
 * Každá záložka si drží vlastní pozici seznamu i filtr.
 */
@Composable
fun UpdatesHistoryScreen(
    onOpenChapter: (chapterId: String) -> Unit,
    onOpenManga: (mangaId: String) -> Unit,
    initialSegment: Int = 0,
) {
    var segment by rememberSaveable { mutableIntStateOf(initialSegment) }
    val savedState = rememberSaveableStateHolder()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .screenCanvas()
            .statusBarsPadding(),
    ) {
        if (useGlassStyle) {
            // Referencni umisteni titulku pro celou appku - sdilene pres ScreenTitleRow
            // (text zacina 12.dp pod stavovou listou). Horizontalni 18.dp zustava.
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
            // Klasika ma STEJNOU hlavickovou strukturu jako glass: nejdriv titulkovy
            // radek v jednotne metrice, pak segmenty (pozadavek uzivatele 2026-12-25:
            // rozlozeni stranek je style-invariantni, lisi se jen vizualni chrome).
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

        savedState.SaveableStateProvider(segment) {
            when (segment) {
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
