package com.haise.jiyu.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp

/** The library and its floating dock share a surface, without recoloring the reader. */
internal object LibraryGlass {
    val light get() = DeepSpace.luminance() > 0.5f
    val canvas get() = if (light || DeepSpace == Color.Black) DeepSpace else Color(0xFF10131E)
    val surface get() = when {
        light -> Color.White
        DeepSpace == Color.Black -> NightBlue
        else -> Color(0xFF1B1E2E)
    }
    val ink get() = if (light) TextPrimary else Color(0xFFF5F5FC)
    val secondary get() = if (light) TextSecondary else Color(0xFFDBDDF1)
    val muted get() = if (light) TextSecondary else Color(0xFFAEB2CB)

    // A warmer highlight for the default violet; custom accents retain their hue.
    val highlight get() = if (Accent == ACCENT_OPTIONS.first().dark.accent) Color(0xFF986BFA) else Accent
    val tint get() = when {
        light -> AccentDark
        Accent == ACCENT_OPTIONS.first().dark.accent -> Color(0xFFC09BFF)
        else -> AccentLight
    }
    val panel get() = Brush.linearGradient(
        listOf(lerp(surface, muted, if (light) 0.06f else 0.09f), surface),
    )
    val rim get() = Brush.linearGradient(
        listOf(muted.copy(alpha = 0.32f), muted.copy(alpha = 0.10f), muted.copy(alpha = 0.21f)),
    )
    val accentRim get() = Brush.linearGradient(
        listOf(lerp(AccentLight, Color.White, 0.45f), highlight.copy(alpha = 0.4f), tint.copy(alpha = 0.72f)),
    )

    fun accentFill(intensity: Float): Brush {
        // Keep white labels readable even with an amber or mint user accent.
        val color = lerp(highlight, Color.Black, (highlight.luminance() - 0.28f).coerceIn(0f, 0.45f))
        val base = Color(0xFF1B1C30)
        return Brush.linearGradient(
            listOf(lerp(base, color, intensity), lerp(base, color, intensity * 0.38f)),
        )
    }
}

internal fun Modifier.glassPanel(
    shape: Shape,
    fill: Brush = LibraryGlass.panel,
    rim: Brush = LibraryGlass.rim,
): Modifier = clip(shape).background(fill).border(0.8.dp, rim, shape)
