package com.haise.jiyu.translate

/** Bílá - výchozí barva boxu, když se nepodaří nasamplovat pozadí bubliny z bitmapy. */
const val DEFAULT_BUBBLE_BG_ARGB: Int = android.graphics.Color.WHITE

/**
 * Jeden přeložený textový blok (bublina) na stránce mangy.
 * Souřadnice jsou relativní (0.0–1.0) vůči rozměrům obrázku,
 * takže fungují nezávisle na rozlišení displeje.
 *
 * @param displayText [translatedText] s měkkými rozdělovníky (viz [GeminiUltraPrompt]) na
 *   platných slabičných hranicích - render (viz ReaderScreen.kt) by měl zalamovat text
 *   podle tohohle pole, ne podle [translatedText], jinak Compose zalomí kdekoliv se vejde.
 * @param bgColorArgb barva pozadí HORNÍ poloviny bubliny nasamplovaná z originálního obrázku
 *   (viz [OcrEngine.sampleBackgroundColor]) - box pak vizuálně splyne s bublinou místo pevně
 *   bílé, která na barevných/šrafovaných bublinách nechávala prosvítat okraj originálu.
 * @param bgColorBottomArgb barva pozadí DOLNÍ poloviny - společně s [bgColorArgb] tvoří
 *   svislý gradient výplně místo jednolité barvy (viz TranslationOverlay). Výchozí hodnota
 *   (stejná jako [bgColorArgb]) degraduje na plnou barvu - staré cache záznamy bez tohohle
 *   pole tak vypadají přesně jako dřív, dokud se stránka znovu nepřeloží.
 * @param isSfx zvukový efekt - viz [BubbleClassifier]; render mu nedává box, jen ho nechá být.
 * @param lineCount kolik OCR řádků bylo sloučeno do téhle bubliny - signál pro
 *   [layoutTranslationBlocks], jestli má smysl box roztahovat nahoru (viz [PositionedTranslationBlock.minTopF]).
 * @param shape skutečný obrys bubliny (flood-fill) - viz [BubbleShapeDetector]. Null =
 *   detekce selhala nebo starý cache formát, [layoutTranslationBlocks] pak použije
 *   heuristický obdélník místo přesného tvaru.
 * @param bubbleType typ bubliny (SPEECH/SHOUT/THOUGHT/...) - viz [BubbleClassifier]. Určuje
 *   řez písma v ReaderScreen.kt (fontFamilyFor).
 * @param isUntranslated model vrátil [GeminiUltraPrompt.UNTRANSLATED_MARKER] (nečitelné OCR/
 *   nesmyslný text) místo skutečného překladu - [BubbleOverlayLayer] takovou bublinu vůbec
 *   nevykresluje (stejně jako SFX), aby čtenář neviděl doslovný anglický placeholder tam,
 *   kde měl být český text.
 * @param bgUniform false = pozadí kolem textu je barevně nesourodé (typicky titulkový/
 *   dekorativní text napsaný přímo přes kresbu, ne v nakreslené bublině) - viz
 *   [OcrEngine.sampleBackgroundColor]. [layoutTranslationBlocks] u takového bloku (bez
 *   detekovaného tvaru) neroztahuje heuristický box tak štědře jako u skutečné bubliny,
 *   protože barevná výplň tam beztak nikdy nesplyne s pestrým okolím.
 * @param nativeLineHeightF průměrná výška JEDNOHO řádku originálního textu (zlomek výšky
 *   stránky), zjištěná z OCR ještě před sloučením řádků do bubliny - viz [mergeNearbyLines].
 *   0f = neznámé (starý cache záznam bez tohohle pole). Render z toho odvodí velikost
 *   písma, jakou měl originál, a zkusí ji jako první volbu místo rovnou hledat největší
 *   velikost, co se vejde - překlad tak vizuálně sedí na originální lettering, dokud se
 *   do bubliny vejde (viz [fitFontSizeToBox]/[fitTextToShape] parametr preferredFontSp).
 */
