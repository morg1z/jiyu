package com.haise.jiyu.source.novel

import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comick.ResolvedCandidate
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.util.normalizeMangaTitle
import com.haise.jiyu.util.stripMediaFormatSuffixes
import com.haise.jiyu.util.report
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.floor
import com.haise.jiyu.util.contentTypeIncludes

/**
 * Novelový protějšek [com.haise.jiyu.source.comick.ComicKChapterResolver] pro
 * agregovaný režim "Novela" (AppMode.NOVEL).
 *
 * Rozdíly oproti ComicK resolveru:
 *  - Neexistuje centrální katalog s referenční evidencí kapitol - vstupem je jen
 *    NÁZEV titulu ze sjednoceného katalogu (NovelHomeViewModel), ne kapitola.
 *  - Žádný slug-probe ani dotažení alternativních názvů (žádná autoritativní
 *    DB názvů, odkud by se vzaly) - match je normalizovaný název.
 *  - Prohledávají se zdroje contentType == NOVEL, ale JEN anglické - agregovaný
 *    Novela režim je určený pro EN katalog (neanglické kopie uživatel stejně
 *    nečte a sweep přes ně jen zdržuje rozlišení titulu).
 *
 * Výstup (ResolvedCandidate) se řadí ve ViewModelu - oblíbený zdroj a počet
 * kapitol rozhodují, protože referenční počet kapitol není známý
 * (totalComicKChapters = 0 → "kompletnost" brány pasivně projdou).
 */
