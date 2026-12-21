package com.haise.jiyu.translate

/**
 * Normalizace VSTUPU pro strojový překlad (MT) - čistě vstupní strana, display/original
 * se netýká. Důvod: keyless MT systémy (Google Translate web tier) jsou na rozdíl od LLM
 * doslova závislé na slovníkových tvarech - letteringové řeži, které LLM přečte bez potíží,
 * pro GT znamenají nesmysl nebo verbatim passthrough:
 *
 *  1) PROTAHLÁ PÍSMENA ("PAAATHETIC", "NOOO") - komiksový důraz sazby. GT je nerozpozná
 *     jako slovo a vrátí je nepřeložené (nebo foneticky přepíše: "paaatetický"), což pak
 *     český lint zabíjí jako podezřelý token a bublina zůstane anglická. Kolaps 3+ opakování
 *     na 1 písmeno dává slovníkový tvar ("pathetic" -> "ubohý"). Běžná anglická/česká slova
 *     nemají trojnásobná písmena, takže kolaps je bezpečný (dvojité "ll"/"tt" se nesahejí).
 *
 *  3) ČÍSLICE MÍSTO PÍSMEN ve velkých letteringových tokenech ("D0", "G0", "B0T") -
 *     comics fonty (CC WildWords a spol.) ML Kit čte O jako 0. GT "D0" nezná a vrátí
 *     verbatim, zatímco "DO" přeloží. Opravuje se jen nula a jen v tokenu začínajícím
 *     písmenem, kde písmen není méně než číslic - "T800" (1 písmeno, 3 číslice) ani
 *     ordina "10TH" (začíná číslicí) se opravou nezasáhnou.
 *
 *  2) POMLČKOVÉ DĚLENÍ SLOV ("KID-NAPPED" ze zalomení "KID-"/"NAPPED") - letteringové
 *     zalomení přežije OCR merge jako jeden token s pomlčkou. LLM to přečte, ale GT
 *     "kid-napped" přeloží nesmyslně ("podřimovaný"!), zatímco "kidnapped" správně
 *     ("unesen"). Spojíme jen se slovníkovým důkazem: spojenec JE slovníkové slovo.
 *     Skutečné spojovníky přežijí, protože jejich spojenec slovem není ("well-known" ->
 *     "wellknown" není slovo -> pomlčka zůstane). Jména typu "spider-man" se mohou spojit
 *     (frekvenční slovníky "spiderman" znají) - pro MT vstup neškodné, jméno přeloží stejně.
 *
 * Aplikuje se až na texty odcházející do MT volání - cache klíče, echo/verbatim kontroly
 * ani displayText se nemění, protože pairing je poziční a originalText zůstává původní.
 */

/**
 * 3+ opakování téhož LATINKOVÉHO písmene - letteringový důraz, ne slovo.
 * Záměrně jen [A-Za-z]: `\p{L}` by zasáhl i japonské opakování (あああ/うーん), což
 * je legitimní důraz v jiném písmu - kolaps na jeden znak by měnil význam vstupu,
 * zatímco odůvodnění normalizace (slovníkové tvary pro GT) je čistě latinkové.
 */
private val STRETCHED_LETTER = Regex("([A-Za-z])\\1{2,}", RegexOption.IGNORE_CASE)

/**
 * Letteringový token: začíná VELKÝM latinkovým písmenem a pokračuje jen velkými
 * písmeny/číslicemi. Záměrně uppercase-only - comics lettering je all-caps a v lowercase
 * textu je riziko zásahu do legitimního identifikátoru (např. "sha256sum") větší než přínos.
 */
private val ALNUM_UPPER_TOKEN = Regex("\\b[A-Z][A-Z0-9]*\\b")

/** Token s jedinou pomlčkou uvnitř (ne na okraji) - kandidát na zalomené slovo. */
private val HYPHENATED_TOKEN = Regex("(?<![^\\s\\p{L}])(\\p{L}{2,})-(\\p{L}{2,})(?![\\p{L}])")

/**
 * @param enWords anglický frekvenční slovník pro dehyphenační důkaz; prázdný = pomlčky
 *   se nespojují (konzervativní).
 */
