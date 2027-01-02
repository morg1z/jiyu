package com.haise.jiyu.translate

/**
 * Vyvážené lámání textu do řádků + odvození povolené šířky každého řádku z tvaru bubliny.
 *
 * Proč vůbec: Compose (a jakékoli "hladové" zalamování) cpe do každého řádku maximum slov a
 * zbytek posune dolů. V bublině pak vznikají rozvržení typu "4 slova / 1 slovo", která na první
 * pohled prozradí strojový překlad. Profesionální komiksový lettering dělá blok textu
 * kosočtvercový - krátký první řádek, delší uprostřed, krátký poslední - aby kopíroval kulatý
 * tvar bubliny.
 *
 * Tenhle soubor obsahuje obě části: [shapeLineWidths] (kolik místa má který řádek podle tvaru)
 * a [breakIntoLines] (jak slova mezi řádky rozdělit, aby se šířky co nejvíc blížily povoleným).
 */

/** Nekonečná cena - řádek, do kterého se přiřazená slova nevejdou (viz [breakIntoLines]). */
private const val INFEASIBLE = Float.MAX_VALUE

/**
 * Jednopísmenné české předložky/spojky, které nesmí zůstat osamocené na konci řádku - viz
 * [breakIntoLines]. Standardní sazečské pravidlo (ne jen předložky - "a"/"i" patří do stejné
 * skupiny), nahlášeno uživatelskou rešerší srovnávající Jiyū s konkurenčními appkami.
 */
private val ORPHAN_PRONE_WORDS = setOf("a", "i", "k", "o", "s", "u", "v", "z")

/**
 * Umělá penalizace (v jednotkách čtverce px, viz cena v [breakIntoLines]) za řádek, který by
 * nechal jednopísmennou předložku/spojku samotnou na svém konci. Dost velká, aby DP vždycky
 * dala přednost jinému rozdělení, pokud nějaké existuje, ale konečná - když je to jediná
 * proveditelná varianta (žádné jiné slovo se na řádek nevejde), rozdělení se pořád vrátí,
 * jen s nejhorší cenou. Bez týhle měkkosti by [breakIntoLines] mohl zbytečně vrátit null
 * (a volající by spadl na víc řádků/menší písmo) i tam, kde orphan byl jediná možnost.
 */
private const val ORPHAN_LINE_END_PENALTY = 1_000_000f

/**
 * Rezerva uvnitř obrysu bubliny: řádek v [shapeLineWidths] dostane jen ~90 % šířky, co
 * tvar v jeho pásu fyzicky dovoluje - text se nelepí na čáru obrysu (a obrys textu
 * nepřesahuje konturu) a těsný tvar stáhne font dolů. Uživatel preferuje menší sazbu
 * ve stylu oficiálního českého lettering před maximalizací na doraz.
 */
internal const val SHAPE_TEXT_WIDTH_FACTOR = 0.9f

/** Je [word] (po odstranění interpunkce na okrajích) jednopísmenná předložka/spojka? */
private fun isOrphanProneWord(word: String): Boolean {
    val core = word.trim { !it.isLetter() }
    return core.length == 1 && core.lowercase() in ORPHAN_PRONE_WORDS
}

/**
 * Rozdělí slova do PŘESNĚ [allowedWidths].size řádků tak, aby součet čtverců nevyužitého místa
 * na řádcích byl nejmenší (klasická "minimum raggedness" dynamika, jen s jinou povolenou šířkou
 * pro každý řádek).
 *
 * Čtverec (ne prostý rozdíl) je tu podstatný - trestá jeden hodně krátký řádek mnohem víc než
 * několik mírně kratších, což je přesně ten rozdíl mezi "4 slova / 1 slovo" a rovnoměrným blokem.
 *
 * @param wordWidths šířky jednotlivých slov (v px) při aktuální velikosti písma
 * @param spaceWidth šířka mezery mezi slovy
 * @param allowedWidths povolená šířka pro každý řádek - viz [shapeLineWidths]
 * @param words skutečný text slov (stejná délka jako [wordWidths]) - když je zadaný, řádky,
 *   které by skončily osamocenou jednopísmennou předložkou/spojkou (viz [ORPHAN_PRONE_WORDS]),
 *   dostanou penalizaci (viz [ORPHAN_LINE_END_PENALTY]), takže DP dá přednost jinému rozdělení,
 *   pokud existuje. Null (výchozí) = staré chování bez týhle kontroly.
 * @return indexy KONCŮ řádků (exkluzivně) - např. [3, 7] znamená slova 0..2 na prvním řádku
 *   a 3..6 na druhém. Null, když rozdělení do tohoto počtu řádků není možné (nějaké slovo se
 *   nevejde ani samo na svůj řádek) - volající pak zkusí víc řádků nebo menší písmo.
 */
