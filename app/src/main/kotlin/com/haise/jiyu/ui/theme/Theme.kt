package com.haise.jiyu.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.haise.jiyu.settings.AccentOption
import com.haise.jiyu.settings.ThemeOption

val JiyuShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small      = RoundedCornerShape(12.dp),
    medium     = RoundedCornerShape(16.dp),
    large      = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/**
 * @param mode ThemeOption.SYSTEM / DARK / LIGHT / TRUE_BLACK - SYSTEM se rozhodne
 * podle OS mezi DARK a LIGHT (true black je vždy jen explicitní volba, ne systémová).
 * @param accentKey klíč z [AccentOption] - akcentová barva appky (výchozí fialová).
 */
@Composable
fun JiyuTheme(
    mode: String = ThemeOption.SYSTEM,
    accentKey: String = AccentOption.VIOLET,
    fontKey: String = UiFont.DEFAULT.key,
    fontScale: Float = 1.0f,
    headingFontKey: String = UiFont.SYSTEM.key,
    glassStyle: Boolean = false,
    content: @Composable () -> Unit,
) {
    val resolvedMode = if (mode == ThemeOption.SYSTEM) {
        if (isSystemInDarkTheme()) ThemeOption.DARK else ThemeOption.LIGHT
    } else mode
    val isLight = resolvedMode == ThemeOption.LIGHT

    // Přepočítá reaktivní paletu (Color.kt) synchronně v rámci téhle kompozice -
    // odtud se to samo propíše do všech obrazovek, které na tyto barvy odkazují.
    // Volání je idempotentní (stejný mode = stejné hodnoty), takže je bezpečné
    // volat ho přímo v těle composable (ne přes LaunchedEffect, kde by se
    // hodnoty aplikovaly až o snímek později a colorScheme níže by na prvním
    // snímku ještě četl staré barvy).
    applyPaletteMode(resolvedMode, accentKey, glassStyle)

    // JIYU-122: context pro file-based resolution importovanych fontu (no-op pro katalog).
    val fontContext = androidx.compose.ui.platform.LocalContext.current

    val colorScheme = remember(resolvedMode, accentKey, glassStyle) {
        if (isLight) {
            lightColorScheme(
                primary = Accent, onPrimary = Color.White,
                primaryContainer = AccentLight.copy(alpha = 0.25f), onPrimaryContainer = AccentDark,
                secondary = Accent, onSecondary = Color.White,
                secondaryContainer = AccentLight.copy(alpha = 0.25f), onSecondaryContainer = AccentDark,
                tertiary = Pink, onTertiary = Color.White,
                tertiaryContainer = PinkLight.copy(alpha = 0.4f), onTertiaryContainer = Color(0xFF831843),
                background = DeepSpace, onBackground = TextPrimary,
                surface = Midnight, onSurface = TextPrimary,
                surfaceVariant = NightBlue, onSurfaceVariant = TextSecondary,
                outline = CardBorder, outlineVariant = CardBorder,
                error = Color(0xFFDC2626), onError = Color.White,
            )
        } else {
            darkColorScheme(
                primary = Accent, onPrimary = Color.White,
                primaryContainer = AccentDark, onPrimaryContainer = AccentLight,
                secondary = Accent, onSecondary = Color.White,
                secondaryContainer = AccentDark, onSecondaryContainer = AccentLight,
                tertiary = Pink, onTertiary = Color.White,
                tertiaryContainer = Color(0xFF831843), onTertiaryContainer = PinkLight,
                background = DeepSpace, onBackground = TextPrimary,
                surface = Midnight, onSurface = TextPrimary,
                surfaceVariant = NightBlue, onSurfaceVariant = TextSecondary,
                outline = CardBorder, outlineVariant = CardBorder,
                error = Color(0xFFF87171), onError = Color.White,
            )
        }
    }

    // JIYU-121: uzivatelske skalovani pisma - nasobi systemovy fontScale pres
    // LocalDensity, takze sp jednotky v cele appce skaluji konzistentne a hit
    // targets (v dp) zustavaji netknute - rozmery layoutu se nemeni, jen text.
    val baseDensity = androidx.compose.ui.platform.LocalDensity.current
    val scaledDensity = remember(baseDensity, fontScale) {
        if (fontScale == 1.0f) baseDensity
        else androidx.compose.ui.unit.Density(baseDensity.density, baseDensity.fontScale * fontScale)
    }
    val typography = remember(fontContext, fontKey, headingFontKey) {
        val base = typographyForKey(fontContext, fontKey) ?: JiyuTypography
        // JIYU-123: nezavisly font nadpisu - SYSTEM znamena sdilet UI font (no-op).
        // Merge jen title/headline rodin; body/label zustavaji v UI fontu.
        val headingFamily = fontFamilyForKey(fontContext, headingFontKey)
        if (headingFamily == null) base else base.copy(
            displayLarge = base.displayLarge.copy(fontFamily = headingFamily),
            displayMedium = base.displayMedium.copy(fontFamily = headingFamily),
            displaySmall = base.displaySmall.copy(fontFamily = headingFamily),
            headlineLarge = base.headlineLarge.copy(fontFamily = headingFamily),
            headlineMedium = base.headlineMedium.copy(fontFamily = headingFamily),
            headlineSmall = base.headlineSmall.copy(fontFamily = headingFamily),
            titleLarge = base.titleLarge.copy(fontFamily = headingFamily),
            titleMedium = base.titleMedium.copy(fontFamily = headingFamily),
            titleSmall = base.titleSmall.copy(fontFamily = headingFamily),
        )
    }
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.ui.platform.LocalDensity provides scaledDensity,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = JiyuShapes,
            // JIYU-117/119: centralni font celeho UI - vymena fontu v nastaveni se
            // projevi okamzite rekomposici (flow v MainActivity), bez restartu a bez
            // zasahu do jednotlivych obrazovek. SYSTEM/unknown = vychozi Inter jako driv.
            typography = typography,
            content = content,
        )
    }
}
