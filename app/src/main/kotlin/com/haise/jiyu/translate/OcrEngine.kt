package com.haise.jiyu.translate

import com.haise.jiyu.BuildConfig
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.haise.jiyu.util.DeviceResourcePolicy
import com.haise.jiyu.util.report
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CancellationException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class RawTextBlock(
    val text: String,
    val leftF: Float,
    val topF: Float,
    val rightF: Float,
    val bottomF: Float,
    /** Kolik původních ML Kit "lines" bylo sloučeno do tohoto bloku - viz [mergeNearbyLines]. */
    val lineCount: Int = 1,
    /** Barva pozadí horní poloviny prstence kolem bubliny - viz [OcrEngine.sampleBackgroundColor]. */
    val bgColorTopArgb: Int = DEFAULT_BUBBLE_BG_ARGB,
    /** Barva pozadí dolní poloviny prstence - společně s [bgColorTopArgb] tvoří gradient výplně (viz TranslationOverlay). */
    val bgColorBottomArgb: Int = DEFAULT_BUBBLE_BG_ARGB,
    /** Skutečný obrys bubliny (flood-fill) - viz [BubbleShapeDetector]. Null = detekce selhala, render použije heuristický obdélník. */
    val shape: List<BubbleShapePoint>? = null,
    /** false = pozadí kolem textu je barevně nesourodé (text napsaný přímo přes kresbu) - viz [OcrEngine.isColorUniform]/[TranslatedBlock.bgUniform]. */
    val bgUniform: Boolean = true,
    /** Průměrná výška JEDNOHO řádku originálu (zlomek výšky stránky) - viz [TranslatedBlock.nativeLineHeightF]. */
    val nativeLineHeightF: Float = 0f,
    /**
     * Svisle sázený text (japonština). Bere se z úhlu, který ML Kit u řádku vrací - viz
     * [isVerticalAngle] - a rozhoduje o tom, jakým pravidlem se blok slučuje ([shouldMerge]).
     */
    val isVertical: Boolean = false,
    /**
     * Řádka/blok pochází z INVERTOVANÉHO OCR průchodu - tj. je to bílý/světlý text na tmavém
     * podkladu (viz [mergeInvertedPassLines]). Provenance je nulově-nákladný důkaz rizikového
     * režimu: ML Kit v normální polaritě tyhle řádky halucinuje i při velkých glyfech
     * (produkce yaoshenji ch.2 str.7), takže rescue pro ně cropuje v opravené polaritě a vision
     * eskalace je spouštěčnější. Propaguje se přes merge chainu - stačí jediný invertovaný
     * člen a sloučený blok nese příznak.
     */
    val fromInvertedPass: Boolean = false,
)

/**
 * Je řádek s tímhle úhlem svisle sázený sloupec?
 *
 * ML Kit u svislé japonštiny vrací `Text.Line.angle` kolem 90° (naměřeno na zařízení:
 * 89,9 až 90,4) a appka ten údaj do teď vůbec nečetla. Je to spolehlivější signál než
 * hádat z poměru stran boxu: jednoznakový sloupec je skoro čtvercový, kdežto dlouhé
 * vodorovné slovo je taky "úzké a dlouhé", jen v druhé ose.
 *
 * Tolerance je široká, protože skeny bývají pootočené. 270° je tatáž svislice opačným
 * směrem - bere se taky, ať se pravidlo nechová jinak podle znaménka.
 */
internal fun isVerticalAngle(angle: Float): Boolean {
    val normalized = ((angle % 360f) + 360f) % 360f
    return normalized in 60f..120f || normalized in 240f..300f
}

/** Výsledek [OcrEngine.sampleBackgroundColor] - dvě barvy (gradient) + signál rovnoměrnosti pro [TranslatedBlock.bgUniform]. */
private data class BgSample(val topArgb: Int, val bottomArgb: Int, val uniform: Boolean)

/**
 * Rozhodnutí, jestli má rescue druhý názor přečíst tahle řádku. Extrahované jako čistá
 * funkce pro JVM testovatelnost - produkční díra, kterou kryje (audit yaoshenji ch.2
 * str.7): ML Kit malou bublinu 杜泽…… přečetl jako `(t.` a gate na cjkRatio výstupu
 * znamenal, že rescue NIKDY nezkusil - kruhová závislost na rozbitém výstupu: čím hůř
 * ML Kit selhal, tím méně pravděpodobné, že rescue vůbec zkusí.
 *
 * Diskriminace bez pohledu na pixely: skutečný latinkový text je hustý na písmena ze
 * definice (slova), zatímco totálně zhalucinovaný výstup je tečkově-interpunkční (`(t.`,
 * `|..`). PP-OCRv6 unified slovník čte i latin a accept-confidence 0.85 chrání před
 * korupcí správných čtení, takže pustit rescue na interpunkční výstupy je bezpečné.
 *
 * Hranice vysky 27px (driv 24): produkční radek 杜泽…… mel ML Kit box 24,9px -
 * glyfy ~20px, tj. tesne nad zdokumentovanou halucinacni zónou <19px, presto totalne
 * zhalucinovaný (obsah dominovany ellipsis). Cena rozsireni: radky v pasu 24-27px
 * se prectou znovu - male mnozstvi, a accept gate zmeny nepusti.
 */
internal fun shouldAttemptRapidOcrRescue(
    lineWidthPx: Float,
    lineHeightPx: Float,
    text: String,
    bgUniform: Boolean = true,
    fromInvertedPass: Boolean = false,
): Boolean {
    if (lineHeightPx <= 0f) return false
    if (lineWidthPx <= lineHeightPx) return false // vertikální sazba - rec model rotaci neumí
    // F3: cap platí v plné výši jen na uniformním pozadí bez inverted provenance - tam
    // zdůvodnění "velké glyfy ML Kit čte dobře" drží. Na art pozadí (nonuniform) ani u
    // white-on-dark řádků (inverted provenance) ne - produkce yaoshenji ch.2 halucinuje
    // i při glyfech 35-50px. Accept-confidence 0.85 chrání správná čtení, cena je jen CPU.
    val uniformTrusted = bgUniform && !fromInvertedPass
    val cap = if (uniformTrusted) RAPIDOCR_RESCUE_MAX_LINE_PX else RAPIDOCR_RESCUE_ART_MAX_LINE_PX
    if (lineHeightPx >= cap) return false
    if (VisionOcrEscalation.cjkRatio(text) >= 0.5f) return true
    return isDegenerateOcrOutput(text)
}

private const val RAPIDOCR_RESCUE_MAX_LINE_PX = 27f

/**
 * Zvýšený cap rescue pro art-strip/white-on-dark řádky - viz [shouldAttemptRapidOcrRescue].
 * Produkční art-strip řádky yaoshenji ch.2: 36-45px (glyfy 25-35px, pitch 43-59px),
 * horní rezerva nad nimi.
 */
private const val RAPIDOCR_RESCUE_ART_MAX_LINE_PX = 60f

/**
 * Degenerovaný OCR výstup: písmena netvoří ani polovinu neprázdných znaků (`(t.`, `|..`,
 * holé `…`). Skutečný text - latinka i CJK - je z definice hustý na písmena. Sdílené
 * mezi rescue gate ([shouldAttemptRapidOcrRescue]) a dedupem invertovaného průchodu
 * ([mergeInvertedPassLines]) - v obou jde o totéž rozhodnutí "tomuhle výstupu nevěříme".
 */
internal fun isDegenerateOcrOutput(text: String): Boolean {
    val nonSpace = text.count { !it.isWhitespace() }
    if (nonSpace == 0) return true // prázdný výstup nad inkoustem je degenerate
    val letters = text.count { it.isLetter() }
    return letters * 2 < nonSpace
}

/**
 * Ořízne bitmapu podle finálního bboxu [RawTextBlock] - pro vision eskalační post-pass
 * (viz [OcrEngine.recognize]), kde už žádný DetectedBubbleBox nemusí existovat (bloky po
 * merge řádků ve všech ne-japonských větvích). Okraj je o něco větší než u
 * [cropBubbleBoxWithMargin] - vision model čte líp s kontextem kolem bubliny a na rozdíl
 * od per-pixel maskování tu větší výřez ničemu nevadí.
 */
internal fun cropBlockWithMargin(bitmap: Bitmap, block: RawTextBlock, marginFraction: Float = 0.12f): Bitmap {
    val w = bitmap.width
    val h = bitmap.height
    val boxW = (block.rightF - block.leftF) * w
    val boxH = (block.bottomF - block.topF) * h
    val marginX = boxW * marginFraction
    val marginY = boxH * marginFraction
    val left = ((block.leftF * w) - marginX).toInt().coerceIn(0, w - 1)
    val top = ((block.topF * h) - marginY).toInt().coerceIn(0, h - 1)
    val right = ((block.rightF * w) + marginX).toInt().coerceIn(left + 1, w)
    val bottom = ((block.bottomF * h) + marginY).toInt().coerceIn(top + 1, h)
    return Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
}

/**
 * Čistá funkce (bez Bitmap) - body na obvodu OCR boxu s okrajem [margin], odkud je
 * bezpečné startovat flood-fill (jsou to body na pozadí bubliny, ne na textu). Testováno
 * v OcrRingSeedsTest.
 */
internal fun ringSeeds(leftF: Float, topF: Float, rightF: Float, bottomF: Float, w: Int, h: Int, margin: Int = 4): List<Pair<Int, Int>> {
    val left = (leftF * w).toInt()
    val top = (topF * h).toInt()
    val right = (rightF * w).toInt()
    val bottom = (bottomF * h).toInt()
    val midX = ((left + right) / 2).coerceIn(0, w - 1)
    val midY = ((top + bottom) / 2).coerceIn(0, h - 1)
    return listOf(
        midX to (top - margin).coerceIn(0, h - 1),
        midX to (bottom + margin).coerceIn(0, h - 1),
        (left - margin).coerceIn(0, w - 1) to midY,
        (right + margin).coerceIn(0, w - 1) to midY,
    )
}

/**
 * Plocha OCR boxu v pixelech - měřítko, proti kterému [BubbleShapeDetector.detectShape] pozná
 * obrys, který se vylil mimo bublinu (viz tam MAX_SHAPE_TO_TEXT_AREA_RATIO).
 */
internal fun textAreaPx(leftF: Float, topF: Float, rightF: Float, bottomF: Float, w: Int, h: Int): Long {
    val width = ((rightF - leftF) * w).toLong().coerceAtLeast(0)
    val height = ((bottomF - topF) * h).toLong().coerceAtLeast(0)
    return width * height
}

/**
 * Loguje reálný poměr tvar/text naměřený u [BubbleShapeDetector.detectShape] (viz tam
 * MAX_SHAPE_TO_TEXT_AREA_RATIO = 18x). Zatím čistě observabilita: `adb logcat -s BubbleShapeRatio`
 * při běžném čtení nasbírá reálnou distribuci, podle které se práh časem doladí na datech
 * misto dalšího odhadu.
 */
private fun logShapeRatio(ratio: Double, accepted: Boolean) {
    Log.d("BubbleShapeRatio", "ratio=%.1fx accepted=%s".format(ratio, accepted))
}

/**
 * Loguje, jaky podil bloku jedne stranky dostal skutecny tvar bubliny vs. spadl na
 * heuristicky fallback ([layoutHeuristic] v TranslationLayout.kt - nejkrehcejsi cast
 * vykreslovaciho pipeline, viz audit). Cistě observabilita: `adb logcat -s ShapeCoverage`
 * pri beznem cteni ukaze, jak casto se na fallback v realnem provozu vubec sahne.
 */
private fun logShapeCoverage(total: Int, withShape: Int) {
    if (total == 0) return
    val fallback = total - withShape
    Log.d("ShapeCoverage", "total=$total shape=$withShape fallback=$fallback (%.0f%%)".format(100.0 * fallback / total))
}

/**
 * Loguje, kdyz [mergeNearbyLines] rozpozná strukturovaná pole (viz
 * [STRUCTURED_FIELD_HEIGHT_RATIO]) a spojí je zalomením místo mezerou. Práh není změřený na
 * reálném zařízení - čistě observabilita: `adb logcat -s StructuredFieldMerge` při běžném
 * čtení ukáže skutečné poměry výšek a hodnotu půjde podle dat doladit.
 */
private fun logStructuredFieldMerge(heightRatio: Float) {
    Log.d("StructuredFieldMerge", "heightRatio=%.2fx".format(heightRatio))
}

/**
 * Loguje výsledek [hasWallBetween] pro KAŽDOU dvojici kandidátů, kterou geometrie
 * ([shouldMerge]) vůbec pustí dál - viz doc komentář [hasWallBetween]'s `onWallCheck`. Bez
 * skutečných dat ze zařízení nejde bezpečně rozhodnout, jestli nahlášené "text přes celou
 * obrazovku" u kaskádové/"sněhulákové" repliky vzniká tady (zeď se nenajde, dva bubliny se
 * spojí do jednoho přeširokého bloku), nebo až v detekci tvaru/rozvržení po sloučení -
 * `adb logcat -s BubbleWallCheck` při přečtení nahlášené stránky ukáže, který z obou je to.
 */