fun breakIntoLines(
    wordWidths: List<Float>,
    spaceWidth: Float,
    allowedWidths: List<Float>,
    words: List<String>? = null,
    spaceBefore: List<Boolean>? = null,
    endLineExtraWidths: List<Float>? = null,
): List<Int>? {
    val wordCount = wordWidths.size
    val lineCount = allowedWidths.size
    if (wordCount == 0 || lineCount == 0 || lineCount > wordCount) return null

    /** Šířka slov [from, to) položených na jeden řádek (včetně mezer mezi nimi). */
    fun lineWidth(from: Int, to: Int): Float {
        var w = 0f
        for (i in from until to) {
            w += wordWidths[i]
            val hasSpaceBefore = spaceBefore?.takeIf { it.size == wordWidths.size }?.get(i) ?: true
            if (i > from && hasSpaceBefore) w += spaceWidth
        }
        // Pomlčka z měkkého rozdělovníku je viditelná jen tehdy, když token skutečně stojí
        // na KONCI řádku. Nemůže proto být zahrnutá ve statické šířce tokenu - ta by ji
        // počítala i uprostřed spojeného slova.
        w += endLineExtraWidths?.takeIf { it.size == wordWidths.size }?.get(to - 1) ?: 0f
        return w
    }

    // dp[i][j] = nejmenší cena rozmístění prvních j slov do prvních i řádků
    val dp = Array(lineCount + 1) { FloatArray(wordCount + 1) { INFEASIBLE } }
    val back = Array(lineCount + 1) { IntArray(wordCount + 1) { -1 } }
    dp[0][0] = 0f

    for (line in 1..lineCount) {
        val allowed = allowedWidths[line - 1]
        for (j in line..wordCount) {
            // Každý řádek musí dostat aspoň jedno slovo, proto k >= line-1.
            for (k in (line - 1) until j) {
                val prev = dp[line - 1][k]
                if (prev >= INFEASIBLE) continue
                val width = lineWidth(k, j)
                if (width > allowed) continue // slovo/slova se na tenhle řádek nevejdou
                val slack = allowed - width
                var cost = prev + slack * slack
                // j < wordCount = za tímhle řádkem ještě něco následuje, takže poslední slovo
                // na něm (index j-1) by bylo vizuálně odtržené od zbytku své fráze. Poslední
                // slovo CELÉHO textu tuhle penalizaci nedostává - tam už nic nenásleduje, co by
                // bylo "odtržené".
                //
                // j - k == 1 je NEZÁVISLÝ druhý důvod k penalizaci, platný i na posledním řádku:
                // řádek tvořený JEN týmhle jedním písmenkem vypadá stejně špatně, ať už za ním
                // něco následuje, nebo je to konec celého textu (nahlášeno v auditu - "...MÁM"
                // + osamocené "O" na vlastním řádku).
                if (words != null && isOrphanProneWord(words[j - 1]) && (j < wordCount || j - k == 1)) {
                    cost += ORPHAN_LINE_END_PENALTY
                }
                if (cost < dp[line][j]) {
                    dp[line][j] = cost
                    back[line][j] = k
                }
            }
        }
    }

    if (dp[lineCount][wordCount] >= INFEASIBLE) return null

    val ends = ArrayDeque<Int>()
    var j = wordCount
    for (line in lineCount downTo 1) {
        ends.addFirst(j)
        j = back[line][j]
        if (j < 0) return null
    }
    return ends.toList()
}

/**
 * Hotová sazba textu do bubliny - viz [fitTextToShape].
 *
 * [centerYF] je výška, na kterou sazba blok skutečně vycentrovala (po zarážce do obrysu).
 * Vykreslení se musí řídit tímhle číslem, ne tím, o co se žádalo: šířky řádků jsou spočítané
 * z tvaru přesně v tomhle pásu, takže vykreslit blok jinde by znamenalo sázet podle jiného
 * místa, než kam text nakonec půjde - a u zúžení obrysu by přetekl přes okraj bubliny.
 */
