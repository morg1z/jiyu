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
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.screenGradient

/**
 * Sloučená obrazovka Novinky + Historie se segmentovým přepínačem nahoře.
 * Vznikla z uživatelského požadavku: dock má omezený počet slotů, Nastavení
 * je častější cíl než Historie — historie proto žije jako druhý segment
 * v oznámeních. Deep link na Routes.HISTORY sem naviguje s initialSegment = 1.
 *
 * Obsah segmentů se při přepnutí znovu vytvoří (scroll pozice se nezachová) -
 * stejné chování jako přepnutí záložek v docku po grace period; ViewModely
 * přežijí (jsou scopnuté na nav entry), takže data se nenačítají znovu.
 */
@Composable
fun UpdatesHistoryScreen(
    onOpenChapter: (chapterId: String) -> Unit,
    onOpenManga: (mangaId: String) -> Unit,
    initialSegment: Int = 0,
) {
    var segment by rememberSaveable { mutableIntStateOf(initialSegment) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(screenGradient)
            .statusBarsPadding(),
    ) {
        // Segmentový přepínač - slim glass pilulka v centru, konzistentní s dockem.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
        ) {
            Row(
                modifier = Modifier
                    .glassPanel(CircleShape)
                    .padding(3.dp)
                    .selectableGroup(),
            ) {
                listOf(
                    stringResource(R.string.main_screen_tab_updates),
                    stringResource(R.string.main_screen_tab_history),
                ).forEachIndexed { index, label ->
                    val active = segment == index
                    Box(
                        modifier = Modifier
                            .selectable(
                                selected = active,
                                onClick = { segment = index },
                                role = Role.Tab,
                            )
                            .then(
                                if (active) Modifier.glassPanel(CircleShape, LibraryGlass.accentFill(0.65f), LibraryGlass.accentRim)
                                else Modifier
                            )
                            .padding(horizontal = 18.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            color = if (active) androidx.compose.ui.graphics.Color.White else LibraryGlass.secondary,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }

        Box(modifier = Modifier.weight(1f)) {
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
