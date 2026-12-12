package com.haise.jiyu.ui.updates

import com.haise.jiyu.data.db.UpdateItem

/**
 * Seskupení feedu aktualizací podle kalendářního dne (JIYU-107).
 *
 * Původně se grupy iterovaly v pořadí prvního výskytu ve vstupu - vstup ale řadí
 * `discoveredAt DESC` (kdy appka kapitolu OBJEVILA), zatímco klíč grupy je
 * `dateUpload` (kdy kapitola VYŠLA). Objevovací pořadí nemá s publikačním dnem
 * nic společného (pozdní scanlation staré kapitoly, fallback zdroj, obnova ze
 * zálohy), takže grupa "10. 5." klidně vyskočila před "12. 5." a feed působil
 * náhodně. Grupy se proto řadí chronologicky podle skutečného data a položky
 * uvnitř grupy podle `dateUpload` sestupně.
 *
 * Položky bez data (`dateUpload == 0`) zůstávají na konci pod číselnou skupinou
 * seřazené podle čísla kapitoly - stejně jako dřív.
 *
 * @param dayKey formátovač kalendářního dne (injectovaný pro testovatelnost,
 *   v produkci `SimpleDateFormat("d. M. yyyy")` nad `dateUpload`)
 * @return uspořádané páry (label, položky) - LinkedHashMap iterace podle vložení
 *   by pořadí znovu rozbila, proto explicitní seznam.
 */
fun groupUpdatesByDate(
    updates: List<UpdateItem>,
    noDateLabel: String,
    dayKey: (Long) -> String,
): List<Pair<String, List<UpdateItem>>> {
    val (dated, undated) = updates.partition { it.dateUpload > 0 }
    val datedGroups = dated
        .groupBy { dayKey(it.dateUpload) }
        .entries
        .sortedByDescending { entry -> entry.value.maxOf { it.dateUpload } }
        .map { (label, items) -> label to items.sortedByDescending { it.dateUpload } }
    val undatedGroups = if (undated.isEmpty()) emptyList()
    else listOf(noDateLabel to undated.sortedByDescending { it.chapterNumber })
    return datedGroups + undatedGroups
}