data class ShapedTextLayout(val fontSp: Float, val lines: List<String>, val centerYF: Float)

/** Hrubý krok hledání velikosti písma (viz [fitTextToShape]). */
private const val SHAPED_COARSE_STEP_SP = 2f

/** Jemný krok doladění kolem hrubě nalezené hranice. */
private const val SHAPED_FINE_STEP_SP = 0.25f

/**
 * Atomický token tvarové sazby. Slovo s měkkými rozdělovníky se rozpadne na několik tokenů;
 * [spaceBefore] říká, jestli je mezi tokenem a předchůdcem skutečná mezera (false uvnitř
 * jednoho slova), a [hyphenBreakAfter] znamená, že zlom za tokenem má vykreslit pomlčku.
 */
internal data class ShapeBreakToken(
    val text: String,
    val spaceBefore: Boolean,
    val hyphenBreakAfter: Boolean,
    val firstInOriginalWord: Boolean,
)

/** Rozdělí vstupní slova na atomické tokeny pro [breakIntoLines]; slova bez soft hyphenu zůstanou beze změny. */
internal fun splitSoftHyphenTokens(words: List<String>): List<ShapeBreakToken> {
    val out = mutableListOf<ShapeBreakToken>()
    for ((wordIndex, word) in words.withIndex()) {
        val pieces = word.split(SOFT_HYPHEN).filter { it.isNotEmpty() }
        if (pieces.size <= 1) {
            out += ShapeBreakToken(
                text = pieces.firstOrNull() ?: word,
                spaceBefore = wordIndex > 0,
                hyphenBreakAfter = false,
                firstInOriginalWord = true,
            )
            continue
        }
        pieces.forEachIndexed { pieceIndex, piece ->
            out += ShapeBreakToken(
                text = piece,
                spaceBefore = if (pieceIndex == 0) wordIndex > 0 else false,
                hyphenBreakAfter = pieceIndex < pieces.lastIndex,
                firstInOriginalWord = pieceIndex == 0,
            )
        }
    }
    return out
}

/** Poskládá tokeny do pevných řádků; viditelnou pomlčku přidá jen token, který řádek skutečně ukončuje. */
internal fun assembleShapedTokens(tokens: List<ShapeBreakToken>, lineEnds: List<Int>): List<String> {
    val lines = mutableListOf<String>()
    var start = 0
    for (end in lineEnds) {
        val sb = StringBuilder()
        for (i in start until end) {
            val token = tokens[i]
            if (i > start && token.spaceBefore) sb.append(' ')
            sb.append(token.text)
            if (i == end - 1 && token.hyphenBreakAfter) sb.append('-')
        }
        lines += sb.toString()
        start = end
    }
    return lines
}

