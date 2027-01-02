package com.haise.jiyu.translate

/** Jeden zalomený řádek textu při konkrétní velikosti písma/šířce - viz [fitFontSizeToBox]. */
data class LineMetrics(val widthPx: Float, val topPx: Float, val bottomPx: Float)

/**
 * Výsledek měření textu při dané velikosti písma a maximální šířce.
 *
 * [longestWordWidthPx] je šířka NEJDELŠÍHO jednotlivého slova (nezalomitelného celku) - bez
 * něj nešlo poznat rozdíl mezi "text se hezky zalomil" a "Compose musel slovo rozsekat
 * uprostřed po písmenech". Oba případy totiž vypadají v [lines] stejně (všechny řádky se
 * vejdou do limitu), protože Compose při zalamování slovo prostě rozřízne - viz
 * [fitFontSizeToBox] a uživatelská zpětná vazba ("KDYBYCH" vykreslené jako "KDYB"/"YCH").
 */
data class TextMeasurement(
    val totalHeightPx: Float,
    val lines: List<LineMetrics>,
    val longestWordWidthPx: Float = 0f,
    // Měřič sám při zalamování rozsekl slovo uprostřed (nouzový char-break) - viz
    // [isMidWordBreak]. Silnější signál než longestWordWidthPx: kontroluje REÁLNÉ pozice
    // zlomů v naměřeném layoutu, takže odchytí i případ, kdy úsek před soft hyphenem
    // "vejde se" podle měření, ale renderer ho stejně zalomí jinde (audit Vagabondu:
    // "VARO­VÁNÍ" -> vykresleno "VAROV"/"ÁNÍ" místo "VARO-"/"VÁNÍ").
    val hasMidWordBreak: Boolean = false,
)

/**
 * Je zlom na pozici [breakOffset] (index prvního znaku NOVÉHO řádku) nelegální zlom
 * uprostřed slova? Legální zlomy: na mezeře, konci řádku "\n", za/peřd soft hyphenem
 * (U+00AD - renderer tam kreslí viditelnou pomlčku) a za tvrdou pomlčkou "-".
 * Nelegální: písmeno|písmeno bez značky zlomu - Compose to dělá jako nouzový wrap, když
 * se ani úsek s pomlčkou nevejde do šířky (vznikne "VAROV"/"ÁNÍ" místo "VARO-"/"VÁNÍ").
 *
 * Písmena omezuju na < U+3000 (latinka/řečtina/cyrilice/arabština...) - CJK znaky smí
 * zalomit kdekoliv (japonština nemá mezery), jinak by každý CJK řádek "selhal".
 */
internal fun isMidWordBreak(text: String, breakOffset: Int): Boolean {
    val prev = text.getOrNull(breakOffset - 1) ?: return false
    val next = text.getOrNull(breakOffset) ?: return false
    if (prev == '\u00AD' || next == '\u00AD' || prev == '-' ||
        prev.isWhitespace() || next.isWhitespace()
    ) return false
    fun hardWordChar(c: Char): Boolean =
        c.isLetterOrDigit() && c.code < 0x3000 && c.code !in 0x0900..0x17FF
    return hardWordChar(prev) && hardWordChar(next)
}

/** Vybraná velikost písma + šířka, na kterou se text má zalomit (viz [fitFontSizeToBox]). */
data class ShapeFitResult(val fontSp: Float, val widthPx: Float)

/**
 * Obdélník (normalizované 0..1 souřadnice stránky) vepsaný do tvaru bubliny - viz
 * [largestInscribedRect].
 */
data class InscribedRect(val leftF: Float, val topF: Float, val rightF: Float, val bottomF: Float) {
    val widthF: Float get() = rightF - leftF
    val heightF: Float get() = bottomF - topF
}

/**
 * Lineárně interpolované levý/pravý okraj obrysu bubliny v konkrétní výšce [yF] (normalizované
 * 0..1 souřadnice stránky) - viz [BubbleShapeDetector]. Body jsou seřazené odshora dolů
 * (rostoucí yF), mimo rozsah se hodnota přichytí na krajní bod.
 */
internal fun shapeBoundsAtYF(shape: List<BubbleShapePoint>, yF: Float): Pair<Float, Float> {
    if (shape.isEmpty()) return 0f to 1f
    if (shape.size == 1) return shape[0].leftF to shape[0].rightF

    val clamped = yF.coerceIn(shape.first().yF, shape.last().yF)
    var i = 0
    while (i < shape.size - 2 && shape[i + 1].yF < clamped) i++
    val a = shape[i]
    val b = shape[i + 1]
    val span = (b.yF - a.yF)
    if (span <= 0.0001f) return a.leftF to a.rightF
    val t = (clamped - a.yF) / span
    val left = a.leftF + (b.leftF - a.leftF) * t
    val right = a.rightF + (b.rightF - a.rightF) * t
    return left to right
}

