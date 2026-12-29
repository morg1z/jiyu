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
import androidx.compose.foundation.layout.offset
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
import androidx.compose.ui.graphics.Shape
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

/**
 * Sdílený povrch karty/kontejneru se STEJNOU geometrií v obou stylech - liší se jen
 * vizuální design: skleněný (`glassPanel`) vs klasický (`NightBlue` + `CardBorder`).
 */
internal fun Modifier.themedSurface(shape: Shape = RoundedCornerShape(15.dp)): Modifier =
    if (useGlassStyle) glassPanel(shape)
    else clip(shape).background(NightBlue).border(1.dp, CardBorder, shape)

/**
 * Sdílený zvýrazněný povrch (např. karta účtu v Nastavení, hero přehled ve Statistikách):
 * stejná geometrie v obou stylech, liší se jen výplň/okraj.
 */
internal fun Modifier.themedAccentSurface(
    shape: Shape = RoundedCornerShape(16.dp),
    intensity: Float = 0.48f,
): Modifier = if (useGlassStyle) {
    glassPanel(shape, LibraryGlass.accentFill(intensity))
} else {
    clip(shape).background(GlowViolet.copy(alpha = 0.16f)).border(1.dp, GlowViolet.copy(alpha = 0.35f), shape)
}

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
    // Jednotna kompaktni geometrie pro OBA styly:
    //   glass   = glassPanel track + liquid akcentova kapka
    //   classic = NightBlue track + jemny border, klouzavy violet indikator
    val glass = useGlassStyle
    val trackShape = RoundedCornerShape(12.dp)
    val segmentShape = RoundedCornerShape(9.dp)
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val iconsFit = maxWidth >= 240.dp * density.fontScale
        Box(
            Modifier
                .themedSurface(trackShape)
                .fillMaxWidth()
                .selectableGroup()
        ) {
            Box(Modifier.padding(3.dp)) {
                var firstBounds by remember { mutableStateOf<Rect?>(null) }
                var secondBounds by remember { mutableStateOf<Rect?>(null) }
                val fraction = remember { Animatable(if (secondSelected) 1f else 0f) }
                LaunchedEffect(secondSelected, move, glass) {
                    val target = if (secondSelected) 1f else 0f
                    if (!move) {
                        fraction.snapTo(target)
                    } else {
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
 * Ikonková dvojpolohová varianta přepínače (např. Mřížka/Seznam v MyList) se shodnou
 * geometrií v obou stylech - dva sloty 38.dp s mezerou 6.dp a klouzavým indikátorem
 * v GPU draw-fázi (liquid deformace ve skleněném stylu, čistá pružina v klasickém).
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
    val glass = useGlassStyle
    val slot = 38.dp
    val gap = 6.dp
    val trackShape = RoundedCornerShape(12.dp)
    val slotShape = RoundedCornerShape(10.dp)
    Box(modifier.themedSurface(trackShape).selectableGroup()) {
        Box(Modifier.padding(3.dp)) {
            val fraction = remember { Animatable(if (secondSelected) 1f else 0f) }
            LaunchedEffect(secondSelected, move, glass) {
                val target = if (secondSelected) 1f else 0f
                if (!move) fraction.snapTo(target)
                else fraction.animateTo(
                    target,
                    if (glass) JiyuMotion.liquidSpring() else JiyuMotion.smoothSpring(),
                )
            }
            val travelPx = with(density) { (slot + gap).toPx() }
            val indicatorModifier = if (glass) {
                Modifier.glassPanel(slotShape, LibraryGlass.accentFill(0.85f), LibraryGlass.accentRim)
            } else {
                Modifier
                    .clip(slotShape)
                    .background(Violet.copy(alpha = 0.25f))
                    .border(1.dp, Violet, slotShape)
            }
            Box(
                Modifier
                    .size(slot)
                    .graphicsLayer {
                        translationX = travelPx * fraction.value
                        val deform = if (glass && move) JiyuMotion.liquidDeform(fraction.velocity) else LiquidDeform(1f, 1f)
                        scaleX = deform.scaleX
                        scaleY = deform.scaleY
                    }
                    .then(indicatorModifier),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                repeat(2) { index ->
                    val right = index == 1
                    val selected = right == secondSelected
                    val icon = if (right) secondIcon else firstIcon
                    val description = if (right) secondDescription else firstDescription
                    val targetTint = when {
                        glass -> if (selected) Color.White else LibraryGlass.secondary
                        else -> if (selected) Violet else TextSecondary
                    }
                    val tint by animateColorAsState(
                        targetValue = targetTint,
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
    val accent = if (useGlassStyle) LibraryGlass.highlight else GlowViolet
    val textColor = if (useGlassStyle) LibraryGlass.ink else TextPrimary
    Row(
        modifier.semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (!page) {
            Spacer(Modifier.size(4.dp, 18.dp).background(accent, CircleShape))
        }
        Text(
            text, color = textColor,
            style = if (page) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium,
            fontSize = if (page) 24.sp else 17.sp,
            fontWeight = FontWeight.ExtraBold,
        )
    }
}

/**
 * Jednotný řádek titulku obrazovky - stejná pozice, typografie i výška v obou stylech,
 * liší se jen výplň písma (glass solid ink vs klasika gradient).
 */
@Composable
fun ScreenTitleRow(
    title: String,
    modifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier,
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
                .then(titleModifier)
                .semantics(mergeDescendants = true) { heading() },
        )
        // Kompenzace 12.dp průhledného okraje v 48.dp Material3 IconButton touch-slotu,
        // aby pravá vizuální hrana koncové ikony lícovala s 16.dp okrajem obsahu pod ní
        // bez zmenšení dotykového cíle.
        Row(
            modifier = Modifier.offset(x = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = trailing,
        )
    }
}

internal fun Modifier.glassCard(): Modifier =
    padding(horizontal = 16.dp, vertical = 4.dp).themedSurface(RoundedCornerShape(15.dp))
