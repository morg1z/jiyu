package com.haise.jiyu.ui.comickhome

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comick.ComicKGenreOption
import com.haise.jiyu.source.comick.ComicKSearchFilters
import com.haise.jiyu.source.comick.ComicKSource
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.util.prioritizePrefixMatches
import com.haise.jiyu.util.report
import com.haise.jiyu.util.toFriendlyMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * ComicK "Procházet" s plnou sadou filtrů (žánry/tagy/demografie/typ/status/
 * content rating/min. kapitol/rok) - viz [ComicKSource.searchAdvanced], kde je
 * seznam ověřených parametrů. Znovupoužívá [ComicKSectionViewModel]'s openManga
 * vzor pro otevírání titulu do knihovny/detailu.
 */
@OptIn(FlowPreview::class)
@HiltViewModel
class ComicKBrowseViewModel @Inject constructor(
    private val savedStateHandle: androidx.lifecycle.SavedStateHandle,
    private val comicKSource: ComicKSource,
    private val repository: MangaRepository,
    settings: SettingsRepository,
) : ViewModel() {

    /** Skryje Suggestive/Erotica možnosti ve filtru content ratingu, když má appka vypnuté 18+ zdroje. */
    val showAdultContent: StateFlow<Boolean> = settings.showAdultSources
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val settingsRepository = settings

    /** Automaticky zaznamenaná historie hledání - viz [SettingsRepository.comickSearchHistory]. */
    val searchHistory: StateFlow<List<String>> = settings.comickSearchHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // JIYU-52: dotaz persistovany v SavedStateHandle - po process death se obnovi
    // a init loadFirstPage() rovnou nacte vysledky pro nej (ne prazdnou katalogovou stranku).
    private val _query = MutableStateFlow(savedStateHandle.get<String>("browseQuery").orEmpty())
    val query: StateFlow<String> = _query.asStateFlow()

    private val _filters = MutableStateFlow(ComicKSearchFilters())
    val filters: StateFlow<ComicKSearchFilters> = _filters.asStateFlow()

    private val _genreOptions = MutableStateFlow<List<ComicKGenreOption>>(emptyList())
    val genreOptions: StateFlow<List<ComicKGenreOption>> = _genreOptions.asStateFlow()

    private val _results = MutableStateFlow<List<SManga>>(emptyList())
    val results: StateFlow<List<SManga>> = _results.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    /** true při načítání 1. stránky nového dotazu/filtru nad existujícím seznamem (zamezí probliknutí prázdné obrazovky). */
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /** Zvyšuje se při každém nahrazení 1. stránky - UI podle něj spolehlivě vrátí scroll na začátek. */
    private val _resultsGeneration = MutableStateFlow(0)
    val resultsGeneration: StateFlow<Int> = _resultsGeneration.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _hasMore = MutableStateFlow(true)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    private val _loadMoreError = MutableStateFlow<String?>(null)
    val loadMoreError: StateFlow<String?> = _loadMoreError.asStateFlow()

    private val _openingManga = MutableStateFlow<SManga?>(null)
    val openingManga: StateFlow<SManga?> = _openingManga.asStateFlow()

    private val _openError = MutableStateFlow<String?>(null)
    val openError: StateFlow<String?> = _openError.asStateFlow()

    private data class SearchRequestKey(val query: String, val filters: ComicKSearchFilters)

    private var page = 1
    private var catalogMode = false
    private var catalogInitialized = false
    private var lastRequestedKey: SearchRequestKey? = null

    // Bez trackovaneho jobu se loadFirstPage() zavolane behem rozbehnuteho searchAdvanced
    // zastavilo na "if (_loading.value) return" v loadMore() - vysledky se uz vycistily,
    // ale novy request se nespustil a obrazovka zustala prazdna az do dalsiho pokusu
    // (audit - napr. prepsani dotazu behem leticiho hledani nebo rychly applyFilters).
    private var searchJob: kotlinx.coroutines.Job? = null

    init {
        // Záměrně nespouštíme katalog + /genre hned v init: ComicKHomeScreen drží
        // instanci pro inline hledání i když lupa není otevřená, takže by každý start
        // Domů zbytečně pálil 2 extra API requesty navíc k /top a /chapter.
        // Samotná obrazovka Procházet volá [ensureCatalogLoaded].
        viewModelScope.launch {
            _query
                .drop(1)
                .map { it.trim() }
                .distinctUntilChanged()
                .debounce(SEARCH_DEBOUNCE_MS)
                .collect { trimmed ->
                    if (!catalogMode && trimmed.isEmpty()) {
                        clearInlineResults()
                        return@collect
                    }
                    val key = SearchRequestKey(trimmed, _filters.value)
                    // Zamezí duplicitnímu API dotazu 250 ms po explicitním submitu / výběru z historie.
                    if (key == lastRequestedKey && (_loading.value || _error.value == null)) {
                        return@collect
                    }
                    loadFirstPage(bypassCache = false)
                }
        }
    }

    /** Aktivuje katalogový režim obrazovky Procházet (idempotentně načte 1. stránku + taxonomie žánrů). */
    fun ensureCatalogLoaded() {
        catalogMode = true
        if (catalogInitialized) return
        catalogInitialized = true
        loadFirstPage(bypassCache = false)
        viewModelScope.launch {
            try {
                _genreOptions.value = comicKSource.getGenreList()
            } catch (e: Exception) {
                e.report("comickbrowse:getGenreList")
            }
        }
    }

    fun setQuery(text: String) {
        _query.value = text
        savedStateHandle["browseQuery"] = text
        if (!catalogMode && text.isBlank()) {
            clearInlineResults()
        }
    }

    /** Vyčistí inline vyhledávání na ComicK Domů bez zbytečného síťového dotazu na prázdný katalog. */
    fun clearInlineSearch() {
        _query.value = ""
        savedStateHandle["browseQuery"] = ""
        clearInlineResults()
    }

    private fun clearInlineResults() {
        searchJob?.cancel()
        lastRequestedKey = null
        page = 1
        _loading.value = false
        _refreshing.value = false
        _results.value = emptyList()
        _error.value = null
        _loadMoreError.value = null
        _hasMore.value = false
    }

    fun search() {
        val trimmed = _query.value.trim()
        if (!catalogMode && trimmed.isEmpty()) {
            clearInlineResults()
            return
        }
        recordHistory()
        val key = SearchRequestKey(trimmed, _filters.value)
        // Explicitní opakovaný submit stejného dotazu / retry po chybě obejde krátkodobou cache.
        val bypassCache = _error.value != null || key == lastRequestedKey
        loadFirstPage(bypassCache = bypassCache)
    }

    /** Zaznamená aktuální dotaz do historie - viz [searchHistory]. Volá se při odeslání
     * hledání (Enter/IME) a při otevření mangy z rozepsaného hledání ([openManga]), tedy
     * v obou reálných místech, kde uživatel dotaz "potvrdí". Prázdný dotaz se nezaznamenává. */
    private fun recordHistory() {
        val q = _query.value.trim()
        if (q.isBlank()) return
        viewModelScope.launch { settingsRepository.addComickSearchHistory(q) }
    }

    fun removeHistoryItem(query: String) {
        viewModelScope.launch { settingsRepository.removeComickSearchHistory(query) }
    }

    /** Vyplní dotaz z historie a rovnou spustí hledání (bez duplicitního debounce dotazu). */
    fun useHistoryItem(query: String) {
        _query.value = query
        savedStateHandle["browseQuery"] = query
        recordHistory()
        loadFirstPage(bypassCache = false)
    }

    fun applyFilters(newFilters: ComicKSearchFilters) {
        _filters.value = newFilters
        loadFirstPage(bypassCache = false)
    }

    fun clearFilters() {
        _filters.value = ComicKSearchFilters(sortBy = _filters.value.sortBy)
        loadFirstPage(bypassCache = false)
    }

    private fun loadFirstPage(bypassCache: Boolean = false) {
        val trimmed = _query.value.trim()
        lastRequestedKey = SearchRequestKey(trimmed, _filters.value)
        page = 1
        _error.value = null
        _loadMoreError.value = null
        _hasMore.value = true
        // Zrus rozbehnuty request stare stranky/dotazu a vynuluj _loading synchronne,
        // protoze finally zruseneho jobu bezi asynchronne a jinak by loadMore() hned skoncilo.
        searchJob?.cancel()
        _loading.value = false
        _refreshing.value = _results.value.isNotEmpty()
        loadMore(isFirstPage = true, bypassCache = bypassCache)
    }

    fun retryLoadMore() {
        _loadMoreError.value = null
        loadMore(isFirstPage = false, bypassCache = true)
    }

    fun loadMore() = loadMore(isFirstPage = false, bypassCache = false)

    private fun loadMore(isFirstPage: Boolean, bypassCache: Boolean) {
        if (_loading.value || (!_hasMore.value && !isFirstPage)) return
        val requestPage = if (isFirstPage) 1 else page
        searchJob = viewModelScope.launch {
            _loading.value = true
            _loadMoreError.value = null
            try {
                val f = _filters.value.copy(query = _query.value.trim())
                val next = comicKSource.searchAdvanced(requestPage, f, bypassCache = bypassCache)
                if (isFirstPage) {
                    val deduped = next.distinctBy { it.sourceId + it.url }
                    val ranked = if (f.query.isNotEmpty()) {
                        prioritizePrefixMatches(deduped, f.query) { it.title }
                    } else {
                        deduped
                    }
                    _results.value = ranked
                    _resultsGeneration.value++
                    _hasMore.value = ranked.isNotEmpty()
                    page = if (ranked.isNotEmpty()) 2 else 1
                } else if (next.isEmpty()) {
                    _hasMore.value = false
                } else {
                    val existingKeys = _results.value.mapTo(HashSet()) { it.sourceId + it.url }
                    val fresh = next
                        .distinctBy { it.sourceId + it.url }
                        .filterNot { (it.sourceId + it.url) in existingKeys }
                    val rankedFresh = if (f.query.isNotEmpty()) {
                        prioritizePrefixMatches(fresh, f.query) { it.title }
                    } else {
                        fresh
                    }
                    _hasMore.value = rankedFresh.isNotEmpty()
                    if (_hasMore.value) {
                        _results.value = _results.value + rankedFresh
                        page++
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Zruseny request (nove hledani / novy filtr) neni chyba - nesmi se reportovat
                // ani psat _error, kdyz uzivatelovi rezultaty muze prave zobrazovat novy job.
                throw e
            } catch (e: Exception) {
                e.report("comickbrowse:searchAdvanced")
                if (isFirstPage) {
                    _results.value = emptyList()
                    _error.value = e.toFriendlyMessage()
                } else if (_results.value.isEmpty()) {
                    _error.value = e.toFriendlyMessage()
                } else {
                    _loadMoreError.value = e.toFriendlyMessage()
                }
            } finally {
                // Zruseny STARY search nesmi vynulovat loading NOVEHO jobu.
                if (searchJob === coroutineContext.job) {
                    _loading.value = false
                    _refreshing.value = false
                }
            }
        }
    }

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 180L
    }

    fun openManga(manga: SManga, onOpened: (String) -> Unit) {
        if (_openingManga.value != null) return
        recordHistory()
        _openingManga.value = manga
        viewModelScope.launch {
            try {
                val id = repository.registerPreview(manga)
                onOpened(id)
            } catch (e: Exception) {
                e.report("comickbrowse:openManga")
                _openError.value = e.toFriendlyMessage()
            } finally {
                _openingManga.value = null
            }
        }
    }

    fun clearOpenError() { _openError.value = null }
}