/** Šířka obrysu bubliny v konkrétní výšce [yF] - viz [shapeBoundsAtYF]. */
fun shapeWidthAtYF(shape: List<BubbleShapePoint>, yF: Float): Float {
    val (left, right) = shapeBoundsAtYF(shape, yF)
    return (right - left).coerceAtLeast(0.0001f)
}

/**
 * Největší osově zarovnaný obdélník, který se CELÝ vejde dovnitř obrysu bubliny.
 *
 * Tohle nahrazuje dřívější (a opakovaně rozbitý) přístup "zalamuj text podle siluety bubliny
 * řádek po řádku". Ten byl principiálně křehký: šířka se počítala zvlášť pro každý řádek,
 * takže stačilo, aby jeden řádek spadl do užšího místa, a zúžení pak rozbilo zalomení všech
 * ostatních; a u složených tvarů (dvojkruhová bublina) navíc text potřeboval i jiný vodorovný
 * střed pro každý řádek, což vedlo na vykreslování řádek-po-řádku a to zase na překrývající se
 * řádky (viz uživatelská zpětná vazba - "OBCHODNÍ"/"STEZKA" přes sebe).
 *
 * Vepsaný obdélník je to, co dělá skutečná sazba: najdi bezpečnou plochu uvnitř tvaru a vysázej
 * text do ní jako jeden normální blok. Text pak nikdy nemůže zasáhnout obrys, řádkování řeší
 * Compose sám (žádné překryvy) a velikost písma vychází z plochy, takže je napříč bublinami
 * konzistentní.
 *
 * O(n²) přes vzorky obrysu (n = 24, viz [BubbleShapeDetector.SAMPLE_COUNT]) - pro každý pár
 * řádků (i, j) je vepsaná šířka dána nejtěsnějším levým/pravým okrajem v tom rozsahu.
 * Vrací null, když tvar nedává použitelný obdélník (prázdný/degenerovaný).
 */
fun largestInscribedRect(shape: List<BubbleShapePoint>): InscribedRect? {
    if (shape.size < 2) return null

    var best: InscribedRect? = null
    var bestArea = 0f

    for (i in shape.indices) {
        var maxLeft = shape[i].leftF
        var minRight = shape[i].rightF
        for (j in i until shape.size) {
            maxLeft = maxOf(maxLeft, shape[j].leftF)
            minRight = minOf(minRight, shape[j].rightF)
            val width = minRight - maxLeft
            if (width <= 0f) break // dál už se rozsah jen zužuje, nemá smysl pokračovat

            val height = shape[j].yF - shape[i].yF
            if (height <= 0f) continue

            val area = width * height
            if (area > bestArea) {
                bestArea = area
                best = InscribedRect(leftF = maxLeft, topF = shape[i].yF, rightF = minRight, bottomF = shape[j].yF)
            }
        }
    }
    return best
}

/**
 * Nejmenší velikost písma, pod kterou sazba překladu nikdy nesmí klesnout.
 *
 * Je to podlaha POSLEDNÍ ZÁCHRANY, ne běžná velikost - fitter vždycky vybírá největší písmo,
 * které se do bubliny vejde, takže sem dosáhne jen text, co se jinam nevejde vůbec.
 *
 * Snížena z 4 na 2 sp (na polovinu): u drobných bublin a u laloků spojených ("kaskádových") bublin, kde
 * text nevyšel ani na 4 sp, se dřív zbytek ořízl obrysem bubliny; drobné písmo je lepší než chybějící text
 * (klepnutím jde stejně přepnout na originál). Fitter k podlaze klesá po krocích, takže k 2 sp dojde jen ten
 * text, který se nevejde ani o něco větší.
 */
const val ABSOLUTE_MIN_FONT_SP = 2f

