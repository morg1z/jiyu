package com.haise.jiyu.ui.navigation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.themedAccentSurface
import com.haise.jiyu.ui.theme.useGlassStyle
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.Bookmark
import compose.icons.tablericons.ChevronDown
import compose.icons.tablericons.Flame
import compose.icons.tablericons.Stack
import compose.icons.tablericons.World

data class BrowseModeSwitcherState(
    val activeMode: String,
    val enabledCount: Int,
    val onOpenPicker: () -> Unit,
)

val LocalBrowseModeSwitcher = staticCompositionLocalOf<BrowseModeSwitcherState?> { null }

private fun modeIcon(mode: String): ImageVector = when (mode) {
    AppMode.COMICK -> TablerIcons.Book
    AppMode.NOVEL -> TablerIcons.Bookmark
    AppMode.COMIC -> TablerIcons.Stack
    AppMode.ADULT -> TablerIcons.Flame
    else -> TablerIcons.World
}

private fun modeShortLabelRes(mode: String): Int = when (mode) {
    AppMode.COMICK -> R.string.browse_mode_short_comick
    AppMode.NOVEL -> R.string.browse_mode_short_novel
    AppMode.COMIC -> R.string.browse_mode_short_comic
    AppMode.ADULT -> R.string.browse_mode_short_adult
    else -> R.string.browse_mode_short_sources
}

/**
 * Compact header pill that exposes the aggregated-mode switcher visibly in every
 * Browse/Home header while keeping the long-press shortcut on the dock tab intact.
 */
@Composable
fun BrowseModePill(
    modifier: Modifier = Modifier,
    compactWhenNarrow: Boolean = false,
) {
    val state = LocalBrowseModeSwitcher.current ?: return
    val contentColor = if (useGlassStyle) LibraryGlass.ink else GlowViolet
    val showLabel = !compactWhenNarrow || LocalConfiguration.current.screenWidthDp >= 412
    val modeLabel = stringResource(modeShortLabelRes(state.activeMode))
    val contentDesc = stringResource(R.string.browse_mode_pill_cd, modeLabel)
    Row(
        modifier = modifier
            .height(30.dp)
            .testTag("browse_mode_pill")
            .themedAccentSurface(CircleShape, intensity = 0.28f)
            .clip(CircleShape)
            .clickable(
                role = Role.Button,
                onClickLabel = contentDesc,
                onClick = state.onOpenPicker,
            )
            .padding(horizontal = if (showLabel) 9.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = modeIcon(state.activeMode),
            contentDescription = if (showLabel) null else contentDesc,
            tint = contentColor,
            modifier = Modifier.size(14.dp),
        )
        if (showLabel) {
            Text(
                text = modeLabel,
                color = contentColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = TablerIcons.ChevronDown,
            contentDescription = null,
            tint = contentColor.copy(alpha = 0.8f),
            modifier = Modifier.size(12.dp),
        )
    }
}