private fun logWallCheck(aText: String, bText: String, wallHits: Int, totalSamples: Int, hasWall: Boolean) {
    Log.d(
        "BubbleWallCheck",
        "hits=$wallHits/$totalSamples wall=$hasWall a=\"${aText.take(24)}\" b=\"${bText.take(24)}\"",
    )
}

/**
 * Loguje confidence, kterou ML Kit vraci u kazdeho rozpoznaneho radku, ale appka ji dosud
 * nikdy necetla ani nikam nezapisovala. `OcrPreprocessOnDeviceTest` zmerila na SYNTETICKEM
 * (strojove vykresenem) textu, ze confidence nepredikuje spolehlive spatne cteni - ale sama
 * priznava, ze se to da rozhodnout jen na SKUTECNYCH skenlacich s rucnim letteringem, kde
 * OCR chybuje samo od sebe. Cistě observabilita: `adb logcat -s OcrConfidence` pri beznem
 * cteni da presne tahle data - text se da vizualne porovnat s confidence a videt, jestli
 * nizka hodnota skutecne odpovida spatnemu cteni na realnych strankach.
 */
private fun logOcrConfidence(language: String, confidence: Float, text: String) {
    if (BuildConfig.DEBUG) Log.d("OcrConfidence", "lang=$language conf=%.3f text=\"%s\"".format(confidence, text.take(40)))
}

/**
 * Loguje, kolikrát finální pořadí čtení skočilo výrazně zpátky nahoru (viz
 * [countBackwardReadingOrderJumps]) - čistě měřicí průchod (plán, EXPERIMENT položka 19),
 * NEMĚNÍ pořadí ani nic jiného. `adb logcat -s ReadingOrderJump` při běžném čtení nasbírá
 * reálnou distribuci, podle které se rozhodne, jestli se vyplatí portovat detekci hranic
 * panelů (Kumiko), nebo je současné geometrické řazení v praxi dost dobré.
 */
private fun logIfSuspiciousReadingOrder(blocks: List<RawTextBlock>) {
    val jumps = countBackwardReadingOrderJumps(blocks)
    if (jumps > 0) Log.d("ReadingOrderJump", "count=$jumps totalBlocks=${blocks.size}")
}

/** Hodnota zdrojového jazyka, která znamená "zjisti si to sám" - viz [resolveAutoLanguage]. */
internal const val AUTO_LANGUAGE = "Auto"

/**
 * Pořadí, ve kterém se pod [AUTO_LANGUAGE] zkoušejí rozpoznávače. Latinka je první schválně:
 * velká část zdrojů v appce jsou anglické skenlace, takže se to obvykle rozhodne hned prvním
 * průchodem. CJK modely mají každý vlastní ML Kit model, latinkový je nechytí.
 */
internal val AUTO_CANDIDATE_LANGUAGES = listOf("English", "Japanese", "Chinese", "Korean")

/**
 * Kolik nebílých znaků stačí, aby se průchod považoval za jistý a další se už nepouštěly.
 *
 * Číslo bylo původně odhad. Změřeno na zařízení (viz AutoLanguageOnDeviceTest; hodnoty jsou
 * počty nebílých znaků, které daný model našel):
 *
 *     japonská stránka   -> English=0,  Japanese=31, Korean=20, Chinese=0
 *     latinková stránka  -> English=57, Japanese=57, Korean=57, Chinese=57
 *     korejská stránka   -> English=0,  Japanese=7,  Korean=18, Chinese=10
 *
 * Dvě věci z toho plynou. Latinkový model na CJK stránce nenajde NIC, ne "pár znaků
 * nesmyslu" - propadnutí na další model má tedy velkou rezervu. A CJK modely čtou latinku
 * stejně dobře jako ten latinkový; že je English první, je proto to, co dělá běžnou
 * anglickou stránku levnou - vyřeší se jediným průchodem.
 *
 * Práh se schválně NESNIŽUJE, i když by to u krátkých CJK stránek ušetřilo průchody (viz
 * korejský řádek, kde se prahu nedosáhne a poběží všechny čtyři modely): reálné japonské
 * skeny běžně nesou i latinku navíc - zvuky, loga, vodoznaky typu "SIRENSCANS.COM" - a s
 * nízkým prahem by se výběr zasekl na latince a zbytek stránky by se ztratil. Raději občas
 * pustit víc modelů než tiše přijít o text.
 */
internal const val AUTO_CONFIDENT_CHARS = 20

/**
 * Containment-overlap, od kterého YOLO detekce "ručí" za OCR blok, který propadl
 * strukturální validací ([isPlausibleTextBlock]) - dva nezávislé signály ve
 * sporu = raději text ponechat (konzervativita proti ztrátě skutečného letteringu).
 */
private const val YOLO_CORROBORATE_OVERLAP = 0.5f

/** Kolik nepokrytých YOLO cropů se na stránce přečte znovu jako recovery (cena ~ML Kit volání na crop). */
private const val MAX_RECOVERY_CROPS = 5

/** Podíl stránky, který smí recovery crop pokrýt - větší je misdetekce panelu, ne lettering. */
private const val MAX_RECOVERY_BOX_AREA_FRACTION = 0.30f

/** Containment, od kterého je YOLO box považovan za "pokrytý existujícím blokem" (žádná recovery). */
private const val RECOVERY_COVERED_OVERLAP = 0.3f

/** Margin recovery cropu - stejná hodnota jako [cropBubbleBoxWithMargin] (0.08). */
private const val RECOVERY_CROP_MARGIN_FRACTION = 0.08f

/**
 * Bezpečná horní hranice jedné manga-ocr inference na bublinu (viz spec sekce 5 - reálně
 * změřeno ~1-1.6s/bublinu i s 10x mobilní ARM penaltou, velká rezerva). Timeout/výjimka
 * padá na ML Kit fallback jen pro TUHLE bublinu, ne pro celou stránku -
 * TranslateRepository.PAGE_OCR_TIMEOUT_MILLIS (40s) zůstává vnější pojistkou beze změny.
 */
internal const val MANGA_OCR_PER_BUBBLE_TIMEOUT_MILLIS = 8000L

/**
 * Timeout na EXPERIMENTÁLNÍ vision-LLM OCR fallback (viz [OcrEngine.recognize] parametr
 * `visionOcrFallback`, plán EXPERIMENT položka 18) - síťové volání na uživatelův vlastní BYOK
 * endpoint, řádově pomalejší než lokální ONNX inference ([MANGA_OCR_PER_BUBBLE_TIMEOUT_MILLIS]),
 * ale pořád musí nechat rozumnou rezervu ve sdíleném [com.haise.jiyu.translate.TranslateRepository.PAGE_OCR_TIMEOUT_MILLIS]
 * rozpočtu celé stránky.
 */
internal const val VISION_OCR_FALLBACK_TIMEOUT_MILLIS = 15_000L

/**
 * Strop jednoho vision eskalačního volání (viz post-pass v [OcrEngine.recognize]) - delší než
 * blank-rescue, protože cloudové vision modely (72B) na hustém cropu běží řádově vteřin až
 * desítek vteřin a zkrácený timeout by chainu umrtvil dřív, než stačí odpovědět.
 */
internal const val VISION_OCR_ESCALATION_TIMEOUT_MILLIS = 30_000L
    private const val VISION_ESCALATION_PARALLELISM = 3

/**
 * Vybere rozpoznávač pro [AUTO_LANGUAGE]: zkouší kandidáty popořadě a bere ten, který našel
 * nejvíc textu. Jakmile některý překročí [AUTO_CONFIDENT_CHARS], zbytek se už nespouští.
 *
 * Proč to vůbec je: "Auto" je v rozbalovátku zdrojového jazyka ve čtečce nabízené jako první
 * možnost, ale [OcrEngine.recognizerFor] pro něj neměl větev a spadl do `else`, tedy na
 * LATINKOVÝ model. Kdo si vybral "Auto" a otevřel japonskou mangu, dostal z OCR nesmysl nebo
 * nic - a k tomu se bubliny seřadily zleva doprava, takže model dostal repliky v obráceném
 * pořadí. Autodetekce v appce prostě žádná nebyla, jen se tak tvářila.
 *
 * Rozpoznávání se předává jako lambda, aby šlo tohle rozhodování otestovat bez ML Kitu.
 *
 * Skóre kandidáta = počet znaků v PÍSMU, kterému jeho model rozumí
 * ([scriptCharCount]): čínský model přečte latinku stejně dobře jako latinkový,
 * takže na anglické stránce nasbíral skóre za skutečný text PLUS halucinované Han
 * znaky ze šrafury/textur (audit Vagabond ch.6 - stránka bez jediné čínské bubliny
 * se rozpoznala jako "Chinese" a šum "::新::.:這鲜重" se propašoval do překladu).
 * Jen písmo-specifické znaky jsou diskriminační: čínské šumové čtení šrafury nic
 * nepřidá klatinskému skóre anglického modelu, kdežto svědčí proti čínskému jen
 * tehdy, když šum čte. U japonštiny rozhoduje přítomnost kany - bez ní (čisté
 * Han) to zjevně byla čínština, takže čínská stránka japonštině nepropadne.
 *
 * @return dvojice (rozpoznaný jazyk, jeho bloky); prázdné bloky = nenašlo se nic nikde.
 */
internal suspend fun resolveAutoLanguage(
    candidates: List<String> = AUTO_CANDIDATE_LANGUAGES,
    recognizeWith: suspend (String) -> List<RawTextBlock>,
): Pair<String, List<RawTextBlock>> {
    var best = candidates.first() to emptyList<RawTextBlock>()
    var bestChars = -1
    for (candidate in candidates) {
        val blocks = recognizeWith(candidate)
        val chars = scriptPageScore(blocks, candidate)
        if (chars > bestChars) {
            best = candidate to blocks
            bestChars = chars
        }
        // Early-break smí jen latinka a japonština s branou kany (ta je díky bráně
        // důkazem skutečné japonštiny). Čínština/korejština se vždy dokončí jako
        // závod - změřeno (CjkRecognizerProbeTest): korejský model na čínské stránce
        // halucinuje 25 hangul slabik a čínský zase čte hangul jako Han (~10), takže
        // early-break na kterémkoliv z nich by ukradl výhru halucinaci. Japonština
        // před branou halucinovala stejně (1 kana odemykala 157 Han), proto musí
        // běžet vždy před čínštinou a nesmí breaknout bez kany.
        val latinish = candidate !in setOf("Japanese", "Chinese", "Chinese (Traditional)", "Korean")
        val confidentJapanese = candidate == "Japanese"
        if (chars >= AUTO_CONFIDENT_CHARS && (latinish || confidentJapanese)) break
        if (chars >= AUTO_CHINESE_DOMINANT_CHARS && candidate in setOf("Chinese", "Chinese (Traditional)")) break
    }
    return best
}

/**
 * Dominantně-jistá čínština - viz [resolveAutoLanguage]. Změřená korejská halucinace
 * na čínských stránkách dosáhla max ~15% skutečného čínského skóre (25 hangul při
 * čínských 169), takže nad 2x prahem je korejský průchod zbytečný. Pod ním (řídké
 * stránky) se korejština vždy dohodnotí - tam by 25 halucinovaných slabik výhru
 * ukrást mohlo.
 */
internal const val AUTO_CHINESE_DOMINANT_CHARS = 40

/**
 * Počet znaků ve "vlastním" písmu modelu - viz [resolveAutoLanguage]. Čínština
 * skóruje Han ideogramy, korejština hangul slabikami a vše ostatní latinkou.
 * Japonština počítá kanu + kanji (Han), ale jen když nějakou kanu má - čistý Han
 * výstup bez kany je prakticky jistě čínština, takže čínská stránka japonštině
 * nesmí propadnout na remízu v pořadí kandidátů.
 */
internal fun scriptCharCount(text: String, language: String): Int {
    var count = 0
    var kana = 0
    var han = 0
    for (c in text) {
        val script = Character.UnicodeScript.of(c.code)
        when (language) {
            "Japanese" -> {
                if (script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA) {
                    kana++
                } else if (script == Character.UnicodeScript.HAN) {
                    han++
                }
            }
            "Korean" -> if (script == Character.UnicodeScript.HANGUL) count++
            "Chinese", "Chinese (Traditional)" -> if (script == Character.UnicodeScript.HAN) count++
            else -> if (script == Character.UnicodeScript.LATIN) count++
        }
    }
    return if (language == "Japanese") kana + han else count
}