/**
 * Dolní mez velikosti písma pro sazbu překladu, odvozená z uživatelova nastavení velikosti
 * textu ve čtečce (0,7-1,6).
 *
 * ## Proč se podlaha NIKDY nezvedá nahoru
 * Dřív se počítala prostě jako `6 * textScale`, takže při nastavení 1,6 vycházela na 9,6 sp.
 * Do malé bubliny (drobná myšlenková bublinka, popisek v rohu panelu) se takové písmo nevejde
 * ani teoreticky - jenže fitter nemá kam ustoupit, vrátí podlahu, a přebytek pak OŘÍZNE obrys
 * bubliny při vykreslení (`Modifier.clip` v TranslationLayer). Výsledek: text z malých bublin
 * mizí, a mizí tím víc, čím větší písmo si uživatel nastavil. Přesně opačně, než co si přál.
 *
 * Nastavení velikosti textu má tedy vliv jen na strop (`36 * textScale`) a na preferovanou
 * velikost. Podlaha se smí posunout jen DOLŮ, u kdo si písmo zmenšuje - tam je menší text
 * vyslovené přání, ne nouzové řešení.
 *
 * ## Proč radši drobné písmo než ořezaný text
 * Nahlášeno uživatelem se snímkem: "když je ten text moc velký a nevleze se do bubliny, tak ho
 * udelej proste menší". Nečitelně malý text jde pořád klepnutím přepnout na originál a dlouhým
 * stiskem ručně opravit; z chybějícího textu se uživatel nedozví ani to, že tam něco bylo.
 */
fun minTranslationFontSp(textScale: Float): Float =
    (ABSOLUTE_MIN_FONT_SP * textScale).coerceAtMost(ABSOLUTE_MIN_FONT_SP)

/**
 * Čitelnostní floor autofitu (audit yaoshenji ch.2): podlaha 2sp znamenala, že se fitter
 * při přetečení zmenšoval beze dně - dlouhé CJK expozice (čeština je 2-3x prostorově
 * delší než hustá CJK sazba) skončily mikroskopickým nečitelným písmem i ve velkých
 * bublinách. Nečitelné plné znění je horší než čitelné zkrácení - zkrácení s výpustkou
 * už pipeline umí ([truncateToFit]) a originál je vždy o klepnutí daleko.
 *
 * Floor se kotví k velikosti písma ORIGINÁLU ([preferredFontSp] odhad z nativeLineHeightF),
 * ne k absolutní konstantě: čtenář originál při té velikosti čte, takže zlomek té velikosti
 * je smysluplná míra čitelnosti bez ohledu na měřítko zobrazení stránky. Poměr 0,5: překlad
 * typicky sedí na 0,6-0,8x nativního (expanze CJK->čeština), floor tedy zasahuje jen u
 * skutečně patologických přetečení, ne u běžné sazby. Bez odhadu nativní velikosti
 * (preferredFontSp null) zůstává absolutní podlaha - stejné chování jako dřív.
 *
 * Interakce s [minTranslationFontSp]: floor je max() obou - uživatelovo zmenšení písma
 * (textScale<1) ctíme jen do hloubky, kam drží čitelnost vůči originálu.
 */
const val READABILITY_FLOOR_RATIO = 0.5f

/**
 * Strop čitelnostního flooru (škálovaný jen směrem dolů při `textScale < 1`): i když měl
 * originál obří písmo (např. 28 sp výkřik/popisek), delší český překlad pořád smí klesnout
 * na dobře čitelných 10–10,5 sp místo toho, aby se zkrátil nebo spadl na samotné „…“.
 */
const val MAX_READABILITY_FLOOR_SP = 10.5f

internal fun readabilityMinFontSp(textScale: Float, preferredFontSp: Float?): Float {
    val absolute = minTranslationFontSp(textScale)
    if (preferredFontSp == null || preferredFontSp <= 0f) return absolute
    val floorCap = MAX_READABILITY_FLOOR_SP * textScale.coerceAtMost(1f)
    val anchored = (preferredFontSp * READABILITY_FLOOR_RATIO).coerceAtMost(floorCap)
    return maxOf(absolute, anchored)
}

/**
 * Šířka nejdelšího NEDĚLITELNÉHO úseku textu - vstup pro [TextMeasurement.longestWordWidthPx],
 * pojistku [fitFontSizeToBox] proti rozseknutí slova uprostřed po písmenech (viz její doc
 * komentář).
 *
 * Slovo se soft hyphenem (viz [hyphenationSegments]) NENÍ jeden nedělitelný kus, i když
 * neobsahuje mezeru - smí se rozlomit přesně tam, kam ho model/appka označila jako platné
 * místo zlomu. Bez tohohle rozdělení se dřív měřila šířka CELÉHO slova (i s rozdělovníkem)
 * jako atomická jednotka - a když se ani tak nevešla do žádné velikosti až po podlahu,
 * [fitFontSizeToBox] se vzdal (`fits()` nikdy neprošlo) a vrátil velikost, při které Compasův
 * VLASTNÍ nouzový zlom slovo rozsekl úplně JINDE, než kam rozdělovník ukazoval - nahlášeno:
 * "PANTEŘÍ" s rozdělovníkem "Pante­rí" (platný, 5+2 písmen) se vykreslilo jako "PANTER"/"Í".
 *
 * @param measureSegment šířka jednoho úseku BEZ zalamování (např. `softWrap = false` u Compose
 *   TextMeasureru) - stejný princip jako u [TextMeasurement.longestWordWidthPx].
 */
