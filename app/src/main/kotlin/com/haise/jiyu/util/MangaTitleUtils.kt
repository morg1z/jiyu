package com.haise.jiyu.util

import com.haise.jiyu.source.SManga

/**
 * Normalizuje název mangy pro porovnávání napříč zdroji (case, diakritika, interpunkce).
 * Používá se pro detekci duplicit - stejná manga na dvou různých zdrojích.
 *
 * NFKD dekompozice + odstranění combining diacritics (`\p{Mn}`) sjednotí přepisy jako
 * "café"/"cafe" - bez tohohle i drobný rozdíl v diakritice znamenal falešnou neshodu.
 * Povolený znakový rozsah kromě Latin/Cyrillic zahrnuje i Hiraganu/Katakanu, CJK Unified
 * Ideographs a Hangul - dřív se tyhle znaky mazaly úplně, takže titul evidovaný jinde jen
 * v původním písmu (bez romanizace) se nikdy nespároval (nahlášený bug).
 */
fun normalizeMangaTitle(title: String): String {
    // Jen U+0300-U+036F ("Combining Diacritical Marks", tj. latinske/cyrilicke prizvuky) -
    // NFKD dekompozice totiz stejnym mechanismem rozklada i japonske znely/polozvucne
    // katakana/hiragana znaky (dakuten/handakuten, U+3099/U+309A) na zakladni znak +
    // kombinujici znamenko. Siroke \p{Mn} by tak omylem "opravilo" napr. "ベ" (be) na
    // "ヘ" (he) - jiny zvuk, ne kosmeticky detail. NFC na konci zpetne slozi vse, co
    // nebylo v cilenem rozsahu (japonske znely znaky), zpet do puvodni jednoznakove podoby.
    val withoutDiacritics = java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFKD)
        .replace(Regex("[\\u0300-\\u036F]+"), "")
    val recomposed = java.text.Normalizer.normalize(withoutDiacritics, java.text.Normalizer.Form.NFC)
    return recomposed.lowercase()
        .replace(Regex("[^a-z0-9\\u00C0-\\u024F\\u0400-\\u04FF\\u3040-\\u30FF\\u4E00-\\u9FFF\\uAC00-\\uD7A3 ]"), "")
        .replace(Regex("\\s+"), " ")
        .trim()
}

/**
 * Slabý "podobný název" filtr pro agregované hledání - některé zdroje dotaz
 * ignorují a místo výsledků vrátí svůj popular listing ("symbie" -> IDW Sonic).
 * Název projde, když obsahuje celý normalizovaný dotaz, je název podřetězec
 * dotazu ("absolute batman issue 1" vs "absolute batman"), nebo trefí aspoň
 * polovinu smysluplných tokenů dotazu (>=3 znaky) - u dotazu s jedním tokenem
 * stačí jeho jediný hit (dřív stačil JEDINÝ hit i u vícetokenového dotazu, takže
 * "solo leveling ragnarok" prošlo i přes "Ragnarok Online" - audit AGG-1).
 * Dotaz ze samých krátkých slov nefiltruje.
 */
fun titleMatchesQuery(title: String, query: String): Boolean {
    val qt = normalizeMangaTitle(query)
    if (qt.isBlank()) return true
    val tt = normalizeMangaTitle(title)
    if (tt.isBlank()) return false
    if (tt.contains(qt) || (tt.length >= MIN_QUERY_TOKEN_LEN && qt.contains(tt))) return true
    val tokens = qt.split(' ').filter { it.length >= MIN_QUERY_TOKEN_LEN }.distinct()
    if (tokens.isEmpty()) return true
    val matched = tokens.count { tt.contains(it) }
    return matched * 2 >= tokens.size
}

private const val MIN_QUERY_TOKEN_LEN = 3

private val EXPLICIT_ADULT_TITLE_MARKER_REGEX = Regex(
    "(?i)(?:^|\\s)[\\[(]\\s*(?:18\\+|18|r-?18|nsfw|adult|hentai)\\s*[\\])]",
)

private val EXPLICIT_ADULT_GENRES = setOf(
    "adult", "hentai", "erotica", "smut", "pornographic", "nsfw", "18+", "r-18", "r18",
)

/**
 * Returns true if a catalog entry carries an explicit bracketed 18+/adult marker in its title
 * (e.g. "[18]", "(18+)", "[R-18]") or an explicit adult genre tag.
 * Plain numbers like "18 Years Old" or "Chapter 18" never match.
 */
fun isExplicitAdultEntry(manga: SManga): Boolean {
    if (EXPLICIT_ADULT_TITLE_MARKER_REGEX.containsMatchIn(manga.title)) return true
    return manga.genres.any { it.trim().lowercase() in EXPLICIT_ADULT_GENRES }
}

private val TRAILING_MEDIA_FORMAT_SUFFIX_REGEX = Regex(
    "(?i)\\s*[\\[(]\\s*(?:web\\s*novel|webnovel|wn|light\\s*novel|ln|novel|complete|completed|ongoing|raw|official|manga|manhwa|manhua|comics?|18\\+|18|r-?18)\\s*[\\])]\\s*$",
)

/**
 * Strips trailing parenthesized/bracketed media-format qualifiers such as "(Web Novel)",
 * "[LN]", "(Completed)", "(18)" while keeping release years like "(2016)" intact.
 * Returns the trimmed original title if stripping would leave an empty string.
 */
fun stripMediaFormatSuffixes(title: String): String {
    val trimmed = title.trim()
    var current = trimmed
    while (true) {
        val next = current.replace(TRAILING_MEDIA_FORMAT_SUFFIX_REGEX, "").trim()
        if (next == current) break
        if (next.isBlank()) return trimmed
        current = next
    }
    return current
}