/**
 * Skóre kandidáta na úrovni CELÉ stránky - viz [resolveAutoLanguage]. Brána poměru
 * kany pro japonštinu se hodnotí až na součtu přes všechny bloky, ne per-blok:
 * krátká kanji bublina ("魔王") kanu nemá a per-blok brána by jí Han znaky sebrala
 * i na skutečné japonské stránce, zatímco halucinace na čínské stránce je řídká
 * PO CELE stránce. Teprve celostránkový poměr kany spolehlivě oddělí "kanji-hustá
 * japonština" (kana 15%+) od "čínština čtená japonským modelem" (změřeno 0.6-6%).
 *
 * Pro nejaponské jazyky je to prostý součet [scriptCharCount] přes bloky.
 */
internal fun scriptPageScore(blocks: List<RawTextBlock>, language: String): Int {
    if (language != "Japanese") return blocks.sumOf { scriptCharCount(it.text, language) }
    var kana = 0
    var han = 0
    for (b in blocks) {
        for (c in b.text) {
            when (Character.UnicodeScript.of(c.code)) {
                Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                Character.UnicodeScript.HAN -> han++
                else -> {}
            }
        }
    }
    // Brána poměru kany: Han se japonštině počítá jen tehdy, když kana tvoří
    // smysluplný díl textu. Reálná japonština má kanu jako gramatické spojky -
    // typicky 20-60% z (han+kana). Změřená halucinace japonského modelu na čínské
    // stránce (CjkRecognizerProbeTest, Twmanga yaoshenji): 1 kana na 157 han
    // (~0.6%) - bez brány ta jediná kana "odemkla" všech 157 Han a japonština
    // na čínské stránce vyhrála, takže OCR produkovalo guláš ('妖見附体' místo
    // '妖灵附体') a překlad byl nesmysl.
    val cjk = kana + han
    return if (cjk > 0 && kana >= cjk * AUTO_JAPANESE_KANA_RATIO) kana + han else kana
}

/**
 * Minimální podíl kany v (han+kana), od kterého japonskému modelu uznáváme i Han znaky
 * - viz [scriptCharCount]. 0.15 = bezpečně nad změřenou halucinací (~1-6%), bezpečně
 * pod reálnou japonskou prózou (20%+ i u kanji-hustého seininu).
 */
internal const val AUTO_JAPANESE_KANA_RATIO = 0.15

/**
 * Čte se tenhle jazyk zprava doleva (japonská řada panelů/bublin)?
 *
 * Dřív se testovala jen japonština. Tradiční čínština (Tchaj-wan, Hongkong) se ale čte stejně
 * zprava doleva - dostávala tedy bubliny seřazené obráceně a překladový model četl repliky
 * pozpátku, což kazí návaznost dialogu.
 *
 * Zjednodušená čínština schválně NE: manhua vychází typicky ve webtoonovém formátu, který se
 * čte zleva doprava, takže zobecnit to na "cokoliv čínského" by chybu jen přesunulo jinam.
 *
 * Omezení: pod [AUTO_LANGUAGE] se tradiční čínština rozpoznat nedá (viz
 * [AUTO_CANDIDATE_LANGUAGES] - oba čínské zápisy čte jeden model), takže tohle zabere jen
 * tehdy, když si uživatel zdrojový jazyk vybere ručně.
 */
internal fun isRightToLeftScript(language: String): Boolean =
    language == "Japanese" || language == "Chinese (Traditional)"

/** Obaluje Bitmap do [PixelSource] pro [BubbleShapeDetector] - jediné místo, kde algoritmus vidí Android typ. */
private class BitmapPixelSource(private val bitmap: Bitmap) : PixelSource {
    override fun colorAt(x: Int, y: Int): Int = bitmap.getPixel(x, y)
}

/**
 * Čistě on-device ML Kit OCR - nemá s HTTP nic společného, stahování/dekódování bitmapy
 * stránky je zodpovědnost volajícího (viz [PageBitmapLoader]), ne tohohle enginu.
 */
