package com.haise.jiyu.ui.novelhome

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.source.novel.NovelResolver
import com.haise.jiyu.util.boundedLruMap
import com.haise.jiyu.util.isExplicitAdultEntry
import com.haise.jiyu.util.normalizeMangaTitle
import com.haise.jiyu.util.prioritizePrefixMatches
import com.haise.jiyu.util.stripMediaFormatSuffixes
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
 * Jedna položka sjednoceného novelového katalogu - stejný titul nalezený na více
 * zdrojích se zobrazuje jednou (deduplikace přes normalizovaný název).
 *
 * [representative] je konkrétní SManga kopie použitá pro obálku/název v gridu.
 * Po kliku NEotvíráme přímo její detail - místo toho jde cesta přes
 * NovelResolver, který titul dohledá ve všech novel zdrojích a vybere nejlepší
 * kopii (ta z listingu nemusí být ta s nejvíc kapitolami).
 */
data class NovelCatalogEntry(
    val key: String,
    val representative: SManga,
    val sourceCount: Int,
    val sourceNames: List<String>,
    /** Referer pro Coil request obálky - hodně novel webů bez něj hotlink blokuje
     * (karta pak padá na placeholder). Bere se z homepageUrl zdroje reprezentanta. */
    val coverReferer: String? = null,
)

/**
 * Sjednotí výpisy jednotlivých zdrojů do deduplikovaného katalogu. Klíč =
 * normalizovaný název; reprezentant = kopie s nejlepším rankem (pozice ve
 * výpisu svého zdroje), u shody ta s obálkou. Řazení: nejlepší rank napříč
 * zdroji, pak počet zdrojů, kde titul existuje (víc kopií = spolehlivější).
 */
