package com.haise.jiyu.source

/**
 * JIYU-63: sdílená TTL cache seznamu tagů/žánrů zdroje.
 *
 * Dosud si ~96 zdrojů kopírovalo vzor `@Volatile cachedTags` bez expirace -
 * taxonomie se nikdy neobnovila (weby žánry občas přidávají/přejmenovávají)
 * a nekompletní fetch (selektorová záměna po redesignu webu vrátí prázdno)
 * se cache zasekl navždy. Sdílená cache řeší:
 *
 * - **TTL** ([TTL_MS], default 24 h) - taxonomie se obnovuje, ale ne při každém
 *   otevření pickeru (ComicKArt tahá ~9k tagů),
 * - **prázdný výsledek se necachuje** - rot selektorů/challenge stránka vrací
 *   prázdno a to NESMÍ zalepit cache; příští otevření zkusí znova. Zdroje zcela bez
 *   tagů zaplatí jeden fetch navíc za otevření - přijatelná cena
 *   za self-healing (a picker je u nich stejně k ničemu),
 * - **deduplikace podle (kind, id)** při zápisu - udržuje konzistentní mapování
 *   bez náhodných duplicit (web občas vypíše žánr dvakrát s různou diakritikou
 *   cesty); první výskyt vyhrává,
 * - **invalidace** pro force-refresh diagnostiky/testy.
 *
 * Čas je injektovatelný pro testy. Thread-safety: nejhůř se souběžně fetchne
 * dvakrát - neškodné (stejná chování jako doposud).
 */
class TagListCache(
    private val ttlMs: Long = TTL_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var entry: Pair<Long, List<FilterTag>>? = null

    /** Cachovaný seznam, nebo null když nic není / záznam expiroval. */
    fun get(): List<FilterTag>? {
        val (ts, tags) = entry ?: return null
        return if (clock() - ts < ttlMs) tags else null
    }

    /** Uloží výsledek fetchu. Prázdný seznam se záměrně NECACHUJE - viz hlavička. */
    fun put(tags: List<FilterTag>) {
        if (tags.isEmpty()) return
        entry = clock() to tags.distinctBy { it.kind to it.id }
    }

    /** Zahodí záznam - další [get] vrátí null a zdroj fetchne čerstvé. */
    fun invalidate() {
        entry = null
    }

    companion object {
        const val TTL_MS = 24 * 60 * 60 * 1000L
    }
}
