package com.haise.jiyu.ui.comichome

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comic.ComicResolver
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.util.boundedLruMap
import com.haise.jiyu.util.isExplicitAdultEntry
import com.haise.jiyu.util.normalizeMangaTitle
import com.haise.jiyu.util.prioritizePrefixMatches
import com.haise.jiyu.util.titleMatchesQuery
import com.haise.jiyu.util.report
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import com.haise.jiyu.util.contentTypeIncludes

/**
 * Jedna položka sjednoceného komiksového katalogu - stejný titul nalezený na více
 * zdrojích se zobrazuje jednou (deduplikace přes normalizovaný název).
 * Komiksový protějšek NovelCatalogEntry - stejná sémantika.
 */
data class ComicCatalogEntry(
    val key: String,
    val representative: SManga,
    val sourceCount: Int,
    val sourceNames: List<String>,
    /** Referer pro Coil request obálky - viz NovelCatalogEntry.coverReferer. */
    val coverReferer: String? = null,
)

/**
 * Sjednotí výpisy jednotlivých zdrojů do deduplikovaného katalogu - stejná logika
 * jako mergeNovelEntries (klíč = normalizovaný název, reprezentant = nejlepší
 * rank, kopie bez obálky penalizované).
 */
internal fun mergeComicEntries(
    listings: List<List<Pair<SManga, Int>>>,
    hideAdultEntries: Boolean = true,
): List<ComicCatalogEntry> {
    data class Acc(var best: Pair<SManga, Int>, var count: Int, val names: LinkedHashSet<String>)
    val groups = LinkedHashMap<String, Acc>()
    for (list in listings) {
        for ((manga, rank) in list) {
            if (hideAdultEntries && isExplicitAdultEntry(manga)) continue
            val key = normalizeMangaTitle(manga.title)
            if (key.isBlank()) continue
            val effectiveRank = rank + if (manga.coverUrl.isNullOrBlank()) NO_COVER_RANK_PENALTY else 0
            val acc = groups[key]
            if (acc == null) {
                groups[key] = Acc(manga to effectiveRank, 1, linkedSetOf(manga.sourceId))
            } else {
                acc.count++
                acc.names += manga.sourceId
                if (effectiveRank < acc.best.second) acc.best = manga to effectiveRank
            }
        }
    }
    return groups.entries
        .sortedWith(compareBy({ it.value.best.second }, { -it.value.count }))
        .take(MAX_CATALOG_ITEMS)
        .map { (key, acc) ->
            ComicCatalogEntry(
                key = key,
                representative = acc.best.first,
                sourceCount = acc.count,
                sourceNames = acc.names.toList(),
            )
        }
}

private const val MAX_CATALOG_ITEMS = 120
private const val NO_COVER_RANK_PENALTY = 10_000

/**
 * Jedna položka feedu "Aktualizace" na Komiks Domů - nejnovější číslo/kapitola
 * titulu dohledaná přes getChapterList zdroje reprezentanta. Vizuální obdoba
 * ComicK chapter updates feedu.
 */
data class ComicChapterUpdate(
    val key: String,
    val manga: SManga,
    val chapterName: String,
    val chapterNumber: Float,
    val dateUpload: Long,
    val sourceName: String,
    val sourceCount: Int,
    val coverReferer: String?,
)

