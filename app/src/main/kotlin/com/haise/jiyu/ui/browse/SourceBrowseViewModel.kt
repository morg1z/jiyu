package com.haise.jiyu.ui.browse

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.isHttpNotFound
import com.haise.jiyu.util.report
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.util.toErrorAction
import com.haise.jiyu.util.toFriendlyMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Obsah jednoho konkrétního zdroje (Populární/Nejnovější, hledání, stránkování). */
@HiltViewModel
class SourceBrowseViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val repository: MangaRepository,
    private val sourceManager: SourceManager,
    private val networkMonitor: NetworkMonitor,
    @param:ApplicationContext private val appContext: Context,
    private val errorActionHandler: com.haise.jiyu.source.ErrorActionHandler,
) : ViewModel() {

    private val sourceId: String = checkNotNull(savedStateHandle["sourceId"])

    // Kotatsu-style deeplink z detailu titulu: klik na tag/autora otevre katalog zdroje
    // s predvyplnenym filtrem (viz MangaDetailScreen). Tag prichazi jako LABEL - id se
    // doresolvuje az z taxonomie zdroje; autor jako jmeno, zdroj ho prelozi na svuj
    // query syntax pres authorSearchQuery().
    private val initialTag: String? = savedStateHandle["tag"]
    private val initialAuthor: String? = savedStateHandle["author"]

    private val _source = MutableStateFlow<MangaSource?>(null)
    val source: StateFlow<MangaSource?> = _source.asStateFlow()

    private val _activeFilter = MutableStateFlow(MangaFilter())
    val activeFilter: StateFlow<MangaFilter> = _activeFilter.asStateFlow()

    private val _results = MutableStateFlow<List<SManga>>(emptyList())
    val results: StateFlow<List<SManga>> = _results.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Akce nabídnutá u chyby (Vyřešit ověření, nová adresa, ...) - viz [com.haise.jiyu.util.ErrorAction]. */
    private val _errorAction = MutableStateFlow<com.haise.jiyu.util.ErrorAction?>(null)
    val errorAction: StateFlow<com.haise.jiyu.util.ErrorAction?> = _errorAction.asStateFlow()

    // Po selhání spojení se jednou zjistí, jestli se web zdroje nepřestěhoval (viz ErrorActionHandler): stejná značka
    // domény se použije rovnou a načtení se zopakuje, jiná se jen nabídne tlačítkem.
    private var mirrorChecked = false

    private suspend fun resolveMirror(e: Exception) {
        if (_errorAction.value != null || mirrorChecked) return
        mirrorChecked = true
        when (val r = errorActionHandler.resolveConnectionError(sourceId, e)) {
            is com.haise.jiyu.source.MirrorResolution.Applied -> retry()
            is com.haise.jiyu.source.MirrorResolution.Suggested -> _errorAction.value = r.action
            com.haise.jiyu.source.MirrorResolution.None -> Unit
        }
    }

    /** Provede nabízenou akci a při úspěchu zopakuje načtení. Navigační akce (přihlášení) řeší UI samo. */
    fun performErrorAction() {
        val action = _errorAction.value ?: return
        viewModelScope.launch {
            _loading.value = true
            val retry = try { errorActionHandler.perform(action) } finally { _loading.value = false }
            if (retry) retry()
        }
    }

    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()

    /** Chyba stránkování (page > 1): zobrazuje se v patičce s tlačítkem „Zkusit znovu“
     * místo zamrzlého nekonečného spinneru, aniž by smazala už načtenou mřížku. */
    private val _loadMoreError = MutableStateFlow<String?>(null)
    val loadMoreError: StateFlow<String?> = _loadMoreError.asStateFlow()

    private val _loadMoreErrorAction = MutableStateFlow<com.haise.jiyu.util.ErrorAction?>(null)
    val loadMoreErrorAction: StateFlow<com.haise.jiyu.util.ErrorAction?> = _loadMoreErrorAction.asStateFlow()

    private var currentPage = 1
    private var lastQuery: String? = null

    /**
     * Generace aktuálního výpisu. Rozjeté stránkování staré generace se po zrušení
     * nesmí vůbec vracet do čítače stránek - jinak by po resetu na stránku 1 odečetlo
     * svou inkrementaci znovu a nechalo `currentPage == 0`.
     */
    private var listingEpoch = 0

    /** Dotaz predvyplneny deeplinkem (autor/tag fallback) - obrazovka ho prevezme do
     * search boxu, at je videt, PROC je vypis filtrovany (a jde jednoduse smazat).
     * StateFlow, protoze se plni az v korutine po synchronni prvni kompozici. */
    private val _prefilledQuery = MutableStateFlow<String?>(null)
    val prefilledQuery: StateFlow<String?> = _prefilledQuery.asStateFlow()

    init {
        viewModelScope.launch {
            val src = sourceManager.getById(sourceId)
            _source.value = src

            // Autor ma prednost pred tagem (klik na autora je explicitnejsi akce);
            // obe vetve samy startuji listing, takze se po nich z bloku odchazi.
            if (src != null && !initialAuthor.isNullOrBlank()) {
                val query = src.authorSearchQuery(initialAuthor) ?: initialAuthor
                _prefilledQuery.value = query
                search(query)
            } else if (src != null && !initialTag.isNullOrBlank()) {
                if (resolveInitialTag(src, initialTag)) {
                    loadPopular(_activeFilter.value)
                } else {
                    // Taxonomie tag nezna (nebo selhalo jeji nacteni) - pokud zdroj umi
                    // vlastni tagovy dotaz (napr. nhentai `tag:"..."`), pouzijeme ho misto
                    // holeho fulltextu v nazvech, ktery vraci jen 1-3 nahodne shody.
                    val fallbackQuery = src.tagSearchQuery(initialTag) ?: initialTag
                    _prefilledQuery.value = fallbackQuery
                    search(fallbackQuery)
                }
            } else {
                loadPopular(_activeFilter.value)
            }
        }
        // Auto-retry when connectivity is restored after an error
        viewModelScope.launch {
            networkMonitor.networkState.drop(1).collect { online ->
                if (!online || _loading.value) return@collect
                when {
                    _error.value != null -> retry()
                    _loadMoreError.value != null -> retryLoadMore()
                }
            }
        }
    }

    /** Label z detailu -> id v taxonomii zdroje. true = filtr aplikovan. */
    private suspend fun resolveInitialTag(src: MangaSource, label: String): Boolean {
        val tags = try { src.getAvailableTags() } catch (e: Exception) { e.rethrowIfControl(); return false }
        val normalized = label.trim()
        val match = tags.firstOrNull { it.label.equals(normalized, ignoreCase = true) }
            ?: tags.firstOrNull { stripTagDecorators(it.label).equals(normalized, ignoreCase = true) }
            ?: return false
        _activeFilter.value = if (match.kind == "tag")
            _activeFilter.value.copy(tags = listOf(match.id))
        else
            _activeFilter.value.copy(genres = listOf(match.id))
        return true
    }

    private fun stripTagDecorators(label: String): String =
        label.trim()
            .replace(Regex("""\s*\(\d[\d,.\s]*\)\s*$"""), "")
            .replace(Regex("""\s*[♀♂]\s*$"""), "")
            .trim()

    // "hasMore" se dřív rozhodovalo podle `page.size >= 20` - domněnka, že plná
    // stránka má vždy 20 položek. Řada zdrojů (MangaWorld, KuraManga a dalších ~17,
    // ověřeno živě: různé tituly na stránce 2 než na stránce 1) má ale přirozenou
    // velikost stránky menší (9, 13, 16...) - první stránka tak vždy vypadala jako
    // poslední a Procházet dál nikdy nenačetlo, i když web měl další stránky plné
    // titulů. "Konec seznamu" pozná appka ted jedině podle PRÁZDNÉ stránky, ne podle
    // magického čísla 20.
    // Joby vsech tri listing cest se trackuji zvlast - loadPopular/search zrusi jak
    // stare prvni stranky, tak rozbehnute loadMore, jinak by se vysledky stare stranky
    // mohly pridat k novemu seznamu (merged z vyse) a zapsat se zpet do _results.
    private var listingJob: Job? = null
    private var loadMoreJob: Job? = null

    fun loadMore() {
        if (_loading.value || !_hasMore.value) return
        if (!networkMonitor.isOnline) {
            _loadMoreError.value = appContext.getString(R.string.detail_error_no_internet)
            _loadMoreErrorAction.value = null
            return
        }
        currentPage++
        val epoch = listingEpoch
        val requestedPage = currentPage
        val q = lastQuery
        val filter = _activeFilter.value
        loadMoreJob = viewModelScope.launch {
            _loading.value = true
            _loadMoreError.value = null
            _loadMoreErrorAction.value = null
            try {
                val page = if (q == null)
                    repository.getPopular(sourceId, requestedPage, filter)
                else
                    repository.search(sourceId, q, requestedPage, filter)
                if (epoch != listingEpoch) return@launch
                if (page.isEmpty()) {
                    _hasMore.value = false
                } else {
                    // Nekteri zdroje vraceji pri strankovani prekryvajici se/duplicitni
                    // polozky (nestabilni razeni mezi requesty) - bez distinctBy tu stejna
                    // sourceId+url dvojice skoncila v seznamu dvakrat, coz LazyVerticalGrid
                    // (key = sourceId+url v SourceBrowseScreen) shodilo s "Key already used"
                    // (nahlaseny pad appky).
                    val merged = (_results.value + page).distinctBy { it.sourceId + it.url }
                    // Web, který za koncem seznamu vrací znovu stránku 1 (nebo pořád tu samou), by jinak
                    // držel "hasMore" navždy a nekonečný scroll by dokola stahoval samé duplicity.
                    _hasMore.value = merged.size > _results.value.size
                    _results.value = merged
                }
            } catch (e: CancellationException) {
                // Zruseni generace, ktera uz je nahrazena novym listingem, nesmi sahat
                // na citac - ten mezitim resetovala nova prvni strana na 1.
                if (epoch == listingEpoch) currentPage--
                throw e
            } catch (e: Exception) {
                if (epoch == listingEpoch) {
                    if (e.isHttpNotFound()) {
                        // HTTP 404/410 za koncem strankovani (page > 1) je bezny konec katalogu -
                        // bez tohoto by loadMore pri kazdem scrollu dokola zkousel tu samou 404 stranku.
                        _hasMore.value = false
                        currentPage--
                    } else {
                        // Načtení stránky selhalo - vracíme čítač a vystavíme chybu v patičce,
                        // aby se nezasekl nekonečný spinner a uživatel mohl dát „Zkusit znovu“.
                        e.report("source:$sourceId:${if (q == null) "popular" else "search"}")
                        currentPage--
                        _loadMoreError.value = e.toFriendlyMessage()
                        _loadMoreErrorAction.value = e.toErrorAction()
                    }
                }
            } finally {
                // Zruseny STARY job nesmi vynulovat loading NOVEHO listovani.
                if (loadMoreJob === coroutineContext.job) _loading.value = false
            }
        }
    }

    fun retryLoadMore() {
        _loadMoreError.value = null
        _loadMoreErrorAction.value = null
        loadMore()
    }

    fun performLoadMoreErrorAction() {
        val action = _loadMoreErrorAction.value ?: return
        viewModelScope.launch {
            _loading.value = true
            val retry = try { errorActionHandler.perform(action) } finally { _loading.value = false }
            if (retry) retryLoadMore()
        }
    }

    // "Zkusit znovu" musí obejít krátkou paměťovou cache výpisu (viz MangaRepository.getPopular), jinak by se po
    // chybě znovu ukázal stejný (prázdný/starý) výsledek.
    private var forceNextListing = false

    fun retry() {
        val q = lastQuery
        forceNextListing = true
        if (q == null) loadPopular(_activeFilter.value) else search(q, _activeFilter.value)
    }

    // ── Otevření detailu mangy ze zdroje (bez přidání do knihovny) ──────────────
    private val _openingManga = MutableStateFlow<SManga?>(null)
    val openingManga: StateFlow<SManga?> = _openingManga.asStateFlow()

    // Chyba jen tohoto konkrétního otevření - na rozdíl od `error` nesmí schovat
    // celou už načtenou mřížku výsledků, proto má vlastní stav (zobrazí se jako snackbar).
    private val _openError = MutableStateFlow<String?>(null)
    val openError: StateFlow<String?> = _openError.asStateFlow()

    fun openManga(manga: SManga, onOpened: (String) -> Unit) {
        if (_openingManga.value != null) return
        _openingManga.value = manga
        viewModelScope.launch {
            try {
                val id = repository.registerPreview(manga)
                onOpened(id)
            } catch (e: Exception) {
                _openError.value = e.toFriendlyMessage()
            } finally {
                _openingManga.value = null
            }
        }
    }

    fun clearOpenError() { _openError.value = null }

    // ── Líné dotažení obálky pro zdroje bez ní ve výpisu ────────────────────────
    // Volané z BrowseMangaCard - LazyVerticalGrid komponuje jen karty ve/blízko
    // viewportu, takže se tohle spustí jen pro to, co uživatel skutečně vidí.
    private val coverFetchInFlight = mutableSetOf<String>()

    fun fetchCoverIfMissing(manga: SManga) {
        if (!manga.coverUrl.isNullOrBlank()) return
        val key = manga.sourceId + manga.url
        if (!coverFetchInFlight.add(key)) return
        viewModelScope.launch {
            val cover = InteractiveChallengePolicy.suppressed { repository.fetchCover(manga) }
            if (!cover.isNullOrBlank()) {
                _results.value = _results.value.map {
                    if (it.sourceId == manga.sourceId && it.url == manga.url) it.copy(coverUrl = cover) else it
                }
            }
        }
    }

    fun setFilters(filter: MangaFilter) {
        _activeFilter.value = filter
        val q = lastQuery
        if (q == null) loadPopular(filter) else search(q, filter)
    }

    fun setShowLatest(latest: Boolean) {
        setFilters(_activeFilter.value.copy(sortBy = if (latest) "latest" else "popular"))
    }

    fun loadPopular(filter: MangaFilter = _activeFilter.value) {
        listingEpoch++
        lastQuery = null
        currentPage = 1
        // Zrus vsechny rozbehnute listovani - bez toho by vysledek stareho popular/search
        // dojel po novem a prepsal ho (audit - search a popular joby si navzajem konkurovaly).
        searchJob?.cancel()
        listingJob?.cancel()
        loadMoreJob?.cancel()
        _loadMoreError.value = null
        _loadMoreErrorAction.value = null
        if (!networkMonitor.isOnline) {
            _error.value = appContext.getString(R.string.detail_error_no_internet)
            _results.value = emptyList()
            _hasMore.value = false
            return
        }
        listingJob = viewModelScope.launch {
            _loading.value = true
            _error.value = null
            _errorAction.value = null
            try {
                val force = forceNextListing
                forceNextListing = false
                val page = repository.getPopular(sourceId, 1, filter, force = force)
                _results.value = page.distinctBy { it.sourceId + it.url }
                _hasMore.value = page.isNotEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.toFriendlyMessage()
                _errorAction.value = e.toErrorAction()
                resolveMirror(e)
                _results.value = emptyList()
                _hasMore.value = false
            } finally {
                if (listingJob === coroutineContext.job) _loading.value = false
            }
        }
    }

    private var searchJob: Job? = null

    // Search se spousti az na IME submit (SourceBrowseScreen driv volala z
    // onQueryChange na kazde pismeno s 350ms debouncem - pri preklopeni stavu
    // se pak search field z kompozice ztratil a klavesnice zavrela; submit-only
    // je stejny vzor jako ComicK browse). Debounce tu proto neni potreba.
    fun search(query: String, filter: MangaFilter = _activeFilter.value) {
        listingEpoch++
        if (query.isBlank()) { searchJob?.cancel(); loadPopular(filter); return }
        lastQuery = query
        currentPage = 1
        listingJob?.cancel()
        loadMoreJob?.cancel()
        searchJob?.cancel()
        _loadMoreError.value = null
        _loadMoreErrorAction.value = null
        if (!networkMonitor.isOnline) {
            _error.value = appContext.getString(R.string.detail_error_no_internet)
            _results.value = emptyList()
            _hasMore.value = false
            return
        }
        searchJob = viewModelScope.launch {
            _loading.value = true
            _error.value = null
            _errorAction.value = null
            try {
                val page = repository.search(sourceId, query, 1, filter)
                _results.value = page.distinctBy { it.sourceId + it.url }
                _hasMore.value = page.isNotEmpty()
            } catch (e: CancellationException) {
                // Debounce zruseni pri dalsim pismenu nesmi smazat _results/error stav
                // noveho hledani, ktere uz muze bezet.
                throw e
            } catch (e: Exception) {
                _error.value = e.toFriendlyMessage()
                _errorAction.value = e.toErrorAction()
                resolveMirror(e)
                _results.value = emptyList()
                _hasMore.value = false
            } finally {
                if (searchJob === coroutineContext.job) _loading.value = false
            }
        }
    }
}
