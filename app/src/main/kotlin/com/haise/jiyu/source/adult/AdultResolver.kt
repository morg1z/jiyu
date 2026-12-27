package com.haise.jiyu.source.adult

import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comick.ResolvedCandidate
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.util.normalizeMangaTitle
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

/**
 * 18+ protějšek [com.haise.jiyu.source.novel.NovelResolver] / [com.haise.jiyu.source.comic.ComicResolver]
 * pro agregovaný režim "18+" (AppMode.ADULT).
 *
 * Oproti Novel/Comic resolveru navíc:
 *  - Filtruje VÝHRADNĚ aktivní anglické 18+ zdroje (`!isBroken && isAdult && en*`) napříč
 *    všemi typy obsahu (manhwa, manga, doujinshi, 18+ novely).
 *  - Podporuje volitelný přímý původ (`originSourceId` + `originUrl` z karty v 18+ katalogu):
 *    u doujinshi/galerií se složitými hranatými závorkami v názvu se zdroj z karty ověří přímo
 *    přes `getChapterList` bez křehkého zpětného fulltextového hledání, zatímco u seriálových
 *    18+ manhw dál běží hlavní huby a vyhraje zdroj s nejvíce kapitolami.
 */
@Singleton
class AdultResolver @Inject constructor(
    private val sourceManager: SourceManager,
    private val settings: SettingsRepository,
) {
    private data class CachedCandidate(val source: MangaSource, val manga: SManga, val chapters: List<SChapter>)

    private class CacheEntry(
        val candidates: List<CachedCandidate>,
        val createdAtMs: Long,
        val complete: Boolean,
    )

    private val cache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>): Boolean =
                size > MAX_CACHED_TITLES
        },
    )

    private val inflightLocks = Array(16) { Mutex() }
    private fun inflightLockFor(key: String) = inflightLocks[(key.hashCode() and Int.MAX_VALUE) % inflightLocks.size]

    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    private fun validCached(
        cacheKey: String,
        requestedChapterNumber: Float?,
        originSourceId: String?,
    ): CacheEntry? {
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
        // Pokud volající předal konkrétní původní zdroj, ale stará cache byla prázdná
        // (např. dřívější hledání jen podle názvu bez originUrl), zkusíme přímé ověření.
        if (cached.candidates.isEmpty() && !originSourceId.isNullOrBlank()) return null
        return cached
    }

    /**
     * Prohledá aktivní EN 18+ zdroje (oblíbené + přímý původ → hlavní 18+ huby → ostatní)
     * a emituje kandidáty průběžně.
     */
    fun findCandidatesFlow(
        adultTitle: String,
        requestedChapterNumber: Float? = null,
        originSourceId: String? = null,
        originUrl: String? = null,
        originCoverUrl: String? = null,
    ): Flow<ResolvedCandidate> = channelFlow {
        val favorites = settings.favoriteSourceIds.first()
        val cacheKey = normalizeMangaTitle(adultTitle).ifBlank {
            listOfNotNull(originSourceId, originUrl).joinToString("|").ifBlank { adultTitle.trim().lowercase() }
        }
        validCached(cacheKey, requestedChapterNumber, originSourceId)?.let { cached ->
            cached.candidates.forEach { send(toResolvedCandidate(it, favorites, requestedChapterNumber)) }
            return@channelFlow
        }
        inflightLockFor(cacheKey).withLock {
            validCached(cacheKey, requestedChapterNumber, originSourceId)?.let { cached ->
                cached.candidates.forEach { send(toResolvedCandidate(it, favorites, requestedChapterNumber)) }
                return@channelFlow
            }
            val found = java.util.Collections.synchronizedList(mutableListOf<CachedCandidate>())
            val skippedSecondaryTier = try {
                searchAndFetchStreaming(
                    adultTitle = adultTitle,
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
            cache.put(cacheKey, CacheEntry(found.toList(), nowMs(), complete = !skippedSecondaryTier))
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
     * Vícevrstvý paralelní sweep přes aktivní EN 18+ zdroje:
     *  - Fáze 1: oblíbené zdroje + přímé ověření `originSourceId`/`originUrl` (pokud bylo předáno)
     *  - Fáze 2: hlavní rychlé 18+ huby (nhentai, Hitomi, ToonGod, Toonily, Hentai20, Manga18fx…)
     *  - Fáze 3: ostatní komunitní 18+ zdroje (běží jen když fáze 1/2 nenašla dostatečný match)
     */
    private suspend fun searchAndFetchStreaming(
        adultTitle: String,
        favorites: Set<String>,
        requestedChapterNumber: Float?,
        originSourceId: String?,
        originUrl: String?,
        originCoverUrl: String?,
        onFound: suspend (CachedCandidate) -> Unit,
    ): Boolean = InteractiveChallengePolicy.suppressed {
        coroutineScope {
            val semaphore = Semaphore(SWEEP_CONCURRENCY)
            val normalizedTarget = normalizeMangaTitle(adultTitle)
            val eligible = sourceManager.getAllForCrossSourceSearch()
                .filter {
                    !it.isBroken &&
                        it.isAdult &&
                        it.language.lowercase().startsWith("en")
                }

            val originSource = if (!originSourceId.isNullOrBlank() && !originUrl.isNullOrBlank()) {
                eligible.firstOrNull { it.id == originSourceId }
            } else null

            // Zdroj z karty ověříme napřímo přes getChapterList, proto ho už zbytečně nehledáme přes search().
            val searchPool = if (originSource != null) eligible.filterNot { it.id == originSource.id } else eligible
            val (favSources, nonFav) = searchPool.partition { it.id in favorites }
            val (primaryHubsRaw, otherSources) = nonFav.partition { it.id in PRIMARY_HUB_RANK }
            val primaryHubs = primaryHubsRaw.sortedBy { PRIMARY_HUB_RANK[it.id] ?: Int.MAX_VALUE }
            val hasPrimaryMatch = AtomicBoolean(false)

            fun recordSufficientMatch(source: MangaSource, chapters: List<SChapter>, trackSufficientMatch: Boolean) {
                if (!trackSufficientMatch || chapters.isEmpty()) return
                val satisfiesTarget = requestedChapterNumber == null ||
                    chapters.any { abs(it.chapterNumber - requestedChapterNumber) < 0.01f }
                if (satisfiesTarget && (source.id in favorites || source.id in PRIMARY_HUB_RANK || source.id == originSource?.id)) {
                    hasPrimaryMatch.set(true)
                }
            }

            suspend fun probeOriginDirect(source: MangaSource, url: String) {
                semaphore.withPermit {
                    try {
                        withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                            val manga = SManga(
                                sourceId = source.id,
                                url = url,
                                title = adultTitle,
                                coverUrl = originCoverUrl?.takeIf { it.isNotBlank() },
                                contentType = source.contentType,
                            )
                            val chapters = source.getChapterList(manga)
                            recordSufficientMatch(source, chapters, trackSufficientMatch = true)
                            onFound(CachedCandidate(source, manga, chapters))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: com.haise.jiyu.source.SourceRateLimitedException) {
                    } catch (e: Exception) {
                        e.report("adult:resolver:origin:${source.id}")
                    }
                }
            }

            suspend fun searchOne(source: MangaSource, trackSufficientMatch: Boolean) {
                semaphore.withPermit {
                    try {
                        withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                            if (normalizedTarget.isBlank()) return@withTimeoutOrNull
                            val results = source.search(adultTitle, 1, MangaFilter())
                            val match = results.firstOrNull { normalizeMangaTitle(it.title) == normalizedTarget }
                            match?.let { m ->
                                val chapters = source.getChapterList(m)
                                recordSufficientMatch(source, chapters, trackSufficientMatch)
                                onFound(CachedCandidate(source, m, chapters))
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: com.haise.jiyu.source.SourceRateLimitedException) {
                    } catch (e: Exception) {
                        e.report("adult:resolver:${source.id}")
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

            // Fáze 2: hlavní rychlé 18+ huby (aby u seriálových manhw vyhrál zdroj s nejvíce kapitolami).
            if (primaryHubs.isNotEmpty() && normalizedTarget.isNotBlank()) {
                primaryHubs.map { s -> launch { searchOne(s, trackSufficientMatch = true) } }.forEach { it.join() }
            }

            // Fáze 3: ostatní komunitní 18+ zdroje - běží jen když hlavní huby/původ nenašly kapitoly.
            if (otherSources.isNotEmpty() && !hasPrimaryMatch.get() && normalizedTarget.isNotBlank()) {
                otherSources.map { s -> launch { searchOne(s, trackSufficientMatch = false) } }.forEach { it.join() }
                false
            } else {
                otherSources.isNotEmpty()
            }
        }
    }

    internal companion object {
        val PRIMARY_ADULT_HUB_IDS: List<String> = listOf(
            "nhentai",
            "hitomi",
            "toongod",
            "toonily",
            "hentai20",
            "manga18fx",
            "imhentai",
            "hentaifox",
            "omegascans",
            "ehentai",
            "hdoujin",
            "hentai3",
            "hentaipaw",
            "manga18club",
            "manhwabuddy",
            "pornhwaz",
            "mangadistrict",
            "manhwa18today",
            "pururin",
            "asmhentai",
        )
        private val PRIMARY_HUB_RANK: Map<String, Int> =
            PRIMARY_ADULT_HUB_IDS.withIndex().associate { (i, id) -> id to i }

        const val MAX_CACHED_TITLES = 128
        const val PER_SOURCE_TIMEOUT_MS = 8_000L
        const val SWEEP_CONCURRENCY = 8
        const val NEGATIVE_CACHE_TTL_MS = 10 * 60 * 1000L
        const val PARTIAL_CACHE_TTL_MS = 30 * 60 * 1000L
    }
}