/**
 * Najde největší velikost písma, při které se [words] dají vyváženě rozsázet do tvaru bubliny -
 * a rovnou vrátí i hotové rozdělení na řádky.
 *
 * Pro každou zkoušenou velikost se projdou počty řádků od nejmenšího (nejmíň řádků = největší
 * text) a hledá se první, do kterého se text vejde: blok se svisle vycentruje v bublině, každý
 * řádek dostane šířku podle tvaru ve svém pásu ([shapeLineWidths]) a slova se mezi řádky
 * rozdělí vyváženě ([breakIntoLines]). Když se nevejde do žádného počtu řádků, velikost se
 * zmenší.
 *
 * Protože [breakIntoLines] vrátí null, kdykoli se jediné slovo nevejde na svůj řádek, nemůže
 * tudy projít rozvržení, ve kterém by se slovo muselo rozseknout uprostřed - to byla hlavní
 * příčina dřívějších "KDYB/YCH" chyb.
 *
 * @param maxLineWidthPx tvrdý strop šířky řádku daný tím, kolik místa dostane SKUTEČNÝ `Text`
 *   composable při vykreslení (šířka boxu bubliny minus jeho padding). Bez něj se sázelo jen
 *   podle geometrie obrysu, jenže obrys bubliny bývá širší než box, do kterého se text nakonec
 *   vykreslí - typicky u hranatého popiskového rámečku, kde tvar pokrývá celý šedý obdélník,
 *   ale box kopíruje jen užší OCR rozsah textu. Sazba pak prošla kontrolou ("slovo se do řádku
 *   vejde"), ale Compose měl při vykreslení k dispozici míň místa a slovo rozsekal uprostřed
 *   po písmenech - viz uživatelský screenshot "SPOLEČNOS" + "T" na dalším řádku.
 * @param preferredFontSp velikost, jakou mělo písmo v ORIGINÁLU (viz [TranslatedBlock.nativeLineHeightF])
 *   - když je zadaná, hledání ji použije jako strop místo [maxFontSp]: zkusí ji jako první
 *   volbu a teprve když se text nevejde, zmenšuje, ale nikdy nezvětší nad tuhle hodnotu.
 *   Null = dřívější chování (hledej rovnou největší velikost, co se vejde).
 * @param centerYF výška, na kterou se má blok textu svisle vycentrovat. Null = střed obalového
 *   obdélníku tvaru (dřívější chování).
 *
 *   Proč to nestačilo: obrys z flood-fillu obsahuje i OCÁSEK bubliny - ten úzký výběžek
 *   ukazující na mluvčího - a u kaskádové bubliny navíc kus nad/pod vlastním lalokem. Obalový
 *   obdélník je pak o dost vyšší než plocha, kde text doopravdy je, a jeho střed leží mimo ni.
 *   Text se tak odtáhne od středu bubliny směrem k ocásku. Změřeno na nahlášené stránce
 *   (1440x3120): horní lalok měl tvar y=0.488..0.645 (střed 0,567), ale vepsaný obdélník
 *   y=0.559..0.645 (střed 0,602) a originální text y=0.572..0.627 (střed 0,600) - sazba tedy
 *   mířila o 0,033 výšky stránky výš, než kde text v originále byl. Střed vepsaného obdélníku
 *   sedí na originál na tři tisíciny, střed obalového obdélníku se mýlí desetkrát víc.
 *
 *   Posun se musí promítnout UŽ SEM, ne až do vykreslení: šířky řádků se odvozují z tvaru
 *   v tom pásu, kde blok leží (viz [shapeLineWidths]), takže posunout hotovou sazbu dodatečně
 *   by znamenalo sázet podle jiného místa, než kam se text nakonec vykreslí.
 * @return null, když se text nevejde ani při [minFontSp] - volající pak spadne na jednodušší
 *   sazbu do vepsaného obdélníku.
 * @param onCapProbe pozorovací hák: zavolá se právě jednou, KDYŽ výsledná velikost narazila
 *   přesně na [preferredFontSp] (odhad z `estimateNativeFontPx` byl skutečný limitující faktor,
 *   ne obecné [maxFontSp]) - s jedním levným extra pokusem o krok větší velikost, jestli by se
 *   vešla i ta. `roomToGrow = true` znamená, že odhad nechal na stole nevyužité místo - viz
 *   stejný hák u [fitFontSizeToBox]. Nic v návratové hodnotě nemění, čistě observabilita.
 */