internal fun normalizeMtInput(text: String, enWords: Set<String>): String {
    // CJK texty tyhle transformace netransformují smysluplně - latinkové regexy je
    // sice nezasahem zmenit nemuzou, ale pro jistotu cestu zkracujeme.
    if (text.isEmpty()) return text
    // OCR přečte tenký tah obrysu bubliny jako '|' nalepený těsně na okraj textu
    // ('|烈焰妖狐') a podobně koncové lomítko z obrisku ('T还有她/') - do překladače
    // tyhle artefakty nepatří, GT se na nich zasekává nebo je kopíruje do výstupu.
    // Lomítko jen u CJK okraje: v latince je "AND/OR" legitimní token. Text zcela bez
    // písmen se nestrinhá - holá interpunkce není ošetřovaný obsah, jen projde dál.
    var result = text.trim('|').ifEmpty { text }
    val hasHan = result.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
    if (hasHan && result.any { it.isLetter() }) {
        // Obě hrany: zadní lomítko z obrisku (v57) i přední z levého obrysu bubliny
        // ('/若不是…' → '/Wenn die Stadt…' v překladu, yaoshenji str. 11). Uvnitř latinky
        // zůstává ("AND/OR"), scope je jen han kontext.
        result = result.trim('/')
    }
    // OCR čte tahy kresby jako zpětná lomítka uvnitř CJK textu ('到了过去 \\!不是梦') a GT
    // je kopíruje do překladu ('ZURÜCKGEKEHRT \! ES IST'). Zpětné lomítko v běžné CJK
    // sazbě neexistuje - na rozdíl od lomítka, které se v CJK interpunkci občas objeví.
    // Scope jen na han kontext: v latince může jít o cestu/regex v systémových mangach.
    if (hasHan) {
        result = result.replace("\\", "")
    }
    result = expandCjkMyriadNumerals(result)
    result = STRETCHED_LETTER.replace(result) { m -> m.groupValues[1] }
    // OCR číslicové záměny v letteringových tokenech: nula za O. Písmen musí být aspoň
    // tolik co číslic, jinak jde spíš o skutečný alfanumerický kód (T800, N7) - a token
    // musí začínat písmenem, takže ordina "10TH"/"2ND" a čistá čísla přežijí.
    result = ALNUM_UPPER_TOKEN.replace(result) { m ->
        val token = m.value
        val letters = token.count { it in 'A'..'Z' }
        val digits = token.count { it.isDigit() }
        if ('0' in token && letters >= digits) token.replace('0', 'O') else token
    }
    if (enWords.isNotEmpty()) {
        result = HYPHENATED_TOKEN.replace(result) { m ->
            val left = m.groupValues[1]
            val right = m.groupValues[2]
            val joined = left + right
            if (joined.lowercase() in enWords) joined else m.value
        }
    }
    return result
}


/**
 * Číslice následovaná jednotkou myriad soustavy (万/億/亿/千/百) - kotva na arabské
 * číslici těsně před jednotkou vylučuje slovní použití (万能 „všemocný", 千葉 „Čiba").
 */
private val MYRIAD_TERM = Regex("(\\d+(?:\\.\\d+)?)([万億亿千百])")

/** Hodnoty myriad jednotek - 万=1e4, 億/亿=1e8, 千=1e3, 百=1e2. */
private val MYRIAD_VALUES = mapOf('万' to 10_000L, '億' to 100_000_000L, '亿' to 100_000_000L, '千' to 1_000L, '百' to 100L)

/**
 * Deterministická expanze CJK myriad numeriků do arabských číslic PŘED MT voláním -
 * NENÍ to překlad, ale přepis téhož čísla do tvaru, který statistický MT zvládá
 * (validace v68, U3: „3804万円" GT zhalucinoval na nesouvisející „NAJETO 99.800 KM",
 * „120万" vyšlo jako „11,2 MILIONU" - desetiná chyba o řád; „右目が30万" číslo ztratilo).
 * GT/ML Kit myriad jednotky systematicky přepočítávají špatně nebo je ignorují,
 * zatímco holé arabské číslo přenesou věrně.
 *
 * Řetězené tvary se sčítají podle pravidel myriad soustavy: „3万5千" = 3×10000+5×1000
 * = 35000, „1億2000万" = 1×1e8+2000×1e4 = 120 000 000. Desetinná čísla se násobí přesně
 * („1.5万" = 15000). Transformace je bezeztrátová - význam se nemění nikdy, takže se
 * nevěší na slovník ani jazyk stránky. Kanji číslice (三百万) se neexpandují - jiný
 * grammar, v1 scope; holé „万" bez číslice (slovní kontext) se nezasáhne díky kotvě.
 *
 * Aplikuje se jen na MT vstup - LLM lanes myriad soustavu rozumí nativně a cache/
 * display/original se netýká (pairing je poziční, originalText zůstává původní).
 */
internal fun expandCjkMyriadNumerals(text: String): String {
    if (!text.any { it in MYRIAD_VALUES }) return text
    return expandMyriadChains(text)
}

/**
 * Řetězec myriad členů - číslice+jednotka opakované těsně za sebou („3万5千", „1億2000万").
 * Negativní lookahead za číslici: hovorový shorthand „12万5" (= 12万5千, tj. 125 000)
 * končí holou číslicí bez jednotky - naivní expanze samotného „12万" by z něj udělala
 * „1200005" (o řád vedle a ještě slepené). Radši neexpandovat vůbec (výstup není horší
 * než baseline, který myriad nezvládá také) - správná expanze shorthandu by vyžadovala
 * dovozovat vynechanou jednotku, což je gramatika, ne přepis.
 */
private val MYRIAD_CHAIN = Regex("(?:\\d+(?:\\.\\d+)?[万億亿千百])+(?!\\d)")

private fun expandMyriadChains(text: String): String =
    MYRIAD_CHAIN.replace(text) { chainMatch ->
        var sum = 0.0
        for (term in MYRIAD_TERM.findAll(chainMatch.value)) {
            val number = term.groupValues[1].toDoubleOrNull() ?: return@replace chainMatch.value
            val unit = MYRIAD_VALUES[term.groupValues[2].single()] ?: return@replace chainMatch.value
            sum += number * unit
        }
        // Desetinná myriad čísla jsou v praxi max 1-2 místa a jednotky jsou stovky+,
        // takže součet je vždy celé číslo; kdyby ne, zachovej rozumnou přesnost.
        if (sum == Math.floor(sum)) sum.toLong().toString() else sum.toString()
    }
