package com.haise.jiyu.util

import java.text.Normalizer

private class FoldedText(
    val folded: String,
    val origStart: IntArray,
    val origEnd: IntArray,
)

/**
 * Složí řetězec do malých písmen bez diakritiky a u každého znaku si zapamatuje
 * přesný UTF-16 rozsah v původním řetězci (zvládá NFC `é`, NFD `e\u0301` i surrogate páry).
 */
private fun foldWithOrigin(text: String): FoldedText {
    val sb = StringBuilder(text.length)
    val starts = ArrayList<Int>(text.length)
    val ends = ArrayList<Int>(text.length)
    var i = 0
    while (i < text.length) {
        val cp = Character.codePointAt(text, i)
        val baseStart = i
        i += Character.charCount(cp)
        // Přibal navazující kombinující diakritiku (NFD) ke stejnému původnímu rozsahu.
        while (i < text.length) {
            val nextCp = Character.codePointAt(text, i)
            if (Character.getType(nextCp) == Character.NON_SPACING_MARK.toInt()) {
                i += Character.charCount(nextCp)
            } else {
                break
            }
        }
        val clusterEnd = i
        val decomposed = Normalizer.normalize(text.substring(baseStart, clusterEnd), Normalizer.Form.NFD)
        for (ch in decomposed) {
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) continue
            sb.append(ch.lowercaseChar())
            starts.add(baseStart)
            ends.add(clusterEnd)
        }
    }
    return FoldedText(
        folded = sb.toString(),
        origStart = IntArray(starts.size) { starts[it] },
        origEnd = IntArray(ends.size) { ends[it] },
    )
}

/** Znormalizuje text pro prefixové porovnání (malá písmena bez diakritiky, nealfanumerika → jedna mezera). */
private fun normalizeForPrefix(text: String): String {
    val folded = foldWithOrigin(text).folded
    val sb = StringBuilder(folded.length)
    var lastWasSpace = true
    for (ch in folded) {
        if (ch.isLetterOrDigit()) {
            sb.append(ch)
            lastWasSpace = false
        } else if (!lastWasSpace) {
            sb.append(' ')
            lastWasSpace = true
        }
    }
    return sb.toString().trim()
}

private class PreparedPrefixQuery(
    val normalized: String,
    val words: List<String>,
)

private fun preparePrefixQuery(query: String): PreparedPrefixQuery? {
    val normalized = normalizeForPrefix(query)
    if (normalized.isEmpty()) return null
    return PreparedPrefixQuery(
        normalized = normalized,
        words = normalized.split(' ').filter { it.isNotEmpty() },
    )
}

private fun rankTitle(title: String, q: PreparedPrefixQuery): Int {
    val t = normalizeForPrefix(title)
    if (t.isEmpty()) return 4

    if (t.startsWith(q.normalized)) return 0

    val queryWords = q.words
    val titleWords = t.split(' ').filter { it.isNotEmpty() }

    if (queryWords.isNotEmpty() && queryWords.all { qw -> titleWords.any { tw -> tw.startsWith(qw) } }) {
        return 1
    }
    if (t.contains(q.normalized) || (queryWords.isNotEmpty() && t.startsWith(queryWords[0]))) {
        return 2
    }
    if (queryWords.isNotEmpty() && queryWords.all { qw -> t.contains(qw) }) {
        return 3
    }
    return 4
}

/**
 * Priorita řazení výsledků při živém vyhledávání (nižší číslo = výš v nabídce):
 *  - `0`: název ZAČÍNÁ celým zadaným dotazem (např. `"solo"` / `"solo lev"` → `"Solo Leveling"`)
 *  - `1`: všechna zadaná slova sedí na začátku slov v názvu (např. `"solo lev"` → `"The Solo Leveling"`)
 *  - `2`: název začíná prvním slovem dotazu nebo obsahuje celý dotaz uvnitř
 *  - `3`: název obsahuje všechna zadaná slova kdekoli v textu
 *  - `4`: ostatní výsledky (např. shoda přes alternativní název na serveru)
 */
fun searchPrefixRank(title: String, query: String): Int {
    val q = preparePrefixQuery(query) ?: return 0
    return rankTitle(title, q)
}

/**
 * Stabilně seřadí výsledky vyhledávání tak, aby tituly začínající na zadaný dotaz
 * vyskakovaly jako první, přičemž uvnitř každé úrovně zachová původní pořadí (popularitu).
 * Dotaz se normalizuje jen jednou a položky se rozdělí v jediném `O(N)` průchodu do 5 košů.
 */
fun <T> prioritizePrefixMatches(items: List<T>, query: String, titleOf: (T) -> String): List<T> {
    if (items.size <= 1) return items
    val prepared = preparePrefixQuery(query) ?: return items
    val buckets = Array(5) { ArrayList<T>() }
    for (item in items) {
        buckets[rankTitle(titleOf(item), prepared)].add(item)
    }
    val out = ArrayList<T>(items.size)
    for (bucket in buckets) {
        out.addAll(bucket)
    }
    return out
}

