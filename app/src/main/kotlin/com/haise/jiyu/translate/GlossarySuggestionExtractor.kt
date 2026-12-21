package com.haise.jiyu.translate

/**
 * Extrakce kandidátů do glosáře z OCR zdrojového textu - lane-independent doplněk k auto-učení
 * přes `new_terms` v LLM odpovědích.
 *
 * ## Proč to existuje
 * Auto-učení glosáře (new_terms) funguje jen když překlad reálně projde LLM lanemi A model se
 * zavděčí pojmy vrátit. Keyless uživatel po vyčerpání kvót padá do GT/ML Kit lanes, kde se
 * neextrahuje nic - a právě tam glosář chybí nejvíc, protože MT lanes pojma zkomolí (POPOCHITA,
 * DEDENJI). Tahle extrakce je deterministická, běží nad OCR zdrojovým textem bez ohledu na lane
 * a produkuje NÁVRHY uživateli (NE automatika - glosář je závazný v promptu a MT substituci,
 * takže cizí ruce do něj nepatří bez odsouhlasení).
 *
 * ## Heuristika (v1, latin-only)
 * Manga lettering bývá celý KAPITÁLKAMI, takže kapitalizace sama o sobě není signál - jediné
 * použitelné signály jsou FREKVENCE a NESLOVNÍKOVOST. Kandidát = token délky 3-20, jen písmena,
 * není v anglickém slovníku (76k tvarů) ani v blocklistu slangu/interjekcí, neobsahuje
 * opakované rány (AAAH), a v kapitole se objeví aspoň 2x. CJK-dominantní bloky se přeskakují
 * celé - detekce vlastních jmen v CJK textu je jiný problém (žádná kapitalizace, žádné mezery).
 *
 * Známé meze (vědomé v1 kompromise):
 * - Pouze unigramy - "LIGHT BEARER" jako dvojice slovníkových slov se nechytí (bigramový
 *   signál je příliš slabý vůči šumu; follow-up).
 * - Jména, která jsou běžná slova (CSM "Power"), slovníkový filtr odfiltruje - nepomáhá se
 *   ani později, dokumentovaná ztráta.
 * - Občas projde slovníkově neznámé fantasy slovo nebo slang - cena false positive je jedno
 *   trvale zamítnutí uživatelem, návrhy se negenerují znovu.
 */

/** Jeden kandidát: zobrazovaná podoba (nejčastější surface forma) + počet výskytů v kapitole. */
data class GlossaryCandidate(val displayForm: String, val occurrences: Int)

private val LATIN_TOKEN = Regex("[A-Za-z]+")
private val CJK_CHAR = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]")

const val MIN_TOKEN_LENGTH = 3
const val MAX_TOKEN_LENGTH = 20

/** Minimální počet výskytů v rámci jedné kapitoly, aby token vůbec vstoupil do DB akumulace. */
const val MIN_CHAPTER_OCCURRENCES = 2

/**
 * Práh pro surfacing návrhu v UI - akumulovaný počet výskytů napříč zpracováními.
 * Per-chapter filter (≥2) už odfazu jednorázový OCR šum, takže nízký práh stačí.
 */
const val MIN_SURFACE_OCCURRENCES = 3

/**
 * Slang/interjekce, co v běžném slovníku nejsou (nebo jsou gramaticky sporné), ale v komiksovém
 * dialogu se opakují pořád a nejsou to jména. Doplňuje slovník, nenahrazuje ho - slovníková
 * slova se filtrují přednostně wordlistem.
 */
private val SLANG_BLOCKLIST = setOf(
    "gonna", "wanna", "gotta", "dunno", "ain", "yeah", "nah", "yep", "nope", "huh",
    "hmm", "hm", "ugh", "ahh", "ohh", "ehh", "heh", "haha", "hahaha", "hehe", "huhu",
    "aaah", "aah", "ooh", "whoa", "woah", "hah", "bah", "pfft", "tch", "hmpf", "hmph",
    "ya", "yer", "em", "ere", "bout", "cos", "cuz", "coz", "gimme", "lemme", "wanna",
    "outta", "kinda", "sorta", "lotta", "ain", "tis", "twas", "yer", "yall", "y'all",
)

