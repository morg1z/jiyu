package com.haise.jiyu.work

/**
 * JIYU-108: adaptivní interval kontroly nových kapitol podle aktivity titulu.
 *
 * Dřív se celá knihovna kontrolovala jedním uživatelským intervalem (6/12/24/48h,
 * default 12h) - aktivně čtený titul tak dostal novou kapitolu s až půldenním zpožděním,
 * zatímco titul neotevřený roky se zbytečně tahal stejně často.
 *
 * Politika (čistě odvozená z existujících sloupců, žádná migrace):
 * - AKTIVNÍ (čteno za posledních [ACTIVE_WINDOW_MS]) - krátký interval [ACTIVE_INTERVAL_MS],
 *   kontroluje ho častý priority worker (viz [ChapterUpdateScheduler.schedulePriority]).
 *   30min freshness floor brání hammeringu zdroje, i když WorkManager spustí práci dřív.
 * - OSTATNÍ - uživatelský základní interval beze změny.
 *
 * WorkManager periodika není přesný alarm (doze, battery saver) - reálná kadence aktivních
 * kontrol je ~30-60min, což je záměrný kompromis "15-30min při vhodných podmínkách" z položky:
 * priority worker má constraint batteryNotLow a běží jen se sítí, takže v nevhodných
 * podmínkách se zdržuje sám systém.
 */
object UpdatePriorityPolicy {

    /** Titul je "aktivní", když ho uživatel četl za poslední 3 dny. */
    const val ACTIVE_WINDOW_MS = 3L * 24 * 60 * 60 * 1000

    /** Freshness floor pro aktivní tituly - častěji se zdroj nezatěžuje ani při předčasném spuštění workera. */
    const val ACTIVE_INTERVAL_MS = 30L * 60 * 1000

    /**
     * Efektivní interval titulu v ms - minimum z uživatelského základu a aktivitního intervalu.
     * Aktivita nikdy neprodlouží čekání nad uživatelův základ (titul čtený před 2 dny s
     * nastaveným 6h intervalem zůstane na 6h, ne na 30min... kratsi ze dvou).
     */
    fun effectiveIntervalMs(lastReadAt: Long, now: Long, baseIntervalMs: Long): Long {
        val active = lastReadAt > 0L && now - lastReadAt <= ACTIVE_WINDOW_MS
        return if (active) minOf(baseIntervalMs, ACTIVE_INTERVAL_MS) else baseIntervalMs
    }

    /**
     * Je titul na řadě pro refresh? `lastChapterRefreshAt` se zapisuje jen po ÚSPĚŠNÉM
     * refreshi (viz MangaRepository.refreshChapters), takže selhání cerstvost falesne
     * nenatahuje a titul se zkusí znovu pri dalsim behu.
     *
     * @param sourceFloorMs minimální interval vynucený zdrojem (ComicK 24h rate-limit ochrana) -
     *   nula pro zdroje bez zvláštního omezení. Výsledná čerstvost je maximum ze všech podlahů.
     */
    fun isDue(
        lastReadAt: Long,
        lastChapterRefreshAt: Long,
        now: Long,
        baseIntervalMs: Long,
        sourceFloorMs: Long = 0L,
    ): Boolean {
        val interval = maxOf(effectiveIntervalMs(lastReadAt, now, baseIntervalMs), sourceFloorMs)
        return lastChapterRefreshAt <= now - interval
    }
}
