package com.haise.jiyu.translate

/**
 * Sanitace českého MT výstupu: strip script-rezidua a kolaps repetencí.
 * Poslední vrstva postprocessingu vedle [CzechTypoCorrections] a
 * [CzechDiacriticsRestorer] - validace v68 (A1.6b).
 *
 * ## Script rezidua
 * GT občas nechá ve jinak českém výstupu nepřeložené CJK/kana/hangul fragmenty:
 * „なハデしち JAKÝ ÚHLEDNÝ…", „TOTO JE SMLOUVA だは" (M7b). Pro českého čtenáře
 * je CJK glyf v české větě vždy chyba (jména patří transliterovaná) - reziduum
 * se stripne, protože obsah věty je lepší než nic. Strip je bezpečný jen když
 * zbytek nese obsah (≥2 písmena) - jinak je blok čisté echo a patří verbatim-echo
 * detekci upstream, ne sem.
 *
 * ## Repetition collapse
 * MT degenerace produkuje adjacent exact opakování, které v přírozené češtině
 * nemá paralelu: „ZAMĚSTNANCE ZAMĚSTNANCE" (C8), „vychutnával…vychutnával" (N3).
 * Kolapsuje se JEN:
 *  - token ≥6 písmen opakovaný adjacenty (whitespace nebo výpustka) - krátká slova
 *    se neopakují nikdy: „no no", „ha ha ha" jsou legitimní interjekce;
 *  - ngram ≥2 slov opakovaný přesně adjacenty přes whitespace.
 * Vokativní/důrazové zdvojení krátkých slov zůstává netknuté. Dvojité zdvojení
 * dlouhého tokenu je v češtině prakticky vždy degenerace (důraz se v češtině
 * nese výpustkou/sazbou, ne kopií obsahového slova).
 *
 * Obě opravy jsou čisté funkce - pro text bez rezidua/repetice identita.
 */
internal object CzechOutputSanitizer {

    /** CJK unified ideographs + ext A, hiragana, katakana, hangul syllables + jamo. */
    private val CJK_RUN = Regex(
        "[一-鿿㐀-䶿぀-ゟ゠-ヿ가-힯㄰-ㅯ]+",
    )

    /**
     * Stripne CJK/hangul/kana rezidua z českého výstupu. Reziduum + okolní whitespace
     * kolabuje na jednu mezenu; když po stripu nezbydou aspoň 2 písmena, vrací se
     * původní text netknutý (blok je echo, ne reziduum - patří upstream detekci).
     */
    fun stripScriptResidue(text: String): String {
        if (text.isEmpty()) return text
        if (!CJK_RUN.containsMatchIn(text)) return text
        val stripped = text.replace(CJK_RUN, " ")
            .replace(Regex(" {2,}"), " ")
            // mezera před interpunkcí vzniklá stripem na konci věty („SMLOUVA だは" -> „SMLOUVA .")
            .replace(Regex(" ([.,!?…])"), "$1")
            .trim()
        val letters = stripped.count { it.isLetter() }
        return if (letters >= 2) stripped else text
    }

    /**
     * Dlouhý token (≥6 písmen) opakovaný adjacenty přes mezery nebo přilepenou výpustku
     * (např. MT degenerace „vychutnával…vychutnával“). Výpustka s mezerou („zázrak… zázrak“)
     * se záměrně nekolabuje, aby zůstala legitimní rétorická anadiplozis (audit OCR-17).
     * Zpětný odkaz \\1 je case-insensitive přes IGNORE_CASE; zachovává se první instance.
     * Iteruje se do fixpointu (běží max 5 průchodů), protože „X X X" regex chytá po dvojicích.
     */
    private val LONG_TOKEN_REPEAT = Regex(
        "(?<!\\p{L})(\\p{L}{6,})((?: +|…+))\\1(?!\\p{L})",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Ngram ≥2 slov (mezerou oddělených, bez interpunkce) opakovaný přesně adjacenty
     * jednou mezerou. Greedy capture + backtracking najde nejdelší opakování; striktnost
     * separatorů je záměrná - čím volnější, tím víc false positives (interjekce, výpustky).
     */
    private val NGRAM_REPEAT = Regex(
        "(?<!\\p{L})(\\p{L}+(?: +\\p{L}+)+) \\1(?!\\p{L})",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Kolabuje adjacent exact repetice podle pravidel v hlavičce objektu. Porovnání je
     * case-insensitive, zachovává se první instance (její casing je v ALL-CAPS sazbě
     * reprezentativní). Čistá funkce.
     */
    fun collapseRepetitions(text: String): String {
        if (text.length < 8) return text
        var result = text
        // ngramy první - jejich kolaps může odstranit i jednotlivé tokenové dvojice,
        // ale ne naopak; nejdelsi struktura se resi pred castmi.
        var pass = 0
        while (pass < 5) {
            val collapsed = NGRAM_REPEAT.replace(result) { m -> m.groupValues[1] }
            if (collapsed == result) break
            result = collapsed
            pass++
        }
        pass = 0
        while (pass < 5) {
            val collapsed = LONG_TOKEN_REPEAT.replace(result) { m -> m.groupValues[1] }
            if (collapsed == result) break
            result = collapsed
            pass++
        }
        return result
    }
}
