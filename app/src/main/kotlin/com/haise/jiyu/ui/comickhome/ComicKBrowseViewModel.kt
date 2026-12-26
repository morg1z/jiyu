package com.haise.jiyu.ui.comickhome

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comick.ComicKGenreOption
import com.haise.jiyu.source.comick.ComicKSearchFilters
import com.haise.jiyu.source.comick.ComicKSource
import com.haise.jiyu.settings.SettingsRepository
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

    private var page = 1

    // Bez trackovaneho jobu se loadFirstPage() zavolane behem rozbehnuteho searchAdvanced
    // zastavilo na "if (_loading.value) return" v loadMore() - vysledky se uz vycistily,
    // ale novy request se nespustil a obrazovka zustala prazdna az do dalsiho pokusu
    // (audit - napr. prepsani dotazu behem leticiho hledani nebo rychly applyFilters).
    private var searchJob: kotlinx.coroutines.Job? = null

    init {
        loadFirstPage()
        viewModelScope.launch {
            try {
                _genreOptions.value = comicKSource.getGenreList()
            } catch (e: Exception) {
                e.report("comickbrowse:getGenreList")
            }
        }
        // Zive hledani za psani (jako napoveda primo na comick.io - viz api.comick.dev/
        // v1.0/search, kterou tam vola kazdy keystroke) - drive setQuery() jen menilo
        // text pole a novy vysledek se natahnul az po explicitnim submitu/Enteru, takze
        // seznam pod polem behem psani zustaval na starych vysledcich. drop(1) preskoci
        // pocatecni prazdnou hodnotu (tu uz resi loadFirstPage() vyse), debounce necha
        // dopsat kratkou pauzu pred dalsim pozadavkem, aby appka nebombardovala API
        // pri kazdem jednom pismenu.
        viewModelScope.launch {
            _query.drop(1).distinctUntilChanged().debounce(350).collect { loadFirstPage() }
        }
    }

    fun setQuery(text: String) {
        _query.value = text
        savedStateHandle["browseQuery"] = text
    }

    fun search() {
        recordHistory()
        loadFirstPage()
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

    /** Vyplní dotaz z historie a rovnou spustí hledání - viz [ComicKBrowseScreen]. */
    fun useHistoryItem(query: String) {
        _query.value = query
        search()
    }

    fun applyFilters(newFilters: ComicKSearchFilters) {
        _filters.value = newFilters
        loadFirstPage()
    }

    fun clearFilters() {
        _filters.value = ComicKSearchFilters(sortBy = _filters.value.sortBy)
        loadFirstPage()
    }

    private fun loadFirstPage() {
        page = 1
        _results.value = emptyList()
        _error.value = null
        _loadMoreError.value = null
        _hasMore.value = true
        // Zrus rozbehnuty request stare stranky/dotazu a vynuluj _loading synchronne,
        // protoze finally zruseneho jobu bezi asynchronne a jinak by loadMore() hned skoncilo.
        searchJob?.cancel()
        _loading.value = false
        loadMore()
    }

    fun retryLoadMore() {
        _loadMoreError.value = null
        loadMore()
    }

    fun loadMore() {
        if (_loading.value || !_hasMore.value) return
        searchJob = viewModelScope.launch {
            _loading.value = true
            _loadMoreError.value = null
            try {
                val f = _filters.value.copy(query = _query.value)
                val next = comicKSource.searchAdvanced(page, f)
                if (next.isEmpty()) {
                    _hasMore.value = false
                } else {
                    val merged = (_results.value + next).distinctBy { it.sourceId + it.url }
                    _hasMore.value = merged.size > _results.value.size
                    _results.value = merged
                    if (_hasMore.value) page++
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Zruseny request (nove hledani / novy filtr) neni chyba - nesmi se reportovat
                // ani psat _error, kdyz uzivatelovi rezultaty muze prave zobrazovat novy job.
                throw e
            } catch (e: Exception) {
                e.report("comickbrowse:searchAdvanced")
                if (_results.value.isEmpty()) _error.value = e.toFriendlyMessage()
                else _loadMoreError.value = e.toFriendlyMessage()
            } finally {
                // Zruseny STARY search nesmi vynulovat loading NOVEHO jobu.
                if (searchJob === coroutineContext.job) _loading.value = false
            }
        }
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