/**
 * Sbalí opakované rány písmen ("AAAH"->"AH", "HMMM"->"HM") - OCR šum i dramatické protažení
 * poznáváme podle toho, že po kolapsu zbývá moc krátký zbytek, nebo že token je skoro celý
 * jeden ran.
 */
private fun isRepetitiveNoise(token: String): Boolean {
    val collapsed = StringBuilder()
    var last = ' '
    for (c in token) {
        if (c != last) {
            collapsed.append(c)
            last = c
        }
    }
    if (collapsed.length <= 2) return true
    // Jeden dominantní znak tvoří přes polovinu tokenu ("OOOOH", "HHHHHAAA") - ranová dramatizace,
    // ne jméno. (Pochita/Denji nemají žádný znak přes půlku.)
    val dominant = token.groupingBy { it }.eachCount().maxOf { it.value }
    return dominant * 2 > token.length && collapsed.length <= 4
}

/**
 * Je blok natolik CJK, že latin tokeny v něm jsou spíš OCR šum/watermark než anglický text?
 * (čínská manhua s občasným latin fragmentem - latin detekce by tam tahala watermarky.)
 */
private fun isCjkDominated(text: String): Boolean {
    var letters = 0
    var cjk = 0
    for (c in text) {
        if (c.isLetter()) {
            letters++
            if (CJK_CHAR.matches(c.toString())) cjk++
        }
    }
    return letters > 0 && cjk * 3 > letters
}

/**
 * Vytáhne kandidáty z OCR zdrojových textů jedné kapitoly.
 *
 * @param texts originální (nepřeložené) texty bublin všech stran kapitoly.
 * @param enWordlist lowercase anglický slovník (76k tvarů) - může být prázdný, pak se slovníkový
 *   filtr přeskočí (lepší víc šumu než nic; asset ale v praxi vždy je).
 * @param existingGlossarySources lowercase zdrojové termíny už v glosáři (včetně seedů) -
 *   navrhovat, co už je zavedené, je zbytečné.
 */
fun extractGlossaryCandidates(
    texts: List<String>,
    enWordlist: Set<String>,
    existingGlossarySources: Set<String>,
): List<GlossaryCandidate> {
    // lowercase klíč -> (počet, mapa surface forem -> jejich počty)
    val counts = mutableMapOf<String, Int>()
    val surfaceForms = mutableMapOf<String, MutableMap<String, Int>>()

    for (text in texts) {
        if (isCjkDominated(text)) continue
        for (match in LATIN_TOKEN.findAll(text)) {
            val token = match.value
            if (token.length < MIN_TOKEN_LENGTH || token.length > MAX_TOKEN_LENGTH) continue
            val lower = token.lowercase()
            if (lower in existingGlossarySources) continue
            if (lower in SLANG_BLOCKLIST) continue
            if (enWordlist.isNotEmpty() && lower in enWordlist) continue
            if (isRepetitiveNoise(token)) continue
            counts[lower] = (counts[lower] ?: 0) + 1
            val forms = surfaceForms.getOrPut(lower) { mutableMapOf() }
            forms[token] = (forms[token] ?: 0) + 1
        }
    }

    return counts.entries
        .filter { it.value >= MIN_CHAPTER_OCCURRENCES }
        .map { (lower, count) ->
            // Nejčastější surface forma; při shodě ta abecedně první (determinismus).
            val display = surfaceForms[lower]!!.entries.maxWithOrNull(
                compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key },
            )!!.key
            GlossaryCandidate(display, count)
        }
        .sortedByDescending { it.occurrences }
}
