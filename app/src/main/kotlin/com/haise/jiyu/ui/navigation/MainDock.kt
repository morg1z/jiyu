package com.haise.jiyu.ui.navigation

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.ui.theme.JiyuMotion
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.glassPanel
import compose.icons.TablerIcons
import compose.icons.tablericons.Bell
import compose.icons.tablericons.Book
import compose.icons.tablericons.Settings
import compose.icons.tablericons.ListCheck
import compose.icons.tablericons.Search

internal data class NavTab(val route: String, @param:StringRes val label: Int, val icon: ImageVector)

private val DockLabelSize = TextAutoSize.StepBased(minFontSize = 7.5.sp, maxFontSize = 9.5.sp, stepSize = 0.25.sp)

@Composable
internal fun mainTabs(appMode: String) = remember(appMode) {
    listOf(
        NavTab(Routes.LIBRARY, R.string.main_screen_tab_library, TablerIcons.Book),
        NavTab(Routes.MY_LIST, R.string.main_screen_tab_list, TablerIcons.ListCheck),
        NavTab(Routes.browseRoute(appMode), R.string.main_screen_tab_browse, TablerIcons.Search),
        NavTab(Routes.UPDATES, R.string.main_screen_tab_updates, TablerIcons.Bell),
        // Nastaveni zabralo slot po Historii - ta se presunula jako segment do
        // obrazovky Novinky (viz UpdatesHistoryScreen), deep linky na Routes.HISTORY dal funguji.
        NavTab(Routes.SETTINGS, R.string.main_screen_tab_settings, TablerIcons.Settings),
    )
}

@Composable
internal fun MainDock(
    tabs: List<NavTab>,
    selectedRoute: String,
    newChaptersCount: Int,
    onBrowseLongClick: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val insets = WindowInsets.navigationBars.union(WindowInsets.displayCutout)
    val navBottom = insets.asPaddingValues().calculateBottomPadding()
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val index = tabs.indexOfFirst { it.route == selectedRoute }.coerceAtLeast(0)
    // Liquid pohyb: pruzina (ne tween) - rychle preklepnuti na jiny tab nese rychlost
    // zpet do kapky misto restartu, a velocity z ni pohani squash-and-stretch nize.
    // Pozice je v jednotkach indexu tabu (0..N-1), takze skok pres vice tabu kapku
    // natahne vic - presne jako voda, co ma dalško letet.
    val move = JiyuMotion.allowMovement()
    val position = remember { Animatable(index.toFloat()) }
    LaunchedEffect(index, move) {
        val target = index.toFloat()
        if (!move) position.snapTo(target)
        else position.animateTo(target, spring(dampingRatio = JiyuMotion.liquidDamping, stiffness = JiyuMotion.liquidStiffness))
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().windowInsetsPadding(insets.only(WindowInsetsSides.Horizontal)),
        contentAlignment = Alignment.Center,
    ) {
        val compact = maxHeight < 800.dp
        val tightLabels = maxWidth < 350.dp * LocalDensity.current.fontScale
        // Plovouci pilulka: sklo jen tesne kolem ikon, nic dal. Kolem i pod pilulkou
        // zustava videt pozadi obrazovky - zadny pruh. Pilulka je o kousek nad gest zonou.
        val bottomGap = navBottom + 12.dp
        Box(
            Modifier.widthIn(max = 560.dp).fillMaxWidth()
                .padding(start = 8.dp, end = 8.dp, top = if (compact) 4.dp else 8.dp, bottom = bottomGap)
                .shadow(12.dp, CircleShape)
                .glassPanel(CircleShape)
                .padding(horizontal = if (tightLabels) 5.dp else 10.dp, vertical = 3.dp),
        ) {
            // Only the highlight moves. Hit regions, badge and labels never shift.
            Box(Modifier.matchParentSize().padding(vertical = if (tightLabels) 2.dp else 5.dp)) {
                Box(
                    Modifier.fillMaxHeight().fillMaxWidth(1f / tabs.size)
                        .graphicsLayer {
                            translationX = direction * size.width * position.value
                            // Kapka se natahne ve smeru letu a splostne na vysku (zachovani
                            // objemu); pri dosednuti velocity -> 0 a zase sedne. Cte se v
                            // bloku, ktery se kazdy snimek prepocte diky position.value.
                            val stretch = if (!move) 1f else 1f + minOf(kotlin.math.abs(position.velocity) * JiyuMotion.liquidStretchPerVelocity, JiyuMotion.liquidMaxStretch)
                            scaleX = stretch
                            scaleY = 1f - (stretch - 1f) * 0.5f
                        }
                        .glassPanel(CircleShape, LibraryGlass.accentFill(0.65f), LibraryGlass.accentRim),
                )
            }
            Row(
                Modifier.fillMaxWidth().selectableGroup(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEachIndexed { i, tab ->
                    val active = index == i
                    val isBrowse = tab.label == R.string.main_screen_tab_browse
                    val tint = if (active) Color.White else LibraryGlass.secondary
                    Column(
                        Modifier.weight(1f).heightIn(min = if (tightLabels) 52.dp else 48.dp)
                            // mergeDescendants: the label text and the selected state share
                            // one accessibility node, so TalkBack/tests read "Knihovna, selected".
                            .semantics(mergeDescendants = true) { selected = active }
                            .combinedClickable(
                                interactionSource = null, indication = ripple(bounded = false, radius = 24.dp),
                                role = Role.Tab,
                                onClick = { onSelect(tab.route) },
                                onLongClickLabel = if (isBrowse) stringResource(R.string.browse_mode_sheet_title) else null,
                                onLongClick = if (isBrowse) onBrowseLongClick else null,
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        BadgedBox(
                            badge = {
                                if (tab.route == Routes.UPDATES && newChaptersCount > 0) {
                                    Badge(
                                        modifier = Modifier.offset(x = 3.dp, y = (-2).dp),
                                        containerColor = Color(0xFFF05B6A), contentColor = Color.White,
                                    ) {
                                        Text(
                                            if (newChaptersCount > 99) "99+" else "$newChaptersCount",
                                            fontSize = 9.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                            },
                        ) {
                            Icon(tab.icon, contentDescription = null, Modifier.size(21.dp), tint)
                        }
                        Text(
                            stringResource(tab.label),
                            modifier = Modifier.padding(horizontal = 3.dp),
                            autoSize = DockLabelSize, lineHeight = 12.sp, letterSpacing = 0.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            color = tint, textAlign = TextAlign.Center,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