/**
 * Jednoprůchodové `O(N)` filtrování + prioritní řazení pro živé návrhy při psaní:
 * každý titul se normalizuje a oboduje nejvýše jednou (místo `filter` + `O(N log N)` `sortedBy`),
 * a jakmile se naplní nejvyšší koš `0` do [limit], průchod skončí okamžitě.
 */
fun <T> filterAndPrioritizePrefixMatches(
    items: List<T>,
    query: String,
    maxRank: Int = 2,
    limit: Int = Int.MAX_VALUE,
    titleOf: (T) -> String,
): List<T> {
    if (items.isEmpty() || limit <= 0) return emptyList()
    val prepared = preparePrefixQuery(query) ?: return emptyList()
    val clampedMax = maxRank.coerceIn(0, 4)
    val buckets = Array(clampedMax + 1) { ArrayList<T>() }
    for (item in items) {
        val rank = rankTitle(titleOf(item), prepared)
        if (rank <= clampedMax) {
            val bucket = buckets[rank]
            if (bucket.size < limit) {
                bucket.add(item)
                if (rank == 0 && bucket.size >= limit) {
                    return bucket
                }
            }
        }
    }
    val out = ArrayList<T>(minOf(limit, items.size))
    for (bucket in buckets) {
        for (item in bucket) {
            out.add(item)
            if (out.size >= limit) return out
        }
    }
    return out
}

/**
 * Vrátí sloučené, nepřekrývající se znakové rozsahy v původním [text], které odpovídají
 * dotazu [query] (celá fráze i jednotlivá napsaná slova, bez ohledu na velikost písmen
 * a diakritiku). Jednoznakové tokeny se zvýrazňují jen na začátku slov, aby při psaní
 * prvního písmene nezbarvily každý výskyt uprostřed slov.
 */
fun findSearchHighlightRanges(text: String, query: String): List<IntRange> {
    val trimmed = query.trim()
    if (text.isEmpty() || trimmed.isEmpty()) return emptyList()

    val target = foldWithOrigin(text)
    if (target.folded.isEmpty()) return emptyList()

    val foldedPhrase = foldWithOrigin(trimmed).folded.replace(Regex("\\s+"), " ").trim()
    if (foldedPhrase.isEmpty()) return emptyList()

    val rawRanges = mutableListOf<IntRange>()

    fun isWordStartAt(idx: Int): Boolean {
        if (idx == 0) return true
        val prev = target.folded[idx - 1]
        if (prev.isLetterOrDigit()) return false
        // Apostrof uprostřed slova (např. "Assassin's", "Hero’s") nezačíná nové slovo.
        if ((prev == '\'' || prev == '\u2019') && idx >= 2 && target.folded[idx - 2].isLetterOrDigit()) {
            return false
        }
        return true
    }

    fun addMatches(needle: String, wordStartOnly: Boolean) {
        if (needle.isEmpty()) return
        var start = 0
        while (start <= target.folded.length - needle.length) {
            val idx = target.folded.indexOf(needle, start)
            if (idx < 0) break
            if (!wordStartOnly || isWordStartAt(idx)) {
                val origStart = target.origStart[idx]
                val origEndExclusive = target.origEnd[idx + needle.length - 1]
                if (origEndExclusive > origStart) {
                    rawRanges.add(origStart until origEndExclusive)
                }
            }
            start = idx + 1
        }
    }

    // 1. Celá zadaná fráze (při 1 znaku jen na začátku slov).
    addMatches(foldedPhrase, wordStartOnly = foldedPhrase.length == 1)

    // 2. Jednotlivá slova z dotazu (při 1 znaku jen na začátku slov, aby např. "solo l"
    //    zvýraznilo "Solo" a počáteční "L", ne každé "l" uvnitř jiných slov).
    val tokens = foldedPhrase.split(' ').filter { it.isNotEmpty() }.distinct()
    if (tokens.size > 1) {
        for (token in tokens) {
            addMatches(token, wordStartOnly = token.length == 1)
        }
    }

    if (rawRanges.isEmpty()) return emptyList()

    // Sloučení překrývajících se a bezprostředně navazujících rozsahů.
    rawRanges.sortWith(compareBy<IntRange> { it.first }.thenBy { it.last })
    val merged = mutableListOf<IntRange>()
    var cur = rawRanges[0]
    for (i in 1 until rawRanges.size) {
        val next = rawRanges[i]
        if (next.first <= cur.last + 1) {
            cur = cur.first..maxOf(cur.last, next.last)
        } else {
            merged.add(cur)
            cur = next
        }
    }
    merged.add(cur)
    return merged
}
