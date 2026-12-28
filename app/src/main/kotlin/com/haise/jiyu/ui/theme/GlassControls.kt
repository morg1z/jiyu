package com.haise.jiyu.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.util.lerp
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
) {
    val density = LocalDensity.current
    val move = JiyuMotion.allowMovement()
    // Jednotna kompaktni geometrie pro OBA styly (prani uzivatele 2026-12): reference je
    // maly Title/Source prepinac v Prochazet.
    //   glass   = glassPanel track + liquid akcentova kapka (vizualni identita)
    //   classic = NightBlue track + jemny border, indikator violet fill jako referencni chipy
    val glass = useGlassStyle
    val trackShape = RoundedCornerShape(12.dp)
    val segmentShape = RoundedCornerShape(9.dp)
    val classicTrack = Modifier
        .clip(trackShape)
        .background(NightBlue)
        .border(1.dp, CardBorder, trackShape)
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val iconsFit = maxWidth >= 240.dp * density.fontScale
        Box(
            (if (glass) Modifier.glassPanel(trackShape) else classicTrack)
                .fillMaxWidth()
                .selectableGroup()
        ) {
            Box(Modifier.padding(3.dp)) {
                // Pozice segmentu vuci tomuto boxu - Row je jedine dite na (0,0), takze
                // positionInParent segmentu sedi na souradnice indikatoru.
                var firstBounds by remember { mutableStateOf<Rect?>(null) }
                var secondBounds by remember { mutableStateOf<Rect?>(null) }
                val fraction = remember { Animatable(if (secondSelected) 1f else 0f) }
                LaunchedEffect(secondSelected, move, glass) {
                    val target = if (secondSelected) 1f else 0f
                    if (!move) {
                        fraction.snapTo(target)
                    } else {
                        // Pruzina kvuli prerusitelnosti - rychle preklepnuti zpet nese
                        // rychlost zpet do kapky misto restartu z nuly.
                        fraction.animateTo(
                            target,
                            if (glass) JiyuMotion.liquidSpring() else JiyuMotion.smoothSpring(),
                        )
                    }
                }
                val start = firstBounds
                val end = secondBounds
                if (start != null && end != null && start.width > 0f && start.height > 0f) {
                    val indicatorModifier = if (glass) {
                        Modifier.glassPanel(segmentShape, LibraryGlass.accentFill(0.85f), LibraryGlass.accentRim)
                    } else {
                        Modifier
                            .clip(segmentShape)
                            .background(Violet.copy(alpha = 0.25f))
                            .border(1.dp, Violet, segmentShape)
                    }
                    // Celá animace pozice, rozměru i liquid deformace běží výhradně v GPU
                    // draw-fázi (graphicsLayer) - 0 rekompozic a 0 relayoutů při 120 Hz.
                    Box(
                        Modifier
                            .size(
                                width = with(density) { start.width.toDp() },
                                height = with(density) { start.height.toDp() },
                            )
                            .graphicsLayer {
                                val f = fraction.value
                                val cx = lerp(start.left + start.width * 0.5f, end.left + end.width * 0.5f, f)
                                val cy = lerp(start.top + start.height * 0.5f, end.top + end.height * 0.5f, f)
                                val w = lerp(start.width, end.width, f)
                                val h = lerp(start.height, end.height, f)
                                val deform = if (glass && move) {
                                    JiyuMotion.liquidDeform(fraction.velocity)
                                } else {
                                    LiquidDeform(1f, 1f)
                                }
                                translationX = cx - start.width * 0.5f
                                translationY = cy - start.height * 0.5f
                                scaleX = (w / start.width) * deform.scaleX
                                scaleY = (h / start.height) * deform.scaleY
                            }
                            .then(indicatorModifier),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    repeat(2) { index ->
                        val right = index == 1
                        val selected = right == secondSelected
                        val icon = if (right) secondIcon else firstIcon
                        val targetTint = when {
                            glass -> if (selected) Color.White else LibraryGlass.secondary
                            else -> if (selected) Violet else TextSecondary
                        }
                        val tint by animateColorAsState(
                            targetValue = targetTint,
                            animationSpec = JiyuMotion.colorSpec,
                            label = "segment_tint",
                        )
                        Row(
                            Modifier.weight(1f)
                                .onGloballyPositioned { coords ->
                                    val rect = Rect(coords.positionInParent(), coords.size.toSize())
                                    if (right) {
                                        if (secondBounds != rect) secondBounds = rect
                                    } else {
                                        if (firstBounds != rect) firstBounds = rect
                                    }
                                }
                                .clip(segmentShape)
                                .selectable(selected, role = Role.Tab, onClick = { if (!selected) onSelect(right) })
                                .heightIn(min = 30.dp)
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                        ) {
                            if (iconsFit && icon != null) Icon(icon, null, Modifier.size(14.dp), tint)
                            Text(
                                text = if (right) second else first,
                                color = tint,
                                style = MaterialTheme.typography.bodyMedium,
                                fontSize = 12.5.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Ikonkova dvojpolohova varianta liquid prepinace (napr. Seznam/Mrizka v MyList).
 * Fixni geometrie - dva ctvercove sloty 38.dp s mezerou 6.dp - takze draha kapky
 * je znama predem a cela animace je jeden graphicsLayer transform (GPU).
 * Stopa zabira stejnych 82.dp jako puvodni dvojice samostatnych policek, takze
 * zapadne presne do 48dp filtr-listy.
 */
@Composable
internal fun GlassIconSegments(
    firstIcon: ImageVector,
    firstDescription: String,
    secondIcon: ImageVector,
    secondDescription: String,
    secondSelected: Boolean,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val move = JiyuMotion.allowMovement()
    val slot = 38.dp
    val gap = 6.dp
    val slotShape = RoundedCornerShape(10.dp)
    Box(modifier.glassPanel(RoundedCornerShape(12.dp)).selectableGroup()) {
        Box(Modifier.padding(3.dp)) {
            val fraction = remember { Animatable(if (secondSelected) 1f else 0f) }
            LaunchedEffect(secondSelected, move) {
                val target = if (secondSelected) 1f else 0f
                if (!move) fraction.snapTo(target)
                else fraction.animateTo(target, JiyuMotion.liquidSpring())
            }
            val travelPx = with(density) { (slot + gap).toPx() }
            Box(
                Modifier
                    .size(slot)
                    .graphicsLayer {
                        translationX = travelPx * fraction.value
                        val deform = if (move) JiyuMotion.liquidDeform(fraction.velocity) else LiquidDeform(1f, 1f)
                        scaleX = deform.scaleX
                        scaleY = deform.scaleY
                    }
                    .glassPanel(slotShape, LibraryGlass.accentFill(0.85f), LibraryGlass.accentRim),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                repeat(2) { index ->
                    val right = index == 1
                    val selected = right == secondSelected
                    val icon = if (right) secondIcon else firstIcon
                    val description = if (right) secondDescription else firstDescription
                    val tint by animateColorAsState(
                        targetValue = if (selected) Color.White else LibraryGlass.secondary,
                        animationSpec = JiyuMotion.colorSpec,
                        label = "icon_segment_tint",
                    )
                    val iconScale = animateFloatAsState(
                        targetValue = if (selected && move) 1.07f else 1f,
                        animationSpec = JiyuMotion.smoothSpring(),
                        label = "icon_segment_scale",
                    )
                    Box(
                        Modifier
                            .size(slot)
                            .clip(slotShape)
                            .selectable(selected, role = Role.Tab, onClick = { if (!selected) onSelect(right) }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            icon,
                            description,
                            Modifier.size(20.dp).graphicsLayer {
                                scaleX = iconScale.value
                                scaleY = iconScale.value
                            },
                            tint = tint,
                        )
                    }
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
        // U page nadpisu zadny ornament - sikma carka odstranena na prani uzivatele;
        // malym podnadpisum zustava tenka svisla carecka.
        if (!page) {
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

/**
 * Jednotny radek titulku obrazovky - referencni metrika je obrazovka Aktivita
 * (prani uzivatele 2026-12: vsechny nadpisy stranek ve STEJNE vysce jako Aktivita).
 */
@Composable
fun ScreenTitleRow(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    val metrics = MaterialTheme.typography.headlineMedium.copy(
        fontSize = 24.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 2.sp,
    )
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = title,
            style = if (useGlassStyle) metrics.copy(color = LibraryGlass.ink) else metrics.copy(brush = titleGradient),
            maxLines = 1,
            modifier = Modifier.weight(1f).padding(vertical = 12.dp)
                .semantics(mergeDescendants = true) { heading() },
        )
        trailing()
    }
}

internal fun Modifier.glassCard() = if (useGlassStyle) {
    padding(horizontal = 14.dp, vertical = 4.dp).glassPanel(RoundedCornerShape(15.dp))
} else this