data class TranslatedBlock(
    val originalText: String,
    val translatedText: String,
    val leftF: Float,
    val topF: Float,
    val rightF: Float,
    val bottomF: Float,
    val displayText: String = translatedText,
    val bgColorArgb: Int = DEFAULT_BUBBLE_BG_ARGB,
    val bgColorBottomArgb: Int = bgColorArgb,
    val isSfx: Boolean = false,
    /**
     * Zda tento SFX blok prošel překladem (uživatelský režim [SfxTranslationMode.TRANSLATE]
     * nebo [SfxTranslationMode.ANNOTATE], JIYU-94).
     *
     * - `false` (výchozí): záměrně nepřeložený SFX (režim `KEEP_ORIGINAL`, dekorativní šum/
     *   vodoznak nebo starší cache záznam) — nikdy se nezapočítává do statistik ani jako
     *   neúspěšná replika.
     * - `true`: SFX šel na překlad a jeho výsledek ([translatedText] / [isUntranslated]) se
     *   započítává do statistik a opravného cyklu normálně.
     */
    val sfxTranslated: Boolean = false,
    /**
     * Titulkový/logo art-text: model vrátil text skoro totožný s OCR originálem (liší se
     * jen poškozením/diakritikou) - audit Vagabondu: "Vagakond" → "Vagabond" renderoval
     * obyčejný box přes ručně kreslené logo. Taková bublina se překladem nezískala nic
     * nového a overlay by jen degradoval originální lettering → render ji přeskočí
     * (sdílený predikát [bubbleSkipReason] = "art_text").
     */
    val isArtText: Boolean = false,
    val lineCount: Int = 1,
    val shape: List<BubbleShapePoint>? = null,
    val bubbleType: BubbleType = BubbleType.SPEECH,
    val isUntranslated: Boolean = false,
    val bgUniform: Boolean = true,
    val nativeLineHeightF: Float = 0f,
    /**
     * Ruční posun vykresleného boxu bubliny v Dp - viz
     * [com.haise.jiyu.data.db.entity.ManualTranslationEntity.offsetXDp]/`offsetYDp` (odkud se
     * napaří přes [applyManualEditsAware]) a [com.haise.jiyu.ui.reader.TranslationOverlay],
     * které o tuhle hodnotu posune vykreslený box PROTI vypočtené pozici. 0f (výchozí) = beze
     * změny - drtivá většina bublin nikdy ruční posun nedostane.
     */
    val offsetXDp: Float = 0f,
    val offsetYDp: Float = 0f,
    /**
     * Poražený fragment webtoon bubliny přešité řezem mezi stránkami (viz
     * [dropSliceBoundaryDuplicates]): tentýž text se vykreslí na sousední stránce a
     * TADY se vykreslí jen výplň/záplata přes originální lettering - bez ní by na
     * přešití zůstala vidět původní angličtina vedle českého překladu (audit RWS
     * ch.215 - bublina četla 2 řádky EN + 3 řádky CZ). Render: patch přes box,
     * žádný text, žádné tap-to-original.
     */
    val seamCover: Boolean = false,
    /**
     * Sjednocený horizontální dosah dedup-páru na řezu (min levého, max pravého okraje
     * obou fragmentů + bezpečnostní rezerva) - viz [dropSliceBoundaryDuplicates]. OCR boxy
     * útržků pokrývají jen prostředek přeříznutého řádku, takže kraje originálních písmen
     * by jinak vykukovaly po stranách krytí (audit RWS ch.215: "HU…ON'T" na p91/92).
     * Render kryjící výplň rozšiřuje na tenhle rozsah místo vlastního OCR boxu.
     * Null = blok není součástí řezového páru / starý cache záznam.
     */
    val seamSpanLF: Float? = null,
    val seamSpanRF: Float? = null,
    /**
     * Stránka/bublina byla přeložená degradovaným záložním modelem proxy
     * (viz [TranslateRepository.DEGRADED_MODELS]) - typicky při vyčerpané denní
     * kvótě primárního modelu. Výsledek se cachuje a zobrazuje stejně, ale UI
     * může čtenáři ukázat, že kvalita je dočasně omezená kvótou (ne chybou
     * appky). False = primární model / starý cache záznam bez příznaku.
     */
    val degraded: Boolean = false,
    /**
     * Který lane vyrobil finální překlad - "gemini"/"openrouter"/"groq"/"ovh_direct"/"ovh"/
     * "byok"/"google_web"/"mlkit" (viz jednotlivé translateWith* v [TranslateRepository]).
     * Forenzní stopa pro diagnostiku (kind="page" záznam) - bez ní se z výsledku nepozná,
     * jestli bublinu přeložil LLM tier, keyless GT, nebo on-device fallback, a tedy PROČ
     * je kvalita jaká je. Null = starý cache záznam / blok bez pokusu o překlad (SFX).
     * Do cache se záměrně neserializuje - je to runtime forenzika překladové session,
     * ne obsahová data; při čtení z cache rozhoduje obsah, ne původ.
     */
    val translationSource: String? = null,
    /**
     * Proč je blok nepřeložený ([isUntranslated]) - "unusable" (model vrátil marker/
     * verbatim/loop, viz [isUsableTranslation]), "lint" (slovníkový lint českého výstupu,
     * viz [flagSuspiciousCzechOutput]), "review_bad" (self-review verdikt BAD),
     * "safety_gate" (leaked token / echo zdroje jiné bubliny, viz TranslationSafetyGate).
     * Null = blok je přeložený, nebo untranslated ze starého cache záznamu bez stopy.
     * Hodnota zůstává i po neúspěšném repair retry - odpovídá na otázku "proč čtenář
     * vidí originál", která se z produkčních stránek jinak nedala zjistit (audit
     * yaoshenji ch.2: nepřeložené dialogy plné vlastních jmen).
     */
    val untranslatedReason: String? = null,
    /**
     * Podezřelé tokeny, kvůli kterým český slovníkový lint blok označil (max pár prvních,
     * comma-joined) - viz [suspiciousCzechTokens]. Jen doplněk k [untranslatedReason]="lint":
     * přesně tyhle tokeny rozhodly, takže false positive lintu (vlastní jména, vzácné
     * skloňované tvary) jde z produkční diagnostiky poznat a vyhodnotit bez reprodukce.
     */
    val lintFlaggedTokens: String? = null,
    /**
     * Kolik repair retry kol blok prošel, než se překlad ujal (viz [fillUntranslatedBlocks]).
     * 0 = překlad z prvního lane; 1+ = výsledek opravného retry - v kombinaci s
     * [translationSource] poznáš, že primární lane selhal a blok zachránil až pozdější
     * provider (typicky keyless GT po mrtvých LLM lanech).
     */
    val repairAttempts: Int = 0,
)
