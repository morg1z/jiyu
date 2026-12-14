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
    GEIST(key = "geist", displayName = "Geist"),
    GEIST_MONO(key = "geist_mono", displayName = "Geist Mono"),
    IBM_PLEX(key = "ibm_plex", displayName = "IBM Plex Sans"),
    JETBRAINS_MONO(key = "jetbrains_mono", displayName = "JetBrains Mono"),
    MANROPE(key = "manrope", displayName = "Manrope"),
    OUTFIT(key = "outfit", displayName = "Outfit"),
    PLUS_JAKARTA(key = "plus_jakarta", displayName = "Plus Jakarta Sans"),
    SPACE_GROTESK(key = "space_grotesk", displayName = "Space Grotesk"),
    ATKINSON(key = "atkinson", displayName = "Atkinson Hyperlegible"),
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

/** Variable font family pres osu weight 400-800 - sdileny pattern pro single-axis
 * variable fonty (JIYU-118). U fontu s nizsim maximem osy se vaha clampne, coz je
 * typograficky bezpecne (zadna synteticka bold napodobenina navrchu). */
@OptIn(ExperimentalTextApi::class)
private fun variableFamily(resId: Int) = FontFamily(
    variableFont(resId, 400),
    variableFont(resId, 500),
    variableFont(resId, 600),
    variableFont(resId, 700),
    variableFont(resId, 800),
)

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
    UiFont.GEIST -> variableFamily(R.font.geist_variable)
    UiFont.GEIST_MONO -> variableFamily(R.font.geist_mono_variable)
    // IBM Plex Sans: bundlovany soubor je offline instantace dvouoseho [wdth,wght]
    // fontu s wdth osou pripnutou na 100 (normal) - stejny duvod jako u Dota,
    // dvouose fonty se na Androidu instantuji nespolehlive. Regenerace:
    // fonttools varLib.instancer wdth=100.
    UiFont.IBM_PLEX -> variableFamily(R.font.ibm_plex_variable)
    UiFont.JETBRAINS_MONO -> variableFamily(R.font.jetbrains_mono_variable)
    UiFont.MANROPE -> variableFamily(R.font.manrope_variable)
    UiFont.OUTFIT -> variableFamily(R.font.outfit_variable)
    UiFont.PLUS_JAKARTA -> variableFamily(R.font.plus_jakarta_variable)
    UiFont.SPACE_GROTESK -> variableFamily(R.font.space_grotesk_variable)
    // Atkinson Hyperlegible: pristupnostni font (maximalni rozlisitelnost glyfu),
    // upstream je jen staticke vahy - Regular+Bold staci pro UI role appky.
    UiFont.ATKINSON -> FontFamily(
        staticFont(R.font.atkinson_regular, FontWeight.Normal),
        staticFont(R.font.atkinson_bold, FontWeight.Bold),
    )
}

/**
 * JIYU-122: centralni resolution klice fontu na FontFamily - zvladne jak katalogove
 * klice (UiFont enum), tak "imported:<id>" klice SAF importu. Null = fallback na
 * systemovy vychozi (typo v theme / dedicnost). Importovany font bez existujiciho
 * souboru (smazana data, restore bez souboru) bezpecne pada na null = vychozi font,
 * presne fallback pozadovany specem.
 *
 * File-based Font s FontVariation osou weight - u statickeho fontu platforma variace
 * ignoruje a tazi vahy synteticky (stejne chovani jako katalogove staticke fonty),
 * u variable fontu interpoluje nativne.
 */
@OptIn(ExperimentalTextApi::class)
fun fontFamilyForKey(context: android.content.Context, key: String): FontFamily? {
    if (!key.startsWith("imported:")) return fontFamilyFor(UiFont.fromKey(key))
    val id = key.removePrefix("imported:")
    // path sanitizace - id je hex hash z importu, ale defensive proti rucne upravenym preferencim
    if (!id.all { it.isDigit() || it in 'a'..'f' }) return null
    val file = java.io.File(context.filesDir, "${ImportedFontStore.IMPORT_DIR}/imported_$id.ttf")
    if (!file.exists()) return null
    // cache: Font objekt je nativni typeface alokace - vytvaret pri kazde rekomposici
    // (picker ukazky, theme) by churnovalo pamet. Klic obsahuje mtime, takze prepsany
    // soubor (reimport) se nacte znovu a stale klicy umrou s mapou.
    val cacheKey = file.absolutePath + ":" + file.lastModified()
    return importedFamilyCache.getOrPut(cacheKey) {
        FontFamily(
            Font(file = file, weight = FontWeight(400), variationSettings = FontVariation.Settings(FontVariation.weight(400))),
            Font(file = file, weight = FontWeight(500), variationSettings = FontVariation.Settings(FontVariation.weight(500))),
            Font(file = file, weight = FontWeight(600), variationSettings = FontVariation.Settings(FontVariation.weight(600))),
            Font(file = file, weight = FontWeight(700), variationSettings = FontVariation.Settings(FontVariation.weight(700))),
            Font(file = file, weight = FontWeight(800), variationSettings = FontVariation.Settings(FontVariation.weight(800))),
        )
    }
}

// JIYU-122: cache nativnich FontFamily pro importovane fonty - bounded (malo importu,
// klic obsahuje mtime tzn. pri reimportu vznikne max 1 zaznam navic)
private val importedFamilyCache = java.util.concurrent.ConcurrentHashMap<String, FontFamily>()

/**
 * JIYU-122: typografie pro libovolny klic fontu vcetne "imported:<id>" - delegat
 * [typographyFor] pro katalog, rucni konstrukce pro import. Null = vychozi.
 */
fun typographyForKey(context: android.content.Context, key: String): Typography? {
    if (!key.startsWith("imported:")) return typographyFor(UiFont.fromKey(key))
    val family = fontFamilyForKey(context, key) ?: return null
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
