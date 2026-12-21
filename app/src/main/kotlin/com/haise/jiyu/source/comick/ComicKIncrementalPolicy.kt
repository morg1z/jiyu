package com.haise.jiyu.source.comick

import com.haise.jiyu.source.ChapterFeedWatermark
import com.haise.jiyu.source.SChapter
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs

/**
 * Čistá rozhodovací politika pro bezpečný hybridní inkrementální fetch kapitol
 * ze zdroje ComicK (JIYU-109/116).
 *
 * Bezpečnostní invariant: **nikdy nezmeškat novou kapitolu** — při jakékoli
 * nejednoznačnosti (backfill uprostřed archivu, pokles hlavy, otočení řazení,
 * přečíslování kapitoly, časový posun, uplynutí safety-net intervalu) raději
 * eskalovat do full scanu než tiše ztratit kapitolu.
 *
 * Proč bez `date-order` parametru:
 *  - Produkčně ověřený endpoint v Jiyū je `GET /comic/{hid}/chapters?page=N&limit=60`,
 *    který vrací kapitoly sestupně podle čísla kapitoly (výchozí `chap-order=0`)
 *    a pole `total`.
 *  - `date-order` nebylo možné živě ověřit z desktopu (api.comick.dev vrací
 *    Cloudflare Managed Challenge 403 `cf-mitigated: challenge`) a ComicK API
 *    u neověřených řadících parametrů na jiných endpointech vrací HTTP 400 nebo
 *    je tiše ignoruje.
 *  - Hybridní strategie na ověřeném endpointu řeší všechny scénáře bezpečně:
 *    1. Běžné nové kapitoly na hlavě (vč. desetinných dílů) -> 1 stránka + early-exit.
 *    2. Backfill uprostřed hlavy / na hranici stránky -> kompletní sken celé stránky
 *       + povinný overlap (`MIN_KNOWN_TRAILING_STREAK`).
 *    3. Hluboký backfill v archivu -> okamžitě odhalen nesouladem serverového `total`
 *       (`remoteTotal > baselineTotal + discoveredNewUrls`) -> eskalace do full scanu.
 *    4. Zrušení / smazání kapitoly -> pokles `total` nebo pokles nejvyššího čísla
 *       na 1. stránce -> eskalace do full scanu bez mazání lokální DB.
 *    5. In-place přečíslování kapitoly -> detekce změny `chapterNumber` pro známé URL
 *       (s otiskem 1. stránky proti opakovanému thrashingu) -> eskalace do full scanu.
 *    6. Případy bez `total` nebo simultánní delete+backfill s nulovou čistou změnou
 *       `total` -> zachyceno periodickým full-scan safety netem (výchozí 7 dnů).
 */
internal object ComicKIncrementalPolicy {

    /** Velikost stránky `/comic/{hid}/chapters` shodná s produkční paginací. */
    const val PAGE_SIZE = 60

    /** Konzervativní interval periodického full-scan safety netu (7 dnů). */
    const val FULL_SCAN_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000L

    /**
     * Minimální počet po sobě jdoucích již známých kapitol na konci poslední stažené
     * stránky nutný pro bezpečný early-exit. Pokud nová kapitola leží až u samotného
     * konce stránky (méně než 10 známých za ní), dotáhne se ještě další stránka jako
     * překryv (ochrana proti dávkám a backfillům překračujícím hranici stránky).
     */
    const val MIN_KNOWN_TRAILING_STREAK = 10

    /**
     * Strop sekvenčních inkrementálních stránek (5 × 60 = 300 kapitol). Pokud ani po
     * tolika stránkách nedorazí watermark, přepne se na paralelní dávkový full scan.
     */
    const val MAX_INCREMENTAL_PAGES = 5

    /**
     * Tolerance pro porovnání desetinných čísel kapitol (`Float`).
     * 0.0001f rozliší i setiny (`12.01` vs `12.02`, `10.1` vs `10.2`, `10.5` vs `10.6`)
     * a zároveň pohltí případný IEEE-754 šum.
     */
    const val CHAPTER_NUMBER_EPS = 0.0001f

    enum class InitialFetchPlan {
        INCREMENTAL,
        FULL_SCAN_FORCED,
        FULL_SCAN_NO_LOCAL_CHAPTERS,
        FULL_SCAN_NEVER_SCANNED,
        FULL_SCAN_SAFETY_NET_DUE,
        FULL_SCAN_CLOCK_SKEW,
    }

    enum class IncrementalPageDecision {
        EARLY_EXIT,
        CONTINUE_INCREMENTAL,
        ESCALATE_FULL_SCAN,
    }

    enum class DecisionReason {
        MATCHED_WATERMARK,
        INSUFFICIENT_KNOWN_STREAK,
        HEAD_BURST_CONTINUES,
        ORDER_ASCENDING,
        HEAD_CHAPTER_DROPPED,
        RENUMBERING_DETECTED,
        REMOTE_TOTAL_EXCEEDS_DISCOVERED,
        REMOTE_TOTAL_DECREASED,
        MAX_INCREMENTAL_PAGES_EXCEEDED,
    }