@Singleton
class NovelResolver @Inject constructor(
    private val sourceManager: SourceManager,
    private val settings: SettingsRepository,
) {
    private data class CachedCandidate(val source: MangaSource, val manga: SManga, val chapters: List<SChapter>)

    /** Položka cache s časem vzniku - potřebné pro TTL negativních i částečných výsledků. */
    private class CacheEntry(
        val candidates: List<CachedCandidate>,
        val createdAtMs: Long,
        val complete: Boolean,
    )

    // Stejná LRU sémantika jako ComicKChapterResolver (LinkedHashMap access-order,
    // čistý JDK - android.util.LruCache je v JVM testech no-op).
    private val cache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>): Boolean =
                size > MAX_CACHED_TITLES
        },
    )

    /** Striped in-flight zámky: souběžná volání téhož titulu sdílí jeden sweep místo duplicitního skenu. */
    private val inflightLocks = Array(16) { Mutex() }
    private fun inflightLockFor(key: String) = inflightLocks[(key.hashCode() and Int.MAX_VALUE) % inflightLocks.size]

    /** Čas se v testech nahrazuje (simulace vypršení negativní/částečné cache). */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    private fun validCached(cacheKey: String, requestedChapterNumber: Float?): CacheEntry? {
        val cached = cache.get(cacheKey) ?: return null
        val ttl = when {
            cached.candidates.isEmpty() -> NEGATIVE_CACHE_TTL_MS
            cached.complete -> Long.MAX_VALUE
            else -> PARTIAL_CACHE_TTL_MS
        }
        if (nowMs() - cached.createdAtMs >= ttl) {
            cache.remove(cacheKey)
            return null
        }
        if (!cached.complete && requestedChapterNumber != null) {
            val covered = cached.candidates.any { c ->
                c.chapters.any { abs(it.chapterNumber - requestedChapterNumber) < 0.01f }
            }
            if (!covered) return null
        }
        return cached
    }

    /**
     * Prohledá všechny aktivní EN NOVEL zdroje (oblíbené → hlavní rychlé huby → komunitní blogy)
     * a emituje kandidáty průběžně. Klíč cache = normalizovaný název.
     */
    fun findCandidatesFlow(
        novelTitle: String,
        requestedChapterNumber: Float? = null,
        originSourceId: String? = null,
        originUrl: String? = null,
        originCoverUrl: String? = null,
    ): Flow<ResolvedCandidate> = channelFlow {
        val favorites = settings.favoriteSourceIds.first()
        val rawNormalized = normalizeMangaTitle(novelTitle)
        val cleanQuery = stripMediaFormatSuffixes(novelTitle)
        val cleanNormalized = normalizeMangaTitle(cleanQuery)
        val cacheKey = cleanNormalized.ifBlank { rawNormalized }
        validCached(cacheKey, requestedChapterNumber)?.let { cached ->
            cached.candidates.forEach { send(toResolvedCandidate(it, favorites, requestedChapterNumber)) }
            return@channelFlow
        }
        inflightLockFor(cacheKey).withLock {
            validCached(cacheKey, requestedChapterNumber)?.let { cached ->
                cached.candidates.forEach { send(toResolvedCandidate(it, favorites, requestedChapterNumber)) }
                return@channelFlow
            }
            val found = java.util.Collections.synchronizedList(mutableListOf<CachedCandidate>())
            val skippedCommunityTier = try {
                searchAndFetchStreaming(
                    novelTitle = novelTitle,
                    cleanQuery = cleanQuery,
                    rawNormalized = rawNormalized,
                    cleanNormalized = cleanNormalized,
                    favorites = favorites,
                    requestedChapterNumber = requestedChapterNumber,
                    originSourceId = originSourceId,
                    originUrl = originUrl,
                    originCoverUrl = originCoverUrl,
                ) { candidate ->
                    val isNew = synchronized(found) {
                        if (found.none { it.source.id == candidate.source.id }) {
                            found.add(candidate)
                            true
                        } else false
                    }
                    if (isNew) send(toResolvedCandidate(candidate, favorites, requestedChapterNumber))
                }
            } catch (e: CancellationException) {
                if (found.isNotEmpty()) {
                    cache.put(cacheKey, CacheEntry(found.toList(), nowMs(), complete = false))
                }
                throw e
            }
            // Negativní výsledek se cachuje stejně jako pozitivní, ale s TTL (viz validCached).
            // Pokud fáze 3 neběžela (hlavní hub už titul s kapitolami našel), uložíme jako částečnou
            // cache (30 min TTL) - specifický požadavek na jinou kapitolu si pak umí sweep rozšířit.
            cache.put(cacheKey, CacheEntry(found.toList(), nowMs(), complete = !skippedCommunityTier))
        }
    }

    private fun toResolvedCandidate(c: CachedCandidate, favorites: Set<String>, requestedChapterNumber: Float?): ResolvedCandidate =
        ResolvedCandidate(
            source = c.source,
            manga = c.manga,
            matchedChapterCount = c.chapters.map { floor(it.chapterNumber).toInt() }.distinct().size,
            hasRequestedChapter = requestedChapterNumber == null ||
                c.chapters.any { abs(it.chapterNumber - requestedChapterNumber) < 0.01f },
            isFavorite = c.source.id in favorites,
            nearestChapterDistance = requestedChapterNumber?.let { target ->
                c.chapters.minOfOrNull { abs(it.chapterNumber - target) }
            },
            minChapterNumber = c.chapters.minOfOrNull { it.chapterNumber },
            maxChapterNumber = c.chapters.maxOfOrNull { it.chapterNumber },
            prefetchedChapters = c.chapters,
        )

    /**
     * Vícevrstvý paralelní sweep přes aktivní EN NOVEL zdroje (oblíbené → hlavní rychlé huby
     * → ostatní komunitní blogy), semafor 8, timeout 8 s na zdroj, rozbité zdroje se přeskakují.
     * Pokud už oblíbený nebo hlavní hub našel titul s kapitolami (a případně požadovanou kapitolou),
     * fáze 3 (desítky pomalých komunitních blogů) se přeskočí a vrací `true` (= částečný sweep).
     */
    private suspend fun searchAndFetchStreaming(
        novelTitle: String,
        cleanQuery: String,
        rawNormalized: String,
        cleanNormalized: String,
        favorites: Set<String>,
        requestedChapterNumber: Float?,
        originSourceId: String?,
        originUrl: String?,
        originCoverUrl: String?,
        onFound: suspend (CachedCandidate) -> Unit,
    ): Boolean = InteractiveChallengePolicy.suppressed {
        // Potlaceni interaktivni Cloudflare vyzvy je scope-bound na korutinu sweepu
        // (InteractiveChallengePolicy ThreadLocal) - coroutineScope musi byt UVNITR
        // suppressed, aby ho zdedily vsechny launch korutiny.
        coroutineScope {
            val semaphore = Semaphore(SWEEP_CONCURRENCY)
            // includeInGlobalSearch se záměrně NEfiltruje - dedikovaný novel sweep
            // pokrývá všechny aktivní EN novel zdroje, ale vyřazuje rozbité (`!it.isBroken`).
            val eligible = sourceManager.getAllForCrossSourceSearch()
                .filter {
                    !it.isBroken &&
                        contentTypeIncludes(it.contentType, "NOVEL") &&
                        it.language.lowercase().startsWith("en") &&
                        !it.isAdult
                }
            val originSource = if (!originSourceId.isNullOrBlank() && !originUrl.isNullOrBlank()) {
                eligible.firstOrNull { it.id == originSourceId }
            } else null
            // Zdroj z karty ověříme napřímo přes getChapterList, proto ho už zbytečně nehledáme přes search().
            val searchPool = if (originSource != null) eligible.filterNot { it.id == originSource.id } else eligible
            val (favSources, nonFav) = searchPool.partition { it.id in favorites }
            val (primaryHubsRaw, communitySources) = nonFav.partition { it.id in PRIMARY_HUB_RANK }
            val primaryHubs = primaryHubsRaw.sortedBy { PRIMARY_HUB_RANK[it.id] ?: Int.MAX_VALUE }
            val hasPrimaryMatch = AtomicBoolean(false)

            fun recordSufficientMatch(chapters: List<SChapter>, trackSufficientMatch: Boolean) {
                if (trackSufficientMatch && chapters.isNotEmpty()) {
                    val satisfiesTarget = requestedChapterNumber == null ||
                        chapters.any { abs(it.chapterNumber - requestedChapterNumber) < 0.01f }
                    if (satisfiesTarget) hasPrimaryMatch.set(true)
                }
            }

            suspend fun probeOriginDirect(source: MangaSource, url: String) {
                semaphore.withPermit {
                    try {
                        withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                            val manga = SManga(
                                sourceId = source.id,
                                url = url,
                                title = novelTitle,
                                coverUrl = originCoverUrl?.takeIf { it.isNotBlank() },
                                contentType = source.contentType,
                            )
                            val chapters = source.getChapterList(manga)
                            recordSufficientMatch(chapters, trackSufficientMatch = true)
                            onFound(CachedCandidate(source, manga, chapters))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: com.haise.jiyu.source.SourceRateLimitedException) {
                    } catch (e: Exception) {
                        e.report("novel:resolver:origin:${source.id}")
                    }
                }
            }

            suspend fun searchOne(source: MangaSource, trackSufficientMatch: Boolean) {
                semaphore.withPermit {
                    try {
                        withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                            val results = source.search(cleanQuery, 1, MangaFilter())
                            val match = results.firstOrNull {
                                normalizeMangaTitle(it.title) == rawNormalized ||
                                    normalizeMangaTitle(stripMediaFormatSuffixes(it.title)) == cleanNormalized
                            }
                            match?.let { m ->
                                val chapters = source.getChapterList(m)
                                recordSufficientMatch(chapters, trackSufficientMatch)
                                onFound(CachedCandidate(source, m, chapters))
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: com.haise.jiyu.source.SourceRateLimitedException) {
                    } catch (e: Exception) {
                        e.report("novel:resolver:${source.id}")
                    }
                }
            }

            // Fáze 1: oblíbené zdroje + přímý původ z karty (obojí běží paralelně).
            val phase1Jobs = buildList {
                if (originSource != null && !originUrl.isNullOrBlank()) {
                    add(launch { probeOriginDirect(originSource, originUrl) })
                }
                favSources.forEach { s -> add(launch { searchOne(s, trackSufficientMatch = true) }) }
            }
            phase1Jobs.forEach { it.join() }
            // Fáze 2: rychlé hlavní novel huby (NovelFire, Royal Road, Wuxiaworld, NovelFull...)
            if (primaryHubs.isNotEmpty()) {
                primaryHubs.map { s -> launch { searchOne(s, trackSufficientMatch = true) } }.forEach { it.join() }
            }
            // Fáze 3: ostatní komunitní novel zdroje - běží jen když žádný oblíbený/hlavní hub
            // zatím nenašel titul s kapitolami (95 % otevření končí už po fázi 2 bez čekání na blogy).
            if (communitySources.isNotEmpty() && !hasPrimaryMatch.get()) {
                communitySources.map { s -> launch { searchOne(s, trackSufficientMatch = false) } }.forEach { it.join() }
                false
            } else {
                communitySources.isNotEmpty()
            }
        }
    }

    internal companion object {
        val PRIMARY_NOVEL_HUB_IDS: List<String> = listOf(
            "novelfire",
            "royalroad",
            "wuxiaworld",
            "novelfull",
            "freewebnovel",
            "novelbuddy",
            "wuxiabox",
            "wuxiaworldsite",
            "ext:readnovelfull",
            "ext:fanmtl",
            "ext:wuxiaspot",
        )
        private val PRIMARY_HUB_RANK: Map<String, Int> =
            PRIMARY_NOVEL_HUB_IDS.withIndex().associate { (i, id) -> id to i }

        const val MAX_CACHED_TITLES = 128
        const val PER_SOURCE_TIMEOUT_MS = 8_000L
        const val SWEEP_CONCURRENCY = 8
        /** TTL negativniho (prazdneho) vysledku sweepu - po jejim vyprseni se titul zkusi znovu (SRC-4). */
        const val NEGATIVE_CACHE_TTL_MS = 10 * 60 * 1000L
        const val PARTIAL_CACHE_TTL_MS = 30 * 60 * 1000L
    }
}
