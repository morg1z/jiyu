package com.haise.jiyu.ui.library

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.CATEGORY_COLORS
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.local.LocalMangaImporter
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.UUID
import javax.inject.Inject
import kotlin.random.Random

enum class LibrarySortOption { TITLE, LAST_UPDATED, UNREAD_COUNT, DATE_ADDED, RANDOM }

internal data class LibraryShelves(
    val type: String,
    val recent: List<ContinueReadingItem>,
    val added: List<MangaEntity>,
    val completed: List<MangaEntity>,
)

internal data class LibraryDashboard(
    val current: ContinueReadingItem?,
    val libraryCount: Int,
    val favoriteCount: Int,
    val minutes: Int,
    val shelves: LibraryShelves,
)

sealed interface LocalImportState {
    data object Idle      : LocalImportState
    data object Importing : LocalImportState
    data class  Done(val chapterId: String) : LocalImportState
    data class  Error(val message: String)  : LocalImportState
}

@HiltViewModel
class LibraryViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: MangaRepository,
    private val refresher: com.haise.jiyu.data.repository.LibraryRefresher,
    private val downloadQueue: DownloadQueue,
    private val localMangaImporter: LocalMangaImporter,
    private val settings: SettingsRepository,
    private val savedState: SavedStateHandle,
) : ViewModel() {

    val categories: StateFlow<List<CategoryEntity>> = repository.observeCategories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // JIYU-52: filtry/sort/kategorie persistovány v SavedStateHandle - přežijí
    // process death (uživatel se vrátí přesně tam, kde byl, ne do resetnuté knihovny).
    val selectedCategoryId: StateFlow<String?> = savedState.getStateFlow("libraryCategory", null)

    val contentTypeFilter = savedState.getStateFlow("libraryType", "ALL")
    fun setContentTypeFilter(type: String) { savedState["libraryType"] = type }

    val readingStatusFilter: StateFlow<String> = savedState.getStateFlow("libraryReadingStatus", "ALL")
    fun setReadingStatusFilter(status: String) { savedState["libraryReadingStatus"] = status }

    val searchQuery = savedState.getStateFlow("libraryQuery", "")

    // Enumy jsou Serializable, SavedStateHandle je uloží přímo.
    val sortOption: StateFlow<LibrarySortOption> = savedState.getStateFlow("librarySort", LibrarySortOption.TITLE)

    val sortAscending: StateFlow<Boolean> = savedState.getStateFlow("librarySortAsc", true)

    // Seed náhodného řazení persistovaný, aby RANDOM po obnově neseřadilo znovu jinak.
    private var randomSeed: Long
        get() = savedState.get<Long>("libraryRandomSeed") ?: System.currentTimeMillis().also { savedState["libraryRandomSeed"] = it }
        set(value) { savedState["libraryRandomSeed"] = value }

    // ── Počty kapitol ─────────────────────────────────────────────────────────
    // Atomické počty (total+unread z jednoho DB scanu, JIYU-21): null = ještě se
    // nenačetlo - UI musí odlišit unknown od skutečné nuly (jinak total-0 vypadá
    // jako "plně přečteno"). Pár je vždy konzistentní - dřívější dva nezávislé
    // debouncované dotazy uměly emitnout čerstvý total se starým unread.
    val chapterCounts: StateFlow<Map<String, com.haise.jiyu.data.db.MangaChapterCount>?> =
        repository.observeChapterCounts()
            .map { list -> list.associateBy { it.mangaId } }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val libraryResults: Flow<List<MangaEntity>> = combine(
        combine(
            selectedCategoryId.flatMapLatest { categoryId ->
                if (categoryId == null) repository.observeLibrary()
                else repository.observeLibraryInCategory(categoryId)
            },
            contentTypeFilter,
            readingStatusFilter,
        ) { list, typeFilter, statusFilter ->
            var result = if (typeFilter == "ALL") list else list.filter { it.contentType == typeFilter }
            if (statusFilter != "ALL") result = result.filter { it.readingStatus == statusFilter }
            result
        },
        searchQuery,
        chapterCounts,
        combine(sortOption, sortAscending, ::Pair),
    ) { list, query, counts, (sort, ascending) ->
        filterAndSortLibrary(list, query, counts, sort, ascending)
    }.flowOn(Dispatchers.Default)

    /**
     * Výsledky hledání pro klasický layout knihovny: hledá napříč celou knihovnou bez
     * typového filtru (klasický režim filtry typu nenabízí, takže starý filtr z nového
     * režimu nesmí tiše skrývat tituly), ale sdílí kanonické sloučení edic (JIYU-35)
     * i stejné řazení jako [libraryResults].
     */
    internal val classicSearchResults: Flow<List<MangaEntity>> = combine(
        repository.observeLibrary(),
        searchQuery,
        chapterCounts,
        combine(sortOption, sortAscending, ::Pair),
    ) { list, query, counts, (sort, ascending) ->
        filterAndSortLibrary(list, query, counts, sort, ascending)
    }.flowOn(Dispatchers.Default)

    private fun filterAndSortLibrary(
        list: List<MangaEntity>,
        query: String,
        counts: Map<String, com.haise.jiyu.data.db.MangaChapterCount>?,
        sort: LibrarySortOption,
        ascending: Boolean,
    ): List<MangaEntity> {
        val filtered = if (query.isBlank()) list
            else list.filter { m ->
                m.title.contains(query, ignoreCase = true) ||
                m.author?.contains(query, ignoreCase = true) == true ||
                m.artist?.contains(query, ignoreCase = true) == true ||
                m.genres.contains(query, ignoreCase = true)
            }

        // JIYU-35: edice kanonickych grup se v gridu slouci do jedne dlazdice
        // (reprezentant = ctena edice, viz dedupeCanonicalLibrary) - jinak by grid
        // ukazoval vice dlazdic, nez hlasi canonical-aware pocitadlo titulu.
        // Az po filtrech: hledani nazvu jakekoli edice vytahne celou skupinu.
        val deduped = dedupeCanonicalLibrary(filtered)
        val sorted = when (sort) {
            LibrarySortOption.TITLE        -> deduped.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title })
            LibrarySortOption.LAST_UPDATED -> deduped.sortedByDescending { it.lastUpdated }
            LibrarySortOption.UNREAD_COUNT -> deduped.sortedByDescending { counts?.get(it.id)?.unread ?: 0 }
            LibrarySortOption.DATE_ADDED   -> deduped.sortedByDescending { it.addedAt }
            LibrarySortOption.RANDOM       -> deduped.shuffled(Random(randomSeed))
        }
        return if (ascending) sorted else sorted.reversed()
    }

    val library = libraryResults.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ── Historie čtení ───────────────────────────────────────────────────────
    val recentlyRead: StateFlow<List<MangaEntity>> = repository.observeRecentlyRead()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ── Dashboard karusely (hlavní Knihovna) ────────────────────────────────────
    // JIYU-101: nullable loading pattern - null znamena "jeste nenacetlo se", ne
    // "prazdne". Bez toho vsechny tri toky startuji jako emptyList a uzivatel s
    // plnou knihovnou vidi po startu falesny prazdny stav "Tva knihovna ceka",
    // dokud Room neemituje (u 1 115 titulu je to viditelne okno). Prazdny stav
    // se smi vykreslit az po potvrzeni, ze knihovna je opravdu prazdna.
    val continueReading: StateFlow<List<ContinueReadingItem>?> = repository.observeContinueReading()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val recentlyAdded: StateFlow<List<MangaEntity>?> = repository.observeRecentlyAdded()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val completed: StateFlow<List<MangaEntity>?> = repository.observeCompleted()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val downloadedPerManga: StateFlow<Map<String, Int>> = repository.observeDownloadedCountPerManga()
        .map { list -> list.associate { it.mangaId to it.count } }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    // ── Statistiky pro dashboard hlavičku ────────────────────────────────────
    // JIYU-101: nullable - count 0 je platna hodnota (prazdna knihovna), kterou
    // ale nesmime ukazat pred prvni emisi jako falesne "0 titulu".
    val libraryCount: StateFlow<Int?> = repository.observeLibraryCount()
        .map { it as Int? }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val favoriteCount: StateFlow<Int?> = repository.observeFavoriteCount()
        .map { it as Int? }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Dnešní čas čtení v minutách — sdílený zdroj pravdy pro klasický i nový dashboard. */
    val todayReadingMinutes: StateFlow<Int> = settings.todayReadingTimeMs
        .map { ms -> (ms / 60_000L).toInt() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    /**
     * Režim rozložení hlavní Knihovny ([com.haise.jiyu.settings.LibraryLayoutMode]):
     * `null` dokud DataStore neemitoval první hodnotu (zabrání probliknutí nového
     * layoutu při startu, když má uživatel zapnutý klasický režim).
     */
    val libraryLayoutMode: StateFlow<String?> = settings.libraryLayoutMode
        .map<String, String?> { it }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // Keep the hero and totals global. Replace all three shelves together so a
    // quick series of taps cannot mix books from different filters.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val shelves = contentTypeFilter.flatMapLatest { type ->
        val all = type == "ALL"
        combine(
            if (all) continueReading.filterNotNull() else repository.observeContinueReading(type),
            if (all) recentlyAdded.filterNotNull() else repository.observeRecentlyAdded(type),
            if (all) completed.filterNotNull() else repository.observeCompleted(type),
        ) { reading, added, finished -> LibraryShelves(type, reading, added, finished) }
    }

    internal val dashboard: StateFlow<LibraryDashboard?> = combine(
        continueReading.filterNotNull(), libraryCount.filterNotNull(), favoriteCount.filterNotNull(),
        settings.todayReadingTimeMs, shelves,
    ) { reading, count, favorites, ms, rows ->
        LibraryDashboard(reading.firstOrNull(), count, favorites, (ms / 60_000L).toInt(), rows)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    internal fun sectionItems(section: LibrarySection, type: String): Flow<List<LibrarySectionItem>> = when (section) {
        LibrarySection.CONTINUE_READING -> repository.observeContinueReading(type, limit = -1)
            .map { rows -> rows.map { LibrarySectionItem(it.manga, it) } }
        LibrarySection.RECENTLY_ADDED -> repository.observeRecentlyAdded(type, limit = -1)
            .map { rows -> rows.map { LibrarySectionItem(it) } }
        LibrarySection.COMPLETED -> repository.observeCompleted(type, limit = -1)
            .map { rows -> rows.map { LibrarySectionItem(it) } }
    }

    fun toggleFavorite(mangaId: String, current: Boolean) = viewModelScope.launch {
        repository.setFavorite(mangaId, !current)
    }

    init {
        viewModelScope.launch {
            // Kontrola prázdnosti a insert běží atomicky v jedné DB transakci (viz
            // CategoryDao.seedDefaultsIfEmpty) - kdyby se LibraryViewModel vytvořil
            // dvakrát rychle po sobě (např. při navigaci mezi taby), oddělené
            // getAllCategories()+createCategory() volání by mezi kontrolou a insertem
            // nechalo prostor pro souběžný běh druhé instance a vzniku duplicitních
            // výchozích kategorií.
            repository.seedDefaultCategoriesIfEmpty(
                listOf(
                    CategoryEntity(id = UUID.randomUUID().toString(), name = "Čtu",           colorHex = "#8B5CF6"),
                    CategoryEntity(id = UUID.randomUUID().toString(), name = "Dokončené",     colorHex = "#10B981"),
                    CategoryEntity(id = UUID.randomUUID().toString(), name = "Plánuji číst", colorHex = "#22D3EE"),
                    CategoryEntity(id = UUID.randomUUID().toString(), name = "Pozastaveno",  colorHex = "#F59E0B"),
                    CategoryEntity(id = UUID.randomUUID().toString(), name = "Odloženo",     colorHex = "#EF4444"),
                ),
            )
        }
    }

    // ── Bulk selection ────────────────────────────────────────────────────────
    private val _selectionMode = MutableStateFlow(false)
    val selectionMode: StateFlow<Boolean> = _selectionMode.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedIds: StateFlow<Set<String>> = _selectedIds.asStateFlow()

    fun enterSelectionMode(firstId: String) {
        _selectionMode.value = true
        _selectedIds.value = setOf(firstId)
    }

    fun toggleSelection(id: String) {
        val next = _selectedIds.value.let { if (id in it) it - id else it + id }
        _selectedIds.value = next
        if (next.isEmpty()) _selectionMode.value = false
    }

    fun selectAll() { _selectedIds.value = library.value.map { it.id }.toSet() }

    fun clearSelection() {
        _selectionMode.value = false
        _selectedIds.value = emptySet()
    }

    fun bulkDownload() {
        val ids = _selectedIds.value.toList(); clearSelection()
        ids.forEach { downloadAllChapters(it) }
    }

    fun bulkMarkRead() {
        val ids = _selectedIds.value.toList(); clearSelection()
        viewModelScope.launch { repository.markAllChaptersRead(ids) }
    }

    fun bulkRemoveFromLibrary() {
        val ids = _selectedIds.value.toList(); clearSelection()
        ids.forEach { removeFromLibrary(it) }
    }

    fun bulkAddToCategory(categoryId: String) {
        val ids = _selectedIds.value.toList(); clearSelection()
        viewModelScope.launch { repository.upsertAllMangaCategories(ids.map { it to categoryId }) }
    }

    /** Označí celou knihovnu (bez ohledu na aktuální filtr/kategorii) jako přečtenou. */
    fun markEntireLibraryAsRead() = viewModelScope.launch {
        val ids = repository.getAllLibraryManga().map { it.id }
        repository.markAllChaptersRead(ids)
    }

    // ── Pull-to-refresh ───────────────────────────────────────────────────────
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _refreshError = MutableStateFlow<String?>(null)
    val refreshError: StateFlow<String?> = _refreshError.asStateFlow()

    fun clearRefreshError() { _refreshError.value = null }

    private var refreshJob: Job? = null

    fun refreshLibrary() {
        // Re-entrancy guard - rychly opakovany pull-to-refresh by jinak spustil
        // druhou kompletni vlnu refreshu paralelni k prvni (audit).
        if (refreshJob?.isActive == true) return
        refreshJob = viewModelScope.launch {
            _isRefreshing.value = true
            _refreshError.value = null
            try {
                // Sdilena pipeline pro kapitoly (JIYU-113) - per-title zamky dedupuji
                // proti workeru, auto-download novinek bezi konzistentne ze vsech cest.
                val allManga = repository.getAllLibraryManga()
                val results = refresher.refreshBatch(allManga)
                // Detaily jedou az po kapitolach, omezene stejnym semaforem a jen pro
                // tituly, jejichz kapitolovy refresh nebezel jinde (skippedLocked uz
                // pravdepodobne obsluhuje worker). Jsou kosmeticke - chyba titul
                // nezabiji a do error reportu se nepocitaji (kapitoly jsou obsah).
                val semaphore = Semaphore(5)
                coroutineScope {
                    results.filter { !it.skippedLocked }.map { result ->
                        async {
                            semaphore.withPermit {
                                try {
                                    val manga = result.manga
                                    val sManga = SManga(manga.sourceId, manga.url, manga.title, manga.coverUrl, manga.description, manga.status, contentType = manga.contentType)
                                    InteractiveChallengePolicy.suppressed { repository.refreshMangaDetails(manga.id, sManga) }
                                } catch (e: Exception) {
                                    if (e is kotlinx.coroutines.CancellationException) throw e
                                }
                            }
                        }
                    }.awaitAll()
                }
                val errors = results.filter { it.failed }.map { it.manga.title }
                if (errors.isNotEmpty()) {
                    val suffix = if (errors.size > 3) context.getString(R.string.library_refresh_error_and_more) else ""
                    _refreshError.value = context.getString(R.string.library_refresh_error, errors.take(3).joinToString(), suffix)
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun selectCategory(id: String?) { savedState["libraryCategory"] = id }

    fun setSearchQuery(query: String) { savedState["libraryQuery"] = query }

    fun setSortOption(option: LibrarySortOption) {
        if (option == LibrarySortOption.RANDOM) randomSeed = System.currentTimeMillis()
        if (sortOption.value == option) savedState["librarySortAsc"] = !sortAscending.value
        else { savedState["librarySort"] = option; savedState["librarySortAsc"] = true }
    }

    fun createCategory(name: String, colorHex: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            repository.createCategory(CategoryEntity(id = UUID.randomUUID().toString(), name = name.trim(), colorHex = colorHex))
        }
    }

    fun deleteCategory(category: CategoryEntity) = viewModelScope.launch {
        if (selectedCategoryId.value == category.id) savedState["libraryCategory"] = null
        repository.deleteCategory(category)
    }

    fun addMangaToCategory(mangaId: String, categoryId: String) = viewModelScope.launch {
        repository.addMangaToCategory(mangaId, categoryId)
    }

    fun removeMangaFromCategory(mangaId: String, categoryId: String) = viewModelScope.launch {
        repository.removeMangaFromCategory(mangaId, categoryId)
    }

    fun observeCategoryIdsForManga(mangaId: String) =
        repository.observeCategoryIdsForManga(mangaId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun nextColor(categories: List<CategoryEntity>): String {
        val usedColors = categories.map { it.colorHex }.toSet()
        return CATEGORY_COLORS.firstOrNull { it !in usedColors } ?: CATEGORY_COLORS[0]
    }

    // ── Long-press akce ───────────────────────────────────────────────────────

    fun removeFromLibrary(mangaId: String) = viewModelScope.launch {
        repository.removeFromLibrary(mangaId)
    }

    fun downloadAllChapters(mangaId: String) {
        viewModelScope.launch {
            val manga = repository.getManga(mangaId) ?: return@launch
            val chapters = repository.getAllChapters(mangaId)
            chapters
                .filter { it.downloadStatus == DownloadStatus.NOT_DOWNLOADED || it.downloadStatus == DownloadStatus.ERROR }
                .forEach { chapter ->
                    repository.setDownloadStatus(chapter.id, DownloadStatus.QUEUED)
                    downloadQueue.enqueue(chapter, manga.url)
                }
        }
    }

    // ── Zobrazení ─────────────────────────────────────────────────────────────
    val gridMode: StateFlow<Boolean> = settings.libraryGridMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)
    fun toggleGridMode() { viewModelScope.launch { settings.setLibraryGridMode(!gridMode.value) } }

    val gridColumns: StateFlow<Int> = settings.libraryGridColumns
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 3)

    // ── Lokální CBZ/ZIP import ────────────────────────────────────────────────
    private val _localImportState = MutableStateFlow<LocalImportState>(LocalImportState.Idle)
    val localImportState: StateFlow<LocalImportState> = _localImportState.asStateFlow()

    fun importLocalFile(uri: Uri) {
        viewModelScope.launch {
            _localImportState.value = LocalImportState.Importing
            localMangaImporter.import(uri).fold(
                onSuccess  = { chapterId -> _localImportState.value = LocalImportState.Done(chapterId) },
                onFailure  = {
                    _localImportState.value = LocalImportState.Error(
                        it.message ?: com.haise.jiyu.util.FriendlyErrorResolver.getString(
                            context,
                            R.string.settings_backup_generic_import_error,
                        ),
                    )
                },
            )
        }
    }

    fun linkLocalArchiveInPlace(uri: Uri) {
        viewModelScope.launch {
            _localImportState.value = LocalImportState.Importing
            localMangaImporter.linkArchiveInPlace(uri).fold(
                onSuccess  = { chapterId -> _localImportState.value = LocalImportState.Done(chapterId) },
                onFailure  = {
                    _localImportState.value = LocalImportState.Error(
                        it.message ?: com.haise.jiyu.util.FriendlyErrorResolver.getString(
                            context,
                            R.string.settings_backup_generic_import_error,
                        ),
                    )
                },
            )
        }
    }

    fun linkLocalFolderInPlace(treeUri: Uri) {
        viewModelScope.launch {
            _localImportState.value = LocalImportState.Importing
            localMangaImporter.linkFolderInPlace(treeUri).fold(
                onSuccess  = { chapterId -> _localImportState.value = LocalImportState.Done(chapterId) },
                onFailure  = {
                    _localImportState.value = LocalImportState.Error(
                        it.message ?: com.haise.jiyu.util.FriendlyErrorResolver.getString(
                            context,
                            R.string.settings_backup_generic_import_error,
                        ),
                    )
                },
            )
        }
    }

    fun clearLocalImportState() { _localImportState.value = LocalImportState.Idle }
}