internal fun longestIndivisibleRunWidthPx(text: String, measureSegment: (String) -> Float): Float =
    text.split(' ', '\n')
        .filter { it.isNotBlank() }
        .flatMap { word ->
            val segments = hyphenationSegments(word)
            // Když Compose láme na soft hyphenu, na konec řádku vykreslí VIDITELNOU
            // pomlčku - měření holého úseku ji nezapočítá, takže úsek "projde"
            // kontrolou a při renderu s pomlčkou přeteče: slovo se pak nouzově
            // rozsekne o znak ZA rozdělovníkem ("VARO­VÁNÍ" -> "VAROV"/"ÁNÍ",
            // "RODI­ČE" -> "RODIČ"/"E" - audit Vagabondu, varovný proužek na obálce).
            // Úsek před zlomem proto měříme s pomlčkou navrch.
            segments.mapIndexed { i, s -> if (i < segments.lastIndex) "$s-" else s }
        }
        .filter { it.isNotEmpty() }
        .maxOfOrNull { measureSegment(it) } ?: 0f

/**
 * Poslední záchrana, když se překlad nevejde do bubliny ANI na podlaze
 * [ABSOLUTE_MIN_FONT_SP] - místo aby Compose klipoval text uprostřed glyfu (audit
 * Vagabondu: "TO JSEM NEMYSL." uříznuté na "NEMYSL" čárou), ubere koncová slova a
 * text uzavře výpustkou. Zkrácený překlad s "…" je čitelnější než viditelně
 * uříznutý řádek; celý originál je vždycky dostupný klepnutím na bublinu (flip).
 *
 * @param fits "vejde se tento kandidát?" - volající ho skládá ze skutečného měření
 *   textu při zvolené velikosti písma (výška i nejdelší nezalomitelný úsek, stejná
 *   podmínka jako [fitFontSizeToBox]).
 */
internal fun truncateToFit(
    text: String,
    maxIterations: Int = 24,
    fits: (String) -> Boolean,
): String {
    if (fits(text)) return text
    // Strukturovaná pole ("\n" = hranice popisek/jméno/podtitul, viz mergeNearbyLines)
    // se zkracovat nesmí - rozbilo by to povinný počet řádků; tam klip stačí.
    if (text.contains('\n')) return text
    var words = text.trim().split(' ').filter { it.isNotBlank() }
    var iterations = 0
    while (words.size > 1 && iterations++ < maxIterations) {
        words = words.dropLast(1)
        val candidate = words.joinToString(" ").trimEnd('.', ',', ';', ':', '!', '?', '…') + "…"
        if (fits(candidate)) return candidate
    }
    return text
}

/** Hrubý krok prvního sestupu z [ShapeFitResult] hledání (viz [fitFontSizeToBox]). */
private const val COARSE_STEP_SP = 2f

/** Jemný krok doladění kolem hrubě nalezené hranice. */
private const val FINE_STEP_SP = 0.25f

