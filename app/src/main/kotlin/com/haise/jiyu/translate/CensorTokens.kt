package com.haise.jiyu.translate

/**
 * Detekce cenzurovaných tokenů zdrojového textu ("B****", "S***", "F**K", "****")
 * pro ochranu placeholder substitucí v MT lanes.
 *
 * ## Proč existuje
 * Cenzura je vytištěná přímo v originále (rozhodnutí nakladatele - appka ji věrně
 * zachovává, žádné "odcenzurování"), ale hvězdičkový token rozloží keyless MT
 * překlad celé věty. Produkční evidence (validace v68, manhwa str.16):
 *
 *   "THAT SLIMY SON OF A B****"  →  GT: "TEN ŠTÍHLÝ SYN"
 *
 * - GT se na hvězdičkovém tokenu zasekne a zbytek věty zahodí. Hvězdičky samotné
 *   přitom překládat nepotřebujeme - ideální výstup je intaktní věta se zachovanou
 *   hvězdičkovou formou ("TEN ŠTÍHLÝ SYN B****").
 *
 * ## Mechanika
 * Žádný vlastní restore: tokeny se ve stejné podobě, v jaké se extrahují, sloučí
 * do glosářové mapy jako identity záznamy ("B****" -> "B****") a projdou celou
 * infrastrukturou [MtGlossaryPlaceholders] - substituce nahradí token neprůhledným
 * placeholdem, který MT nemá co rozbít, a restore po překladu vrátí hvězdičkovou
 * formu zpět. Identity target znamená, že případné case-mutace tokenu jsou
 * bez významu - restore vždy vrátí přesně tu formu, co byla ve zdroji.
 *
 * ## Co je a není cenzurovaný token
 * Token = maximalní běh latinkových písmen a hvězdiček, obsahující aspoň 2 hvězdičky.
 * Filtry proti falešným zásahům:
 *  - jediná hvězdička nestačí - ta má legitimní použití (footnote markery v novelách,
 *    násobení "2*3", emphasis *SLOWLY* v komiksech), zatímco dvojice hvězdiček v běžném
 *    textu prakticky neexistuje mimo cenzuru.
 *  - markdown emphasis "**bold**" se ZAHODÍ: token začínající i končící hvězdičkou
 *    a obsahující písmena je obalený normální text, ne cenzura - jeho písmena potřebují
 *    překlad a substituce by celý obalený obsah ukradla. Čisté hvězdičky ("****") bez
 *    písmen se ale placeholderují - v cenzuře běžná forma a žádný obsah nekradou.
 *
 * Extrakce na maximalních bězích znamená, že tokeny se nikdy nepřekrývají -
 * length-descending substituce v [MtGlossaryPlaceholders.prepare] si s případnými
 * podslovy ("****" uvnitř "B****") poradí sama.
 */
internal object CensorTokens {

    private val CANDIDATE = Regex("[A-Za-z*]+")

    /**
     * Všechny distinktní cenzurované tokeny textu v pořadí prvního výskytu.
     */
    fun extract(text: String): List<String> {
        val seen = linkedSetOf<String>()
        for (match in CANDIDATE.findAll(text)) {
            val token = match.value
            if (isCensoredToken(token)) seen += token
        }
        return seen.toList()
    }

    /** Sjednocení extrakce napříč sadou textů (jedna stránka/dávka). */
    fun extractAll(texts: List<String>): List<String> {
        val seen = linkedSetOf<String>()
        for (text in texts) seen += extract(text)
        return seen.toList()
    }

    internal fun isCensoredToken(token: String): Boolean {
        if (token.count { it == '*' } < 2) return false
        val hasLetters = token.any { it.isLetter() }
        // Markdown emphasis "**bold**": hvězdičkově obalené slovo potřebuje překlad.
        // Čisté hvězdičky ("****") žádná písmena nemají - nic se neukradne.
        if (hasLetters && token.first() == '*' && token.last() == '*') return false
        return true
    }
}