fun fitTextToShape(
    words: List<String>,
    minFontSp: Float,
    maxFontSp: Float,
    shape: List<BubbleShapePoint>,
    centerF: Float,
    shapeTopF: Float,
    shapeBottomF: Float,
    pageWidthPx: Float,
    pageHeightPx: Float,
    measureWord: (word: String, fontSp: Float) -> Float,
    spaceWidth: (fontSp: Float) -> Float,
    lineHeightPx: (fontSp: Float) -> Float,
    maxLines: Int = 12,
    maxLineWidthPx: Float = Float.MAX_VALUE,
    preferredFontSp: Float? = null,
    centerYF: Float? = null,
    onCapProbe: (preferredFontSp: Float, roomToGrow: Boolean) -> Unit = { _, _ -> },
): ShapedTextLayout? {
    if (words.isEmpty() || shape.size < 2 || pageHeightPx <= 0f) return null
    val shapeHeightF = shapeBottomF - shapeTopF
    if (shapeHeightF <= 0f) return null
    val effectiveMinFontSp = minFontSp.coerceAtMost(maxFontSp)
    val searchCeiling = preferredFontSp?.coerceIn(effectiveMinFontSp, maxFontSp) ?: maxFontSp

    val breakTokens = splitSoftHyphenTokens(words)

    /** Hotové řádky + výška, na kterou se blok vycentroval (viz [ShapedTextLayout.centerYF]). */
    fun attempt(fontSp: Float): Pair<List<String>, Float>? {
        // measureWord z call-site přidává rezervu na obrys k KAŽDÉMU měřenému řetězci. Po
        // rozdělení slova na tokeny by se rezerva násobila počtem segmentů, takže ji držíme
        // jen u prvního tokenu původního slova; obsahová šířka se získá odečtem prázdného
        // měření. U měřičů bez rezervy (JVM testy) je tohle identické prosté šířce.
        val hasHyphenBreaks = breakTokens.any { it.hyphenBreakAfter }
        val strokeReserve = if (hasHyphenBreaks) measureWord("", fontSp).coerceAtLeast(0f) else 0f
        val hyphenWidth = if (hasHyphenBreaks) {
            (measureWord("-", fontSp) - strokeReserve).coerceAtLeast(0f)
        } else {
            0f
        }
        val tokenWidths = breakTokens.map { token ->
            if (!hasHyphenBreaks) {
                measureWord(token.text, fontSp)
            } else {
                val contentWidth = (measureWord(token.text, fontSp) - strokeReserve).coerceAtLeast(0f)
                contentWidth + if (token.firstInOriginalWord) strokeReserve else 0f
            }
        }
        val endLineExtras = breakTokens.map { if (it.hyphenBreakAfter) hyphenWidth else 0f }
        val spaceBefore = breakTokens.map { it.spaceBefore }
        val space = spaceWidth(fontSp)
        val lineHeight = lineHeightPx(fontSp)
        if (lineHeight <= 0f) return null

        val maxLineCount = minOf(maxLines, breakTokens.size)
        for (lineCount in 1..maxLineCount) {
            val blockHeightF = (lineCount * lineHeight) / pageHeightPx
            if (blockHeightF > shapeHeightF) break // víc řádků se do bubliny svisle nevejde

            // Blok se centruje na [centerYF] (těžiště SKUTEČNÉ textové plochy), ne na střed
            // obalového obdélníku tvaru - viz doc komentář parametru. Zarážka drží blok celý
            // uvnitř obrysu i pro střed, který by ho jinak vytlačil ven.
            val blockTopF = centerYF
                ?.let { (it - blockHeightF / 2f).coerceIn(shapeTopF, shapeBottomF - blockHeightF) }
                ?: (shapeTopF + (shapeHeightF - blockHeightF) / 2f)
            val allowed = shapeLineWidths(
                shape = shape,
                centerF = centerF,
                blockTopF = blockTopF,
                blockBottomF = blockTopF + blockHeightF,
                lineCount = lineCount,
                pageWidthPx = pageWidthPx,
            ).map { it.coerceAtMost(maxLineWidthPx) } // viz [maxLineWidthPx]
            val ends = breakIntoLines(
                tokenWidths,
                space,
                allowed,
                breakTokens.map { it.text },
                spaceBefore = spaceBefore,
                endLineExtraWidths = endLineExtras,
            ) ?: continue
            return assembleShapedTokens(breakTokens, ends) to (blockTopF + blockHeightF / 2f)
        }
        return null
    }

    var coarse = searchCeiling
    var result = attempt(coarse)
    while (result == null && coarse - SHAPED_COARSE_STEP_SP >= effectiveMinFontSp) {
        coarse -= SHAPED_COARSE_STEP_SP
        result = attempt(coarse)
    }
    // Hrubý krok nemusí na podlahu trefit přesně (např. strop 35,5 a podlaha 2) - poslední záchrana je zkusit
    // přímo podlahu, ať text, který se vejde jen na ní, nepropadne do náhradní sazby.
    if (result == null && coarse > effectiveMinFontSp) {
        coarse = effectiveMinFontSp
        result = attempt(coarse)
    }
    var best = result ?: return null

    var fine = coarse
    while (fine + SHAPED_FINE_STEP_SP <= searchCeiling) {
        val next = attempt(fine + SHAPED_FINE_STEP_SP) ?: break
        fine += SHAPED_FINE_STEP_SP
        best = next
    }

    // preferredFontSp byl skutecny limitujici faktor, jen kdyz je PRISNEJSI nez maxFontSp -
    // jinak dosazeni stropu nic nerika o tom, jestli odhad nechal misto na stole (viz stejna
    // uvaha u fitFontSizeToBox).
    if (preferredFontSp != null && searchCeiling < maxFontSp && fine >= searchCeiling) {
        val probeSp = searchCeiling + SHAPED_FINE_STEP_SP
        val roomToGrow = probeSp <= maxFontSp && attempt(probeSp) != null
        onCapProbe(searchCeiling, roomToGrow)
    }

    return ShapedTextLayout(fontSp = fine, lines = best.first, centerYF = best.second)
}

