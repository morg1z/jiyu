package com.haise.jiyu.translate

/**
 * Lint ČESKÉHO překladového výstupu - poslední obrana proti zkomoleninám, kterým
 * model při slibném OCR přesto vyrobí (audit Vagabondu: "ZATÍŽETE", "NEMYSL.",
 * "MUSELI", germanismus "UPS!").
 *
 * Princip opačný než u [cleanOcrLatinText]: tady se nic neopravuje, jen se
 * OZNAČÍ podezřelé tokeny - slova, která nejsou ve frekvenčním slovníku
 * (`assets/cs_common_words.txt`, ~250k nejčastějších tvarů z OpenSubtitles 2018)
 * a zároveň
 * nevypadají jako vlastní jméno/pojem. Flagovaný blok se v
 * [TranslateRepository] převezme jako `isUntranslated` a dostane repair retry
 * přes zbylé providery v [fillUntranslatedBlocks]; když ani retry nepomůže,
 * čtenář vidí originál místo zkomoleniny.
 *
 * @param original zdrojový text bubliny - slouží k poznání vlastních jmen:
 *   token překladu, který se (po normalizaci) liší od některého zdrojového
 *   tokenu o ≤2 editační kroky, se bere jako jméno/pojem (Takezō~Takezo,
 *   Frodo~Frodovi, Sakura~Sakuře) a nikdy se neflaguje.
 * @param englishWords anglický slovník (`en_common_words.txt`) - český výstup,
 *   který obsahuje anglické slovo, je verbatim únik ze zdroje ("SURVIVOR",
 *   "I CHCETE" z auditu) a flaguje se vždy, i když se slovu shoduje se zdrojem
 *   (u "SURVIVOR" by jmenový filtr podobnost s originálem viděl jako jméno a
 *   pustil by ho - proto je anglický hit vyhodnocený PŘED jmenovým filtrem).
 */
internal fun suspiciousCzechTokens(
    translated: String,
    original: String,
    dictionary: Set<String>,
    englishWords: Set<String> = emptySet(),
    czechCore: Set<String> = emptySet(),
): List<String> {
    if (dictionary.isEmpty()) return emptyList()
    val originalTokens = original.split(LETTER_SPLIT)
        .filter { it.count(Char::isLetter) >= MIN_LINT_TOKEN_LENGTH }
        .map { normalizeLintToken(it) }
        .filter { it.isNotEmpty() }
    // Jmenový escape edit-distance je pro CJK originály strukturálně mrtvý - zdrojové
    // tokeny jsou CJK znaky a transliterace (Tianze) se jim o ≤2 kroky nikdy nepřiblíží.
    // Přitom transliterace je pro cizí vlastní jména JEDINÁ korektní cesta a čeština je
    // pozná spolehlivě ortograficky: uprostřed věty se velké písmeno píše jen u vlastního
    // jména. Audit yaoshenji ch.2 str.9: "Jaké hory Tianze, sněhové pole Tianbei?" bylo
    // zabité lintem (2/6 tokenů = přesně práh) přestože jde o vzorový překlad.
    val cjkOriginal = VisionOcrEscalation.cjkRatio(original) >= 0.5f
    return translated.split(LETTER_SPLIT)
        .asSequence()
        .filter { it.count(Char::isLetter) >= MIN_LINT_TOKEN_LENGTH }
        .distinctBy { it.lowercase() }
        .filter { rawToken ->
            val token = rawToken.lowercase()
            // Anglický únik - nejdřív, aby ho jmenový filtr ani slovník nemohly
            // odpustit. Ocásek frekvenčního slovníku obsahuje i angličtinu z titulků
            // ("enemy", "line" sedí v cs_common_words.txt), takže "je ve slovníku"
            // nestačí - česká výjimka platí jen pro čisté jádro (top 50k tvarů).
            if (token in englishWords && token !in czechCore && token !in CZECH_RPG_LOANWORDS) return@filter true
            if (token in dictionary || token in CZECH_RPG_LOANWORDS) return@filter false
            val plain = normalizeLintToken(token)
            if (originalTokens.any { orig -> levenshteinAtMost(plain, orig, 2) }) return@filter false
            // Transliterace vlastního jména z CJK - viz komentář výš. Title-case je
            // přísný tvar (první velké, zbytek malé): all-caps zkomoleniny ("ZATÍŽETE")
            // ani zkomoleniny malými ("nemysl") únik nezachytí. Anglická slova
            // title-case ("Blood Moon") už je dávno chytil EN filtr nad tím.
            if (cjkOriginal && isTitleCaseTransliteration(rawToken)) return@filter false
            true
        }
        .map { it.lowercase() }
        .toList()
}