@Singleton
class OcrEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val maskSegmenter: BubbleMaskSegmenter,
    private val bubbleBoxDetector: BubbleBoxDetector,
    private val mangaOcrPipeline: MangaOcrPipeline,
) {
    // Lazy recognizers: CJK jazyky mají vlastní ML Kit model, ostatní spadají na latinkový výchozí
    private val japaneseRecognizer by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
    private val chineseRecognizer by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private val koreanRecognizer by lazy { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
    private val latinRecognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    /**
     * Anglický slovník (76k tvarů, sdílený asset s MT normalizací) pro slovníkový trigger
     * vision eskalace - roztroušená drama sazba dává versálkové tokeny, které ve slovníku
     * nejsou (ONENMELMING), zatímco legitimní caps-lock lettering mangy jsou normální slova.
     * Načítá se lazy až při první stránce s aktivní eskalací; selhání čtení = trigger ztichne
     * (bezpečná degradace - eskalace pak běží jen na geometrické signály).
     */
    private val enOcrWordlist: Set<String>? by lazy {
        runCatching {
            context.assets.open("en_wordlist_full.txt").bufferedReader().use { reader ->
                reader.readLines().mapTo(HashSet()) { it.trim() }
            }
        }.getOrNull()
    }

    private fun recognizerFor(language: String) = when (language) {
        "Japanese" -> japaneseRecognizer
        "Chinese", "Chinese (Traditional)" -> chineseRecognizer
        "Korean" -> koreanRecognizer
        else -> latinRecognizer
    }

    /**
     * @param visionOcrFallback EXPERIMENTÁLNÍ poslední záchrana pro jednotlivou bublinu, když
     *   selže jak manga-ocr, tak ML Kit crop fallback (viz [recognizeJapaneseWithMangaOcr],
     *   plán EXPERIMENT položka 18) - null (výchozí) = vypnuto, appka se chová přesně jako
     *   dřív. Volající ([TranslateRepository]) sem dá lambdu jen když má uživatel nastavený a
     *   nakonfigurovaný vlastní BYOK endpoint ([ByokTranslateClient]) A ještě neutratil svůj
     *   rozpočet volání na tuhle kapitolu - samotný [OcrEngine] o BYOK/kvótách nic neví,
     *   stejný testovatelný vzor jako [resolveAutoLanguage]/`detectWithTallImageSlicing`
     *   (chování injektované jako parametr, ne pevná závislost v konstruktoru - vyhne se tak
     *   nutnosti měnit všechny existující přímé konstrukce [OcrEngine] v androidTestech).
     */
    suspend fun recognize(
        bitmap: Bitmap,
        language: String = "Japanese",
        visionOcrFallback: (suspend (Bitmap) -> String?)? = null,
        /**
         * Override YOLO confidence prahu pro detekci bublin - null = výchozí (0.25).
         * Retry průchod stránek ocr_no_text (validace v68 M7: barevné color-spread
         * stránky manga ch.1 pg2-3 flaky no_text) běží se sníženým prahem - stylizovaný
         * lettering na pestrém podkladu detektor hodnotí nejistě a defaultní práh ho
         * zahodí dřív, než ho manga-ocr vůbec zkusí přečíst. První průchod se nemění,
         * takže cache existujících stránek zůstává konzistentní. POZOR: záměrně stojí
         * PŘED [onPartial] - trailing lambda volajících se váže na poslední parametr
         * a existující call-sitey by se jinak tiše rozbily.
         */
        yoloConfThreshold: Float? = null,
        /**
         * Průběžně dostává nejlepší dosud rozpoznanou podobu stránky - voláno po každé
         * dokončené japonské bublině a po merge řádků. TranslateRepository z ní při
         * timeoutu stránky poskládá částečný výsledek, místo aby 40s rozpoznané práce
         * propadlo jako "bez textu" (audit OCR-3).
         */
        onPartial: ((List<RawTextBlock>) -> Unit)? = null,
    ): List<RawTextBlock> = withContext(Dispatchers.IO) {
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        if (w == 0f || h == 0f) return@withContext emptyList()

        // Pod "Auto" se rozpoznávač vybírá podle toho, který na téhle stránce opravdu něco
        // našel (viz resolveAutoLanguage) - dřív pro "Auto" neexistovala větev a spadlo to
        // na latinku, takže japonská stránka nevrátila nic použitelného.
        // OCR-13: dlouhé webtoon pruhy se řežou na překrývající se díly (<= 8000 px) jak pro
        // normální, tak pro invertovaný průchod, aby ML Kit ani inverze nealokovaly stovky MB
        // nativní paměti na jednu stránku.
        val (resolvedLanguage, lines) = if (language == AUTO_LANGUAGE) {
            resolveAutoLanguage { candidate -> recognizeLinesOnBitmap(candidate, bitmap, invert = false) }
        } else {
            language to recognizeLinesOnBitmap(language, bitmap, invert = false)
        }

        // Bílé písmo na tmavé kresbě (audit Vagabondu: "SOMEONE'S THERE." v nočním
        // panelu zůstalo nepřeložené) ML Kit v normální polaritě nevidí - na stránce
        // s výrazným tmavým podílem proběhne navíc jeden průchod na INVERTOVANÉ
        // bitmapě a jeho řádky se přidají jen tam, kde normální průchod nic nenašel.
        // Invertovaný průchod se navíc vždy zkusí, když normální nenašel VŮBEC NIC
        // (stránka ocr_no_text): světlý caption lettering na šedé/pestre kresbě nemá
        // dost tmavé plochy na práh, ale v inverzi ho ML Kit přečte (audit Vagabond
        // ch.6 - stránka s bílými captiony "FOR THE FIRST TIME IN MY LIFE" na
        // kresbě mečů dávala opakovaně 0 bloků).
        val allLines = if (shouldRunInvertedOcrPass(bitmap) || lines.isEmpty()) {
            val inverted = recognizeLinesOnBitmap(
                resolvedLanguage,
                bitmap,
                invert = true,
                skipBrightSlices = lines.isNotEmpty(),
            )
            // F3: invertované řádky nesou provenance příznak (white-on-dark - režim, kde ML
            // Kit halucinuje i velké glyfy) a degenerované normální čtení (`(t.`) už čistého
            // invertovaného kandidáta nepotlačí - viz [mergeInvertedPassLines].
            mergeInvertedPassLines(lines, inverted)
        } else {
            lines
        }
        // Celostránková nula nemusí znamenat prázdnou stránku - viz [recognizeInQuadrants].
        // Japonština řádky k OBJEVENÍ textu nepotřebuje (bubliny čte manga-ocr přes YOLO
        // boxy; `allLines` jí slouží jen pro dopočet lineCount), proto skládací průchod
        // běží jen pro řádkovou větev.
        val mergedLines = if (allLines.isEmpty() && resolvedLanguage != "Japanese") {
            recognizeInQuadrants(bitmap, resolvedLanguage, w, h)
        } else {
            allLines
        }

        // Sampling barvy pozadí i detekce tvaru bubliny potřebují ještě živou bitmapu,
        // proto běží tady a ne až v TranslateRepository, kam se bitmapa vůbec nedostane
        // (jen relativní souřadnice).
        val pixelSource = BitmapPixelSource(bitmap)
        // Pořadí, ve kterém tenhle seznam skončí, je i pořadí, ve kterém bubliny uvidí
        // překladový model (viz GeminiUltraPrompt.buildUserPrompt) - bez řazení do
        // skutečného pořadí čtení dostával model repliky v podstatě náhodně (podle
        // union-find indexu z mergeNearbyLines), což kazilo návaznost dialogu.
        //
        // noWallBetween: čistě geometrická blízkost (shouldMerge) nestačí - dvě RŮZNÉ
        // bubliny/captions vedle sebe můžou geometrii splňovat, ale mezi nimi je vždycky
        // vizuální hranice (obrys, jiná barva boxu). Bez týhle kontroly se sloučily do
        // jednoho bloku: jedna bublina zmizela beze zbytku (viz uživatelská zpětná vazba),
        // druhá na stránce s reklamou vytvořila jednu přebujelou barevnou plochu.
        //
        // Japonština má od téhle chvíle úplně jinou cestu (viz spec sekce 4): manga-ocr
        // čte VÝŘEZ CELÉ bubliny najednou, ne řádek po řádku, takže se `lines` (ML-Kit
        // trial, co jen ROZHODL, že stránka je japonská) NESLUČUJE přes mergeNearbyLines -
        // shouldMerge je pravidlo pro řádkové OCR, ne pro celobublinové. `lines` se ale
        // dál předává do recognizeJapaneseWithMangaOcr, protože jeho řádková geometrie je
        // jediný způsob, jak dopočítat RawTextBlock.lineCount pro celobublinový box (viz
        // tam) - bez toho by každý japonský blok nesl lineCount=1 bez ohledu na skutečný
        // počet řádků, což tiše rozbíjí TranslationLayout i BubbleClassifier (audit finding
        // Important #3).
        //
        // YOLO detektor (BubbleBoxDetector) - nezávislý vizuální signál "kde je bublina",
        // počítá se JEDNOU tady a sdílí mezi oběma větvemi níž: japonština ho odjakživa
        // potřebovala pro celobublinový crop (manga-ocr), NE-japonské jazyky ho teď navíc
        // používají jako DALŠÍ veto proti špatně sloučeným řádkům (viz
        // [linesInDifferentYoloBoxes]) - stejný nezávislý detektor, žádný nový model. Dlouhý
        // webtoon/manhwa pruh se před detekcí rozřeže na překrývající se díly (viz
        // [detectWithTallImageSlicing]) - na "normální" stránce je to no-op.
        //
        // Na paměťově vytíženém/slabém zařízení (DeviceResourcePolicy.shouldAttemptOnDeviceModels
        // == false) se YOLO/manga-ocr vůbec nezkouší - ONNX modely by na takovém telefonu spíš
        // skončily OOM než použitelným výsledkem. Japonština pak spadá na stejnou
        // ML-Kit-line-merge cestu jako ostatní jazyky (bez YOLO korekce, protože není co sdílet).
        // Gate se vyhodnocuje per-page, ale modely se nikdy neukládají (singleton) - po
        // prvním načtení je paměť irrevocabolně committed, takže re-evaluation nic nechrání
        // a jen způsobuje flapping: stránka 3 by četla manga-ocrem a stránka 4 ML-Kitem podle
        // momentálního systémového tlaku. Pozitivní rozhodnutí se proto latchuje - jakmile
        // se modely jednou zkusily, zůstává cesta konzistentní do restartu procesu. Negativní
        // se latchovat nesmí: transientní memory spike (typicky právě OCR inflight zatížení,
        // které měření samo zatěžuje) by jinak zavřel bránu natrvalo. Měření samotné běží
        // per-page i po latchi - je to levný syscall a čerstvé vstupy v logu ukážou vývoj
        // tlaku (A2.1 device validace čte právě je).
        val modelsDiagnosis = DeviceResourcePolicy.diagnoseOnDeviceModels(context)
        val onDeviceModelsOk = if (onDeviceModelsLatched) {
            true
        } else {
            modelsDiagnosis.decision.also { ok ->
                if (ok) onDeviceModelsLatched = true
            }
        }
        if (BuildConfig.DEBUG) {
            // A2.1 observabilita - bez vstupů gate se na zařízení nepozná, proč se
            // japonská stránka sveze do line-merge cesty (validace v68: manga-ocr
            // v produkci evidovaně neběží). latched=true znamená modelsOk z latch
            // rozhodnutí, ne z čerstvého měření - interpretovat první stránku kapitoly.
            Log.d(
                "OcrPath",
                "lang=$resolvedLanguage modelsOk=$onDeviceModelsOk " +
                    "availMB=${modelsDiagnosis.availableBytes / 1024 / 1024} lowMem=${modelsDiagnosis.lowMemory} latched=$onDeviceModelsLatched",
            )
        }
        val yoloBoxes = if (onDeviceModelsOk) {
            detectWithTallImageSlicing(bitmap) { slice ->
                bubbleBoxDetector.detect(slice, confThreshold = yoloConfThreshold ?: 0.25f)
            }
        } else {
            emptyList()
        }
        val mergedBase = if (resolvedLanguage == "Japanese" && onDeviceModelsOk) {
            // Kazda dokoncena bublina se hned hlasi jako castecny vysledek - japonska
            // cesta ma per-bublinu strop 8 s a 5+ tezkych bublin pretece strankovy
            // timeout, takze bez sinku by se rozpoznany text zahodil cely (OCR-3).
            val partialAcc = mutableListOf<RawTextBlock>()
            sortIntoReadingOrder(
                recognizeJapaneseWithMangaOcr(bitmap, allLines, yoloBoxes, visionOcrFallback) { block ->
                    partialAcc += block
                    onPartial?.invoke(sortIntoReadingOrder(partialAcc.toList(), rightToLeft = true))
                },
                rightToLeft = true,
            )
        } else {
            val pageAspectRatio = if (bitmap.height > 0) bitmap.width.toFloat() / bitmap.height.toFloat() else 1f
            sortIntoReadingOrder(
                // Po řádkovém merge ještě sloučíme bloky padající do STEJNÉHO YOLO boxu -
                // jsou to dva textové kusy pod jedním kresleným obrysem (audit Vagabondu:
                // "MATA-HACHI'S BEEN" zůstalo EN vedle přeložené půlky téže bubliny).
                // Poslední sloučení: řádky caption letteringu na kresbě (mimo YOLO
                // boxy) sesaděné pod sebou do jednoho bloku - jinak se každý díl
                // věty překládá zvlášť a stránka vyjde napůl EN, napůl CS (viz
                // [mergeArtCaptionBlocks]).
                mergeArtCaptionBlocks(
                    mergeBlocksInSameYoloBox(
                        mergeNearbyLines(
                            rapidOcrRescueLines(context, bitmap, mergedLines, resolvedLanguage),
                            noWallBetween = { a, b ->
                                !hasWallBetween(
                                    pixelSource,
                                    bitmap.width,
                                    bitmap.height,
                                    a,
                                    b,
                                    onWallCheck = { hits, total, hasWall -> logWallCheck(a.text, b.text, hits, total, hasWall) },
                                ) && !linesInDifferentYoloBoxes(a, b, yoloBoxes)
                            },
                            onStructuredFieldMerge = ::logStructuredFieldMerge,
                            pageAspectRatio = pageAspectRatio,
                        ),
                        yoloBoxes,
                        pageAspectRatio = pageAspectRatio,
                    ),
                    yoloBoxes,
                    noWallBetween = { a, b ->
                        !hasWallBetween(pixelSource, bitmap.width, bitmap.height, a, b)
                    },
                    pageAspectRatio = pageAspectRatio,
                ),
                // Rozhoduje ROZPOZNANÝ jazyk, ne ten nastavený - pod "Auto" byl nastavený jazyk
                // doslova "Auto", takže japonská stránka dostala pořadí zleva doprava a model
                // četl repliky pozpátku.
                rightToLeft = isRightToLeftScript(resolvedLanguage),
            ).filter { block ->
                // Strukturální filtr "je to opravdu text" - ML Kit detekuje i čte
                // najednou, takže umí halucinovat blok na čisté kresbě (šrafování,
                // rastr, náplň) a patch pak přemaluje kresbu (audit Vagabond p17).
                // Japonská větev filtr nepotřebuje - její bloky už jsou gated
                // YOLO+manga-ocr detektorem. Filtr je konzervativní: zamítá jen
                // struktury, které lettering nedávají A které zároveň nepotvrdí
                // nezávislý YOLO detektor (dva nesouhlasné signály -> spíš text).
                var rejectReason: String? = null
                val plausible = isPlausibleTextBlock(
                    pixelSource, bitmap.width, bitmap.height,
                    block.leftF, block.topF, block.rightF, block.bottomF,
                ) { rejectReason = it }
                when {
                    plausible -> true
                    yoloBoxes.any { blockOverlapsBox(block, it) >= YOLO_CORROBORATE_OVERLAP } -> {
                        if (BuildConfig.DEBUG) {
                            Log.d("OcrBlockFilter", "rescue reason=$rejectReason text=\"${block.text.take(30)}\"")
                        }
                        true
                    }
                    else -> {
                        if (BuildConfig.DEBUG) {
                            Log.d("OcrBlockFilter", "reject reason=$rejectReason text=\"${block.text.take(30)}\" box=[${block.leftF},${block.topF},${block.rightF},${block.bottomF}]")
                        }
                        false
                    }
                }
            }
        }
        val merged = if (resolvedLanguage != "Japanese" && onDeviceModelsOk) {
            // Recovery: YOLO textové regiony, do kterých žádný blok nespadá =
            // lettering, který ML Kit přeskočil (stránky "ocr_no_text" nebo
            // osamocený free text/SFX). Crop se přečte znovu s větším zoomem -
            // stejná cesta jako japonská větev, jen s ML Kit recognizerem.
            sortIntoReadingOrder(
                mergedBase + recoverMissedTextBlocks(bitmap, resolvedLanguage, mergedBase, yoloBoxes, pixelSource),
                rightToLeft = isRightToLeftScript(resolvedLanguage),
            )
        } else {
            mergedBase
        }
        // Vision eskalační post-pass: bloky, jejichž rozpoznaný text je podezřelý
        // (malé CJK glyfy - změřená halucinační zóna ML Kit, zkomolená drama sazba -
        // viz [VisionOcrEscalation.shouldEscalate]), se přečtou znovu vision LLM chainou
        // a jejich text se nahradí. Na rozdíl od blank-rescue (který chytá jen "nic
        // nerozpoznáno") tahle cesta řeší horší režim selhání: recognizer sebevědomě
        // vrátil ŠPATNÝ text. Eskalace běží až po kompletním merge - geometrically
        // finální bloky, jediný crop na blok, žádná duplicitní práce za sloučené řádky.
        // Null lambda (výchozí) = vypnuto, stránka se chová přesně jako dřív.
        val escalated = if (visionOcrFallback == null) {
            merged
        } else {
            val wordlist = enOcrWordlist
            val isKnownWord: (String) -> Boolean = { w -> wordlist == null || wordlist.contains(w) }
            // Eskalace běží paralelně s omezenou mírou - sériově by hustá manhua stránka
            // (10+ podezřelých bloků) přes 2 req/min anonymní OVH lanes trvala minuty.
            // Rate limity jednotlivých lanes hlídá ProviderHealth, takže souběžnost jen
            // zrychluje čekání, ne porušuje kvóty (429 lane odstaví, chaina jede dál).
            val indexed = merged.mapIndexedNotNull { index, block ->
                val heightPx = (block.bottomF - block.topF) * h
                if (VisionOcrEscalation.shouldEscalate(
                        block.text,
                        heightPx,
                        block.lineCount,
                        block.isVertical,
                        isKnownWord,
                        fromInvertedPass = block.fromInvertedPass,
                        kanaExpected = resolvedLanguage == "Japanese",
                    )
                ) {
                    index to block
                } else {
                    null
                }
            }
            if (indexed.isEmpty()) {
                merged
            } else {
                val semaphore = kotlinx.coroutines.sync.Semaphore(VISION_ESCALATION_PARALLELISM)
                val replacements = coroutineScope {
                    indexed.map { (index, block) ->
                        async {
                            semaphore.withPermit {
                                val crop = cropBlockWithMargin(bitmap, block)
                                val visionText = try {
                                    withTimeoutOrNull(VISION_OCR_ESCALATION_TIMEOUT_MILLIS) { visionOcrFallback(crop) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    if (BuildConfig.DEBUG) Log.d("OcrEngine", "vision escalation failed: ${e.message}")
                                    null
                                }
                                if (!visionText.isNullOrBlank() && visionText != block.text) {
                                    if (BuildConfig.DEBUG) {
                                        Log.d("OcrEngine", "vision escalation replaced \"${block.text.take(30)}\" -> \"${visionText.take(30)}\"")
                                    }
                                    index to visionText
                                } else {
                                    null
                                }
                            }
                        }
                    }.map { it.await() }
                }
                val replacementMap = replacements.filterNotNull().toMap()
                merged.mapIndexed { index, block -> replacementMap[index]?.let { block.copy(text = it) } ?: block }
            }
        }
        // Kompletni slouceny seznam (pred anotaci barev/tvaru) - posledni a nejlepsi
        // castecny vysledek, ktery pri timeoutu jeste muze poslouzit (OCR-3).
        onPartial?.invoke(escalated)
        // A2.4 observabilita: slovnikova konzistence latin OCR. Ciste mereni pro
        // logcat (OcrNoise) - zadny autofix, zadne flagovani bloku (spec 2.4).
        // Pocita se jen v DEBUG buildech: metrika zatim nema konzumenta mimo
        // logcat a v release by byla mrtva prace. Az repair lane bude mit klice,
        // zvedne se odsud do confidence penalty.
        if (BuildConfig.DEBUG) {
            val wordlist = enOcrWordlist
            if (wordlist != null) {
                val isKnownWord: (String) -> Boolean = { w -> wordlist.contains(w) }
                var latinBlocks = 0
                var noisyBlocks = 0
                var worstRatio = 0f
                for (block in escalated) {
                    // CJK-dominantni bloky latin slovnikem nemerit - jmena/kanji
                    // by metriku zahltily false misses (merime OCR sum latinky).
                    if (VisionOcrEscalation.cjkRatio(block.text) >= 0.5f) continue
                    val score = LatinOcrNoise.score(block.text, isKnownWord)
                    if (score.tokens < 2) continue
                    latinBlocks++
                    if (score.missRatio > worstRatio) worstRatio = score.missRatio
                    if (score.missRatio >= 0.5f) {
                        noisyBlocks++
                        Log.d(
                            "OcrNoise",
                            "noisy block miss=${score.missed}/${score.tokens} " +
                                "misses=${score.missedSample} text=\"${block.text.take(40)}\"",
                        )
                    }
                }
                Log.d("OcrNoise", "latinBlocks=$latinBlocks noisy=$noisyBlocks worstMissRatio=%.2f".format(worstRatio))
            }
        }
        logIfSuspiciousReadingOrder(escalated)
        // Prvni pruchod: klasicke (flood-fill / edge-aware) pokusy o tvar pro kazdy blok. Bloky,
        // kde OBA selzaly, se sesbiraji do `needsMaskSegmenter` - GPL model (viz nize) se pak
        // spusti nejvyse JEDNOU za celou stranku, ne opakovane za kazdou takovou bublinu (ktera
        // by jinak sdileny OCR timeout mohla vycerpat, viz TranslateRepository.PAGE_OCR_TIMEOUT_MILLIS).
        data class Pending(val block: RawTextBlock, val bgSample: BgSample, val others: List<RawTextBlock>, val shapeFromClassic: List<BubbleShapePoint>?)
        val pending = escalated.mapIndexed { index, block ->
            val bgSample = sampleBackgroundColor(bitmap, block)
            val detected = BubbleShapeDetector.detectShape(
                source = pixelSource,
                width = bitmap.width,
                height = bitmap.height,
                seeds = ringSeeds(block.leftF, block.topF, block.rightF, block.bottomF, bitmap.width, bitmap.height),
                // Detektor tvaru (flood-fill) potřebuje JEDNU referenční barvu pozadí, ne
                // gradient - průměr obou polovin je pro tenhle účel dost přesný.
                bgColorArgb = averageArgb(bgSample.topArgb, bgSample.bottomArgb),
                textAreaPx = textAreaPx(block.leftF, block.topF, block.rightF, block.bottomF, bitmap.width, bitmap.height),
                onRatioMeasured = ::logShapeRatio,
            )
            // Kaskadova replika byva nakreslena jako dve PREKRYVAJICI SE bublinky, ktere tvori
            // jednu spojitou bilou plochu - flood-fill se pres ten pas prelije do sousedniho
            // laloku a vratil by tvar pokryvajici oba. Vypln by pak premalovala cizi text, a to
            // i text, ktery appka vubec neprelozila. Viz clampShapeToOwnLobe.
            //
            // Kdyz flood-fill selze (MAX_SHAPE_TO_TEXT_AREA_RATIO/odtekly obrys), pouzije se
            // jeste jednodussi paprskovy fallback, ktery najde hranici bubliny pres barevnou
            // zmenu okolo OCR boxu - viz [BubbleShapeDetector.edgeAwareShape].
            val bgColor = averageArgb(bgSample.topArgb, bgSample.bottomArgb)
            val others = escalated.filterIndexed { i, _ -> i != index }
            val shapeFromClassic = when {
                detected != null -> clampShapeToOwnLobe(shape = detected, own = block, others = others)
                bgSample.uniform -> BubbleShapeDetector.edgeAwareShape(
                    source = pixelSource,
                    width = bitmap.width,
                    height = bitmap.height,
                    leftF = block.leftF,
                    topF = block.topF,
                    rightF = block.rightF,
                    bottomF = block.bottomF,
                    bgColorArgb = bgColor,
                )?.let { edgeShape -> clampShapeToOwnLobe(shape = edgeShape, own = block, others = others) }
                else -> null
            }
            Pending(block, bgSample, others, shapeFromClassic)
        }

        // POSLEDNI zaloha pro bubliny s hranatym/"impact" obrysem, kde flood-fill nenajde
        // uzavrenou barevnou hranici ani zjednodusenym paprskovym pokusem vys - viz
        // BubbleMaskSegmenter (GPL-3.0, assets/models/NOTICE.md). Spousti se jen kdyz aspon
        // jeden blok potrebuje zalohu, a i pak jen JEDNOU pro celou stranku.
        val pageSegmentation = if (pending.any { it.shapeFromClassic == null }) maskSegmenter.detectPage(bitmap) else null

        val result = pending.map { p ->
            val shape = p.shapeFromClassic ?: pageSegmentation?.let { page ->
                maskSegmenter.matchShape(
                    page = page,
                    targetLeftF = p.block.leftF,
                    targetTopF = p.block.topF,
                    targetRightF = p.block.rightF,
                    targetBottomF = p.block.bottomF,
                )
            }?.let { segShape -> clampShapeToOwnLobe(shape = segShape, own = p.block, others = p.others) }
            p.block.copy(
                bgColorTopArgb = p.bgSample.topArgb,
                bgColorBottomArgb = p.bgSample.bottomArgb,
                bgUniform = p.bgSample.uniform,
                shape = shape,
            )
        }
        logShapeCoverage(result.size, result.count { it.shape != null })
        result
    }

    /**
     * Poslední celostránková záchrana před outcome "no_text": stránku rozřízne na
     * překrývající se čtvrtky a ML Kit spustí na každé zvlášť, řádky přepočte do
     * souřadnic stránky a zdeduplikuje. Obří dekorativní plochy (velké kanji SFX,
     * celostránkové ilustrace) umí nativní detekci textových bloků vyradit natolik,
     * že recognizer na celé stránce nevrátí ANI JEDEN řádek, i když na ní normální
     * lettering je (audit: strana s "YOU BASTARD!" vedle obřího kanji SFX - celá
     * stránka opakovaně 0 řádků). Volá se JEN když normální i invertovaný průchod
     * skončily prázdné - 4 ML Kit volání se tak platí jen na stránce, jejíž výsledek
     * by jinak byla nula.
     */
    private suspend fun recognizeInQuadrants(
        bitmap: Bitmap,
        language: String,
        w: Float,
        h: Float,
    ): List<RawTextBlock> {
        val out = mutableListOf<RawTextBlock>()
        for (tile in QUADRANT_TILES) {
            val l0 = (tile[0] * w).toInt().coerceIn(0, bitmap.width - 1)
            val t0 = (tile[1] * h).toInt().coerceIn(0, bitmap.height - 1)
            val r0 = (tile[2] * w).toInt().coerceIn(l0 + 1, bitmap.width)
            val b0 = (tile[3] * h).toInt().coerceIn(t0 + 1, bitmap.height)
            val tileW = (r0 - l0).toFloat()
            val tileH = (b0 - t0).toFloat()
            val tile = Bitmap.createBitmap(bitmap, l0, t0, r0 - l0, b0 - t0)
            val tileLines = try {
                recognizeLines(language, InputImage.fromBitmap(tile, 0), tileW, tileH).also {
                    // Recyklovat až po normálním dokončení ML Kit úlohy (ne při CancellationException -
                    // viz audit Important #5, nativní vlákno ML Kitu by mohlo ještě číst buffer).
                    if (tile !== bitmap) tile.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (tile !== bitmap) tile.recycle()
                e.report("ocr:quadrant")
                emptyList()
            }
            for (line in tileLines) {
                val mapped = line.copy(
                    leftF = (l0 + line.leftF * tileW) / w,
                    topF = (t0 + line.topF * tileH) / h,
                    rightF = (l0 + line.rightF * tileW) / w,
                    bottomF = (t0 + line.bottomF * tileH) / h,
                )
                if (out.none { normalizedOverlap(it, mapped) >= 0.5f }) out += mapped
            }
        }
        return out
    }

    /**
     * Má stránka tolik tmavé plochy, že se vyplatí zkusit invertovaný OCR průchod
     * (bílé písmo na tmavé kresbě - viz komentář u `allLines` v [recognize])?
     * Podmínka drží extra ML Kit call jen na skutečně tmavých stránkách - světlá
     * stránka nemá co objevit.
     */
    private fun shouldRunInvertedOcrPass(bitmap: Bitmap): Boolean {
        val sample = Bitmap.createScaledBitmap(bitmap, INVERSE_SAMPLE_W, INVERSE_SAMPLE_H, true)
        val pixels = IntArray(INVERSE_SAMPLE_W * INVERSE_SAMPLE_H)
        try {
            sample.getPixels(pixels, 0, INVERSE_SAMPLE_W, 0, 0, INVERSE_SAMPLE_W, INVERSE_SAMPLE_H)
        } finally {
            if (sample !== bitmap) sample.recycle()
        }
        return darkPixelFraction(pixels) >= DARK_FRACTION_FOR_INVERSE_PASS
    }

    /**
     * Spustí ML Kit rozpoznávání řádků nad [bitmap] (normálně nebo s inverzí barev).
     * U dlouhých webtoon pruhů ([shouldSliceForOcr]) rozřeže bitmapu na překrývající se
     * horizontální díly, takže ani inverze ani interní buffery ML Kitu nepřesáhnou velikost
     * jedné dlaždice (OCR-13). Dočasné bitmapy se recyklují až po normálním návratu ML Kitu,
     * nikdy ne při zrušení korutiny (audit Important #5).
     */
    private suspend fun recognizeLinesOnBitmap(
        language: String,
        bitmap: Bitmap,
        invert: Boolean,
        skipBrightSlices: Boolean = false,
    ): List<RawTextBlock> {
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        if (!shouldSliceForOcr(bitmap.width, bitmap.height)) {
            if (!invert) {
                return recognizeLines(language, InputImage.fromBitmap(bitmap, 0), w, h)
            }
            val invertedBmp = invertColors(bitmap)
            return recognizeLines(language, InputImage.fromBitmap(invertedBmp, 0), w, h).also {
                invertedBmp.recycle()
            }
        }

        val regions = computeOcrSliceRegions(bitmap.width, bitmap.height)
        val collected = mutableListOf<RawTextBlock>()
        for (region in regions) {
            val sliceH = region.bottomPxExcl - region.topPxIncl
            val tile = Bitmap.createBitmap(bitmap, 0, region.topPxIncl, bitmap.width, sliceH)
            val sliceLines = if (!invert) {
                recognizeLines(language, InputImage.fromBitmap(tile, 0), w, sliceH.toFloat()).also {
                    if (tile !== bitmap) tile.recycle()
                }
            } else if (skipBrightSlices && !shouldRunInvertedOcrPass(tile)) {
                if (tile !== bitmap) tile.recycle()
                continue
            } else {
                val invTile = invertColors(tile)
                if (tile !== bitmap) tile.recycle()
                recognizeLines(language, InputImage.fromBitmap(invTile, 0), w, sliceH.toFloat()).also {
                    if (invTile !== tile && invTile !== bitmap) invTile.recycle()
                }
            }
            collected += remapSliceRawBlocks(sliceLines, region, bitmap.height)
        }
        return deduplicateSliceRawBlocks(collected)
    }

    /** Podíl pixelů s luminancí pod 70/255 - tmavé panely, kde může být bílý lettering. */
    internal fun darkPixelFraction(pixels: IntArray): Float {
        if (pixels.isEmpty()) return 0f
        var dark = 0
        for (p in pixels) {
            val lum = 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
            if (lum < DARK_LUMINANCE_THRESHOLD) dark++
        }
        return dark.toFloat() / pixels.size
    }

    /**
     * Je podklad řádkové oblasti jednolitý? - interior měření pro uniformity-aware cap
     * rescue (viz [rapidOcrRescueLines]). Delegát na kalibrovanou [isUniformBackground]
     * z TextPatch logiky: near-median podíl + prostorová koherence luminance, což je
     * záměrně robustní vůči inkoustu uvnitř (medián dominuje, tahy jsou menšina).
     */
    private fun measureInteriorUniform(bitmap: Bitmap, line: RawTextBlock): Boolean {
        val crop = cropBlockWithMargin(bitmap, line, marginFraction = 0f)
        val cw = crop.width
        val ch = crop.height
        if (cw < 8 || ch < 4) return true // titěrný crop - nechat konzervativní uniform větev
        val lum = IntArray(cw * ch)
        for (y in 0 until ch) {
            for (x in 0 until cw) {
                val p = crop.getPixel(x, y)
                lum[y * cw + x] = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
            }
        }
        return isUniformBackground(lum, cw, ch, 0, 0, cw, ch)
    }

    /**
     * Druhy nazor nad ML Kit recognizerem pro male CJK radky - PP-OCRv6 rec-only pipeline
     * (viz [RapidOcrRecognizer]). ML Kit u ~15px glyphu halucinuje znaky (zmereno 2026-12-19),
     * PP-OCRv6 je na stejnem materialu presny (zmereno 2026-12-20: 23/23 na 15px JPEG q75).
     *
     * Scope je SCHVALNE uzky:
     * - jen horizontalni radky (w>h) - vertikalni sazba vyzaduje rotaci glyphu, kterou rec
     *   model neumi; vertikalni japonstinu obstara manga-ocr
     * - jen cinsky-jazykove cesty ("Chinese"/"Chinese (Traditional)") - PP-OCRv6 small slovnik
     *   nema hangul vubec (overeno 2026-12-20: 0/11172 slabik), korean by dostal spatne znaky
     * - vyskovy cap je uniformity-aware (v68/F3): 27px na uniformnim pozadi (velke glyfy
     *   tam ML Kit cte dobre, nema smysel palit CPU na prejmenovani spravneho textu),
     *   60px na nonuniform art pozadi a u white-on-dark radku z inverted pruchodu -
     *   produkce yaoshenji ch.2 tam halucinuje i pri glyfech 35-50px. Inverted radky
     *   se cropuji v opravene polarite (PP-OCR je trenovany dark-on-light). Accept-confidence
     *   0.85 chrani spravna cteni pred korupci, cena rozsireni je jen CPU.
     *
     * Bezi az po inverzi/quadrant sberatelskych cestach, takze opravi texty pred merge -
     * spravny text pak protece celou pipeline (merge, validace, preklad) a vision eskalace
     * se pro nej uz neaktivuje = uspora kvot. Nedostupny model (nestazeny) = no-op.
     */
    private fun rapidOcrRescueLines(context: android.content.Context, bitmap: Bitmap, lines: List<RawTextBlock>, resolvedLanguage: String): List<RawTextBlock> {
        if (resolvedLanguage != "Chinese" && resolvedLanguage != "Chinese (Traditional)") return lines
        if (!RapidOcrRecognizer.isReady(context)) return lines
        val h = bitmap.height
        var replaced = 0
        val out = lines.map { line ->
            val lineHeightPx = (line.bottomF - line.topF) * h
            val lineWidthPx = (line.rightF - line.leftF) * bitmap.width
            // Uniformita pozadí se měří jen pro řádky v pásmu, kde na ní záleží
            // (27-60px - pod 27 rescue běží tak jako tak, nad 60 nikdy) a jen pro
            // ne-invertované řádky (inverted provenance cap zvedá sama). Měří se
            // INTERIÉR řádky near-median+koherence metrikou [isUniformBackground],
            // NE prstenec [sampleBackgroundColor]: ring kolem tenké řádkové boxu
            // kontaminují tahy písma (OCR box glyfy poddimenzuje), takže by i čistá
            // bublina změřila nonuniform a cap 60 by se fakticky vzdalil na všechno
            // - ztráta kontroly CPU nákladů. Interiér s inkoustem uvnitř měří papír
            // korektně (změřená separace 58-66% vs art 5-16%, viz TextPatch).
            val needsUniformity = lineHeightPx >= RAPIDOCR_RESCUE_MAX_LINE_PX &&
                lineHeightPx < RAPIDOCR_RESCUE_ART_MAX_LINE_PX &&
                !line.fromInvertedPass
            val bgUniform = if (needsUniformity) measureInteriorUniform(bitmap, line) else true
            if (!shouldAttemptRapidOcrRescue(lineWidthPx, lineHeightPx, line.text, bgUniform, line.fromInvertedPass)) {
                return@map line
            }
            val crop = cropBlockWithMargin(bitmap, line, marginFraction = 0.06f)
            // F3 polarity fix: řádka z invertovaného průchodu je white-on-dark, ale crop je
            // z NORMÁLNÍ bitmapy - PP-OCRv6 je trénovaný na tmavý text na světlém podkladu,
            // takže bez inverze cropu četl špatně nebo nic a rescue plnil CPU zbytečně.
            val recInput = if (line.fromInvertedPass) invertColors(crop) else crop
            val rec = RapidOcrRecognizer.recLine(context, recInput)
            if (rec != null && rec.first.isNotBlank() && rec.second >= RapidOcrRecognizer.ACCEPT_CONFIDENCE && rec.first != line.text) {
                replaced++
                line.copy(text = rec.first)
            } else {
                line
            }
        }
        if (replaced > 0 && BuildConfig.DEBUG) Log.d("OcrEngine", "rapidocr rescue: replaced $replaced/${lines.size} lines")
        return out
    }

    /** Invertovaná kopie bitmapy - bílý text na černé kresbě se stane černým na bílém. */
    private fun invertColors(bitmap: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        val matrix = ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        Canvas(out).drawBitmap(bitmap, 0f, 0f, Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) })
        return out
    }

    /**
     * Podíl menšího boxu pokrytý druhým (containment, ne IoU - malý řádek uvnitř
     * velkého bloku má padnout taky). >=0,5 znamená, že invertovaný řádek popisuje
     * stejné místo, co už normální průchod našel, a přidával by jen duplicitu.
     */
    private fun normalizedOverlap(a: RawTextBlock, b: RawTextBlock): Float {
        val interW = minOf(a.rightF, b.rightF) - maxOf(a.leftF, b.leftF)
        val interH = minOf(a.bottomF, b.bottomF) - maxOf(a.topF, b.topF)
        if (interW <= 0f || interH <= 0f) return 0f
        val inter = interW * interH
        val areaA = (a.rightF - a.leftF) * (a.bottomF - a.topF)
        val areaB = (b.rightF - b.leftF) * (b.bottomF - b.topF)
        return inter / minOf(areaA, areaB).coerceAtLeast(0.000001f)
    }

    /**
     * Containment-overlap mezi OCR blokem a YOLO detekcí (podíl MENŠÍHO boxu pokrytý
     * druhým) - stejné měřítko jako [normalizedOverlap], jen pro různé typy.
     */
    private fun blockOverlapsBox(block: RawTextBlock, box: DetectedBubbleBox): Float =
        yoloOverlapFraction(
            block.leftF, block.topF, block.rightF, block.bottomF,
            box.leftF, box.topF, box.rightF, box.bottomF,
        )

    /**
     * Recovery pro "ocr_no_text" / přeskočený lettering (plán Fáze 2A): YOLO boxy,
     * do kterých nespadá ŽÁDNÝ finální OCR blok, se oříznou (stejný margin jako
     * [cropBubbleBoxWithMargin]) a přečtou znovu ML Kitem - na izolovaném výřezu
     * je text pro recognizer relativně větší, takže ho najde i tam, kde celostránkový
     * průchod selhal. Řádky z jednoho cropu se sloučí do JEDNOHO bloku (stejně jako
     * japonská celobublinová cesta), jinak by se každý řádek překládal zvlášť.
     *
     * Pojistky: max [MAX_RECOVERY_CROPS] cropů na stránku (cena), strop velikosti
     * boxu (obří misdetekce = panel, ne text), garbagge/strukturální filtr na
     * výsledku (crop kresby nesmí vyrobit halucinaci jako p17) a dedup vůči
     * existujícím i mezi recovery bloky navzájem.
     */
    private suspend fun recoverMissedTextBlocks(
        bitmap: Bitmap,
        language: String,
        existing: List<RawTextBlock>,
        yoloBoxes: List<DetectedBubbleBox>,
        pixelSource: PixelSource,
    ): List<RawTextBlock> {
        val pageW = bitmap.width.toFloat()
        val pageH = bitmap.height.toFloat()
        val uncovered = selectRecoveryCrops(existing, yoloBoxes)
        if (uncovered.isEmpty()) return emptyList()
        if (BuildConfig.DEBUG) {
            Log.d(
                "OcrRecovery",
                "yoloBoxes=${yoloBoxes.size} covered=${yoloBoxes.size - uncovered.size} crops=${uncovered.size} existing=${existing.size}",
            )
        }

        val out = mutableListOf<RawTextBlock>()
        for (box in uncovered) {
            val boxW = (box.rightF - box.leftF) * pageW
            val boxH = (box.bottomF - box.topF) * pageH
            val l0 = ((box.leftF * pageW) - boxW * RECOVERY_CROP_MARGIN_FRACTION).toInt()
                .coerceIn(0, bitmap.width - 1)
            val t0 = ((box.topF * pageH) - boxH * RECOVERY_CROP_MARGIN_FRACTION).toInt()
                .coerceIn(0, bitmap.height - 1)
            val r0 = ((box.rightF * pageW) + boxW * RECOVERY_CROP_MARGIN_FRACTION).toInt()
                .coerceIn(l0 + 1, bitmap.width)
            val b0 = ((box.bottomF * pageH) + boxH * RECOVERY_CROP_MARGIN_FRACTION).toInt()
                .coerceIn(t0 + 1, bitmap.height)
            val cropW = r0 - l0
            val cropH = b0 - t0
            val crop = Bitmap.createBitmap(bitmap, l0, t0, cropW, cropH)
            val lines = try {
                recognizeLines(
                    language,
                    InputImage.fromBitmap(crop, 0),
                    cropW.toFloat(),
                    cropH.toFloat(),
                )
            } catch (e: Exception) {
                emptyList()
            }
            // Bílý lettering na tmavém/polrastrům pozadí recognizer v normální
            // polaritě nepřečte - zkusit inverzi, stejný princip jako celostránkový
            // invertovaný průchod v [recognize].
            var foundInInvertedCrop = false
            var cropLines = if (lines.isEmpty()) {
                try {
                    recognizeLines(
                        language,
                        InputImage.fromBitmap(invertColors(crop), 0),
                        cropW.toFloat(),
                        cropH.toFloat(),
                    ).also { foundInInvertedCrop = it.isNotEmpty() }
                } catch (e: Exception) {
                    emptyList()
                }
            } else {
                lines
            }
            // Stylizovaný display lettering (jagged burst) ML Kit nepřečte ani na
            // izolovaném výřezu - tahy jsou pro něj na hraně. Zvětšená kopie cropu
            // mu vrátí víc pixelů na tah (měření: UPSCALE_2X zvedá confidence ve
            // všech scénářích; na cropu je cena zanedbatelná - na celé stránce by
            // čtyřnásobek pixelů nešel, viz OcrPreprocessOnDeviceTest). Souřadnice
            // se mapují přes zlomky, takže rozlišení zdroje nemění nic na výsledku.
            if (cropLines.isEmpty()) {
                val upscaled = preprocessForOcr(crop, OcrPreprocessing.UPSCALE_2X)
                cropLines = try {
                    recognizeLines(
                        language,
                        InputImage.fromBitmap(upscaled, 0),
                        upscaled.width.toFloat(),
                        upscaled.height.toFloat(),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }
            // Úplně poslední pokus: Otsuova binarizace smyje z cropu šrafování/okraje
            // burstu, které detektoru zaměňují tahy za texturu (u obyčejného textu
            // naopak škodí - proto až jako záchrana, viz OcrPreprocessOnDeviceTest).
            if (cropLines.isEmpty()) {
                val binarized = preprocessForOcr(crop, OcrPreprocessing.BINARIZE)
                cropLines = try {
                    recognizeLines(
                        language,
                        InputImage.fromBitmap(binarized, 0),
                        binarized.width.toFloat(),
                        binarized.height.toFloat(),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
            }
            // Bez crop.recycle() schvalne (audit Important #5): pri zruseni stranky
            // uprostred ML Kit volani by recycle mohl bezet, zatimco nativni kod jeste
            // cte buffer bitmapy - GC ji uklidi normalne.
            if (cropLines.isEmpty()) continue
            // Řádky sloučit do jednoho celobublinového bloku (union boxu v page
            // souřadnicích) - jednotlivé řádky by se překládaly odděleně.
            val mapped = cropLines.map { line ->
                line.copy(
                    leftF = (l0 + line.leftF * cropW) / pageW,
                    topF = (t0 + line.topF * cropH) / pageH,
                    rightF = (l0 + line.rightF * cropW) / pageW,
                    bottomF = (t0 + line.bottomF * cropH) / pageH,
                )
            }
            val block = RawTextBlock(
                text = mapped.joinToString(" ") { it.text },
                leftF = mapped.minOf { it.leftF },
                topF = mapped.minOf { it.topF },
                rightF = mapped.maxOf { it.rightF },
                bottomF = mapped.maxOf { it.bottomF },
                lineCount = mapped.size,
                isVertical = mapped.all { it.isVertical },
                // Řádky přečtené až na invertovaném cropu = white-on-dark lettering -
                // provenance řídí eskalační trigger stejně jako u celostránkové inverze.
                // Upscale/binarize větev flag nenastavuje: běží jen když inverze nic
                // nenašla, takže foundInInvertedCrop zůstává false.
                fromInvertedPass = foundInInvertedCrop,
            )
            if (existing.any { normalizedOverlap(it, block) >= RECOVERY_COVERED_OVERLAP }) continue
            if (out.any { normalizedOverlap(it, block) >= RECOVERY_COVERED_OVERLAP }) continue
            // Crop kresby (YOLO false-positive) nesmí vyrobit novou halucinaci -
            // stejný strukturální důkaz jako u hlavního filtru.
            var rejectReason: String? = null
            val plausible = isPlausibleTextBlock(
                pixelSource, bitmap.width, bitmap.height,
                block.leftF, block.topF, block.rightF, block.bottomF,
                onReject = { rejectReason = it },
            )
            // Výjimka jen pro texture_field: vysoké inkoustové pokrytí v boxu, který
            // YOLO označil za bublinu, je typicky SILNÝ display lettering (audit:
            // "BATARD" v jagged burstu, coverage 82 %) - dva souhlasné signály
            // (YOLO + reálné OCR řádky) jako u rescue v hlavním filtru. Ostatní
            // důvody (no_ink, near_empty, parallel_hatching) jsou struktury, které
            // text nedává - ty se drží, jinak by tu gate přestal existovat.
            val rescued = !plausible &&
                rejectReason?.startsWith("texture_field") == true &&
                yoloOverlapFraction(
                    block.leftF, block.topF, block.rightF, block.bottomF,
                    box.leftF, box.topF, box.rightF, box.bottomF,
                ) >= YOLO_CORROBORATE_OVERLAP
            if (!plausible && !rescued) {
                if (BuildConfig.DEBUG) {
                    Log.d("OcrRecovery", "reject crop reason=$rejectReason text=\"${block.text.take(30)}\"")
                }
                continue
            }
            if (rescued && BuildConfig.DEBUG) {
                Log.d("OcrRecovery", "rescue crop reason=$rejectReason text=\"${block.text.take(30)}\"")
            }
            if (BuildConfig.DEBUG) {
                Log.d("OcrRecovery", "recovered text=\"${block.text.take(40)}\" lines=${block.lineCount}")
            }
            out += block
        }
        return out
    }

    /**
     * Jeden průchod ML Kitem daným rozpoznávačem, převedený na [RawTextBlock] s relativními
     * souřadnicemi.
     *
     * ML Kit "textBlocks" jsou odstavcová seskupení odladěná na fotky dokumentů/účtenek, ne
     * na manga bubliny - běžně buď slijí dvě sousední bubliny do jednoho bloku, nebo naopak
     * rozseknou jednu bublinu na víc bloků. Jdeme proto o úroveň níž na "lines" (řádky) a
     * slučujeme je vlastní geometrickou heuristikou ([mergeNearbyLines]), která lépe odpovídá
     * tomu, co člověk vnímá jako jednu bublinu.
     *
     * (Zkoušeno i slučování na úrovni slov/elements - u ručně psaného komiksového písma ML Kit
     * občas vrátí boundingBox jednoho "Line" objektu kratší, než je skutečná výška víceřádkového
     * textu, ale jednotlivá slova mají stejně chybné souřadnice, takže to problém neřešilo, a
     * navíc to rozbilo slučování slov na stejném řádku - viz [shouldMerge], jehož práh je
     * odvozený z výšky vstupu, a slova jsou o řád nižší než řádky. Opravu chybějící výšky řeší
     * [RawTextBlock.lineCount] - viz [PositionedTranslationBlock.minTopF] v TranslationLayout.kt.)
     */
    private suspend fun recognizeLines(language: String, image: InputImage, w: Float, h: Float): List<RawTextBlock> {
        // Kdyz strankovy timeout uz vyprsel, nema smysl startovat nativni ML Kit task -
        // ten se zrusit neda a bez checku by zbytecne bezel na pozadi (audit OCR-5).
        currentCoroutineContext().ensureActive()
        val result = suspendCancellableCoroutine { cont ->
            val task = recognizerFor(language).process(image)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
            // ML Kit Task cancel() NEMA - po zruseni stranky nativni prace dobehne na
            // pozadi a resume na mrtve continuation je no-op. Handler task drzi nazivu
            // az do dokonceni/zruseni, aby GC task nezahodil driv, nez listenery dobehly.
            cont.invokeOnCancellation { task }
        }
        return result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val box = line.boundingBox ?: return@mapNotNull null
            if (line.text.isBlank()) return@mapNotNull null
            // Male UI prvky (teckovy ukazatel postupu, prazdna listovaci lista...) obcas ML Kit
            // omylem precte jako par znaku/hvezdicek - nahlaseno na "herni stat box" (viz
            // BubbleMerge.kt STRUCTURED_FIELD_*): vedle "God's Legion Mage"/"Skye Han" se
            // objevil blok "- e******" (confidence 0,371), ktery pak vizualne kolidoval s
            // realnym prekladem. MangaOcrGarbageFilter uz presne tenhle vzor (kratky
            // opakujici se retezec) resil pro manga-ocr cestu - ML Kit cesta ho dosud vubec
            // nemela, i kdyz stejnemu druhu chyby nijak nebrani.
            if (MangaOcrGarbageFilter.isPathologicalOutput(line.text)) return@mapNotNull null
            logOcrConfidence(language, line.confidence, line.text)
            RawTextBlock(
                text = line.text,
                leftF = (box.left / w).coerceIn(0f, 1f),
                topF = (box.top / h).coerceIn(0f, 1f),
                rightF = (box.right / w).coerceIn(0f, 1f),
                bottomF = (box.bottom / h).coerceIn(0f, 1f),
                isVertical = isVerticalAngle(line.angle),
            )
        }
    }

    /**
     * Japonská větev [recognize] - viz spec sekce 4. Na rozdíl od ML Kit cesty čte VÝŘEZ
     * CELÉ bubliny najednou ([MangaOcrPipeline]), ne řádek po řádku, takže tady netřeba
     * [mergeNearbyLines].
     *
     * Selhání/timeout jednotlivé bubliny padá na ML Kit ([recognizeCropWithMlKit]) - appka
     * nikdy nesmí zůstat bez textu jen kvůli tomuhle modelu (spec "Cíl").
     *
     * @param mlKitLines řádky z předchozího ML-Kit trial průchodu (viz [recognize] - stejné
     *   volání, které rozhodlo, že stránka je japonská). Používají se JEN pro dopočet
     *   [RawTextBlock.lineCount] (viz [lineCountForBox]) - manga-ocr text samotný z nich
     *   nevychází.
     * @param boxes YOLO detekce (viz [recognize], které je počítá JEDNOU pro celou stránku a
     *   sdílí je i s ne-japonskou větví - viz [linesInDifferentYoloBoxes]).
     */
    /**
     * Latch pozitivniho gate rozhodnuti pro on-device modely - viz komentar v [recognize].
     * Volatile staci: zavodeni workeru max zduplikuje jedno levne mereni (syscall),
     * zapis true je idempotentni.
     */
    @Volatile
    private var onDeviceModelsLatched = false

    private suspend fun recognizeJapaneseWithMangaOcr(
        bitmap: Bitmap,
        mlKitLines: List<RawTextBlock>,
        boxes: List<DetectedBubbleBox>,
        visionOcrFallback: (suspend (Bitmap) -> String?)? = null,
        /** Každá dokončená bublina - pro průběžné částečné výsledky (audit OCR-3). */
        onBubbleDone: ((RawTextBlock) -> Unit)? = null,
    ): List<RawTextBlock> {
        val pixelSource = PixelSource { x, y -> bitmap.getPixel(x, y) }
        val out = mutableListOf<RawTextBlock>()
        var mangaOk = 0
        var mlKitOk = 0
        var visionOk = 0
        var unread = 0
        for (box in boxes) {
            val crop = cropBubbleBoxWithMargin(bitmap, box)
            // Bez finally { crop.recycle() } schválně: recognizeCropWithMlKit níž nemá
            // invokeOnCancellation na svém suspendCancellableCoroutine, takže při zrušení
            // stránkové korutiny uprostřed ML Kit volání by recycle() mohl běžet, zatímco
            // ML Kit ještě čte nativní buffer bitmapy - riziko nativního pádu (audit finding
            // Important #5). minSdk 26 / ART bitmapy uklidí GC normálně, není potřeba ruční
            // recycle ani složitější cancellation-aware guard.
            val mangaOcrText = withTimeoutOrNull(MANGA_OCR_PER_BUBBLE_TIMEOUT_MILLIS) {
                mangaOcrPipeline.recognizeCrop(crop)
            }
            val mlKitText = if (mangaOcrText.isNullOrBlank()) recognizeCropWithMlKit(crop) else null
            // EXPERIMENT (plán položka 18): poslední záchrana, jen když OBĚ předchozí cesty
            // selhaly A volající vůbec dodal lambdu (viz [visionOcrFallback] doc komentář u
            // [recognize] - null mimo BYOK konfiguraci/rozpočet appku nechá chovat se přesně
            // jako dřív).
            val visionText = if (mangaOcrText.isNullOrBlank() && mlKitText.isNullOrBlank() && visionOcrFallback != null) {
                withTimeoutOrNull(VISION_OCR_FALLBACK_TIMEOUT_MILLIS) { visionOcrFallback(crop) }
            } else {
                null
            }
            val text = mangaOcrText.takeUnless { it.isNullOrBlank() }
                ?: mlKitText.takeUnless { it.isNullOrBlank() }
                ?: visionText
            if (!text.isNullOrBlank()) {
                // Blok nese rámeček PÍSMA jako na ML Kit cestě, ne celé bubliny.
                val textBox = textBoxInsideBubble(pixelSource, bitmap.width, bitmap.height, box)
                val lineCount = lineCountForBox(box, mlKitLines)
                val leftF = textBox?.leftF ?: box.leftF
                val topF = textBox?.topF ?: box.topF
                val rightF = textBox?.rightF ?: box.rightF
                val bottomF = textBox?.bottomF ?: box.bottomF
                val block = RawTextBlock(
                    text = text,
                    leftF = leftF,
                    topF = topF,
                    rightF = rightF,
                    bottomF = bottomF,
                    lineCount = lineCount,
                    nativeLineHeightF = estimateMangaNativeLineHeightF(
                        mlKitLines = mlKitLines,
                        box = box,
                        textLeftF = leftF,
                        textTopF = topF,
                        textRightF = rightF,
                        textBottomF = bottomF,
                        lineCount = lineCount,
                        pageAspectRatio = bitmap.width.toFloat() / bitmap.height.toFloat(),
                    ),
                )
                out += block
                onBubbleDone?.invoke(block)
                when {
                    !mangaOcrText.isNullOrBlank() -> mangaOk++
                    !mlKitText.isNullOrBlank() -> mlKitOk++
                    else -> visionOk++
                }
            } else {
                unread++
            }
        }
        if (BuildConfig.DEBUG) {
            // A2.1 observabilita - per-box outcomes: kolik bublin přečetl manga-ocr,
            // kolik spadlo na ML Kit crop fallback, kolik zůstalo nepřečtených.
            // Zdravá manga-ocr cesta má mangaOk dominantní; samé mlKitOk znamenají,
            // že manga-ocr sice běží, ale čte prázdno (model/crop problém).
            Log.d("OcrPath", "jpBoxes=${boxes.size} mangaOk=$mangaOk mlkitFallback=$mlKitOk vision=$visionOk unread=$unread")
        }
        return out
    }

    /**
     * Kolik ML-Kit "lines" (viz [recognizeLines]) padá středem svého boxu dovnitř `box`
     * (celobublinový YOLO box, viz [BubbleBoxDetector]) - obnovuje [RawTextBlock.lineCount]
     * pro manga-ocr cestu, která čte celou bublinu najednou a žádné vlastní řádky nemá (viz
     * audit finding Important #3). Containment na středu bodu je záměrně jednoduché - stačí
     * nebýt tiše špatně, nemusí to být pixel-perfektní; ML Kit řádky navíc nejsou primárním
     * zdrojem textu na téhle větvi, jen geometrickým vodítkem.
     *
     * Když padne nula řádků dovnitř (ML Kit na tuhle bublinu nic nenašel/box se nekryje),
     * vrací se 1 - stejný výchozí stav jako [RawTextBlock.lineCount] měl předtím.
     */
    private fun lineCountForBox(box: DetectedBubbleBox, mlKitLines: List<RawTextBlock>): Int {
        val count = mlKitLines.count { line ->
            val centerX = (line.leftF + line.rightF) / 2f
            val centerY = (line.topF + line.bottomF) / 2f
            centerX in box.leftF..box.rightF && centerY in box.topF..box.bottomF
        }
        return count.coerceAtLeast(1)
    }

    /**
     * ML Kit záloha pro jednu už oříznutou bublinu - viz spec sekce 4/5. Stejný recognizer,
     * co [recognizeLines] pro "Japanese", jen na oříznutém výřezu misto celé stránky a se
     * spojeným výsledkem do jednoho stringu (nepotřebujeme řádkovou geometrii, jen text).
     */
    private suspend fun recognizeCropWithMlKit(crop: Bitmap): String? {
        val image = InputImage.fromBitmap(crop, 0)
        val result: Text = try {
            // Stejny duvod jako v recognizeLines - task uz se nespusti, kdyz je
            // korutina mrtva (audit OCR-5).
            currentCoroutineContext().ensureActive()
            suspendCancellableCoroutine { cont ->
                val task = japaneseRecognizer.process(image)
                    .addOnSuccessListener { cont.resume(it) }
                    .addOnFailureListener { cont.resumeWithException(it) }
                cont.invokeOnCancellation { task }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("translate:ocrEngine:mangaOcrMlKitFallback")
            return null
        }
        // joinToString("") bez mezer, ne " ": MangaOcrPostProcess.postProcess (manga-ocr
        // cesta) stripuje VŠECHNY mezery, takže tenhle ML-Kit fallback musí produkovat
        // konzistentní text bez ohledu na to, která cesta bublinu přečetla - jinak by stejný
        // downstream překladový prompt viděl jednou text s mezerami a jednou bez (audit
        // finding Minor #2).
        return result.textBlocks.flatMap { it.lines }.joinToString("") { it.text }.ifBlank { null }
    }

    /**
     * Dopočítá jen tvar bubliny pro už přeložené bloky ze starého cache formátu
     * (shape == null), bez nového OCR/ML Kit volání - viz TranslateRepository.getCachedPage
     * migrace. Blok, který už tvar má, nebo je SFX (nemá box vůbec), se přeskočí beze změny.
     */
    suspend fun detectShapesOnly(bitmap: Bitmap, blocks: List<TranslatedBlock>): List<TranslatedBlock> = withContext(Dispatchers.IO) {
        val w = bitmap.width
        val h = bitmap.height
        if (w == 0 || h == 0) return@withContext blocks
        val pixelSource = BitmapPixelSource(bitmap)

        // Stejne dvouprchodove schema jako v recognize() (viz komentar tam): nejdriv klasicke
        // pokusy pro kazdy neotvarovany blok, GPL model (viz BubbleMaskSegmenter) az pak a
        // nejvyse JEDNOU pro celou stranku - ne opakovane za kazdou bublinu.
        data class Pending(val tb: TranslatedBlock, val own: RawTextBlock?, val others: List<RawTextBlock>?, val shapeFromClassic: List<BubbleShapePoint>?)
        fun asRawTextBlock(b: TranslatedBlock) = RawTextBlock(text = b.originalText, leftF = b.leftF, topF = b.topF, rightF = b.rightF, bottomF = b.bottomF)
        val toResolve = blocks.filter { it.shape == null && !it.isPreservedSfx() }
        val pending = toResolve.map { tb ->
            val detected = BubbleShapeDetector.detectShape(
                source = pixelSource,
                width = w,
                height = h,
                seeds = ringSeeds(tb.leftF, tb.topF, tb.rightF, tb.bottomF, w, h),
                bgColorArgb = tb.bgColorArgb,
                textAreaPx = textAreaPx(tb.leftF, tb.topF, tb.rightF, tb.bottomF, w, h),
                onRatioMeasured = ::logShapeRatio,
            )
            // own/others slouzi jen edgeAwareShape-clampu a pripadne pozdejsi GPL zaloze - kdyz
            // uz klasicky flood-fill (detected) uspel, ani jedno z toho se nepouzije, takze se
            // schvalne nepocita.
            if (detected != null) return@map Pending(tb, own = null, others = null, shapeFromClassic = detected)

            val own = asRawTextBlock(tb)
            val others = blocks.filter { it !== tb }.map(::asRawTextBlock)
            val shapeFromClassic = if (tb.bgUniform) {
                BubbleShapeDetector.edgeAwareShape(
                    source = pixelSource,
                    width = w,
                    height = h,
                    leftF = tb.leftF,
                    topF = tb.topF,
                    rightF = tb.rightF,
                    bottomF = tb.bottomF,
                    bgColorArgb = tb.bgColorArgb,
                )?.let { edgeShape -> clampShapeToOwnLobe(shape = edgeShape, own = own, others = others) }
            } else {
                null
            }
            Pending(tb, own, others, shapeFromClassic)
        }

        // Stejna POSLEDNI zaloha jako v recognize() - viz komentar tam a BubbleMaskSegmenter
        // (GPL-3.0, assets/models/NOTICE.md). Bez tohohle by stary cache bez shape (migrace)
        // nikdy nedostal vyhodu GPL zalohy, i kdyz nove rozpoznane stranky uz ano.
        val pageSegmentation = if (pending.any { it.shapeFromClassic == null }) maskSegmenter.detectPage(bitmap) else null

        // Poradi `pending` odpovida poradi `toResolve` (obojí vzniklo stejnym .map/.filter nad
        // `blocks`), takze se da bezpecne zipovat zpatky podle indexu - na rozdil od parovani
        // podle rovnosti TranslatedBlock to nekolidovalo by ani u dvou bloku se stejnym obsahem.
        val resolvedShapes = pending.map { p ->
            // own/others jsou tu vzdycky non-null: shapeFromClassic je null jen kdyz `detected`
            // selhalo, a to je jedina cesta, kde se vubec pocitaly - viz vys.
            p.shapeFromClassic ?: pageSegmentation?.let { page ->
                maskSegmenter.matchShape(
                    page = page,
                    targetLeftF = p.tb.leftF,
                    targetTopF = p.tb.topF,
                    targetRightF = p.tb.rightF,
                    targetBottomF = p.tb.bottomF,
                )
            }?.let { segShape -> clampShapeToOwnLobe(shape = segShape, own = p.own!!, others = p.others!!) }
        }
        var nextResolved = 0
        blocks.map { tb ->
            if (tb.shape == null && !tb.isPreservedSfx()) tb.copy(shape = resolvedShapes[nextResolved++]) else tb
        }
    }

    /**
     * Nasampluje průměrnou barvu tenkého prstence pixelů těsně kolem OCR boxu (mimo text,
     * ale typicky pořád uvnitř bubliny) - viz [TranslatedBlock.bgColorArgb]. Bez tohohle
     * je přeložený box vždy bílý, což na barevných/šrafovaných bublinách (shout efekty,
     * system boxy) nechává viditelně prosvítat okraj originálu kolem hran boxu.
     *
     * Vrací DVĚ barvy (horní/dolní polovina prstence podle svislé pozice vzorku) místo
     * jedné, pro gradient výplně - viz TranslationOverlay. Horní/dolní ŘÁDEK prstence jde
     * celý do své poloviny; levý/pravý SLOUPEC se rozpadne mezi obě poloviny sám podle
     * y-pozice každého vzorku ([sample] níž), žádná speciální logika navíc není potřeba.
     */
    private fun sampleBackgroundColor(bitmap: Bitmap, block: RawTextBlock): BgSample {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return BgSample(DEFAULT_BUBBLE_BG_ARGB, DEFAULT_BUBBLE_BG_ARGB, uniform = true)
        val margin = 4

        val left = (block.leftF * w).toInt()
        val top = (block.topF * h).toInt()
        val right = (block.rightF * w).toInt()
        val bottom = (block.bottomF * h).toInt()

        val ringLeft = (left - margin).coerceIn(0, w - 1)
        val ringTop = (top - margin).coerceIn(0, h - 1)
        val ringRight = (right + margin).coerceIn(0, w - 1)
        val ringBottom = (bottom + margin).coerceIn(0, h - 1)
        if (ringRight <= ringLeft || ringBottom <= ringTop) return BgSample(DEFAULT_BUBBLE_BG_ARGB, DEFAULT_BUBBLE_BG_ARGB, uniform = true)

        val topSamples = mutableListOf<IntArray>()
        val bottomSamples = mutableListOf<IntArray>()
        val leftSamples = mutableListOf<IntArray>()
        val rightSamples = mutableListOf<IntArray>()
        val midY = (ringTop + ringBottom) / 2
        val midX = (ringLeft + ringRight) / 2

        fun sample(x: Int, y: Int) {
            if (x < 0 || x >= w || y < 0 || y >= h) return
            val px = bitmap.getPixel(x, y)
            val rgb = intArrayOf((px shr 16) and 0xFF, (px shr 8) and 0xFF, px and 0xFF)
            if (y <= midY) topSamples += rgb else bottomSamples += rgb
            if (x <= midX) leftSamples += rgb else rightSamples += rgb
        }

        // Vzorkujeme jen obvod prstence (ne celou plochu) - max ~80 bodů, dost na stabilní
        // průměr a zanedbatelné vůči jednomu OCR volání na stránku.
        val maxSamplesPerSide = 20
        val stepX = ((ringRight - ringLeft).coerceAtLeast(1) / maxSamplesPerSide).coerceAtLeast(1)
        var x = ringLeft
        while (x <= ringRight) { sample(x, ringTop); sample(x, ringBottom); x += stepX }
        val stepY = ((ringBottom - ringTop).coerceAtLeast(1) / maxSamplesPerSide).coerceAtLeast(1)
        var y = ringTop
        while (y <= ringBottom) { sample(ringLeft, y); sample(ringRight, y); y += stepY }

        // Rozhodování o jednolitosti žije v [isBackgroundUniformDirectional] - je to čistá
        // funkce, aby šla testovat bez Bitmapy. Vedle přísné tolerance na odlehlý vzorek
        // detekuje i hladké směrové gradienty (svislé/vodorovné) a posílá je na inpainting.
        val uniform = isBackgroundUniformDirectional(topSamples, bottomSamples, leftSamples, rightSamples)
        return BgSample(colorFor(topSamples, uniform), colorFor(bottomSamples, uniform), uniform)
    }

    /**
     * Rovnoměrné pozadí: prostý průměr (jako dřív - stabilní pro skutečné bubliny).
     * Nerovnoměrné (pestrá kresba): průměr jen z nejčastějšího barevného "kbelíku"
     * (kvantizace po [COLOR_BUCKET_SIZE] úrovních na kanál) místo průměru přes úplně
     * odlišné barvy - ten totiž skoro vždy vyjde jako neexistující "zabahněná" barva
     * (viz uživatelská zpětná vazba - hnědá placka přes barevnou titulní kresbu),
     * zatímco dominantní barva okolí aspoň vizuálně patří k té kresbě.
     */
    private fun colorFor(samples: List<IntArray>, uniform: Boolean): Int {
        if (samples.isEmpty()) return DEFAULT_BUBBLE_BG_ARGB
        val source = if (uniform) samples else {
            val buckets = HashMap<Triple<Int, Int, Int>, MutableList<IntArray>>()
            for (s in samples) {
                val key = Triple(s[0] / COLOR_BUCKET_SIZE, s[1] / COLOR_BUCKET_SIZE, s[2] / COLOR_BUCKET_SIZE)
                buckets.getOrPut(key) { mutableListOf() }.add(s)
            }
            buckets.values.maxByOrNull { it.size } ?: samples
        }
        val avgR = source.sumOf { it[0] } / source.size
        val avgG = source.sumOf { it[1] } / source.size
        val avgB = source.sumOf { it[2] } / source.size
        return android.graphics.Color.rgb(avgR, avgG, avgB)
    }

    private companion object {
        private const val COLOR_BUCKET_SIZE = 32

        /** Rozměry vzorkovací miniatury pro [shouldRunInvertedOcrPass]. */
        private const val INVERSE_SAMPLE_W = 48
        private const val INVERSE_SAMPLE_H = 72

        /** Kolik stránky musí být tmavé, aby se spustil invertovaný OCR průchod. */
        private const val DARK_FRACTION_FOR_INVERSE_PASS = 0.25f

        /** Luminace (0-255), pod kterou pixel počítáme jako tmavý - viz [darkPixelFraction]. */
        private const val DARK_LUMINANCE_THRESHOLD = 70.0

        /**
         * Čtyři překrývající se čtvrtky stránky pro [recognizeInQuadrants] - každá jako
         * [leftF, topF, rightF, bottomF]. Překryv ~15 % strany: text ležící přesně na
         * hraně řezu má na sousední čtvrtce celý svůj box.
         */
        private val QUADRANT_TILES = listOf(
            floatArrayOf(0f, 0f, 0.575f, 0.575f),
            floatArrayOf(0.425f, 0f, 1f, 0.575f),
            floatArrayOf(0f, 0.425f, 0.575f, 1f),
            floatArrayOf(0.425f, 0.425f, 1f, 1f),
        )
    }
}

/** Containment-overlap dvou normalizovaných boxů (podíl MENŠÍHO pokrytý druhým) - čistá funkce. */
internal fun yoloOverlapFraction(
    aL: Float, aT: Float, aR: Float, aB: Float,
    bL: Float, bT: Float, bR: Float, bB: Float,
): Float {
    val interW = minOf(aR, bR) - maxOf(aL, bL)
    val interH = minOf(aB, bB) - maxOf(aT, bT)
    if (interW <= 0f || interH <= 0f) return 0f
    val inter = interW * interH
    val areaA = (aR - aL) * (aB - aT)
    val areaB = (bR - bL) * (bB - bT)
    return inter / minOf(areaA, areaB).coerceAtLeast(0.000001f)
}

/**
 * Výběr YOLO boxů pro recovery přečtení (Fáze 2A): ty, do kterých nespadá žádný
 * finální OCR blok, omezené velikostí a počtem. Čistá funkce pro unit testy.
 */
internal fun selectRecoveryCrops(
    existing: List<RawTextBlock>,
    yoloBoxes: List<DetectedBubbleBox>,
    maxCrops: Int = MAX_RECOVERY_CROPS,
    maxAreaFraction: Float = MAX_RECOVERY_BOX_AREA_FRACTION,
    coveredOverlap: Float = RECOVERY_COVERED_OVERLAP,
): List<DetectedBubbleBox> = yoloBoxes
    .filter { box ->
        (box.rightF - box.leftF) * (box.bottomF - box.topF) <= maxAreaFraction &&
            existing.none {
                yoloOverlapFraction(
                    it.leftF, it.topF, it.rightF, it.bottomF,
                    box.leftF, box.topF, box.rightF, box.bottomF,
                ) >= coveredOverlap
            }
    }
    .take(maxCrops)