@HiltViewModel
class ComicHomeViewModel @Inject constructor(
    private val sourceManager: SourceManager,
    private val repository: MangaRepository,
) : ViewModel() {

    private val _items = MutableStateFlow<List<ComicCatalogEntry>>(emptyList())
    val items: StateFlow<List<ComicCatalogEntry>> = _items.asStateFlow()

    /** Katalog ve variantě "Nejnovější" - viz NovelHomeViewModel.latestItems. */
    private val _latestItems = MutableStateFlow<List<ComicCatalogEntry>>(emptyList())
    val latestItems: StateFlow<List<ComicCatalogEntry>> = _latestItems.asStateFlow()

    private val _latestLoading = MutableStateFlow(false)
    val latestLoading: StateFlow<Boolean> = _latestLoading.asStateFlow()

    private val _updates = MutableStateFlow<List<ComicChapterUpdate>>(emptyList())
    val updates: StateFlow<List<ComicChapterUpdate>> = _updates.asStateFlow()

    private val _updatesLoading = MutableStateFlow(false)
    val updatesLoading: StateFlow<Boolean> = _updatesLoading.asStateFlow()

    private val _showLatest = MutableStateFlow(false)
    val showLatest: StateFlow<Boolean> = _showLatest.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _failedSources = MutableStateFlow(0)
    val failedSources: StateFlow<Int> = _failedSources.asStateFlow()

    private var feedJob: Job? = null
    private var searchJob: Job? = null
    private var latestJob: Job? = null
    private var updatesJob: Job? = null
    private var enrichJob: Job? = null

    /** Cachovaný popular feed - zavření hledání (clearSearch) ho vrátí okamžitě v 0 ms bez stahování celého Domů znovu. */
    @Volatile private var cachedPopularItems: List<ComicCatalogEntry> = emptyList()

    private class TimedSearch(val items: List<ComicCatalogEntry>, val fetchedAtMs: Long)
    private val searchCache = boundedLruMap<String, TimedSearch>(MAX_CACHED_SEARCHES)
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    init { loadFeed() }

    /** Agregovaný Komiks režim je JEN pro aktivní anglické comic zdroje (rozbité `!isBroken`
     * se přeskakují) seřazené s hlavními rychlými huby vpředu. */
    private suspend fun comicSources() = sourceManager.getAll()
        .filter { !it.isBroken && contentTypeIncludes(it.contentType, "COMIC") && it.language.lowercase().startsWith("en") && !it.isAdult }
        .sortedBy { PRIMARY_HUB_RANK[it.id] ?: Int.MAX_VALUE }

    private fun mergeWithReferer(listings: List<List<Pair<SManga, Int>>>): List<ComicCatalogEntry> =
        mergeComicEntries(listings).map { entry ->
            entry.copy(coverReferer = sourceManager.getByIdSync(entry.representative.sourceId)?.homepageUrl)
        }

    fun setShowLatest(latest: Boolean) { _showLatest.value = latest }

    fun loadFeed(force: Boolean = false) {
        searchJob?.cancel()
        feedJob?.cancel()
        latestJob?.cancel()
        updatesJob?.cancel()
        enrichJob?.cancel()
        if (force) {
            cachedPopularItems = emptyList()
            synchronized(searchCache) { searchCache.clear() }
        }
        feedJob = viewModelScope.launch {
            _loading.value = true
            _query.value = ""
            _failedSources.value = 0
            try {
                val sources = comicSources()
                val listings = java.util.concurrent.CopyOnWriteArrayList<List<Pair<SManga, Int>>>()
                coroutineScope {
                    val semaphore = Semaphore(MAX_CONCURRENT_SOURCES)
                    sources.map { source ->
                        async {
                            val list = semaphore.withPermit {
                                try {
                                    withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                                        InteractiveChallengePolicy.noSolve {
                                            repository.getPopular(source.id, 1, MangaFilter(), force)
                                        }
                                    }?.take(PER_SOURCE_FEED_LIMIT)
                                        ?.mapIndexed { index, m -> m to index }
                                        .orEmpty()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    _failedSources.update { it + 1 }
                                    e.report("comichome:feed:${source.id}")
                                    emptyList()
                                }
                            }
                            if (list.isNotEmpty()) {
                                listings.add(list)
                                val merged = mergeWithReferer(listings.toList())
                                cachedPopularItems = merged
                                _items.value = merged
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                if (feedJob === coroutineContext.job) _loading.value = false
            }
        }
        latestJob = viewModelScope.launch { loadLatestFeed(force) }
    }

    private suspend fun loadLatestFeed(force: Boolean) {
        _latestLoading.value = true
        _latestItems.value = emptyList()
        try {
            val sources = comicSources().filter { "latest" in it.availableSorts }
            val listings = java.util.concurrent.CopyOnWriteArrayList<List<Pair<SManga, Int>>>()
            coroutineScope {
                val semaphore = Semaphore(MAX_CONCURRENT_SOURCES)
                sources.map { source ->
                    async {
                        val list = semaphore.withPermit {
                            try {
                                withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                                    InteractiveChallengePolicy.noSolve {
                                        repository.getPopular(source.id, 1, MangaFilter(sortBy = "latest"), force)
                                    }
                                }?.take(PER_SOURCE_FEED_LIMIT)
                                    ?.mapIndexed { index, m -> m to index }
                                    .orEmpty()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                _failedSources.update { it + 1 }
                                e.report("comichome:latest:${source.id}")
                                emptyList()
                            }
                        }
                        if (list.isNotEmpty()) {
                            listings.add(list)
                            _latestItems.value = mergeComicEntries(listings.toList()).map { entry ->
                                entry.copy(coverReferer = sourceManager.getByIdSync(entry.representative.sourceId)?.homepageUrl)
                            }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            if (latestJob === currentCoroutineContext().job) _latestLoading.value = false
        }
        loadUpdatesFeed()
        enrichTopEntries()
    }

    /**
     * Dotáhne detaily top položek, kterým listingy nenesly žánry/status - bez
     * toho by Domů sekce (Dokončené, žánrové řady) u komiksů zůstaly prázdné,
     * protože comic listingy tahle metadata většinou nemají. Jde přes sdílenou
     * details cache repository (zadny DB zapis), bounded semafor + timeout.
     * Položky, co metadata uz maji (napi. z listing API), se preskakuji.
     */
    private fun enrichTopEntries() {
        enrichJob?.cancel()
        enrichJob = viewModelScope.launch {
            val union = (_items.value + _latestItems.value).distinctBy { it.key }
            val targets = union
                .filter { it.representative.genres.isEmpty() && it.representative.status == null }
                .take(ENRICH_LIMIT)
            if (targets.isEmpty()) return@launch
            coroutineScope {
                val semaphore = Semaphore(ENRICH_CONCURRENT)
                targets.map { entry ->
                    async {
                        val details = semaphore.withPermit {
                            try {
                                withTimeoutOrNull(ENRICH_TIMEOUT_MS) {
                                    InteractiveChallengePolicy.noSolve {
                                        repository.fetchDetails(entry.representative)
                                    }
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                e.report("comichome:enrich:${entry.representative.sourceId}")
                                null
                            }
                        }
                        if (details != null) applyDetails(entry.key, details)
                    }
                }.awaitAll()
            }
        }
    }

    private fun applyDetails(key: String, details: SManga) {
        fun patch(list: List<ComicCatalogEntry>) = list.map { e ->
            if (e.key != key) e else e.copy(
                representative = details.copy(
                    // Detail muze mit slabsi/zadnou obalku - drz lepsi variantu.
                    coverUrl = details.coverUrl ?: e.representative.coverUrl,
                    title = details.title.ifBlank { e.representative.title },
                ),
            )
        }
        cachedPopularItems = patch(cachedPopularItems)
        if (_query.value.isBlank()) _items.update(::patch)
        _latestItems.update(::patch)
    }

    private fun loadUpdatesFeed() {
        updatesJob?.cancel()
        updatesJob = viewModelScope.launch {
            _updatesLoading.value = true
            _updates.value = emptyList()
            try {
                val candidates = _latestItems.value.take(UPDATES_FEED_LIMIT)
                val collected = java.util.concurrent.CopyOnWriteArrayList<ComicChapterUpdate>()
                coroutineScope {
                    val semaphore = Semaphore(MAX_CONCURRENT_SOURCES)
                    candidates.map { entry ->
                        async {
                            val update = semaphore.withPermit {
                                try {
                                    withTimeoutOrNull(UPDATES_TIMEOUT_MS) {
                                        InteractiveChallengePolicy.noSolve {
                                            val source = sourceManager.getByIdSync(entry.representative.sourceId)
                                                ?.takeIf { !it.isBroken } ?: return@noSolve null
                                            val newest = source.getChapterList(entry.representative).maxByOrNull { it.dateUpload } ?: return@noSolve null
                                            ComicChapterUpdate(
                                                key = entry.key,
                                                manga = entry.representative,
                                                chapterName = newest.name,
                                                chapterNumber = newest.chapterNumber,
                                                dateUpload = newest.dateUpload,
                                                sourceName = source.name,
                                                sourceCount = entry.sourceCount,
                                                coverReferer = entry.coverReferer,
                                            )
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    e.report("comichome:updates:${entry.representative.sourceId}")
                                    null
                                }
                            }
                            if (update != null) {
                                collected.add(update)
                                _updates.value = collected.toList()
                            }
                        }
                    }.awaitAll()
                }
            } finally {
                if (updatesJob === coroutineContext.job) _updatesLoading.value = false
            }
        }
    }

    fun search(q: String) {
        val trimmed = q.trim()
        if (trimmed.isBlank()) return
        _query.value = trimmed
        searchJob?.cancel()
        // Feed zapisuje do stejného seznamu - pomalý zdroj by výsledky hledání přepsal populárními tituly.
        feedJob?.cancel()
        enrichJob?.cancel()
        val cacheKey = trimmed.lowercase()
        val cached = synchronized(searchCache) { searchCache[cacheKey] }
            ?.takeIf { nowMs() - it.fetchedAtMs < SEARCH_CACHE_TTL_MS }
        if (cached != null) {
            _searching.value = false
            _items.value = cached.items
            return
        }
        // Vynulovat items - jinak se behem hledani ukazuje jako "vysledky" stary
        // popular feed, a kdyz nic nematchuje, zustane viset misto empty stavu.
        _items.value = emptyList()
        searchJob = viewModelScope.launch {
            _searching.value = true
            try {
                val sources = comicSources()
                val semaphore = Semaphore(MAX_CONCURRENT_SOURCES)
                val listings = java.util.concurrent.CopyOnWriteArrayList<List<Pair<SManga, Int>>>()
                coroutineScope {
                    sources.map { source ->
                        async {
                            val list = semaphore.withPermit {
                                try {
                                    withTimeoutOrNull(PER_SOURCE_TIMEOUT_MS) {
                                        InteractiveChallengePolicy.noSolve {
                                            repository.search(source.id, trimmed, 1, MangaFilter())
                                        }
                                    }?.filter { titleMatchesQuery(it.title, trimmed) }
                                        ?.take(PER_SOURCE_SEARCH_LIMIT)
                                        ?.mapIndexed { index, m -> m to index }
                                        .orEmpty()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    e.report("comichome:search:${source.id}")
                                    emptyList()
                                }
                            }
                            if (list.isNotEmpty()) {
                                listings.add(list)
                                _items.value = prioritizePrefixMatches(mergeWithReferer(listings.toList()), trimmed) {
                                    it.representative.title
                                }
                            }
                        }
                    }.awaitAll()
                }
                val finalItems = _items.value
                if (finalItems.isNotEmpty()) {
                    synchronized(searchCache) { searchCache[cacheKey] = TimedSearch(finalItems, nowMs()) }
                }
            } finally {
                if (searchJob === coroutineContext.job) _searching.value = false
            }
        }
    }

    /** Zavření hledání: obnoví už načtený popular feed v 0 ms bez stahování celého Domů znovu. */
    fun clearSearch() {
        searchJob?.cancel()
        _searching.value = false
        _query.value = ""
        val cached = cachedPopularItems
        if (cached.isNotEmpty()) {
            _items.value = cached
            _loading.value = false
        } else {
            loadFeed()
        }
    }

    private companion object {
        val PRIMARY_HUB_RANK: Map<String, Int> =
            ComicResolver.PRIMARY_COMIC_HUB_IDS.withIndex().associate { (i, id) -> id to i }
        const val MAX_CONCURRENT_SOURCES = 8
        const val PER_SOURCE_TIMEOUT_MS = 10_000L
        const val UPDATES_TIMEOUT_MS = 8_000L
        const val PER_SOURCE_FEED_LIMIT = 15
        const val PER_SOURCE_SEARCH_LIMIT = 10
        const val UPDATES_FEED_LIMIT = 12
        const val ENRICH_LIMIT = 16
        const val ENRICH_CONCURRENT = 4
        const val ENRICH_TIMEOUT_MS = 10_000L
        const val MAX_CACHED_SEARCHES = 32
        const val SEARCH_CACHE_TTL_MS = 2L * 60 * 1000L
    }
}