    data class PageEvaluation(
        val decision: IncrementalPageDecision,
        val reason: DecisionReason,
    )

    /**
     * Rozhodne ještě před prvním HTTP dotazem, zda smí běžet inkrementální režim
     * nebo je nutný plánovaný full scan.
     */
    fun decideInitialPlan(
        knownChapterCount: Int,
        watermark: ChapterFeedWatermark?,
        nowMs: Long,
        forceFullScan: Boolean = false,
        fullScanIntervalMs: Long = FULL_SCAN_INTERVAL_MS,
    ): InitialFetchPlan {
        if (forceFullScan) return InitialFetchPlan.FULL_SCAN_FORCED
        if (knownChapterCount <= 0) return InitialFetchPlan.FULL_SCAN_NO_LOCAL_CHAPTERS
        val lastFull = watermark?.lastFullScanAt ?: 0L
        if (lastFull <= 0L) return InitialFetchPlan.FULL_SCAN_NEVER_SCANNED
        if (nowMs < lastFull) return InitialFetchPlan.FULL_SCAN_CLOCK_SKEW
        if (nowMs - lastFull >= fullScanIntervalMs) return InitialFetchPlan.FULL_SCAN_SAFETY_NET_DUE
        return InitialFetchPlan.INCREMENTAL
    }

    /** Nejvyšší kladné číslo kapitoly na stránce (ignoruje bezčíselné/0 speciály a oneshoty). */
    fun maxPositiveChapterNumber(chapters: List<SChapter>): Float? =
        chapters.asSequence()
            .map { it.chapterNumber }
            .filter { it > 0f }
            .maxOrNull()

