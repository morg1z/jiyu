package com.haise.jiyu.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.util.lerp
import kotlin.math.roundToInt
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
    // Reduced-motion gate: animator_duration_scale == 0 znamena systemove vypnute animace.
    // Posuv indikatoru sam o sobe je funkeni (ukazuje zmenu stavu), takze zustava jako
    // rychly tween; dekorativni liquid natazeni se vypne.
    val context = LocalContext.current
    val motionScale = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }
    // Jednotna kompaktni geometrie pro OBA styly (prani uzivatele 2026-12): reference je
    // maly Title/Source prepinac v Prochazet. Drive mely segmenty v nekompaktnim rezimu
    // min-height 48.dp + track padding 4.dp (= 56.dp celkem, ~75% nad referenci) a v
    // kompaktnim 42.dp; Classic vetve si navic kazda obrazovka improvizovala vlastni
    // fallback (velka Buttons, slash-textove toggly, glass pilulky v klasickem stylu).
    // Ted: jedna komponenta, jedna velikost, track/indikator se jen prebarvi podle stylu.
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
                LaunchedEffect(secondSelected) {
                    val target = if (secondSelected) 1f else 0f
                    if (motionScale == 0f) {
                        fraction.snapTo(target)
                    } else {
                        // Spring kvuli prerusitelnosti - rychle preklepnuti zpet nese
                        // rychlost zpet do kapky misto restartu z nuly.
                        fraction.animateTo(
                            target,
                            spring(dampingRatio = JiyuMotion.liquidDamping, stiffness = JiyuMotion.liquidStiffness),
                        )
                    }
                }
                val start = firstBounds
                val end = secondBounds
                if (start != null && end != null) {
                    val f = fraction.value
                    val x = lerp(start.left, end.left, f)
                    val y = lerp(start.top, end.top, f)
                    val w = lerp(start.width, end.width, f)
                    val h = lerp(start.height, end.height, f)
                    // Liquid squash-and-stretch z rychlosti pruziny - pouze glass identita;
                    // classic zustava ciste klouzavy (prani uzivatele: klasika minimalna).
                    val velocity = kotlin.math.abs(fraction.velocity)
                    val stretch = if (!glass || motionScale == 0f) 1f
                        else 1f + minOf(velocity * JiyuMotion.liquidStretchPerVelocity, JiyuMotion.liquidMaxStretch)
                    val indicatorModifier = if (glass) {
                        Modifier.glassPanel(segmentShape, LibraryGlass.accentFill(0.85f), LibraryGlass.accentRim)
                    } else {
                        Modifier
                            .clip(segmentShape)
                            .background(Violet.copy(alpha = 0.25f))
                            .border(1.dp, Violet, segmentShape)
                    }
                    Box(
                        Modifier
                            .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
                            .width(with(density) { w.toDp() })
                            .height(with(density) { h.toDp() })
                            .graphicsLayer {
                                scaleX = stretch
                                scaleY = 1f - (stretch - 1f) * 0.5f
                            }
                            .then(indicatorModifier),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    repeat(2) { index ->
                        val right = index == 1
                        val selected = right == secondSelected
                        val icon = if (right) secondIcon else firstIcon
                        val tint = when {
                            glass -> if (selected) Color.White else LibraryGlass.secondary
                            else -> if (selected) Violet else TextSecondary
                        }
                        Row(
                            Modifier.weight(1f)
                                .onGloballyPositioned { coords ->
                                    val rect = Rect(coords.positionInParent(), coords.size.toSize())
                                    if (right) secondBounds = rect else firstBounds = rect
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
    val context = LocalContext.current
    val motionScale = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }
    val slot = 38.dp
    val gap = 6.dp
    val slotShape = RoundedCornerShape(10.dp)
    Box(modifier.glassPanel(RoundedCornerShape(12.dp)).selectableGroup()) {
        Box(Modifier.padding(3.dp)) {
            val fraction = remember { Animatable(if (secondSelected) 1f else 0f) }
            LaunchedEffect(secondSelected) {
                val target = if (secondSelected) 1f else 0f
                if (motionScale == 0f) fraction.snapTo(target)
                else fraction.animateTo(
                    target,
                    spring(dampingRatio = JiyuMotion.liquidDamping, stiffness = JiyuMotion.liquidStiffness),
                )
            }
            val travelPx = with(density) { (slot + gap).toPx() }
            Box(
                Modifier
                    .size(slot)
                    .graphicsLayer {
                        translationX = travelPx * fraction.value
                        // Cte se v bloku, ktery se kazdy snimek prepocte diky fraction.value.
                        val stretch = if (motionScale == 0f) 1f else 1f + minOf(
                            kotlin.math.abs(fraction.velocity) * JiyuMotion.liquidStretchPerVelocity,
                            JiyuMotion.liquidMaxStretch,
                        )
                        scaleX = stretch
                        scaleY = 1f - (stretch - 1f) * 0.5f
                    }
                    .glassPanel(slotShape, LibraryGlass.accentFill(0.85f), LibraryGlass.accentRim),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                repeat(2) { index ->
                    val right = index == 1
                    val selected = right == secondSelected
                    val icon = if (right) secondIcon else firstIcon
                    val description = if (right) secondDescription else firstDescription
                    Box(
                        Modifier
                            .size(slot)
                            .clip(slotShape)
                            .selectable(selected, role = Role.Tab, onClick = { if (!selected) onSelect(right) }),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            icon, description, Modifier.size(20.dp),
                            tint = if (selected) Color.White else LibraryGlass.secondary,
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
 * Text zacina 12.dp pod spodkem stavove listy v obou stylech; radek nema fixni
 * vysku, vertikalni padding nese sam titulek, takze se ikony v trailing centrovi
 * prirozene zarovnaji. Horizontalni odsazeni si drzi volajici (obsahove sloupce
 * obrazovek se lisi) - sjednocena je pouze vertikala + typografie (24.sp ExtraBold,
 * glass = GlassHeading/page, klasika = gradient screenTitleStyle). Drive kazda
 * obrazovka skladala hlavicku rucne (48dp boxy, top paddingy 16/22.dp, offset
 * hacky) a titulky se pri prepinani tabu viditelne posouvaly.
 */
@Composable
fun ScreenTitleRow(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {},
) {
    // Jedina typografie pro oba styly - lisi se POUZE vypln (glass solid ink vs
    // klasika gradient brush = chrome), metriky jsou z konstrukce identicke: stejny
    // fontSize/fontWeight/letterSpacing/lineHeight, takze titulek sedi na stejnem
    // miste a ma stejnou vysku bez ohledu na styl (pozadavek uzivatele 2026-12-25).
    // Drive klasika pres screenTitleStyle dostala lineHeight=Unspecified (~28sp)
    // zatimco glass headlineMedium (32sp) - titulky mely v klasiku jinou vysku radku.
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
