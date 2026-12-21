package com.haise.jiyu.ui.library

import com.haise.jiyu.data.db.entity.MangaEntity

/**
 * Slučování edic kanonických grup v knihovním gridu (JIYU-35).
 *
 * Počet titulů v knihovně (`observeLibraryCount`) počítá kanonická díla — grid by bez
 * sloučení ukazoval víc dlaždic, než hlásí počítadlo. Reprezentant skupiny je edice,
 * kterou uživatel skutečně čte:
 *  1. edice s nejnovějším `lastReadAt` (> 0) — aktivní čtecí edice,
 *  2. jinak nejdřív přidaná edice — "prvotní" titul, který uživatel zanesl do knihovny.
 *
 * Dedup se aplikuje AŽ po filtrech (typ/status/hledání) — hledání názvu kterékoli edice
 * tak vytáhne celou skupinu, i když je reprezentantem jiná edice. Badge nepřečtených
 * a status filtr se vztahují k reprezentantovi (dokumentované zjednodušení: skutečný
 * logický počet nepřečtených napříč edicemi by vyžadoval plnou cross-edition analýzu
 * kapitol na každé dlaždici). Přístup ke všem edicím zůstává přes detail titulu.
 *
 * Tituly bez canonicalId ("" — neopravený import, jediná edice) procházejí beze změny;
 * prázdná grupa se neslípne do jedné (klíčem je pak vlastní id).
 */
fun dedupeCanonicalLibrary(list: List<MangaEntity>): List<MangaEntity> {
    if (list.size < 2) return list
    val groups = list.groupBy { it.canonicalId.ifBlank { "solo:${it.id}" } }
    if (groups.size == list.size) return list // žádné grupy - rychlá cesta bez alokací
    return groups.values.map { editions ->
        if (editions.size == 1) editions[0]
        else editions
            .filter { it.lastReadAt > 0 }
            .maxByOrNull { it.lastReadAt }
            ?: editions.minByOrNull { it.addedAt }!!
    }
}