    /**
     * Deterministický SHA-256 otisk 1. stránky (`url` + normalizované číslo kapitoly v pořadí).
     * Slouží k detekci trvalého in-place přečíslování bez nekonečného thrashingu full scanů
     * při každém dalším refreshi (DB řádek se destruktivně nepřepisuje).
     */
    fun computePage1Fingerprint(chapters: List<SChapter>): String? {
        if (chapters.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        for (ch in chapters) {
            val normalized = if (ch.chapterNumber == 0f) 0f else ch.chapterNumber
            val line = "${ch.url}|${String.format(Locale.US, "%.4f", normalized)}\n"
            digest.update(line.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Detekuje podezřelé vzestupné řazení kladných čísel kapitol na stránce (např. kdyby
     * API otočilo výchozí `chap-order` z sestupného na vzestupné). Bezčíselné kapitoly
     * (`<= 0f`, prology/oneshoty) se přeskakují, protože mohou ležet kdekoli.
     */
    fun isOrderSuspiciouslyAscending(chapters: List<SChapter>): Boolean {
        val numbered = chapters.asSequence()
            .map { it.chapterNumber }
            .filter { it > 0f }
            .toList()
        if (numbered.size < 2) return false
        var ascPairs = 0
        var descPairs = 0
        for (i in 0 until numbered.lastIndex) {
            val a = numbered[i]
            val b = numbered[i + 1]
            when {
                b > a + CHAPTER_NUMBER_EPS -> ascPairs++
                a > b + CHAPTER_NUMBER_EPS -> descPairs++
            }
        }
        return ascPairs > descPairs && numbered.first() < numbered.last() - CHAPTER_NUMBER_EPS
    }

    /**
     * Vrátí true, pokud některá již známá kapitola (stejné `url` / chapter HID) změnila
     * na serveru své číslo oproti lokální DB.
     */
    fun hasRenumberedChapter(
        chapters: List<SChapter>,
        knownChaptersByUrl: Map<String, Float>,
    ): Boolean = chapters.any { ch ->
        val stored = knownChaptersByUrl[ch.url]
        stored != null && abs(stored - ch.chapterNumber) > CHAPTER_NUMBER_EPS
    }

    /**
     * Vrátí true, pokud nejvyšší kladné číslo na 1. stránce kleslo pod dříve ověřený vrchol
     * (zrušení/smazání nejnovější kapitoly, přečíslování dolů, nebo posun/změna řazení API).
     */
    fun hasHeadDropped(page1TopChapter: Float?, expectedTopChapter: Float?): Boolean {
        if (expectedTopChapter == null || expectedTopChapter <= 0f) return false
        if (page1TopChapter == null) return true
        return page1TopChapter < expectedTopChapter - CHAPTER_NUMBER_EPS
    }

    /**
     * Stavové vyhodnocování jednotlivých stránek v rámci jednoho inkrementálního běhu.
     * Drží deduplikovanou množinu nově objevených URL a akumuluje trailing streak
     * známých kapitol i přes hranice stránek.
     */
    class IncrementalSessionState(
        private val knownChaptersByUrl: Map<String, Float>,
        private val watermark: ChapterFeedWatermark?,
        private val observedRemoteTotal: Int?,
        private val page1Fingerprint: String?,
        private val page1TopChapter: Float?,
        private val minKnownTrailingStreak: Int = MIN_KNOWN_TRAILING_STREAK,
        private val maxIncrementalPages: Int = MAX_INCREMENTAL_PAGES,
    ) {
        private val seenNewUrls = HashSet<String>()
        private val knownMaxPositive: Float? =
            knownChaptersByUrl.values.asSequence().filter { it > 0f }.maxOrNull()

        var trailingKnownStreak: Int = 0
            private set

        val discoveredNewUrlCount: Int
            get() = seenNewUrls.size

        fun evaluatePage(page: Int, pageChapters: List<SChapter>): PageEvaluation {
            for (ch in pageChapters) {
                if (ch.url in knownChaptersByUrl) {
                    trailingKnownStreak++
                } else {
                    seenNewUrls.add(ch.url)
                    trailingKnownStreak = 0
                }
            }

            // 1. Kontrola směru řazení (uvnitř stránky i mezi stránkami).
            if (isOrderSuspiciouslyAscending(pageChapters)) {
                return PageEvaluation(IncrementalPageDecision.ESCALATE_FULL_SCAN, DecisionReason.ORDER_ASCENDING)
            }
            if (page > 1 && page1TopChapter != null) {
                val pageMax = maxPositiveChapterNumber(pageChapters)
                if (pageMax != null && pageMax > page1TopChapter + CHAPTER_NUMBER_EPS) {
                    return PageEvaluation(IncrementalPageDecision.ESCALATE_FULL_SCAN, DecisionReason.ORDER_ASCENDING)
                }
            }

            // 2. Kontrola poklesu hlavy (na 1. stránce).
            if (page == 1) {
                val expectedTop = watermark?.lastRemoteTopChapter ?: knownMaxPositive
                if (hasHeadDropped(page1TopChapter, expectedTop)) {
                    return PageEvaluation(IncrementalPageDecision.ESCALATE_FULL_SCAN, DecisionReason.HEAD_CHAPTER_DROPPED)
                }
            }

            // 3. Detekce in-place přečíslování (s ochranou proti opakovanému full scanu,
            //    pokud se otisk 1. stránky od posledního full scanu nezměnil).
            if (hasRenumberedChapter(pageChapters, knownChaptersByUrl)) {
                val unchangedSinceLastScan = page == 1 &&
                    page1Fingerprint != null &&
                    page1Fingerprint == watermark?.lastRemotePage1Fingerprint
                if (!unchangedSinceLastScan) {
                    return PageEvaluation(IncrementalPageDecision.ESCALATE_FULL_SCAN, DecisionReason.RENUMBERING_DETECTED)
                }
            }

            // 4. Rekonciliace serverového `total` (pokud API pole vrátilo).
            if (observedRemoteTotal != null) {
                val baselineTotal = watermark?.lastRemoteTotal ?: knownChaptersByUrl.size
                val expectedTotal = baselineTotal + seenNewUrls.size
                if (observedRemoteTotal < expectedTotal) {
                    // Server nahlásil méně kapitol než dřív + nově nalezené (smazání / zrušení / nahrazení).
                    return PageEvaluation(IncrementalPageDecision.ESCALATE_FULL_SCAN, DecisionReason.REMOTE_TOTAL_DECREASED)
                }
                if (observedRemoteTotal > expectedTotal) {
                    // Server má víc kapitol než jsme našli. Pokud jsme už hluboko ve známých
                    // kapitolách, jde o hluboký backfill pod aktuální pozicí -> full scan.
                    if (trailingKnownStreak >= minKnownTrailingStreak) {
                        return PageEvaluation(
                            IncrementalPageDecision.ESCALATE_FULL_SCAN,
                            DecisionReason.REMOTE_TOTAL_EXCEEDS_DISCOVERED,
                        )
                    }
                    // Jinak stále probíhá dávka nových kapitol na začátku seznamu -> zkus další stránku.
                    return if (page >= maxIncrementalPages) {
                        PageEvaluation(IncrementalPageDecision.ESCALATE_FULL_SCAN, DecisionReason.MAX_INCREMENTAL_PAGES_EXCEEDED)
                    } else {
                        PageEvaluation(IncrementalPageDecision.CONTINUE_INCREMENTAL, DecisionReason.HEAD_BURST_CONTINUES)
                    }
                }
            }

            // 5. Máme dostatečný překryv po sobě jdoucích známých kapitol?
            if (trailingKnownStreak >= minKnownTrailingStreak) {
                return PageEvaluation(IncrementalPageDecision.EARLY_EXIT, DecisionReason.MATCHED_WATERMARK)
            }

            return if (page >= maxIncrementalPages) {
                PageEvaluation(IncrementalPageDecision.ESCALATE_FULL_SCAN, DecisionReason.MAX_INCREMENTAL_PAGES_EXCEEDED)
            } else {
                PageEvaluation(IncrementalPageDecision.CONTINUE_INCREMENTAL, DecisionReason.INSUFFICIENT_KNOWN_STREAK)
            }
        }
    }
}