/**
 * Sazba PŘEDEM DANÝCH řádků do tvaru bubliny - na rozdíl od [fitTextToShape] žádné
 * přeskládávání slov podle šířky, každý vstupní řádek zůstane svým vlastním řádkem.
 *
 * Existuje kvůli strukturovaným polím (viz `mergeNearbyLines`/`STRUCTURED_FIELD_HEIGHT_RATIO`
 * v BubbleMerge.kt - typicky herní "stat box" popisek/jméno/podtitul, spojené znakem nového
 * řádku místo mezerou právě proto, aby se NIKDY neslily zpátky do jedné plynulé věty). Kdyby
 * takový text šel přes [fitTextToShape], `text.split(' ', '\n')` by "\n" smazalo na obyčejnou
 * mezeru a [breakIntoLines] by řádky mohl přerovnat do jiné sady podle změřené šířky - přesně
 * to, čemu měl [BubbleMerge] zabránit (code-review nález).
 *
 * Řádek, který se nevejde na svůj pás ani při [minFontSp], selže celé sazbě (vrátí null) -
 * nezalamuje se dovnitř řádku (na rozdíl od [fitTextToShape], kde je to úloha
 * [breakIntoLines]), protože pořadí/počet řádků musí zůstat přesně podle originálu.
 */
fun fitFixedLinesToShape(
    lines: List<String>,
    minFontSp: Float,
    maxFontSp: Float,
    shape: List<BubbleShapePoint>,
    centerF: Float,
    shapeTopF: Float,
    shapeBottomF: Float,
    pageWidthPx: Float,
    pageHeightPx: Float,
    measureLine: (line: String, fontSp: Float) -> Float,
    lineHeightPx: (fontSp: Float) -> Float,
    maxLineWidthPx: Float = Float.MAX_VALUE,
    preferredFontSp: Float? = null,
    centerYF: Float? = null,
    onCapProbe: (preferredFontSp: Float, roomToGrow: Boolean) -> Unit = { _, _ -> },
): ShapedTextLayout? {
    if (lines.isEmpty() || shape.size < 2 || pageHeightPx <= 0f) return null
    val shapeHeightF = shapeBottomF - shapeTopF
    if (shapeHeightF <= 0f) return null
    val effectiveMinFontSp = minFontSp.coerceAtMost(maxFontSp)
    val searchCeiling = preferredFontSp?.coerceIn(effectiveMinFontSp, maxFontSp) ?: maxFontSp
    val lineCount = lines.size

    /** Střed, na který se blok vycentroval, nebo null, když se řádky (v pevném pořadí/počtu) nevejdou. */
    fun attempt(fontSp: Float): Float? {
        val lineHeight = lineHeightPx(fontSp)
        if (lineHeight <= 0f) return null
        val blockHeightF = (lineCount * lineHeight) / pageHeightPx
        if (blockHeightF > shapeHeightF) return null

        val blockTopF = centerYF
            ?.let { (it - blockHeightF / 2f).coerceIn(shapeTopF, shapeBottomF - blockHeightF) }
            ?: (shapeTopF + (shapeHeightF - blockHeightF) / 2f)
        val allowed = shapeLineWidths(
            shape = shape,
            centerF = centerF,
            blockTopF = blockTopF,
            blockBottomF = blockTopF + blockHeightF,
            lineCount = lineCount,
            pageWidthPx = pageWidthPx,
        ).map { it.coerceAtMost(maxLineWidthPx) }

        for (i in lines.indices) {
            if (measureLine(lines[i], fontSp) > allowed[i]) return null
        }
        return blockTopF + blockHeightF / 2f
    }

    var coarse = searchCeiling
    var centerResult = attempt(coarse)
    while (centerResult == null && coarse - SHAPED_COARSE_STEP_SP >= effectiveMinFontSp) {
        coarse -= SHAPED_COARSE_STEP_SP
        centerResult = attempt(coarse)
    }
    // Viz fitTextToShape: podlaha se vždycky zkusí přesně, i když na ni hrubý krok netrefí.
    if (centerResult == null && coarse > effectiveMinFontSp) {
        coarse = effectiveMinFontSp
        centerResult = attempt(coarse)
    }
    var bestCenter = centerResult ?: return null

    var fine = coarse
    while (fine + SHAPED_FINE_STEP_SP <= searchCeiling) {
        val next = attempt(fine + SHAPED_FINE_STEP_SP) ?: break
        fine += SHAPED_FINE_STEP_SP
        bestCenter = next
    }

    if (preferredFontSp != null && searchCeiling < maxFontSp && fine >= searchCeiling) {
        val probeSp = searchCeiling + SHAPED_FINE_STEP_SP
        val roomToGrow = probeSp <= maxFontSp && attempt(probeSp) != null
        onCapProbe(searchCeiling, roomToGrow)
    }

    return ShapedTextLayout(fontSp = fine, lines = lines, centerYF = bestCenter)
}

