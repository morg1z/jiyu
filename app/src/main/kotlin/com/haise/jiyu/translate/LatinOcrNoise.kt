package com.haise.jiyu.translate

/**
 * A2.4 - slovníková konzistence latin OCR jako observabilita (REPAIR_PLAN 2.4).
 *
 * Evidence z validace v68: "ANYTHING ABUT" (ABOUT), V/W záměny v řetězcích typu
 * LOWEC, shout OCR noise - GT pak překládá šum do šumu a v českém výstupu se to
 * ztratí mezi legitimními divnostmi strojového překladu. Slovníková konzistence
 * je levný signál, který umí tyhle případy *změřit*: kolik latin tokenů bloku
 * není slovníkové slovo.
 *
 * Záměrně ŽÁDNÝ autofix ani flagování celých bublin (spec) - skóre se jen loguje
 * (logcat tag OcrNoise, DEBUG buildy) a validační kolo 2 z něj umí vyčíst, jak
 * často latin OCR šum vůbec vzniká. Až bude repair lane s klíči, metrika se může
 * zvednout z logcatu do confidence penalty - proto je výstup datová třída, ne
 * jen logovací string.
 *
 * Meze metriky (vědomě akceptované, dokumentované ve spec):
 * - Jména vlastní (DENJI, POCHITA) slovníkem neprojdou a počítají se jako miss -
 *   bez kontextu je od šumu nerozlišíš. Metrika proto nikdy nesmí být hard gate.
 * - Záměny produkující skutečné slovo (ABOUT→ABUT) slovník nechytí - měří se jen
 *   "neexistující slovo" režim šumu, ne "špatné slovo" režim.
 */
object LatinOcrNoise {

    /** Tokeny kratší než tolik písmen se nehodnotí - interjekce/šum pod 3 znaky. */
    internal const val MIN_TOKEN_LETTERS = 3

    /**
     * Max tokenů v jednom bloku, které se vypíší do logu - dlouhý blok by jinak
     * zaplavil logcat desítkami kandidátů.
     */
    internal const val MAX_LOGGED_MISSES = 4

    data class NoiseScore(
        /** Hodnocených latin tokenů (3+ písmen). */
        val tokens: Int,
        /** Kolik z nich není slovníkové slovo ani po kolapsu protažení. */
        val missed: Int,
        /** Ukázka miss tokenů pro log (lower-case, max [MAX_LOGGED_MISSES]). */
        val missedSample: List<String>,
    ) {
        val missRatio: Float get() = if (tokens == 0) 0f else missed.toFloat() / tokens
    }

    /**
     * Skóruje slovníkovou konzistenci latin tokenů v OCR textu.
     *
     * Lookup konvence zrcadlí [VisionOcrEscalation.looksLikeScrambledLatin]:
     * slovník je lowercase (en_wordlist_full), versálkový lettering se normalizuje
     * lowercasenutím. Miss se počítá až když selže i kolaps protažených písmen
     * (COOOL→cool je legitimní letteringové protažení, ne šum) - stejná filozofie
     * jako collapseElongations v normalizeMtInput. Tokeny s číslicí uvnitř písmen
     * (AINT0HH) jsou podezřelé vždy - legitimní slova číslice uprostřed nemívají.
     */
    fun score(text: String, isKnownWord: (String) -> Boolean): NoiseScore {
        var tokens = 0
        var missed = 0
        val missedSample = mutableListOf<String>()
        for (raw in text.split(Regex("\\s+"))) {
            val letters = raw.filter { it.isLetter() }
            if (letters.length < MIN_TOKEN_LETTERS) continue
            // Latinka jen - CJK/hangul tokeny do latin slovníku nepatří vůbec
            // (jmenový filtr by je označil jako miss, což by metriku zahltillo).
            if (!letters.all { it.code < 0x250 }) continue
            tokens++
            val lookup = letters.lowercase()
            val hasDigitNoise = raw.any { it.isDigit() }
            val known = !hasDigitNoise &&
                (isKnownWord(lookup) || isKnownWord(collapseElongations(lookup)))
            if (!known) {
                missed++
                if (missedSample.size < MAX_LOGGED_MISSES) missedSample += lookup
            }
        }
        return NoiseScore(tokens, missed, missedSample)
    }

    /**
     * Zkolabuje běhy 3+ stejných písmen na dvojici - letteringové protažení
     * ("COOOL"→"cool", "AAAAH"→"aah"). Dvojice zůstávají (skutečná slova jako
     * "cool"/"hell" dvojité písmeno potřebují).
     */
    internal fun collapseElongations(token: String): String {
        val out = StringBuilder(token.length)
        var run = 0
        var prev = ' '
        for (ch in token) {
            if (ch == prev) {
                run++
                if (run <= 2) out.append(ch)
            } else {
                run = 1
                out.append(ch)
                prev = ch
            }
        }
        return out.toString()
    }
}
