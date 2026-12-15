package com.haise.jiyu.source

/**
 * Watermark stav z předchozího ověřeného syncu seznamu kapitol jednoho titulu.
 * Používá se pro bezpečný inkrementální fetch (JIYU-109/116).
 */
data class ChapterFeedWatermark(
    /** Čas (epoch ms) posledního ověřeného KOMPLETNÍHO full scanu archivu (0 = nikdy). */
    val lastFullScanAt: Long = 0L,
    /** Serverem hlášený celkový počet kapitol (`total`) z posledního ověřeného syncu (null = neznámý). */
    val lastRemoteTotal: Int? = null,
    /** Nejvyšší kladné číslo kapitoly na 1. stránce při posledním ověřeném syncu (null = neznámé / prázdné). */
    val lastRemoteTopChapter: Float? = null,
    /** Deterministický otisk 1. stránky (URL + čísla kapitol) z posledního ověřeného syncu. */
    val lastRemotePage1Fingerprint: String? = null,
)

/**
 * Kontext předávaný repozitářem do [IncrementalChapterSource.getChapterListIncremental].
 */
data class IncrementalChapterContext(
    /** Mapa známých hostitelských kapitol titulu v lokální DB (`chapter.url -> chapter.chapterNumber`). */
    val knownChaptersByUrl: Map<String, Float>,
    /** Poslední uložený watermark (null = ještě nikdy neuložen). */
    val watermark: ChapterFeedWatermark? = null,
    /** Volitelné známé externí ID titulu (u ComicK `MangaEntity.comickHid`), které ušetří `/comic/{slug}` dotaz. */
    val knownRemoteId: String? = null,
    /** Aktuální čas (epoch ms) - injektovatelný v unit testech. */
    val nowMs: Long = System.currentTimeMillis(),
    /** Vynutit full scan bez ohledu na watermark. */
    val forceFullScan: Boolean = false,
)

/**
 * Režim, ve kterém inkrementální fetch skutečně doběhl.
 */
enum class ChapterFetchMode {
    /** Inkrementální fetch skončil bezpečným early-exitem po přečtení hlavy seznamu. */
    INCREMENTAL_EARLY_EXIT,
    /** Inkrementální fetch došel přirozeně na poslední stránku celého seznamu (krátký titul / konec archivu). */
    INCREMENTAL_REACHED_END,
    /** Inkrementální fetch odhalil anomálii (backfill total mismatch, změna řazení, přečíslování, pokles hlavy, limit stránek) a eskaloval do full scanu. */
    ESCALATED_FULL_SCAN,
    /** Full scan byl zvolen už na startu (první fetch, chybějící nebo expirovaný safety-net watermark, forceFullScan). */
    SCHEDULED_FULL_SCAN,
}

/**
 * Výsledek [IncrementalChapterSource.getChapterListIncremental].
 */
data class IncrementalChapterResult(
    val chapters: List<SChapter>,
    val mode: ChapterFetchMode,
    /** True pokud fetch neskončil timeoutem ani podezřelou prázdnou odpovědí nad neprázdnou DB. */
    val isComplete: Boolean,
    /** Aktualizovaný watermark k uložení až PO úspěšném DB zápisu; null = stávající watermark zachovat beze změny. */
    val updatedWatermark: ChapterFeedWatermark?,
    /** Počet skutečně stažených stránek seznamu kapitol (metrika a testy). */
    val pagesFetched: Int,
)

/**
 * Volitelná schopnost zdroje podporovat bezpečný inkrementální fetch kapitol (JIYU-109/116)
 * místo stránkování celého archivu při každém refreshi.
 *
 * Zdroje, které tohle rozhraní neimplementují, fungují beze změny přes [MangaSource.getChapterList].
 */
interface IncrementalChapterSource {
    suspend fun getChapterListIncremental(
        manga: SManga,
        context: IncrementalChapterContext,
    ): IncrementalChapterResult
}