/** Pomocník - z indexů konců řádků (viz [breakIntoLines]) složí skutečné řádky textu. */
fun assembleLines(words: List<String>, lineEnds: List<Int>): List<String> {
    val lines = mutableListOf<String>()
    var start = 0
    for (end in lineEnds) {
        lines += words.subList(start, end).joinToString(" ")
        start = end
    }
    return lines
}

/**
 * Povolená šířka pro každý z [lineCount] řádků textového bloku, odvozená ze skutečného tvaru
 * bubliny.
 *
 * Blok textu je svisle vycentrovaný v bublině (rozsah [blockTopF]..[blockBottomF]) a KAŽDÝ
 * řádek dostane šířku podle nejužšího místa tvaru ve SVÉM vodorovném pásu. V oválné bublině
 * tak prostřední řádky dostanou víc místa než krajní - a [breakIntoLines] z toho udělá ten
 * kosočtvercový blok, který dělá skutečný lettering.
 *
 * Šířka se měří SYMETRICKY kolem pevné osy [centerF]: `2 * min(centerF - left, right - centerF)`.
 * Díky tomu můžou být všechny řádky vycentrované na jednu osu (jeden obyčejný `Text` se
 * `TextAlign.Center`) a přesto je zaručeno, že žádný nepřeteče obrys. Dřívější pokus dávat
 * každému řádku vlastní vodorovný střed vedl na vykreslování řádek po řádku a to zase na
 * překrývající se řádky - tomuhle se tím vyhneme.
 *
 * Rezerva uvnitř obrysu: řádek dostane jen ~90 % šířky, co tvar v jeho pásu fyzicky
 * dovoluje (viz [SHAPE_TEXT_WIDTH_FACTOR]). Bez ní se text lepil přesně na čáru obrysu
 * (a obrys textu mírně přesahoval konturu) - hlášené jako "písmo až na okraj balónku".
 * Hlavně ale menší použitelná šířka stáhne font dolů, když je tvar těsný - uživatel
 * preferuje menší sazbu ve stylu oficiálního českého lettering před maximalizací na doraz.
 *
 * @param samplesPerLine kolik bodů se v pásu jednoho řádku vzorkuje (min přes ně)
 */
fun shapeLineWidths(
    shape: List<BubbleShapePoint>,
    centerF: Float,
    blockTopF: Float,
    blockBottomF: Float,
    lineCount: Int,
    pageWidthPx: Float,
    samplesPerLine: Int = 3,
): List<Float> {
    if (lineCount <= 0) return emptyList()
    val blockHeight = blockBottomF - blockTopF
    if (blockHeight <= 0f) return List(lineCount) { 0f }

    val lineHeight = blockHeight / lineCount
    return (0 until lineCount).map { i ->
        val bandTop = blockTopF + i * lineHeight
        var halfWidth = Float.MAX_VALUE
        for (s in 0 until samplesPerLine) {
            val t = if (samplesPerLine == 1) 0.5f else s / (samplesPerLine - 1).toFloat()
            val yF = bandTop + lineHeight * t
            val (left, right) = shapeBoundsAtYF(shape, yF)
            halfWidth = minOf(halfWidth, centerF - left, right - centerF)
        }
        (2f * halfWidth * pageWidthPx * SHAPE_TEXT_WIDTH_FACTOR).coerceAtLeast(0f)
    }
}
