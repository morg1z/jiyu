package com.haise.jiyu.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import compose.icons.TablerIcons
import compose.icons.tablericons.Clock
import compose.icons.tablericons.Flame

internal val choiceShape get() = if (useGlassStyle) RoundedCornerShape(10.dp) else CircleShape

@Composable
internal fun GlassSegments(
    first: String,
    second: String,
    secondSelected: Boolean,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    firstIcon: ImageVector? = null,
    secondIcon: ImageVector? = null,
    compact: Boolean = false,
) {
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val iconsFit = maxWidth >= (if (compact) 260.dp else 310.dp) * LocalDensity.current.fontScale
        val track = if (compact) Modifier.width(IntrinsicSize.Max)
            else Modifier.fillMaxWidth().glassPanel(RoundedCornerShape(14.dp)).padding(4.dp)
        Row(
            track.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(2) { index ->
                val right = index == 1
                val selected = right == secondSelected
                val icon = if (right) secondIcon else firstIcon
                val tint = if (selected) Color.White else LibraryGlass.secondary
                val shape = RoundedCornerShape(if (compact) 9.dp else 10.dp)
                val panel = when {
                    selected -> Modifier.glassPanel(shape, LibraryGlass.accentFill(0.85f), LibraryGlass.accentRim)
                    compact -> Modifier.glassPanel(shape)
                    else -> Modifier.clip(shape)
                }
                Row(
                    Modifier.weight(1f)
                        .clip(shape)
                        .selectable(selected, role = Role.Tab, onClick = { if (!selected) onSelect(right) })
                        // The compact panel is 36 dp high inside a 48 dp tap target.
                        .padding(vertical = if (compact) 6.dp else 0.dp)
                        .then(panel)
                        .heightIn(min = if (compact) 36.dp else 48.dp)
                        .padding(horizontal = if (compact) 14.dp else 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp, Alignment.CenterHorizontally),
                ) {
                    if (iconsFit && icon != null) Icon(icon, null, Modifier.size(if (compact) 15.dp else 18.dp), tint)
                    Text(
                        text = if (right) second else first,
                        color = tint,
                        style = MaterialTheme.typography.bodyMedium,
                        fontSize = if (compact) 13.sp else 14.sp,
                        fontWeight = if (compact) FontWeight.SemiBold else if (selected) FontWeight.Bold else FontWeight.Medium,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
internal fun CatalogSegments(latest: Boolean, onSelect: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    GlassSegments(
        stringResource(R.string.source_browse_popular),
        stringResource(R.string.source_browse_latest),
        latest, onSelect, modifier, TablerIcons.Flame, TablerIcons.Clock,
        compact = true,
    )
}

@Composable
internal fun GlassHeading(text: String, modifier: Modifier = Modifier, page: Boolean = false) {
    val accent = LibraryGlass.highlight
    Row(
        modifier.semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (page) {
            Canvas(Modifier.size(18.dp, 30.dp)) {
                drawPath(Path().apply {
                    moveTo(0f, size.height)
                    lineTo(size.width * 0.6f, 0f)
                    lineTo(size.width, 0f)
                    close()
                }, accent)
            }
        } else {
            Spacer(Modifier.size(4.dp, 18.dp).background(accent, CircleShape))
        }
        Text(
            text, color = LibraryGlass.ink,
            style = if (page) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium,
            fontSize = if (page) 24.sp else 17.sp,
            fontWeight = FontWeight.ExtraBold,
        )
    }
}

internal fun Modifier.glassCard() = if (useGlassStyle) {
    padding(horizontal = 14.dp, vertical = 4.dp).glassPanel(RoundedCornerShape(15.dp))
} else this
