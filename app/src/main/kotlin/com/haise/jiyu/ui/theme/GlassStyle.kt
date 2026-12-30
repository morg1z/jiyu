package com.haise.jiyu.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Barva nadpisů (dřív duotone gradient, teď jednotná akcentní barva - klidnější, čitelnější) */
val titleGradient get() = Brush.linearGradient(colors = listOf(TextPrimary, TextPrimary))

/**
 * Nadpis obrazovky/sekce s gradient brushem. POZOR: ad-hoc `TextStyle(...)` v Compose
 * NESPAJUJE fontFamily z LocalTextStyle/theme - parametr style se bere jako hotovy,
 * takze nadpisy postavene na holy TextStyle ignoruji uzivateluv vyber fontu a renderuji
 * se systemovym (regrese JIYU-119 odchycena na SM-S948B: vsechny gradient titulky
 * zustavaly v Roboto pri kazdem fontu). Proto helper vychazi z theme typografie
 * a meni jen vizualni parametry.
 */
@androidx.compose.runtime.Composable
fun screenTitleStyle(
    fontSize: androidx.compose.ui.unit.TextUnit,
    letterSpacing: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
    lineHeight: androidx.compose.ui.unit.TextUnit = androidx.compose.ui.unit.TextUnit.Unspecified,
): androidx.compose.ui.text.TextStyle =
    androidx.compose.material3.MaterialTheme.typography.headlineMedium.copy(
        brush = titleGradient,
        fontSize = fontSize,
        fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold,
        letterSpacing = letterSpacing,
        lineHeight = lineHeight,
    )

/** Sekcni titulky (NovelHome/ComicKHome) - stejny problem, mensi role. */
@androidx.compose.runtime.Composable
fun sectionTitleTextStyle(brush: androidx.compose.ui.graphics.Brush): androidx.compose.ui.text.TextStyle =
    androidx.compose.material3.MaterialTheme.typography.titleMedium.copy(
        brush = brush,
        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
        fontSize = 16.sp,
    )

/** Gradient pozadí pro celou obrazovku - jemný, téměř neznatelný přechod */
val screenGradient get() = Brush.verticalGradient(
    colors = listOf(
        ScreenGradientTop,
        DeepSpace,
    ),
)

/**
 * Centralni platno pozadi obrazovky - screenGradient + pevna ambientni svetla
 * zona v hornim okraji (za status bar), ktera NAHRAZUJE drivejsi per-screen
 * gradientni bandy hlavicek (NightBlue -> transparent).
 *
 * Proc (audit uzivatele 2026-12 - "dark bars / seams / abrupt transitions"):
 * bandy vykreslovane uvnitr scrollovaneho obsahu vykazovaly tri nechtene artefakty:
 *  1. VERTIKALNI PRUHY po stranach - lazy kontejnery meri polozky tesnymi
 *     constraints a horizontalni contentPadding (12.dp) band urezal, takze po
 *     stranach prosvitalo jine pozadi (napr. Prochazet).
 *  2. HORIZONTALNI PRUH nahore - zona status baru se malovala screenGradient
 *     topem (ScreenGradientTop), zatimco band zacinal az pod nim v NightBlue;
 *     na jejich rozhrani vznikla tvrda hrana (napr. My List).
 *  3. BAND JAKO CELEK vypadal jako cizi tmavy pruh nad obsahem.
 * Negativni bleed pres layout() lazy kontejner orizne zpet a negativni padding
 * Compose zakazuje - plnohodnotny edge-to-edge band uvnitr scrollu NEJDE udelat.
 *
 * Reseni: emphasis hlavicky prenesen do PEVNEHO pozadi - svetla zona je soucast
 * platna obrazovky, sahá od kraje ke kraji a od horni hrany displeje, takze zadne
 * okraje nemaji cim vytvaret pruhy. Pri scrollu zustava jako ambientni osvetleni,
 * coz je standardni chovani gradientovych pozadi. Per-screen bandy se smazaly.
 */
@androidx.compose.runtime.Composable
fun Modifier.screenCanvas(): Modifier {
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val glowColor = NightBlue
    val bg = screenGradient
    return this
        .background(bg)
        .drawWithCache {
            val glowHeight = topInset.toPx() + 96.dp.toPx()
            val glowBrush = Brush.verticalGradient(
                colors = listOf(glowColor, glowColor.copy(alpha = 0f)),
                startY = 0f,
                endY = glowHeight,
            )
            onDrawBehind {
                drawRect(
                    brush = glowBrush,
                    size = androidx.compose.ui.geometry.Size(size.width, glowHeight),
                )
            }
        }
}

/** Plné pozadí karty (dřív "glass" gradient) */
val glassGradient get() = if (useGlassStyle) LibraryGlass.panel else Brush.linearGradient(
    colors = listOf(NightBlue, NightBlue),
)

/** Jemný jednobarevný okraj karty - žádný duotone lem */
val glassBorderBrush get() = if (useGlassStyle) LibraryGlass.rim else Brush.linearGradient(
    colors = listOf(CardBorder, CardBorder),
)

/** Přidá tenký, klidný border (bez pozadí – to se řeší zvlášť) */
fun Modifier.glassBorder(radius: Dp = 16.dp): Modifier = this.border(
    width = 1.dp,
    brush = glassBorderBrush,
    shape = RoundedCornerShape(radius),
)

/**
 * Dřív vrhala výraznou barevnou "glow" záři pod kartou (typický cyberpunk/AI
 * efekt) - teď jen velmi jemný, téměř neviditelný stín pro nepatrnou hloubku,
 * ať karty nepůsobí naprosto ploše na tmavém pozadí.
 */
fun Modifier.violetGlow(radius: Float = 24f, alpha: Float = 0.25f): Modifier =
    this.drawWithCache {
        val cornerPx = 16.dp.toPx()
        val corner = CornerRadius(cornerPx, cornerPx)
        val spread = (radius * 0.08f).dp.toPx().coerceIn(0.5.dp.toPx(), 3.dp.toPx())
        val baseAlpha = (alpha * 0.16f).coerceIn(0f, 0.25f)
        val nearColor = Color.Black.copy(alpha = baseAlpha)
        val farColor = Color.Black.copy(alpha = baseAlpha * 0.5f)
        val nearOffset = Offset(0f, 2.dp.toPx())
        val farOffset = Offset(-spread, 4.dp.toPx())
        val nearSize = Size(size.width, size.height)
        val farSize = Size(size.width + spread * 2f, size.height)
        onDrawBehind {
            drawRoundRect(color = farColor, topLeft = farOffset, size = farSize, cornerRadius = corner)
            drawRoundRect(color = nearColor, topLeft = nearOffset, size = nearSize, cornerRadius = corner)
        }
    }
