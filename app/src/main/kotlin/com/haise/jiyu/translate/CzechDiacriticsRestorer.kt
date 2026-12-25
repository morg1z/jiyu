package com.haise.jiyu.translate

/**
 * Detekce a oprava celovětní ztráty diakritiky v českém MT výstupu - poslední
 * vrstva postprocessingu před lintem, vedle [CzechTypoCorrections].
 *
 * ## Proč existuje
 * GT občas vrátí překlad systematicky bez české diakritiky (validace v68, comics
 * str.46: „PRACE" za „PRÁCE", „ZAMESTNANCE" za „ZAMĚSTNANCE"). Slovníkový lint
 * [suspiciousCzechTokens] je proti tomu slepý, protože frekvenční slovník
 * `cs_common_words.txt` pochází z OpenSubtitles korpusu, kde je internetová
 * čeština bez diakritiky hojně zastoupená - stripnuté tvary („prace") jsou v něm
 * samy o sobě „platná slova" a lint žádný token neflaguje. Zkomolený výstup
 * projde do čtečky.
 *
 * ## Proč restorer a ne lint/retry
 * Strip je deterministické chování modelu - repair retry by stejný výstup vyrobil
 * znovu za cenu kvóty (stejná lekce jako DŘÍŽET, viz [CzechTypoCorrections]).
 * Restaurace je navíc bezpečnější než zahození: čeština bez diakritiky ztrácí
 * informaci, ale unikátní reverse-mapování ho vrací zpět beze zbytku.
 *
 * ## Mechanika
 * 1. GATE [needsRestoration]: text je „stripped" když má ≥15 písmen, NULOVOU
 *    diakritiku a ≥2 tokeny s unikátní restaurací. Požadavek dvou restaurovatelných
 *    tokenů je silná bariéra false-positive: náhodný ASCII text (cizí jména, anglické
 *    věty, zkratky) do českého unikátního indexu dvakrát netrefí. Krátké repliky
 *    („JO", „NE", „HM") délková brána vyloučí - diakritiku nemají legitimně.
 * 2. RESTORE [restore]: token má restauraci jen když jeho stripped forma mapuje
 *    v reverse indexu na PRÁVĚ JEDNO české slovo. Ambiguální klíče (jeste→ještě/jestě,
 *    porad→pořád/pořad/poraď) se nikdy nerestauují - zůstane čitelný stripped tvar,
 *    což je přísně lepší než hádanka měnící význam.
 * 3. Reverse index se staví z `cs_core_words.txt` (top 50k, „čistá hlava"), NE
 *    z common: ocásek frekvenčního slovníku obsahuje korpusový šum, který by se
 *    sám stal cílem restaurace. Kandidáti s nečeskými akcenty (ù/à/è - grave čeština
 *    nezná) se při stavbě indexu filtrují, takže nevytvářejí falešnou ambiguitu.
 *
 * 4. Klíč, který je sám slovem ve slovníku, se restauruje jen když je diakritický tvar
 *    aspoň [MIN_RANK_RATIO]× výš v pořadí četnosti. Bez toho se nejběžnější slova bez
 *    diakritiky přepisovala na korpusový šum: „je"→„jé", „moc"→„moč", „za"→„ža",
 *    „co"→„čo" (audit OCR-10: 311 poškozených slov z 2 337, 57 % vět). Pouhé „klíč je ve
 *    slovníku → přeskočit" by zase zahodilo „neni"→„není", protože slovník sám obsahuje
 *    internetové tvary bez diakritiky.
 *
 * ## Dokumentované meze
 * - Slovo se dvěma blízko četnými tvary (dat/dát, akci/akcí, hotova/hotová) zůstává bez
 *   diakritiky. Čitelný stripped tvar je lepší než jiné slovo.
 * - Poloviční/míchaný strip (část věty s diakritikou) branou neprojde - cíleně:
 *   evidovaný produkční jev je systematický strip celého výstupu.
 * - Restaurace nevytváří skloňování ani kontext - jen vrací jednoznačné tvary.
 */
internal object CzechDiacriticsRestorer {

    /** Minimální počet písmen v textu pro gate - krátké repliky diakritiku legitimně nemají. */
    private const val MIN_LETTERS = 15

    /** Kolik tokenů s unikátní restaurací gate vyžaduje - bariéra false-positive. */
    private const val MIN_RESTORABLE_TOKENS = 2

    /**
     * O kolik musí být diakritický tvar četnější než stejně psané ASCII slovo ze slovníku.
     * Změřeno na 664 českých větách appky (strip → restore): 50 poškodí 12 slov z ~2 300,
     * stejně jako úplné vynechání takových klíčů, ale zachová „neni"→„není"; nižší poměry
     * přidávají záměny ze→že a dat→dát.
     */
    private const val MIN_RANK_RATIO = 50

    /** České písmena s diakritikou - jejich úplná absence v dlouhém textu je signál stripu. */
    private val CZECH_DIACRITIC_CHARS = "áéíóúůěščřžýďťňÁÉÍÓÚŮĚŠČŘŽÝĎŤŇ".toSet()