/**
 * Najde největší velikost písma (mezi [minFontSp] a [maxFontSp]), při které se text vejde do
 * zadaného obdélníku ([boxWidthPx] x [maxHeightPx]) - A ZÁROVEŇ se do šířky vejde i nejdelší
 * jednotlivé slovo.
 *
 * Ta druhá podmínka je to podstatné a dřív úplně chyběla: Compose při zalamování slovo, které
 * se nevejde, prostě rozsekne uprostřed po písmenech ("KDYBYCH" -> "KDYB"/"YCH"). Vzniklé
 * řádky pak samozřejmě VŠECHNY splňují šířkový limit, takže starý fitter takové zmrzačené
 * rozvržení vyhodnotil jako úspěch a ještě se ho snažil "vylepšit" zvětšením písma. Kontrola
 * [TextMeasurement.longestWordWidthPx] tenhle celý druh selhání odřízne u kořene - fitter
 * musí zvolit menší písmo, dokud se nejdelší slovo nevejde vcelku.
 *
 * Hledání je dvoufázové (hrubý krok [COARSE_STEP_SP], pak jemné doladění [FINE_STEP_SP]) -
 * lineární krok od velkého stropu dolů by u každé bubliny znamenal desítky měření navíc.
 *
 * @param preferredFontSp velikost, jakou mělo písmo v ORIGINÁLU (odvozená z výšky OCR řádku,
 *   viz [TranslatedBlock.nativeLineHeightF]) - když je zadaná, hledání ji použije jako strop
 *   místo [maxFontSp]: zkusí ji jako první volbu (překlad pak vizuálně sedí na originální
 *   lettering, ne na uměle nafouknuté maximum, co se do bubliny vejde) a teprve když se
 *   nevejde, zmenšuje - ale NIKDY nezvětší nad tuhle hodnotu, i kdyby v bublině zbylo místo.
 *   Null = dřívější chování (hledej rovnou největší velikost, co se vejde).
 * @param onCapProbe pozorovací hák: zavolá se právě jednou, KDYŽ výsledná velikost narazila
 *   přesně na [preferredFontSp] (odhad z [estimateNativeFontPx] byl skutečný limitující
 *   faktor, ne obecné [maxFontSp] ani nedostatek místa) - s jedním levným extra měřením
 *   (`fits(strop + krok)`), jestli by se vešla i o krok větší velikost. `roomToGrow = true`
 *   znamená, že odhad nechal na stole nevyužité místo - sbírá se, aby šlo časem posoudit,
 *   jestli se [estimateNativeFontPx] má ladit výš, místo dalšího odhadu. Nic v návratové
 *   hodnotě nemění, čistě observabilita.
 */
fun fitFontSizeToBox(
    minFontSp: Float,
    maxFontSp: Float,
    boxWidthPx: Float,
    maxHeightPx: Float,
    measure: (fontSp: Float, maxWidthPx: Float) -> TextMeasurement,
    preferredFontSp: Float? = null,
    onCapProbe: (preferredFontSp: Float, roomToGrow: Boolean) -> Unit = { _, _ -> },
): ShapeFitResult {
    fun fits(fontSp: Float): Boolean {
        val measured = measure(fontSp, boxWidthPx)
        if (measured.totalHeightPx > maxHeightPx) return false
        // Rezerva 0.5px na zaokrouhlení mezi měřením a skutečným vykreslením.
        if (measured.longestWordWidthPx > boxWidthPx + 0.5f) return false
        // Měřič sám musel slovo rozsekat uprostřed (nouzový char-break) - renderer udělá
        // totéž. Zmenšit písmo a zkusit znovu; na podlaze sejmout pojistkou volajícího.
        if (measured.hasMidWordBreak) return false
        return true
    }

    val effectiveMinFontSp = minFontSp.coerceAtMost(maxFontSp)
    val searchCeiling = preferredFontSp?.coerceIn(effectiveMinFontSp, maxFontSp) ?: maxFontSp

    var coarse = searchCeiling
    while (coarse > effectiveMinFontSp && !fits(coarse)) {
        // coerceAtLeast: hrubý krok nesmí podlézt podlahu (dřív např. 5 -> 3 při podlaze 4 ověřil velikost, kterou
        // pak coerceIn stejně zvedl zpátky na 4, kde se text nevešel) - a podlaha se vždycky zkusí přesně.
        coarse = (coarse - COARSE_STEP_SP).coerceAtLeast(effectiveMinFontSp)
    }
    if (!fits(coarse)) return ShapeFitResult(effectiveMinFontSp, boxWidthPx)

    var fine = coarse
    while (fine + FINE_STEP_SP <= searchCeiling && fits(fine + FINE_STEP_SP)) {
        fine += FINE_STEP_SP
    }
    val chosen = fine.coerceIn(effectiveMinFontSp, maxFontSp)

    // preferredFontSp byl skutecny limitujici faktor, jen kdyz je PRISNEJSI nez maxFontSp -
    // jinak dosazeni stropu nic nerika o tom, jestli odhad nechal misto na stole.
    if (preferredFontSp != null && searchCeiling < maxFontSp && chosen >= searchCeiling) {
        val probeSp = searchCeiling + FINE_STEP_SP
        val roomToGrow = probeSp <= maxFontSp && fits(probeSp)
        onCapProbe(searchCeiling, roomToGrow)
    }

    return ShapeFitResult(chosen, boxWidthPx)
}