internal fun mergeNovelEntries(
    listings: List<List<Pair<SManga, Int>>>,
    hideAdultEntries: Boolean = true,
): List<NovelCatalogEntry> {
    data class Acc(var best: Pair<SManga, Int>, var count: Int, val names: LinkedHashSet<String>)
    val groups = LinkedHashMap<String, Acc>()
    for (list in listings) {
        for ((manga, rank) in list) {
            if (hideAdultEntries && isExplicitAdultEntry(manga)) continue
            val strippedTitle = stripMediaFormatSuffixes(manga.title)
            val key = normalizeMangaTitle(strippedTitle)
            if (key.isBlank()) continue
            // Kopie BEZ obalky se chova, jako by mela o [NO_COVER_RANK_PENALTY] horsi rank -
            // jinak reprezentantem skoncila karta, ktera nikdy nenacte cover (source listing
            // coverUrl nenaplňuje / host blokuje hotlink) a grid je plny placeholderu.
            val effectiveRank = rank + if (manga.coverUrl.isNullOrBlank()) NO_COVER_RANK_PENALTY else 0
            val candidateHasSuffix = strippedTitle != manga.title.trim()
            val acc = groups[key]
            if (acc == null) {
                groups[key] = Acc(manga to effectiveRank, 1, linkedSetOf(manga.sourceId))
            } else {
                acc.count++
                acc.names += manga.sourceId
                val bestTitle = acc.best.first.title.trim()
                val bestHasSuffix = stripMediaFormatSuffixes(bestTitle) != bestTitle
                val betterRank = effectiveRank < acc.best.second
                val cleanerTie = effectiveRank == acc.best.second && bestHasSuffix && !candidateHasSuffix
                if (betterRank || cleanerTie) acc.best = manga to effectiveRank
            }
        }
    }
    return groups.entries
        .sortedWith(compareBy({ it.value.best.second }, { -it.value.count }))
        .take(MAX_CATALOG_ITEMS)
        .map { (key, acc) ->
            NovelCatalogEntry(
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
 * Jedna položka feedu "Aktualizace" na Novela Domů - nejnovější kapitola titulu
 * dohledaná pres getChapterList zdroje reprezentanta (latest sweep urči, KDE se
 * nedavno neco pridalo; chapter list pak presne cislo+datum). Vizuální obdoba
 * ComicK chapter updates feedu.
 */
data class NovelChapterUpdate(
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
class NovelHomeViewModel @Inject constructor(
    private val sourceManager: SourceManager,
    private val repository: MangaRepository,
) : ViewModel() {

    private val _items = MutableStateFlow<List<NovelCatalogEntry>>(emptyList())
    val items: StateFlow<List<NovelCatalogEntry>> = _items.asStateFlow()

    /** Katalog ve variantě "Nejnovější" (sweep se sortBy=latest u zdrojů, co řazení
     * umí) - druhá polovina přepínače na Domů a obsah Katalogu v latest módu. */
    private val _latestItems = MutableStateFlow<List<NovelCatalogEntry>>(emptyList())
    val latestItems: StateFlow<List<NovelCatalogEntry>> = _latestItems.asStateFlow()

    private val _latestLoading = MutableStateFlow(false)
    val latestLoading: StateFlow<Boolean> = _latestLoading.asStateFlow()

    /** Feed posledních kapitol (viz [NovelChapterUpdate]) pro sekci Aktualizace. */
    private val _updates = MutableStateFlow<List<NovelChapterUpdate>>(emptyList())
    val updates: StateFlow<List<NovelChapterUpdate>> = _updates.asStateFlow()

    private val _updatesLoading = MutableStateFlow(false)
    val updatesLoading: StateFlow<Boolean> = _updatesLoading.asStateFlow()

    /** false = sekce/katalog ukazují Populární sweep, true = Nejnovější sweep. */
    private val _showLatest = MutableStateFlow(false)
    val showLatest: StateFlow<Boolean> = _showLatest.asStateFlow()

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /** Kolik zdrojů se nepodařilo načíst (rate-limit/timeout/CF) - info chip. */
    private val _failedSources = MutableStateFlow(0)
    val failedSources: StateFlow<Int> = _failedSources.asStateFlow()

    private var feedJob: Job? = null
    private var searchJob: Job? = null
    private var latestJob: Job? = null
    private var updatesJob: Job? = null
    private var enrichJob: Job? = null

    /** Cachovaný popular feed - zavření hledání (clearSearch) ho vrátí okamžitě v 0 ms bez stahování celého Domů znovu. */
    @Volatile private var cachedPopularItems: List<NovelCatalogEntry> = emptyList()

    private class TimedSearch(val items: List<NovelCatalogEntry>, val fetchedAtMs: Long)
    private val searchCache = boundedLruMap<String, TimedSearch>(MAX_CACHED_SEARCHES)
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    init { loadFeed() }

    /** Agregovaný Novela režim je JEN pro aktivní anglické novel zdroje (rozbité `!isBroken`
     * se přeskakují) seřazené s hlavními rychlými huby vpředu. */
    private suspend fun novelSources() = sourceManager.getAll()
        .filter { !it.isBroken && contentTypeIncludes(it.contentType, "NOVEL") && it.language.lowercase().startsWith("en") && !it.isAdult }
        .sortedBy { PRIMARY_HUB_RANK[it.id] ?: Int.MAX_VALUE }

    /** Dosud nasbírané výpisy -> merge + doplnění cover refereru ze zdroje reprezentanta. */
    private fun mergeWithReferer(listings: List<List<Pair<SManga, Int>>>): List<NovelCatalogEntry> =
        mergeNovelEntries(listings).map { entry ->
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
                val sources = novelSources()
                // Per-source výstup: List<Pair<SManga, rank ve výpisu zdroje>>.
                // Výsledky se do gridu emitují INKREMENTÁLNĚ - jakmile doběhne každý zdroj,
                // hned se přemerže a překreslí katalog.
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
                                    e.report("novelhome:feed:${source.id}")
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
        // Latest sweep + z nej postavený feed Aktualizace běží paralelně vedle
        // popular sweepu - Domů sekce se plní průběžně stejně jako katalog.
        latestJob = viewModelScope.launch { loadLatestFeed(force) }
    }

    /** Sweep "Nejnovější" - jen zdroje, co umí sortBy=latest (jinak by listing
     * vracel popular a sekce lhala). Po dokončení spustí build feedu Aktualizace. */
    private suspend fun loadLatestFeed(force: Boolean) {
        _latestLoading.value = true
        _latestItems.value = emptyList()
        try {
            val sources = novelSources().filter { "latest" in it.availableSorts }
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
                                e.report("novelhome:latest:${source.id}")
                                emptyList()
                            }
                        }
                        if (list.isNotEmpty()) {
                            listings.add(list)
                            _latestItems.value = mergeNovelEntries(listings.toList()).map { entry ->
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
     * Dotáhne detaily top položek, kterým listingy nenesly žánry/status - část
     * novel zdrojů je plní už v listingu (NovelBuddy), jiné až v detailu; bez
     * enrichmentu by Domů sekce (Dokončené, žánrové řady) byly řídké. Jde přes
     * sdílenou details cache repository (žádný DB zápis), bounded semafor +
     * timeout. Položky, co metadata už mají, se přeskakují.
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
                                e.report("novelhome:enrich:${entry.representative.sourceId}")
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
        fun patch(list: List<NovelCatalogEntry>) = list.map { e ->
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

    /** Aktualizace: z nejčerstvějších titulů latest sweepu dotažeme seznamy kapitol
     * a vezmeme z nich nejnovější - výsledek = ComicK-styl feed "Ch.N · před X h".
     * Emituje se inkrementálně, pořadí drží rank latest sweepu (≈ chronologii). */
    private fun loadUpdatesFeed() {
        updatesJob?.cancel()
        updatesJob = viewModelScope.launch {
            _updatesLoading.value = true
            _updates.value = emptyList()
            try {
                val candidates = _latestItems.value.take(UPDATES_FEED_LIMIT)
                val collected = java.util.concurrent.CopyOnWriteArrayList<NovelChapterUpdate>()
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
                                            NovelChapterUpdate(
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
                                    e.report("novelhome:updates:${entry.representative.sourceId}")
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

    /** Sjednocené hledání napříč aktivními EN novel zdroji (hlavní huby vpředu + 2min cache). */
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
                val sources = novelSources()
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
                                    e.report("novelhome:search:${source.id}")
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
            NovelResolver.PRIMARY_NOVEL_HUB_IDS.withIndex().associate { (i, id) -> id to i }
        const val MAX_CONCURRENT_SOURCES = 8
        const val PER_SOURCE_TIMEOUT_MS = 10_000L
        const val UPDATES_TIMEOUT_MS = 8_000L
        const val PER_SOURCE_FEED_LIMIT = 15
        const val PER_SOURCE_SEARCH_LIMIT = 10
        /** Kolik nejčerstvějších titulů z latest sweepu dostane dotažený seznam kapitol (12 = 6 řádků). */
        const val UPDATES_FEED_LIMIT = 12
        const val ENRICH_LIMIT = 16
        const val ENRICH_CONCURRENT = 4
        const val ENRICH_TIMEOUT_MS = 10_000L
        const val MAX_CACHED_SEARCHES = 32
        const val SEARCH_CACHE_TTL_MS = 2L * 60 * 1000L
    }
}