    /**
     * Písmena povolená v restauračních kandidátech. Česká ortografie zná jen háčkové
     * a čárkové tvary výše - cokoli jiného (ù/à/è/ô...) je korpusový šum frekvenčního
     * slovníku, který by jinak vytvářel falešnou ambiguitu nebo se sám stal cílem.
     */
    private val CZECH_LETTERS: Set<Char> =
        ('a'..'z').toSet() + CZECH_DIACRITIC_CHARS.map { it.lowercaseChar() }

    private val TOKEN_SPLIT = Regex("[^\\p{L}]+")

    // Cache je klíčovaná identitou slovníku: produkce předává vždy stejnou instanci
    // (csCoreWordlist singleton v TranslateRepository), takže se index staví jednou.
    // Bez klíčování by první zavolání navždy určilo index pro všechny - testy nad
    // mini-slovníky by si navzájem přepisovaly stav (a API by předstíralo parametr,
    // který ignoruje).
    @Volatile
    private var reverseIndex: Pair<Set<String>, Map<String, String>>? = null

    /**
     * Staví reverse index stripped→unikátní český tvar z core slovníku. Voláno s již
     * načteným slovníkem (sdíleným s lintem) - žádné vlastní I/O. Čistá funkce
     * kvůli testovatelnosti.
     *
     * Spoléhá na to, že [czechCore] iteruje od nejčetnějšího slova (`cs_core_words.txt` je
     * takto seřazený a `toSet()` pořadí zachovává) - viz [MIN_RANK_RATIO].
     */
    internal fun buildReverseIndex(czechCore: Set<String>): Map<String, String> {
        val candidates = HashMap<String, MutableSet<String>>()
        val ranks = HashMap<String, Int>(czechCore.size * 2)
        for (word in czechCore) {
            val lower = word.lowercase()
            ranks.putIfAbsent(lower, ranks.size + 1)
            if (lower.any { it.isLetter() && it.lowercaseChar() !in CZECH_LETTERS }) continue
            val stripped = stripDiacritics(lower)
            if (stripped == lower) continue // slovo nemá diakritiku - není co restaurovat
            candidates.getOrPut(stripped) { mutableSetOf() }.add(lower)
        }
        // Jen unikátní klíče - ambiguální by restaurování měnilo význam hádankou.
        return candidates.filterValues { it.size == 1 }.mapValues { it.value.single() }
            .filter { (stripped, restored) ->
                val asciiRank = ranks[stripped] ?: return@filter true
                ranks.getValue(restored).toLong() * MIN_RANK_RATIO <= asciiRank
            }
    }

    /** ASCII strip diakritiky: NFKD rozklad + zahození combining marks (\\p{Mn}). */
    private val COMBINING_MARKS = Regex("\\p{Mn}+")

    internal fun stripDiacritics(text: String): String {
        val normalized = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKD)
        return COMBINING_MARKS.replace(normalized, "")
    }

    private fun index(czechCore: Set<String>): Map<String, String> {
        reverseIndex?.let { if (it.first === czechCore) return it.second }
        synchronized(this) {
            reverseIndex?.let { if (it.first === czechCore) return it.second }
            val built = buildReverseIndex(czechCore)
            reverseIndex = czechCore to built
            return built
        }
    }

    /**
     * Gate: je text systematicky stripnutý český výstup? viz mechaniku výše.
     * Potřebuje core slovník kvůli restaurovatelnosti (silná false-positive bariéra).
     */
    fun needsRestoration(text: String, czechCore: Set<String>): Boolean {
        val letters = text.filter { it.isLetter() }
        if (letters.length < MIN_LETTERS) return false
        if (letters.any { it in CZECH_DIACRITIC_CHARS }) return false
        val idx = index(czechCore)
        if (idx.isEmpty()) return false
        val restorable = text.split(TOKEN_SPLIT)
            .filter { it.isNotEmpty() }
            .map { it.lowercase() }
            .distinct()
            .count { it in idx }
        return restorable >= MIN_RESTORABLE_TOKENS
    }

    /**
     * Restauruje diakritiku v gated textu. Volat jen když [needsRestoration] vrací true -
     * samotná funkce gate nekontroluje (je čistá a testovatelná per-token).
     * Casing se zrcadlí ze zdrojového tokenu (DRŽET/Držet/držet), tokeny bez unikátní
     * restaurace zůstávají netknuté.
     */
    fun restore(text: String, czechCore: Set<String>): String {
        if (text.isEmpty()) return text
        val idx = index(czechCore)
        if (idx.isEmpty()) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i].isLetter()) {
                var j = i + 1
                while (j < text.length && text[j].isLetter()) j++
                val token = text.substring(i, j)
                val replacement = idx[token.lowercase()]
                out.append(if (replacement != null) mirrorCase(token, replacement) else token)
                i = j
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    /** Zrcadlení casingu - stejná pravidla jako [CzechTypoCorrections]. */
    private fun mirrorCase(original: String, replacement: String): String {
        val letters = original.filter { it.isLetter() }
        return when {
            letters.isNotEmpty() && letters.all { it.isUpperCase() } -> replacement.uppercase()
            original.firstOrNull()?.isUpperCase() == true &&
                original.drop(1).all { !it.isLetter() || it.isLowerCase() } ->
                replacement.replaceFirstChar { it.uppercase() }
            else -> replacement
        }
    }
}
