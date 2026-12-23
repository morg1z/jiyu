package com.haise.jiyu.util

/**
 * Sjednocené rozpoznání typu obsahu (MANGA/MANHWA/MANHUA/NOVEL) z textového popisku webu -
 * stejná `when` větev byla nezávisle zkopírovaná do ~20 zdrojových tříd (audit nalez
 * "normalizeContentType duplikovaná napříč zdroji"). `default` řeší, že různé weby mají různý
 * převažující typ obsahu, takže když text nesedí na žádnou známou hodnotu, mají se chovat jinak
 * (web zaměřený na manhwa má chybějící/neznámý typ raději brát jako "MANHWA" než "MANGA").
 *
 * Zdroje s odlišnou logikou (ne jen jiným defaultem) - MadaraSource/ManhwaBuddySource/
 * ToongodSource (nullable návratová hodnota, `else -> null` má jiný význam pro volajícího) a
 * ValirScansSource (širší množina NOVEL synonym) - si nechávají vlastní implementaci.
 */
fun normalizeContentType(text: String?, default: String = "MANGA"): String = when (text?.trim()?.lowercase()) {
    "manga" -> "MANGA"
    "manhwa" -> "MANHWA"
    "manhua" -> "MANHUA"
    "novel", "light novel" -> "NOVEL"
    else -> default
}

/**
 * Primární (první) složka multi-tag typu obsahu: "MANGA|NOVEL" -> "MANGA".
 * Prostý typ projde beze změny. Pravidlo multi-tagu: primární typ řídí CHOVÁNÍ
 * (co se nastampuje na tituly v katalogu/detailu jako výchozí, behaviorální větve
 * scraperu jako Madara novel-text extrakce), dodatečné složky za "|" přidávají
 * jen discovery viditelnost (browse filtr, novel/comic feedy, cross-source sweepy).
 */
fun primaryContentType(type: String): String = type.substringBefore('|')

/**
 * True, když typ obsahuje danou složku - u prostého typu ("NOVEL") jde o obyčejné
 * porovnání, u multi-tagu ("MANGA|NOVEL") o členství v množině složek.
 * Porovnání je case-insensitive a tolerantní k mezerám kolem "|".
 */
fun contentTypeIncludes(type: String, token: String): Boolean =
    type.split('|').any { it.trim().equals(token, ignoreCase = true) }
