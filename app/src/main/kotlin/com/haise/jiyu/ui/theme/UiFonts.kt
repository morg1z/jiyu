package com.haise.jiyu.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import com.haise.jiyu.R

/**
 * Kurátorovaný katalog UI fontů (JIYU-117/118). Každá položka je ověřená zvlášť
 * (JIYU-124): SIL OFL licence (evidence v assets/fonts/licenses/), česká diakritika,
 * čísla. Variabilní fonty jedou přes FontVariation osu weight - jeden soubor pokryje
 * celou škálu vah, takže váhy zůstávají typograficky přesné (ne syntetický bold).
 *
 * JIYU-119: Doto je výslovný požadavek vlastníka a MUSÍ fungovat pro celé UI
 * (navigace, titulky, nastavení, tlačítka, čísla) - proto je v katalogu jako
 * plnohodnotná volba, ne jen display novelty.
 */
enum class UiFont(
    val key: String,
    val displayName: String,
    /** Ukázka pro živý náhled v pickeru - česká diakritika + dlouhý tvar + čísla (JIYU-120). */
    val sampleText: String = "Příliš žluťoučký kůň 0123",
) {
    SYSTEM(key = "system", displayName = "Systémový"),
    INTER(key = "inter", displayName = "Inter"),
    EXO2(key = "exo2", displayName = "Exo 2"),
    COMIC_NEUE(key = "comic_neue", displayName = "Comic Neue"),
    DOTO(key = "doto", displayName = "Doto"),
    ;

    companion object {
        val DEFAULT = INTER
        fun fromKey(key: String?): UiFont = entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

@OptIn(ExperimentalTextApi::class)
private fun variableFont(resId: Int, weight: Int) = Font(
    resId = resId,
    weight = FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

private fun staticFont(resId: Int, weight: FontWeight) = Font(resId = resId, weight = weight)

/** FontFamily pro katalogovou položku - nevariable fonty mají separátní soubory
 * per váha, variabilní jedou přes osu. Weights 400/500/600/700/800 pokrývají
 * všechny typografické role appky. */
@OptIn(ExperimentalTextApi::class)
fun fontFamilyFor(font: UiFont): FontFamily? = when (font) {
    // null = Compose default (system font) - zadny asset se nenacita.
    UiFont.SYSTEM -> null
    UiFont.INTER -> FontFamily(
        variableFont(R.font.inter_variable, 400),
        variableFont(R.font.inter_variable, 500),
        variableFont(R.font.inter_variable, 600),
        variableFont(R.font.inter_variable, 700),
        variableFont(R.font.inter_variable, 800),
    )
    UiFont.EXO2 -> FontFamily(
        variableFont(R.font.exo2_variable, 400),
        variableFont(R.font.exo2_variable, 500),
        variableFont(R.font.exo2_variable, 600),
        variableFont(R.font.exo2_variable, 700),
        variableFont(R.font.exo2_variable, 800),
    )
    UiFont.COMIC_NEUE -> FontFamily(
        staticFont(R.font.comic_neue_regular, FontWeight.Normal),
        staticFont(R.font.comic_neue_bold, FontWeight.Bold),
    )
    // Doto: bundlovany soubor je offline instantace upstream dvouoseho variable fontu
    // s ROND osou pripnutou na 0 - ostrejsi body jsou v UI ctenarsky lepsi a soubor
    // je o 45% mensi (245 KB vs 457 KB). Regenerace: fonttools varLib.instancer ROND=0.
    UiFont.DOTO -> FontFamily(
        variableFont(R.font.doto_variable, 400),
        variableFont(R.font.doto_variable, 500),
        variableFont(R.font.doto_variable, 600),
        variableFont(R.font.doto_variable, 700),
        variableFont(R.font.doto_variable, 800),
    )
}

/**
 * Material3 typografie s aplikovaným fontem na VŠECHNY styly - appka volá temer vsude
 * `Text(fontSize=..., fontWeight=...)` bez explicitniho fontFamily, Compose ho doplni
 * sloučenim s LocalTextStyle (= MaterialTheme.typography.bodyLarge), takže tohle jedno
 * misto pokryje celé UI bez zásahu do každého Text() - přesně pozadavek JIYU-119.
 * SYSTEM varianta vraci null (= zachovat vychozi typography beze zmeny).
 */
fun typographyFor(font: UiFont): Typography? {
    val family = fontFamilyFor(font) ?: return null
    return Typography().run {
        copy(
            displayLarge = displayLarge.copy(fontFamily = family),
            displayMedium = displayMedium.copy(fontFamily = family),
            displaySmall = displaySmall.copy(fontFamily = family),
            headlineLarge = headlineLarge.copy(fontFamily = family),
            headlineMedium = headlineMedium.copy(fontFamily = family),
            headlineSmall = headlineSmall.copy(fontFamily = family),
            titleLarge = titleLarge.copy(fontFamily = family),
            titleMedium = titleMedium.copy(fontFamily = family),
            titleSmall = titleSmall.copy(fontFamily = family),
            bodyLarge = bodyLarge.copy(fontFamily = family),
            bodyMedium = bodyMedium.copy(fontFamily = family),
            bodySmall = bodySmall.copy(fontFamily = family),
            labelLarge = labelLarge.copy(fontFamily = family),
            labelMedium = labelMedium.copy(fontFamily = family),
            labelSmall = labelSmall.copy(fontFamily = family),
        )
    }
}