/**
 * Vypadá token jako transliterované vlastní jméno - první písmeno velké, zbylá písmena
 * malá (title-case)? All-caps tvary ("ZATÍŽETE") ani lowercase zkomoleniny sem nepatří.
 */
private fun isTitleCaseTransliteration(token: String): Boolean {
    val letters = token.filter { it.isLetter() }
    if (letters.length < MIN_LINT_TOKEN_LENGTH) return false
    return letters.first().isUpperCase() && letters.drop(1).all { it.isLowerCase() }
}

/**
 * Je překlad natolik podezřelý, že je lepší ukázat originál? Podezřelých tokenů
 * musí být ALESPOŇ TRETINA kontrolovaných slov - jedna vyjímaná podoba (vokativ,
 * který slovník nezná, neologismus) celý překlad neshodí, ale samotné
 * "ZATÍŽETE" (1 z 1) nebo "TO JSEM NEMYSL." (1 ze 2) ano.
 *
 * Pozn.: dřív tu bylo pravidlo "u bloku s <=5 kontrolovanými slovy stačí JEDNO
 * podezřelé" - ve spojení s neúplným slovníkem to ale flagovalo i správné
 * překlady (1 vzácný skloňovaný tvar ze 4-5 slov -> untranslated, viz audit
 * Vagabond ch.1, kde ~16 bublin skrývalo hotový český překlad). Všechny
 * zdokumentované zkomoleniny ("ZATÍŽETE", "NEMYSL.", "K ZBRAĎ", "DVAJKRÁT",
 * "HLUPAKI") jsou 1-3 tokenové a třtinové pravidlo je chytí i bez výjimky.
 */
internal fun isSuspiciousCzechOutput(
    translated: String,
    original: String,
    dictionary: Set<String>,
    englishWords: Set<String> = emptySet(),
    czechCore: Set<String> = emptySet(),
): Boolean {
    if (dictionary.isEmpty()) return false
    val checked = translated.split(LETTER_SPLIT).count { it.count(Char::isLetter) >= MIN_LINT_TOKEN_LENGTH }
    if (checked == 0) return false
    val flagged = suspiciousCzechTokens(translated, original, dictionary, englishWords, czechCore).size
    return flagged > 0 && flagged * 3 >= checked
}

/**
 * Lint se pouští i na třípísmenná slova - "zbraď" ("zbraně"), "lís" ("nás")
 * z auditu by se s délkou 4 nikdy nezkontrolovala. Krátké tokeny jako "už",
 * "asi", "mě" jsou ve frekvenčním slovníku, takže false-positive riziko zůstává
 * malé - a jmenový filtr je pořád aktivní.
 */
private const val MIN_LINT_TOKEN_LENGTH = 3

/** Common RPG/manga loanwords established in Czech fan & official translations. */
private val CZECH_RPG_LOANWORDS = setOf(
    "rank", "ranku", "ranky", "boss", "bosse", "quest", "questy", "buff", "debuff",
    "skill", "skilly", "dungeon", "dungeony", "mana", "many", "level", "levelu",
    "party", "loot", "raid", "tank", "healer", "mage", "npc",
)

private val LETTER_SPLIT = Regex("[^\\p{L}]+")

/** Normalizace pro porovnání s originálem - lowercase + bez diakritiky (sdílí tabulku s [isArtTextEcho]). */
private fun normalizeLintToken(token: String): String = buildString(token.length) {
    for (c in token) {
        // Nejdřív lowercase - STRIP_DIACRITICS je klíčovaná malými znaky.
        val lower = c.lowercaseChar()
        val plain = STRIP_DIACRITICS[lower] ?: lower
        if (plain.isLetterOrDigit()) append(plain)
    }
}
