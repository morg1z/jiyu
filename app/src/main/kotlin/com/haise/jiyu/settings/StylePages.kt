package com.haise.jiyu.settings

/**
 * Stránky s vlastním přepisem vizuálního stylu (skleněný ↔ původní) přes tužku
 * v hlavičce. Stránka bez přepisu následuje globální výchozí styl z Vzhledu;
 * globální přepínač přepisy ruší ("sjednotit vše").
 *
 * Detail mangy, čtečka, nastavení a ostatní podstránky přepis nemají - čtečka
 * je záměrně styl oddělená a detail/podstránky následují globální výchozí,
 * aby v rámci jednoho navigačního flow nedocházelo ke skákání stylu.
 */
object StylePages {
    const val LIBRARY = "library"
    const val MY_LIST = "mylist"
    const val UPDATES = "updates"
    const val BROWSE = "browse"
    const val CATALOG = "catalog"

    val ALL = listOf(LIBRARY, MY_LIST, UPDATES, BROWSE, CATALOG)

    /**
     * Navigační cesta -> klíč stránky, nebo null pro cesty bez vlastního stylu
     * (ty následují globální výchozí). Pokryvá i modovité varianty Procházet
     * (ComicK/Novel/Comic home) a shared Aktivitu (Novinky i Historie segmenty).
     */
    fun pageKeyForRoute(route: String?): String? = when {
        route == null -> null
        route == "library" -> LIBRARY
        route == "my_list" -> MY_LIST
        route == "updates" || route == "history" -> UPDATES
        route == "browse" || route == "comick_home" || route == "novel_home" ||
            route == "comic_home" || route == "adult_home" ||
            route.startsWith("comick_section") || route == "comick_browse" -> BROWSE
        route.startsWith("source_browse") -> CATALOG
        else -> null
    }
}
