package com.haise.jiyu.ui.detail

import coil.imageLoader
import com.haise.jiyu.translate.GlossaryRepository
import com.haise.jiyu.data.repository.MangaNotesRepository
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.haise.jiyu.R
import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.data.tracking.ComickAuthManager
import com.haise.jiyu.data.tracking.ComickImportManager
import com.haise.jiyu.data.tracking.ComickRepository
import com.haise.jiyu.data.tracking.ComickTitle
import com.haise.jiyu.data.tracking.localStatusToComick
import com.haise.jiyu.data.tracking.KitsuAuthManager
import com.haise.jiyu.data.tracking.KitsuManga
import com.haise.jiyu.data.tracking.KitsuRepository
import com.haise.jiyu.data.tracking.MalManga
import com.haise.jiyu.data.tracking.MalRepository
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.data.tracking.MuManga
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.MangaNoteEntity
import com.haise.jiyu.data.db.entity.MangaTagEntity
import com.haise.jiyu.data.repository.DuplicateContentVerifier
import com.haise.jiyu.data.repository.DuplicateMatch
import com.haise.jiyu.data.repository.DuplicatePairKey
import com.haise.jiyu.data.repository.DuplicateUnavailableReason
import com.haise.jiyu.data.repository.DuplicateVerificationResult
import com.haise.jiyu.data.repository.LogicalChapters
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.repository.chapterMatchKey
import com.haise.jiyu.data.repository.englishOnlyChapters
import com.haise.jiyu.data.repository.preferEnglishChapters
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.source.CrossSourceSearch
import com.haise.jiyu.source.RelinkCandidate
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comick.ComicKSource
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.source.comick.ComicKComment
import com.haise.jiyu.source.comick.ComicKRecommendation
import com.haise.jiyu.source.comick.SCover
import com.haise.jiyu.util.NetworkMonitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import com.haise.jiyu.util.toErrorAction
import com.haise.jiyu.util.toFriendlyMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.roundToInt
import com.haise.jiyu.util.isHttpNotFound
import com.haise.jiyu.util.report

@HiltViewModel
class MangaDetailViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    @param:dagger.hilt.android.qualifiers.ApplicationContext private val appContext: Context,
    private val repository: MangaRepository,
    private val refresher: com.haise.jiyu.data.repository.LibraryRefresher,
    private val downloadQueue: DownloadQueue,
    private val translateQueue: com.haise.jiyu.translate.TranslateQueue,
    private val networkMonitor: NetworkMonitor,
    private val notesRepository: MangaNotesRepository,
    private val glossaryRepository: GlossaryRepository,
    // Nullable: návrhy jsou nadstavba - bez repozitáře (ruční konstrukce v testech) se nezobrazí.
    private val glossarySuggestionRepository: com.haise.jiyu.translate.GlossarySuggestionRepository? = null,
    private val settings: com.haise.jiyu.settings.SettingsRepository,
    private val aniListRepository: AniListRepository,
    private val malRepository: MalRepository,
    private val kitsuAuthManager: KitsuAuthManager,
    private val kitsuRepository: KitsuRepository,
    private val muRepository: MangaUpdatesRepository,
    private val comickAuthManager: ComickAuthManager,
    private val comickRepository: ComickRepository,
    private val comickImportManager: ComickImportManager,
    private val sourceManager: SourceManager,
    private val comicKSource: ComicKSource,
    private val errorActionHandler: com.haise.jiyu.source.ErrorActionHandler,
    private val crossSourceSearch: CrossSourceSearch,
    private val trackerSyncCoordinator: com.haise.jiyu.data.tracking.TrackerSyncCoordinator,
    private val chapterAnalyzer: com.haise.jiyu.data.repository.CanonicalChapterAnalyzer,
    private val duplicateVerifier: DuplicateContentVerifier,
) : ViewModel() {

    // Navigation převádí text "null" v odkazu na skutečný null, takže jiyu://…?mangaId=null z cizí
    // appky nebo QR kódu projde i jako "povinný" argument. Neznámé id smí skončit prázdnou
    // obrazovkou, ne pádem.
    private val mangaId: String = savedStateHandle.get<String>("mangaId").orEmpty()

    init {
        // Načtení lokální cache výsledků obsahové verifikace duplicit (JIYU-36) –
        // čistě lokální čtení z filesDir, nula sítě, žádné stahování stránek na pozadí.
        viewModelScope.launch {
            try { duplicateVerifier.preloadCache() } catch (e: Exception) {
                e.report("detail:preloadDupVerifyCache")
            }
        }
        // Self-heal lastReadChapterId ukazujiciho na ne-EN radek (zapis z doby pred
        // EN preferenci) - namapuje se na EN radek tehoz cisla, jinak "Pokracovat"
        // i karta knihovny ukazuji spatnou kapitolu. Jednorazova DB operace.
        viewModelScope.launch {
            try { repository.healLastReadChapter(mangaId) } catch (e: Exception) {
                e.report("detail:healLastRead")
            }
        }
        // Auto-retry chapter load when connectivity is restored after an error
        viewModelScope.launch {
            networkMonitor.networkState.drop(1).collect { online ->
                if (online && _errorMessage.value != null && !_isRefreshing.value) refreshChapters()
            }
        }
        // Detail endpoint doplňuje popis/stav/žánry/contentType (a u ComicK i demographic/anime/
        // final chapter), které se v rychlém výpisu (getPopular/search) neposílají - listingové
        // SManga.contentType navíc defaultuje na "MANGA" (nebo site-wide odhad zdroje), takže bez
        // obohacení by detail hlásil "Manga" i u manhwy. Dotáhneme je jednou potichu na pozadí
        // hned při prvním otevření titulu, aby uživatel neplatil "cenu" ručního pull-to-refreshe
        // jen proto, aby viděl základní metadata. Fire-and-forget: refreshMangaDetails() sám
        // ignoruje síťové chyby, žádný loading indikátor se tu nezobrazuje - ale DB čtení/zápis
        // (observeMangaById().first{}, mangaDao uvnitř repository) tím pokryté nejsou, proto
        // try/catch + e.report() i tady. description.isNullOrBlank() slouží jako "ještě
        // neobohaceno" signál, aby se tohle nespouštělo znovu při každém otevření detailu.
        // noSolve: u Cloudflare-chráněného zdroje kosmetický refresh nesmí sám od sebe
        // vytáhnout interaktivní výzvu - tu dostane až vědomý pull-to-refresh.
        viewModelScope.launch {
            try {
                val current = repository.observeMangaById(mangaId).first { it != null }
                if (current != null && current.description.isNullOrBlank() && networkMonitor.isOnline) {
                    val sManga = SManga(current.sourceId, current.url, current.title, current.coverUrl, current.description, current.status, contentType = current.contentType)
                    InteractiveChallengePolicy.noSolve {
                        repository.refreshMangaDetails(mangaId, sManga)
                    }
                }
            } catch (e: Exception) {
                e.report("detail:autoRefreshDetails")
            }
        }
        // Instant-open: tap-to-detail cesty volají registerPreview() (jen upsert
        // metadat) a navigují hned - seznam kapitol se dotáhne až tady, až je
        // obrazovka vidět. Prázdný první stav v DB = ještě nenačtené -> stáhnout
        // kapitoly na pozadí. Volá se přímo repository.refreshChapters (jako dřív
        // openPreview), NE refreshChapters() tady nahoře - ten by navíc spustil
        // refreshMangaDetails(force=true), což by duplikovalo auto-details blok
        // výše. Detaily zůstávají na něm, tady jde jen o kapitoly. Titul, co už
        // kapitoly v DB má, se netrefí - ukáže se okamžitě z cache. Běží jednou za
        // život VM, takže se zacyklit nemůže ani u titulu s opravdu 0 kapitolami.
        // Pozor: `manga` se tu NESMÍ použít - deklaruje se až za init blokem a
        // viewModelScope (Main.immediate) pouští tělo launch hned při konstrukci,
        // kdy ještě není inicializovaný (NPE). Proto observeMangaById primo,
        // stejne jako auto-details blok výše.
        viewModelScope.launch {
            val entity = repository.observeMangaById(mangaId).first { it != null } ?: return@launch
            if (repository.observeChapters(mangaId).first().isNotEmpty()) return@launch
            if (!networkMonitor.isOnline) {
                _errorMessage.value = appContext.getString(R.string.detail_error_no_internet)
                return@launch
            }
            _isRefreshing.value = true
            try {
                // Sdilena pipeline (JIYU-113): zamky dedupuji proti workeru - kdyz titul
                // zrovna resi background sweep, nebudeme tahat dvakrat; vysledek dorazi
                // reaktivne pres Room.
                val result = refresher.refreshTitle(entity)
                result.error?.let { e ->
                    _errorMessage.value = appContext.getString(R.string.detail_error_refresh_failed, e.toFriendlyMessage())
                    _errorAction.value = e.toErrorAction()
                }
            } finally {
                _isRefreshing.value = false
            }
        }
        // Stale-refresh-on-open (JIYU-23): titul, co uz kapitoly v DB ma, se ukaze okamzite
        // z cache, ale data mezi periodickymi behy updateru (vychozi 12 h) zustavaji zastarala -
        // driv se pri otevreni detailu NIKDY neaktualizovaly a uzivatel musel manualne
        // pull-to-refreshnout. Tady se pri otevreni spusti potichu background refresh,
        // kdyz je seznam kapitol starsi nez CHAPTER_LIST_STALE_MS (posledni uspesny refresh
        // dela i updater/manualni pull, takze se nepretizeni zdroje nekoname). Tiche selhani:
        // nevalidni cache je lepsi nez zadna a chybovy banner by u ctenari otravoval - chybu
        // uvidí az pri vedomem pull-to-refreshi. Zadny loading indikator, cache uz je videt.
        viewModelScope.launch {
            try {
                val entity = repository.observeMangaById(mangaId).first { it != null } ?: return@launch
                val hasChapters = repository.observeChapters(mangaId).first().isNotEmpty()
                if (!shouldAutoRefreshChapterList(entity.lastChapterRefreshAt, networkMonitor.isOnline, hasChapters)) return@launch
                val sManga = SManga(entity.sourceId, entity.url, entity.title, entity.coverUrl, entity.description, entity.status, contentType = entity.contentType)
                // noSolve: stejny duvod jako auto-details blok vyse - automaticky refresh
                // nesmi sam od sebe vytahnout interaktivni anti-bot vyzvu.
                InteractiveChallengePolicy.noSolve {
                    repository.refreshChapters(mangaId, sManga)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:autoRefreshStaleChapters")
            }
        }
    }

    val manga: StateFlow<MangaEntity?> = repository.observeMangaById(mangaId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** Citelny nazev zdroje (napr. "ComicK") - viz detail_info_source, pomaha dohledat
     * odkud konkretni titul je, kdyz je potreba ladit chybu specifickou pro jeden zdroj. */
    val sourceName: StateFlow<String?> = manga
        .map { it?.sourceId }
        .distinctUntilChanged()
        .map { id -> id?.let { sourceManager.getById(it)?.name ?: it } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val isNsfwContent: StateFlow<Boolean> = manga
        .map { m ->
            m != null && com.haise.jiyu.security.ScreenshotPolicyEvaluator.isMangaNsfw(
                m,
                sourceManager.getByIdSync(m.sourceId)?.isAdult == true,
            )
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val bookmarks: StateFlow<List<com.haise.jiyu.data.db.entity.PageBookmarkEntity>> = manga
        .map { it?.id }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id.isNullOrBlank()) kotlinx.coroutines.flow.flowOf(emptyList()) else repository.observeBookmarksForManga(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun deleteBookmark(id: Long) {
        viewModelScope.launch { repository.deleteBookmark(id) }
    }

    /** Čitelný název libovolného zdroje - pro řádky alternativních vydání. */
    /** Umí zdroj aktualni mangy server-side vyhledat tituly autora? Rizid klikatelnost
     * autora v detailu/info sheetu - bez capability by klik dal jen zmateny fulltext. */
    val authorBrowseSupported: StateFlow<Boolean> = manga
        .map { m ->
            val current = m ?: return@map false
            val author = current.author?.takeIf { it.isNotBlank() } ?: return@map false
            sourceManager.getByIdSync(current.sourceId)?.authorSearchQuery(author) != null
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun sourceDisplayName(sourceId: String): String = sourceManager.getByIdSync(sourceId)?.name ?: sourceId

    // Galerie vsech historickych obalek - jen ComicK (viz ComicKSource.getCoverGallery
    // proc jinde nejde). null = jeste nenacteno, prazdny seznam = nacteno a fakt nic neni.
    private val _coverGallery = MutableStateFlow<List<SCover>?>(null)
    val coverGallery: StateFlow<List<SCover>?> = _coverGallery.asStateFlow()
    private var coverGalleryLoading = false

    fun loadCoverGallery() {
        val current = manga.value ?: return
        if (current.sourceId != "comick" || coverGalleryLoading || _coverGallery.value != null) return
        coverGalleryLoading = true
        viewModelScope.launch {
            try {
                _coverGallery.value = comicKSource.getCoverGallery(current.url)
            } catch (e: Exception) {
                e.report("detail:loadCoverGallery")
                _coverGallery.value = emptyList()
            } finally {
                coverGalleryLoading = false
            }
        }
    }

    // Komentare pod titulem (jen ComicK, viz ComicKSource.getComments) - jen ke cteni,
    // appka nema napojeny ComicK ucet potrebny pro psani novych. Stranky se hromadi do
    // jednoho seznamu (stejny vzor jako ComicKBrowseViewModel.loadMore), commentsHasMore
    // rika UI, jestli jeste ma smysl zobrazit "Nacist dalsi".
    private val _comments = MutableStateFlow<List<ComicKComment>>(emptyList())
    val comments: StateFlow<List<ComicKComment>> = _comments.asStateFlow()
    private val _commentsTotal = MutableStateFlow(0)
    val commentsTotal: StateFlow<Int> = _commentsTotal.asStateFlow()
    private val _commentsLoading = MutableStateFlow(false)
    val commentsLoading: StateFlow<Boolean> = _commentsLoading.asStateFlow()
    private val _commentsError = MutableStateFlow<String?>(null)
    val commentsError: StateFlow<String?> = _commentsError.asStateFlow()
    private var commentsHasMore = true
    private var commentsPage = 1

    fun loadMoreComments() {
        val current = manga.value ?: return
        if (current.sourceId != "comick" || _commentsLoading.value || !commentsHasMore) return
        _commentsLoading.value = true
        viewModelScope.launch {
            try {
                val result = comicKSource.getComments(current.url, commentsPage)
                _comments.value = _comments.value + result.comments
                _commentsTotal.value = result.total
                commentsHasMore = result.hasMore
                commentsPage++
                _commentsError.value = null
            } catch (e: Exception) {
                e.report("detail:loadComments")
                _commentsError.value = e.toFriendlyMessage()
            } finally {
                _commentsLoading.value = false
            }
        }
    }

    // "Doporučené" (ComicK Recommendations) - jen ComicK, viz ComicKSource.getRecommendations.
    // null = jeste nenacteno (lazy, az na klepnuti - stejny vzor jako coverGallery vyse),
    // prazdny seznam = nacteno a titul zadna doporuceni nema.
    private val _recommendations = MutableStateFlow<List<ComicKRecommendation>?>(null)
    val recommendations: StateFlow<List<ComicKRecommendation>?> = _recommendations.asStateFlow()
    private var recommendationsLoading = false

    fun loadRecommendations() {
        val current = manga.value ?: return
        if (current.sourceId != "comick" || recommendationsLoading || _recommendations.value != null) return
        recommendationsLoading = true
        viewModelScope.launch {
            try {
                _recommendations.value = comicKSource.getRecommendations(current.url)
            } catch (e: Exception) {
                e.report("detail:loadRecommendations")
                _recommendations.value = emptyList()
            } finally {
                recommendationsLoading = false
            }
        }
    }

    private val _openingRecommendation = MutableStateFlow(false)
    val openingRecommendation: StateFlow<Boolean> = _openingRecommendation.asStateFlow()

    fun openRecommendation(target: SManga, onOpened: (String) -> Unit) {
        if (_openingRecommendation.value) return
        _openingRecommendation.value = true
        viewModelScope.launch {
            try {
                val id = repository.registerPreview(target)
                onOpened(id)
            } catch (e: Exception) {
                e.report("detail:openRecommendation")
                _errorMessage.value = e.toFriendlyMessage()
            } finally {
                _openingRecommendation.value = false
            }
        }
    }

    val relatedManga: StateFlow<List<SManga>> = flow {
        emit(emptyList())
        try { emit(repository.getRelatedManga(mangaId)) } catch (e: Exception) { e.report("detail:relatedManga") }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ── Řazení + filtrování kapitol ───────────────────────────────────────────
    // JIYU-52: razeni/filtry seznamu kapitol persistovany v SavedStateHandle -
    // preziji process death (klice jsou per nav-backstack-entry, tj. per-manga).
    val sortAscending: StateFlow<Boolean> = savedStateHandle.getStateFlow("chapterSortAsc", false)

    val chapterFilter: StateFlow<String> = savedStateHandle.getStateFlow("chapterQuery", "")

    val statusFilter: StateFlow<String> = savedStateHandle.getStateFlow("chapterStatusFilter", "ALL")
    fun setStatusFilter(filter: String) { savedStateHandle["chapterStatusFilter"] = filter }

    val selectedScanlator: StateFlow<String?> = savedStateHandle.getStateFlow("chapterScanlator", null)
    fun setScanlator(s: String?) { savedStateHandle["chapterScanlator"] = s }

    private val _rawChapters: Flow<List<ChapterEntity>> = repository.observeChapters(mangaId)

    val availableScanlators: StateFlow<List<String>> = _rawChapters.map { chs ->
        chs.mapNotNull { it.scanlationGroup }.distinct().sorted()
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chapters: StateFlow<List<ChapterEntity>> = combine(
        _rawChapters,
        sortAscending,
        chapterFilter,
        statusFilter,
        selectedScanlator,
    ) { list, asc, textFilter, statusFilter, scanlator ->
        var result = list
        if (textFilter.isNotBlank()) {
            result = result.filter { it.name.contains(textFilter, ignoreCase = true) }
        }
        result = when (statusFilter) {
            "UNREAD"     -> result.filter { !it.read }
            "READ"       -> result.filter { it.read }
            "DOWNLOADED" -> result.filter { it.downloadStatus == DownloadStatus.DOWNLOADED }
            else         -> result
        }
        if (scanlator != null) {
            result = result.filter { it.scanlationGroup == scanlator }
        }
        // Vicejazycne agregatory (ComicK, comickart): u cisla s EN verzi zahodit
        // ne-EN radky, jinak se michaly jako nerozlisitelne duplicity (audit).
        result = result.preferEnglishChapters()
        // Otevrit jde vzdycky jen EN radek (resolver na to ma strict gate), takze
        // cizojazycne radky - i ty bez EN protejsku, ktere dedup necha - ze
        // seznamu schovat uplne, jinak tap konci chybou/necitelnou kapitolou
        // (nahlaseno: "Coffee wo Shizuka ni" oteviralo vietnamstinu). Kdyby
        // filtr seznam vyprazdnil cely (titul existuje jen v jinem jazyce),
        // nechat vsechno - titul zustane citelny.
        result.englishOnlyChapters().takeIf { it.isNotEmpty() }?.let { result = it }
        if (asc) result.sortedBy { it.chapterNumber }
        else result.sortedByDescending { it.chapterNumber }
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ── Logická kapitolová analýza (JIYU-30/36 integrace) ────────────────────
    // Read-only report nad kanonickou grupou: krytí, mezery, kandidáti duplicit.
    // Přepočet jen při STRUKTURÁLNÍ změně kapitol - read flag/lastPageRead se mění
    // při každém čtení, analýzu neovlivňuje a u mega-seriálů je detekce duplicit
    // kvadratická (běží na IO, ale zbytečné přepočty jsou nepřípustné). Změny v
    // JINÝCH edicích grupy se sem nedostanou reaktivně - pokryté přepočtem při
    // změně této edice a při znovuotevření detailu; mezery se ukazují z cache
    // rychle a zpřesní se po prvním refreshi.
    private val chapterStructure: Flow<List<ChapterStructureKey>> = _rawChapters.map { chs ->
        chs.map {
            ChapterStructureKey(it.id, it.chapterNumber, it.volume, it.scanlationGroup, it.name, it.pageCount, it.dateUpload)
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    val chapterAnalysis: StateFlow<com.haise.jiyu.data.repository.LogicalChapters.Analysis?> =
        chapterStructure
            .mapLatest { structure ->
                if (structure.isEmpty()) null
                else try {
                    chapterAnalyzer.analyze(mangaId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.report("detail:chapterAnalysis")
                    null
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // ── On-demand obsahová verifikace duplicit kapitol (JIYU-36) ─────────────
    // Definitivní výsledky (ověřená duplicita / vyvráceno / neprůkazné) žijí v
    // sdílené perzistentní cache [duplicateVerifier.cachedResults]; přechodné
    // stavy nedostupnosti (offline degradace) drží jen tahle session mapa, aby
    // šlo ověření zkusit znovu po návratu připojení.
    private val _transientDuplicateResults =
        MutableStateFlow<Map<DuplicatePairKey, DuplicateVerificationResult>>(emptyMap())
    private val _verifyingDuplicatePairs = MutableStateFlow<Set<DuplicatePairKey>>(emptySet())
    val verifyingDuplicatePairs: StateFlow<Set<DuplicatePairKey>> = _verifyingDuplicatePairs.asStateFlow()

    val duplicateVerifications: StateFlow<Map<DuplicatePairKey, DuplicateVerificationResult>> =
        combine(duplicateVerifier.cachedResults, _transientDuplicateResults) { cached, transient ->
            transient + cached
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    /**
     * Spustí on-demand multi-page obsahovou verifikaci kandidátského páru (JIYU-36).
     * Výhradně na explicitní akci uživatele – nikdy se nevolá na pozadí a nikdy
     * nemění čtenářský pokrok ani uživatelská data.
     */
    fun verifyDuplicateCandidate(candidate: LogicalChapters.DuplicationCandidate) {
        val key = DuplicatePairKey.of(candidate)
        if (key in _verifyingDuplicatePairs.value) return
        viewModelScope.launch {
            _verifyingDuplicatePairs.update { it + key }
            try {
                val result = duplicateVerifier.verify(candidate)
                if (result is DuplicateVerificationResult.Unavailable) {
                    _transientDuplicateResults.update { it + (key to result) }
                } else {
                    _transientDuplicateResults.update { it - key }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:verifyDuplicate")
                _transientDuplicateResults.update {
                    it + (key to DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.FETCH_FAILED))
                }
            } finally {
                _verifyingDuplicatePairs.update { it - key }
            }
        }
    }

    /** Edice kanonické grupy BEZ aktuální - pro sekci "Další vydání" (JIYU-35). */
    val otherEditions: StateFlow<List<MangaEntity>> = manga.map { m ->
        if (m == null) emptyList()
        else try {
            repository.getCanonicalEditions(mangaId).filter { it.id != mangaId }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("detail:otherEditions")
            emptyList()
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Rozlišení mezery na konkrétní kapitolu v dané edici - pro akci gap řádku.
     * Sdílená implementace [com.haise.jiyu.data.repository.resolveLogicalChapter]:
     * EN-preferovaný řádek, celočíselná přednostně, jinak nejnižší díl (x.1),
     * bonusy x.5+ vyloučeny. Čistě lokální DB dotaz, žádná síť.
     */
    suspend fun resolveGapChapter(editionId: String, logicalNumber: Int): ChapterEntity? {
        val chs = repository.observeChapters(editionId).first()
        return com.haise.jiyu.data.repository.resolveLogicalChapter(chs, logicalNumber)
    }

    // ── Continue tlačítko ─────────────────────────────────────────────────────
    // Pozor na _rawChapters (NE filtrovaný `chapters`): aktivni text/status/scanlator
    // filtr by jinak schoval lastReadChapterId z hlediska a "Pokracovat" skocilo na
    // minByOrNull FILTROVANEHO seznamu - tj. na uplne jinou kapitolu, nebo zmizelo
    // uplne (audit - hlaseny "Spatne pokracovani pri zapnutem filtru").
    val continueChapter: StateFlow<ChapterEntity?> = combine(manga, _rawChapters) { m, chs ->
        // EN filtr i fallback na plny seznam resi pickContinueChapter uvnitr -
        // potrebuje raw radky i pro mapovani lastReadId skryteho EN filtrem.
        pickContinueChapter(chs, m?.lastReadChapterId)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // ── První nepřečtená kapitola (#33) ───────────────────────────────────────
    val firstUnreadChapter: StateFlow<ChapterEntity?> = _rawChapters.map { chs ->
        chs.englishOnlyChapters().ifEmpty { chs }.filter { !it.read }.minByOrNull { it.chapterNumber }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // ── Auto-stahování (#32) ──────────────────────────────────────────────────
    val autoDownload: StateFlow<Boolean> = manga.map { it?.autoDownload ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // ── Vyloučit z aktualizací ────────────────────────────────────────────────
    val excludeFromUpdates: StateFlow<Boolean> = manga.map { it?.excludeFromUpdates ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun toggleExcludeFromUpdates() = viewModelScope.launch {
        repository.setExcludeFromUpdates(mangaId, !excludeFromUpdates.value)
    }

    // ── Oblíbené ──────────────────────────────────────────────────────────────
    val isFavorite: StateFlow<Boolean> = manga.map { it?.isFavorite ?: false }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /**
     * B1 - spekulativni prefetch page-listu pri tapu na kapitolu. Driv se seznam stranek
     * zacal stahovat az uvnitr readeru (serial waterfall: navigace -> reader init ->
     * page list fetch ze site -> teprve pak prvni image). Tap na kapitolu je silny signal
     * ctenarskeho umyslu - fetch zacne okamzite a reader (volajici [MangaRepository.getChapterPages]
     * se stejnym klicem) si rozbehnute volani precte ze sdilene cache SourceContentCache,
     * takze se zadna prace nezduplikuje: loader bezi v aplikacnim scope cache i kdyby se
     * detail mezitim zavrel. Fire-and-forget - vysledek tady nikoho nezajima, jde jen o
     * naplneni cache pred prichodem readeru.
     */
    fun prefetchChapterContent(chapter: com.haise.jiyu.data.db.entity.ChapterEntity) {
        viewModelScope.launch {
            runCatching {
                val manga = repository.getManga(chapter.mangaId) ?: return@launch
                val pages = repository.getChapterPages(chapter.sourceId, chapter.url, manga.url)
                // Druhy k waterfalls collapse: prefetch prvni potrebne stranky - te, kde
                // ctenar skoncil (continue), jinak prvni. Jen na unmetered siti - na
                // metered se spekulativne nestahuji megabyty. URL se sestavi PRESNE jako
                // v readeru (pageDisplayUrl logika: imageUrl > lazy encode), jinak by
                // Coil klic nesedel a prefetch byl zbytecny.
                if (!networkMonitor.isUnmetered) return@launch
                if (pages.isEmpty()) return@launch
                // prectena kapitola se typicky otevira znovu od zacatku - prefetch posledni
                // pozice by byl zbytecny download
                val position = if (chapter.read) 0 else chapter.lastPageRead.coerceIn(0, pages.size - 1)
                val page = pages[position]
                val displayUrl = com.haise.jiyu.util.LazyPageUrl.displayUrlFor(page, chapter.sourceId)
                if (displayUrl.isBlank()) return@launch
                appContext.imageLoader.enqueue(
                    coil.request.ImageRequest.Builder(appContext).data(displayUrl).build(),
                )
            }
        }
    }

    fun toggleFavorite() = viewModelScope.launch {
        repository.setFavorite(mangaId, !isFavorite.value)
    }

    // ── Poznámky (#27) ────────────────────────────────────────────────────────
    val mangaNote: StateFlow<MangaNoteEntity?> = notesRepository.observeNote(mangaId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // ── Tagy (#26) ────────────────────────────────────────────────────────────
    val mangaTags: StateFlow<List<MangaTagEntity>> = notesRepository.observeTags(mangaId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ── Slovník AI překladu (konzistentní jména/techniky napříč kapitolami) ────
    val glossary: StateFlow<List<GlossaryEntity>> = glossaryRepository.observeForManga(mangaId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val defaultTargetLanguage: StateFlow<String> = settings.targetLanguage
        .stateIn(viewModelScope, SharingStarted.Eagerly, "Czech")

    fun addGlossaryEntry(sourceTerm: String, targetTerm: String, targetLanguage: String, protectExact: Boolean = false) {
        val source = sourceTerm.trim()
        val target = targetTerm.trim()
        if (source.isBlank() || target.isBlank()) return
        // Limit delky/poctu slov - bez nej tenhle primy DAO zapis obchazel jediny filtr v
        // appce (isPlausibleGlossaryTerm se aplikuje jen na modelem navrzene terminy), takze
        // sem slo rucne vlozit cokoli libovolne dlouheho, co pak jde do promptu (nahlaseno v auditu).
        viewModelScope.launch {
            glossaryRepository.addManual(mangaId, source, target, targetLanguage, protectExact)
            // Přijetí návrhu = ruční přidání stejného pojmu (viz ReaderViewModel.addGlossaryEntry).
            glossarySuggestionRepository?.consumeIfSuggested(mangaId, source)
        }
    }

    /** Strojem navržené kandidáty do glosáře (viz extractGlossaryCandidates) pro surfacing v detailu. */
    val glossarySuggestions: StateFlow<List<com.haise.jiyu.data.db.entity.GlossarySuggestionEntity>> =
        (glossarySuggestionRepository?.observePending(mangaId) ?: kotlinx.coroutines.flow.flowOf(emptyList()))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Trvale zamítne návrh - už se nenabídne (v1). */
    fun dismissGlossarySuggestion(suggestion: com.haise.jiyu.data.db.entity.GlossarySuggestionEntity) {
        viewModelScope.launch { glossarySuggestionRepository?.dismiss(suggestion) }
    }

    fun removeGlossaryEntry(entry: GlossaryEntity) = viewModelScope.launch { glossaryRepository.delete(entry) }

    /** Přepne [GlossaryEntity.protectExact] na existujícím záznamu - viz [GlossaryBottomSheet]. */
    fun toggleGlossaryProtectExact(entry: GlossaryEntity) {
        viewModelScope.launch { glossaryRepository.setProtectExact(entry, !entry.protectExact) }
    }

    /**
     * Uloží/zruší volitelný kontext pro AI překladač (viz
     * [com.haise.jiyu.data.db.entity.MangaEntity.translationContextNote]) - NA ROZDÍL od
     * [mangaNote] výše se posílá modelu při každém překladu. Prázdný/jen-mezerový text = žádný
     * kontext (ukládá se null, ne prázdný řetězec). Nemění existující cache - projeví se až u
     * příštího/ručně vyžádaného překladu (viz [com.haise.jiyu.ui.reader.ReaderViewModel.retranslatePage]).
     */
    fun setTranslationContextNote(note: String) {
        viewModelScope.launch { repository.setTranslationContextNote(mangaId, note) }
    }

    // ── Čtecí status ──────────────────────────────────────────────────────────
    val readingStatus: StateFlow<String?> = manga.map { it?.readingStatus }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * Nastavení statusu (Čtu/Dokončeno/...) samo o sobě NEpřidává mangu do knihovny -
     * [MangaDao.setReadingStatus] jen zapíše sloupec `readingStatus`, zatímco Knihovna i
     * Seznam (viz [MangaDao.observeLibrary]/[MangaDao.observeByReadingStatus]) filtrují
     * na `inLibrary = 1`. Bez tohohle volání by manga se zvoleným statusem, na kterou
     * uživatel nikdy neťukl bookmark ikonu, zůstala navždy neviditelná v obou seznamech -
     * přesně nahlášený bug (status nastaven, historie čtení existuje, ale 0 titulů všude).
     */
    fun setReadingStatus(status: String?) = viewModelScope.launch {
        repository.setReadingStatus(mangaId, status)
        if (status != null && manga.value?.inLibrary != true) addToLibrary()
        pushComickStatus(status)
    }

    // ── Hodnocení (#41) ───────────────────────────────────────────────────────
    val userRating: StateFlow<Int?> = manga.map { it?.userRating }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // ── Čas čtení této mangy ──────────────────────────────────────────────────
    val readingTimeMs: StateFlow<Long> = manga.map { it?.readingTimeMs ?: 0L }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    // ── MAL tracking ──────────────────────────────────────────────────────────
    val malId: StateFlow<Int?> = manga.map { it?.malId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val malScore: StateFlow<Float?> = manga.map { it?.malScore }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val malHasClientId get() = malRepository.hasClientId

    private val _malSearchResults = MutableStateFlow<List<MalManga>>(emptyList())
    val malSearchResults: StateFlow<List<MalManga>> = _malSearchResults.asStateFlow()

    private val _malSearchLoading = MutableStateFlow(false)
    val malSearchLoading: StateFlow<Boolean> = _malSearchLoading.asStateFlow()

    private var searchMalJob: Job? = null

    fun searchMal(query: String) {
        searchMalJob?.cancel()
        searchMalJob = viewModelScope.launch {
            _malSearchLoading.value = true
            try {
                _malSearchResults.value = malRepository.searchManga(query)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:searchMal")
            } finally {
                // Zrušené hledání (nahrazené novějším) vypínač nesmí shodit - běží už další.
                if (isActive) _malSearchLoading.value = false
            }
        }
    }

    fun linkMalId(malManga: MalManga) = viewModelScope.launch {
        repository.setMalId(mangaId, malManga.id)
        repository.setMalScore(mangaId, malManga.score)
    }

    fun unlinkMal() = viewModelScope.launch {
        val oldId = malId.value ?: manga.value?.malId
        repository.setMalId(mangaId, null)
        repository.setMalScore(mangaId, null)
        if (oldId != null) settings.clearTrackerHighWatermark("${com.haise.jiyu.settings.TrackerWatermarkPrefix.MAL}$oldId")
    }

    fun openMalPage(context: Context) {
        malId.value?.let { malRepository.openMalPage(context, it) }
    }

    /** Stáhne uživatelův status/skóre z MAL webu zpět do appky (obousměrná synchronizace). */
    fun syncFromMal() = viewModelScope.launch {
        val id = malId.value ?: return@launch
        val remote = malRepository.getMyStatus(id) ?: return@launch
        remote.status?.let { status ->
            val mapped = when (status) {
                "reading"      -> "READING"
                "completed"    -> "COMPLETED"
                "on_hold"      -> "ON_HOLD"
                "dropped"      -> "DROPPED"
                "plan_to_read" -> "PLAN_TO_READ"
                else           -> null
            }
            if (mapped != null) repository.setReadingStatus(mangaId, mapped)
        }
        remote.score?.let { score -> repository.setRating(mangaId, score * 10) }
    }

    // ── AniList tracking ──────────────────────────────────────────────────────
    val aniListIsLoggedIn: StateFlow<Boolean> = aniListRepository.isAuthenticated
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val aniListId: StateFlow<Int?> = settings.aniListIdMap
        .map { json ->
            try { org.json.JSONObject(json).optInt(mangaId, 0).takeIf { it > 0 } } catch (_: Exception) { null }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _aniListSearchResults = MutableStateFlow<List<AniListRepository.AniListManga>>(emptyList())
    val aniListSearchResults: StateFlow<List<AniListRepository.AniListManga>> = _aniListSearchResults.asStateFlow()

    private val _aniListSearchLoading = MutableStateFlow(false)
    val aniListSearchLoading: StateFlow<Boolean> = _aniListSearchLoading.asStateFlow()

    private var searchAniListJob: Job? = null

    fun searchAniList(query: String) {
        searchAniListJob?.cancel()
        searchAniListJob = viewModelScope.launch {
            _aniListSearchLoading.value = true
            try {
                _aniListSearchResults.value = aniListRepository.searchManga(query)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:searchAniList")
            } finally {
                // Zrušené hledání (nahrazené novějším) vypínač nesmí shodit - běží už další.
                if (isActive) _aniListSearchLoading.value = false
            }
        }
    }

    fun linkAniList(result: AniListRepository.AniListManga) = viewModelScope.launch {
        aniListRepository.linkManually(mangaId, result.id)
    }

    fun unlinkAniList() = viewModelScope.launch {
        aniListRepository.unlink(mangaId)
    }

    fun openAniListPage(context: Context) {
        aniListId.value?.let { id ->
            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://anilist.co/manga/$id")))
        }
    }

    // ── Kitsu tracking ────────────────────────────────────────────────────────
    val kitsuId: StateFlow<String?> = manga.map { it?.kitsuId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val kitsuScore: StateFlow<Float?> = manga.map { it?.kitsuScore }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val kitsuIsLoggedIn: StateFlow<Boolean> = kitsuAuthManager.isLoggedIn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _kitsuSearchResults = MutableStateFlow<List<KitsuManga>>(emptyList())
    val kitsuSearchResults: StateFlow<List<KitsuManga>> = _kitsuSearchResults.asStateFlow()

    private val _kitsuSearchLoading = MutableStateFlow(false)
    val kitsuSearchLoading: StateFlow<Boolean> = _kitsuSearchLoading.asStateFlow()

    private var searchKitsuJob: Job? = null

    fun searchKitsu(query: String) {
        searchKitsuJob?.cancel()
        searchKitsuJob = viewModelScope.launch {
            _kitsuSearchLoading.value = true
            try {
                _kitsuSearchResults.value = kitsuRepository.searchManga(query)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:searchKitsu")
            } finally {
                // Zrušené hledání (nahrazené novějším) vypínač nesmí shodit - běží už další.
                if (isActive) _kitsuSearchLoading.value = false
            }
        }
    }

    fun linkKitsu(kitsuManga: KitsuManga) = viewModelScope.launch {
        repository.setKitsuId(mangaId, kitsuManga.id)
        repository.setKitsuScore(mangaId, kitsuManga.score)
        val userId = kitsuRepository.fetchUserId()
        if (userId != null) kitsuAuthManager.saveUserId(userId)
    }

    fun unlinkKitsu() = viewModelScope.launch {
        val oldId = kitsuId.value ?: manga.value?.kitsuId
        repository.setKitsuId(mangaId, null)
        repository.setKitsuScore(mangaId, null)
        if (oldId != null) settings.clearTrackerHighWatermark("${com.haise.jiyu.settings.TrackerWatermarkPrefix.KITSU}$oldId")
    }

    fun openKitsuPage(context: Context) {
        kitsuId.value?.let { kitsuRepository.openKitsuPage(context, it) }
    }

    /** Stáhne uživatelův status/skóre z Kitsu webu zpět do appky (obousměrná synchronizace). */
    fun syncFromKitsu() = viewModelScope.launch {
        val id = kitsuId.value ?: return@launch
        val remote = kitsuRepository.getMyLibraryEntry(id) ?: return@launch
        remote.status?.let { status ->
            val mapped = when (status) {
                "current"   -> "READING"
                "completed" -> "COMPLETED"
                "on_hold"   -> "ON_HOLD"
                "dropped"   -> "DROPPED"
                "planned"   -> "PLAN_TO_READ"
                else        -> null
            }
            if (mapped != null) repository.setReadingStatus(mangaId, mapped)
        }
        remote.ratingTwenty?.let { rt -> repository.setRating(mangaId, rt * 5) }
    }

    // ── MangaUpdates tracking ─────────────────────────────────────────────────
    val muId: StateFlow<Long?> = manga.map { it?.mangaUpdatesId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val muIsLoggedIn: StateFlow<Boolean> = muRepository.isLoggedIn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _muSearchResults = MutableStateFlow<List<MuManga>>(emptyList())
    val muSearchResults: StateFlow<List<MuManga>> = _muSearchResults.asStateFlow()

    private val _muSearchLoading = MutableStateFlow(false)
    val muSearchLoading: StateFlow<Boolean> = _muSearchLoading.asStateFlow()

    private var searchMuJob: Job? = null

    fun searchMu(query: String) {
        searchMuJob?.cancel()
        searchMuJob = viewModelScope.launch {
            _muSearchLoading.value = true
            try {
                _muSearchResults.value = muRepository.searchManga(query)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:searchMu")
            } finally {
                // Zrušené hledání (nahrazené novějším) vypínač nesmí shodit - běží už další.
                if (isActive) _muSearchLoading.value = false
            }
        }
    }

    fun linkMu(muManga: MuManga) = viewModelScope.launch {
        repository.setMangaUpdatesId(mangaId, muManga.id)
    }

    fun unlinkMu() = viewModelScope.launch {
        val oldId = muId.value ?: manga.value?.mangaUpdatesId
        repository.setMangaUpdatesId(mangaId, null)
        if (oldId != null) settings.clearTrackerHighWatermark("${com.haise.jiyu.settings.TrackerWatermarkPrefix.MANGA_UPDATES}$oldId")
    }

    fun openMuPage(context: Context) {
        muId.value?.let { muRepository.openMuPage(context, it) }
    }

    /** Stáhne uživatelův status/skóre z MangaUpdates webu zpět do appky (obousměrná synchronizace). */
    fun syncFromMu() = viewModelScope.launch {
        val id = muId.value ?: return@launch
        val remote = muRepository.getMyStatus(id) ?: return@launch
        remote.listId?.let { listId ->
            val mapped = when (listId) {
                0    -> "READING"
                1    -> "PLAN_TO_READ"
                2    -> "COMPLETED"
                3    -> "DROPPED"
                4    -> "ON_HOLD"
                else -> null
            }
            if (mapped != null) repository.setReadingStatus(mangaId, mapped)
        }
        remote.rating?.let { r -> repository.setRating(mangaId, (r * 10).toInt()) }
    }

    // ── Comick tracking ───────────────────────────────────────────────────────
    val comickHid: StateFlow<String?> = manga.map { it?.comickHid }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val comickIsConnected: StateFlow<Boolean> = comickAuthManager.isConnected
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val comickHasWriteScope: StateFlow<Boolean> = comickAuthManager.hasWriteScope
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _comickSearchResults = MutableStateFlow<List<ComickTitle>>(emptyList())
    val comickSearchResults: StateFlow<List<ComickTitle>> = _comickSearchResults.asStateFlow()

    private val _comickSearchLoading = MutableStateFlow(false)
    val comickSearchLoading: StateFlow<Boolean> = _comickSearchLoading.asStateFlow()

    private var searchComickJob: Job? = null

    fun searchComick(query: String) {
        searchComickJob?.cancel()
        searchComickJob = viewModelScope.launch {
            _comickSearchLoading.value = true
            try {
                _comickSearchResults.value = comickRepository.searchTitles(query)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:searchComick")
            } finally {
                // Zrušené hledání (nahrazené novějším) vypínač nesmí shodit - běží už další.
                if (isActive) _comickSearchLoading.value = false
            }
        }
    }

    fun linkComick(title: ComickTitle) = viewModelScope.launch {
        repository.setComickHid(mangaId, title.hid)
        // Titul na Comick sledovat nemusíme - getLibraryEntry pak vrati null a sync je no-op.
        // Schvalne BEZ comickSyncMode gate (na rozdil od syncFromComick): rucni navazani
        // je vedomy akt uzivatele, takze remote status/rating/progress aplikujeme i v OFF.
        comickImportManager.syncMangaFromRemote(mangaId, title.hid)
    }

    fun unlinkComick() = viewModelScope.launch {
        repository.setComickHid(mangaId, null)
    }

    fun openComickPage(context: Context) {
        val m = manga.value ?: return
        // Comick-source manga ma v url slug (lepsi odkaz); jinak hid - web ho taky resolvne.
        val slug = m.url.removePrefix("https://api.comick.dev/comic/")
            .takeIf { m.sourceId == "comick" && it != m.url }
        val target = slug ?: comickHid.value ?: return
        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://comick.dev/comic/$target")))
    }

    /**
     * Stáhne uživatelův status/rating/progress z Comick zpět do appky. Stejná pravidla
     * jako import: remote progress se aplikuje jen když je vyšší než lokální. Zamčené
     * na sync mode != off (viz Nastavení -> Služby -> Comick).
     */
    fun syncFromComick() = viewModelScope.launch {
        val hid = comickHid.value ?: return@launch
        if (settings.comickSyncMode.first() == com.haise.jiyu.settings.ComickSyncMode.OFF) return@launch
        comickImportManager.syncMangaFromRemote(mangaId, hid)
    }

    /** Spolecny gate pro vsechny write pushy: twoway mode + skutecne udeleny write scope. */
    private suspend fun canPushComick(hid: String?): Boolean =
        hid != null &&
            settings.comickSyncMode.first() == com.haise.jiyu.settings.ComickSyncMode.TWOWAY &&
            comickAuthManager.hasWriteScope.first()

    private suspend fun pushComickStatus(status: String?) {
        val hid = comickHid.value ?: return
        if (!canPushComick(hid)) return
        // null = user status zrusil; Comick neumi status "odebrat" (jen unfollow) - nepushujem.
        val code = localStatusToComick(status) ?: return
        try {
            comickRepository.patchEntry(hid, status = code)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("detail:comick:pushStatus")
        }
    }

    private suspend fun pushComickRating(rating: Int?, clear: Boolean) {
        val hid = comickHid.value ?: return
        if (!canPushComick(hid)) return
        try {
            comickRepository.patchEntry(hid, rating = rating, clearRating = clear)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("detail:comick:pushRating")
        }
    }

    /**
     * Unfollow na Comick - VYHRADNE explicitni potvrzena akce uzivatele (sync nikdy nevola
     * DELETE). Smaze vzdaleny zaznam (status+progress+poznamky na Comicku) a odpoji lokalni
     * hid; lokalni knihovna zustava nedotcena. Gated na write scope (sync mode muze byt pull).
     */
    fun unfollowComick() = viewModelScope.launch {
        val hid = comickHid.value ?: return@launch
        if (!comickAuthManager.hasWriteScope.first()) return@launch
        if (comickRepository.deleteEntry(hid)) repository.setComickHid(mangaId, null)
    }

    // ── Kategorie ─────────────────────────────────────────────────────────────
    val allCategories: StateFlow<List<CategoryEntity>> = repository.observeCategories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val mangaCategoryIds: StateFlow<List<String>> = repository.observeCategoryIdsForManga(mangaId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ── Pull-to-refresh & error ───────────────────────────────────────────────
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** Akce k chybě obnovení (Vyřešit ověření, nová adresa, ...) - viz [com.haise.jiyu.util.ErrorAction]. */
    private val _errorAction = MutableStateFlow<com.haise.jiyu.util.ErrorAction?>(null)
    val errorAction: StateFlow<com.haise.jiyu.util.ErrorAction?> = _errorAction.asStateFlow()

    /** Provede nabízenou akci a při úspěchu obnoví kapitoly znovu. */
    fun performErrorAction() {
        val action = _errorAction.value ?: return
        viewModelScope.launch {
            val retry = errorActionHandler.perform(action)
            _errorAction.value = null
            if (retry) refreshChapters()
        }
    }

    // ── Akce ──────────────────────────────────────────────────────────────────

    fun toggleSort() { savedStateHandle["chapterSortAsc"] = !sortAscending.value }

    fun setChapterFilter(query: String) { savedStateHandle["chapterQuery"] = query }

    fun markAllRead() {
        viewModelScope.launch {
            val chapters = repository.getAllChapters(mangaId)
            repository.markChaptersRead(chapters.map { it.id })
            // Trackery: "oznacit vse prectene" pushne progress na nejvyssi kapitolu -
            // bez toho by hromadna akce nechala AniList/Comick/Kitsu/... tise pozadu
            // (push se normalne dela jen v readeru pri docteni kapitoly).
            val top = chapters.filter { it.chapterNumber > 0 }.maxByOrNull { it.chapterNumber }
            val m = manga.value
            if (top != null && m != null) trackerSyncCoordinator.syncReadProgress(m, top)
        }
    }

    fun toggleCategory(categoryId: String) {
        viewModelScope.launch {
            if (categoryId in mangaCategoryIds.value) repository.removeMangaFromCategory(mangaId, categoryId)
            else repository.addMangaToCategory(mangaId, categoryId)
        }
    }

    fun removeFromLibrary() {
        viewModelScope.launch {
            repository.removeFromLibrary(mangaId)
        }
    }

    // ── Přidání do knihovny (z náhledu mangy ze zdroje, co ještě není přidaná) ──
    data class PendingLibraryAdd(
        val sourceName: String,
        val matches: List<DuplicateMatch>,
        val newChapterCount: Int,
    )

    private val _pendingLibraryAdd = MutableStateFlow<PendingLibraryAdd?>(null)
    val pendingLibraryAdd: StateFlow<PendingLibraryAdd?> = _pendingLibraryAdd.asStateFlow()

    fun addToLibrary() {
        val m = manga.value ?: return
        viewModelScope.launch {
            val matches = repository.findLibraryMatchesByTitle(m.title, m.sourceId)
            if (matches.isNotEmpty()) {
                val sourceName = sourceManager.getById(m.sourceId)?.name ?: m.sourceId
                _pendingLibraryAdd.value = PendingLibraryAdd(sourceName, matches, chapters.value.size)
                return@launch
            }
            performAddToLibrary()
        }
    }

    private fun performAddToLibrary() {
        viewModelScope.launch {
            repository.addExistingToLibrary(mangaId)
            val catId = settings.defaultCategoryId.first()
            if (catId != null) repository.addMangaToCategory(mangaId, catId)
        }
    }

    fun confirmAddDespiteDuplicate() {
        _pendingLibraryAdd.value = null
        performAddToLibrary()
    }

    fun cancelDuplicateAdd() { _pendingLibraryAdd.value = null }

    fun refreshChapters() {
        val current = manga.value ?: return
        if (!networkMonitor.isOnline) {
            _errorMessage.value = appContext.getString(R.string.detail_error_no_internet)
            return
        }
        // Souběžný refresh (dvojklik, pull-to-refresh + automatický po obnovení sítě) by spustil dva
        // běhy nad stejnými daty - druhý se zahodí.
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            _errorMessage.value = null
            _errorAction.value = null
            _relinkOffered.value = false
            try {
                val sManga = SManga(current.sourceId, current.url, current.title, current.coverUrl, current.description, current.status, contentType = current.contentType)
                // Detaily jedou SOUBĚŽNĚ s kapitolami - jsou nezávislé (jiný endpoint,
                // jiný DB zápis) a sériově by refresh zbytečně platil dva síťové
                // kolečka. Detaily jsou kosmetické - jejich chyba/zrušení při
                // selhání kapitol nevadí (refreshMangaDetails sám síťové chyby polyká).
                kotlinx.coroutines.coroutineScope {
                    val details = async {
                        runCatching { repository.refreshMangaDetails(mangaId, sManga) }
                    }
                    repository.refreshChapters(mangaId, sManga)
                    details.await()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bezny refresh selhal - zkusi se jeste najit titul podle nazvu na STEJNEM
                // zdroji (web mohl prestavet URL, titul porad existuje) drivnez se ukaze
                // chyba. Cokoliv v recovery selze -> tise se spadne zpet na PUVODNI chybu,
                // recovery nikdy nezhorsi soucasne chovani (viz MangaRepository.recoverMangaLink).
                // Jen při jednoznačném "nenalezeno" (HTTP 404/410) - výpadek sítě, timeout nebo 5xx
                // znamenají, že web je dočasně nedostupný, ne že titul změnil adresu; hledání podle
                // názvu by mohlo knihovní záznam přepojit na úplně jiný titul.
                val recovered = if (isNotFoundError(e)) {
                    try { repository.recoverMangaLink(mangaId) } catch (e2: kotlinx.coroutines.CancellationException) { throw e2 } catch (_: Exception) { false }
                } else {
                    false
                }
                if (recovered) {
                    _errorMessage.value = null
                    val fresh = repository.getManga(mangaId)
                    if (fresh != null) {
                        val freshManga = SManga(fresh.sourceId, fresh.url, fresh.title, fresh.coverUrl, fresh.description, fresh.status, contentType = fresh.contentType)
                        try { repository.refreshMangaDetails(mangaId, freshManga) } catch (_: Exception) { /* kosmeticke detaily, neni kriticke */ }
                    }
                } else {
                    _errorMessage.value = appContext.getString(R.string.detail_error_refresh_failed, e.toFriendlyMessage())
                    _errorAction.value = e.toErrorAction()
                    // Refresh selhal i po same-source recovery -> nabídni přesun na jiný zdroj
                    // (mrtvá doména = UnknownHost/timeout, ne jen 404 - proto bez rozdílu chyby).
                    if (current.sourceId != "comick") _relinkOffered.value = true
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    private suspend fun queueDownload(chapter: ChapterEntity, mangaUrl: String) =
        downloadQueue.enqueueManual(repository, chapter, mangaUrl)

    fun downloadChapter(chapter: ChapterEntity) {
        if (chapter.sourceId == "comick") return
        val mangaUrl = manga.value?.url ?: return
        viewModelScope.launch {
            queueDownload(chapter, mangaUrl)
        }
    }

    fun downloadAll() {
        val mangaUrl = manga.value?.url ?: return
        viewModelScope.launch {
            chapters.value
                // JIYU-38: sdilena EN politika - cizojazycne radky strict ctecka neotevre,
                // stahovat je je plytvani datama/mistom. Jednojazycne zdroje (null jazyk)
                // filtr propuští beze zmeny.
                .englishOnlyChapters()
                .filter { it.downloadStatus == DownloadStatus.NOT_DOWNLOADED || it.downloadStatus == DownloadStatus.ERROR }
                .filter { it.sourceId != "comick" }
                .forEach { chapter ->
                    queueDownload(chapter, mangaUrl)
                }
        }
    }

    fun downloadUnread() {
        val mangaUrl = manga.value?.url ?: return
        viewModelScope.launch {
            chapters.value
                .englishOnlyChapters() // JIYU-38 - viz downloadAll
                .filter { !it.read && (it.downloadStatus == DownloadStatus.NOT_DOWNLOADED || it.downloadStatus == DownloadStatus.ERROR) }
                .filter { it.sourceId != "comick" }
                .forEach { chapter ->
                    queueDownload(chapter, mangaUrl)
                }
        }
    }

    /**
     * Zaradi dalsich [n] neprectenych kapitol k prekladu na pozadi (viz TranslateChapterWorker).
     *
     * Bere se od nejnizsiho cisla kapitoly z NEPRECTENYCH - to je "kam se ctenar dostal".
     * Prelozit dopredu uz precetene kapitoly nedava smysl a jen by to sezralo znakovou kvotu.
     */
    fun translateNextN(n: Int) {
        viewModelScope.launch {
            val ids = com.haise.jiyu.translate.chaptersToTranslateAhead(
                chapters.value.map {
                    com.haise.jiyu.translate.TranslatableChapter(
                        id = it.id,
                        number = it.chapterNumber,
                        read = it.read,
                    )
                },
                count = n,
            )
            translateQueue.enqueue(
                ids,
                settings.targetLanguage.first(),
                settings.sourceLanguage.first(),
                settings.sfxTranslationMode.first(),
            )
        }
    }

    fun downloadFirstN(n: Int) {
        val mangaUrl = manga.value?.url ?: return
        viewModelScope.launch {
            chapters.value
                .filter { !it.read && (it.downloadStatus == DownloadStatus.NOT_DOWNLOADED || it.downloadStatus == DownloadStatus.ERROR) }
                .filter { it.sourceId != "comick" }
                .sortedBy { it.chapterNumber }
                .take(n)
                .forEach { chapter ->
                    queueDownload(chapter, mangaUrl)
                }
        }
    }

    fun markReadUpTo(chapterId: String) {
        viewModelScope.launch {
            val target = repository.getChapter(chapterId) ?: return@launch
            repository.markChaptersRead(
                repository.getAllChapters(mangaId)
                    .filter { it.chapterNumber <= target.chapterNumber }
                    .map { it.id },
            )
        }
    }

    fun markChapterRead(chapterId: String, read: Boolean) {
        viewModelScope.launch {
            // Rucni "precteno" razitkuje cas zmeny stejne jako davkove markChaptersRead -
            // lastReadAt=0 by vymazal cas posledniho cteni (ztrata udaje o aktivite) a proti
            // davkovemu chovani bylo nekonzistentni. U "neprecteno" zustava 0 (semantika
            // resetu pozice - viz ChapterDao.updateProgress).
            repository.updateReadProgress(
                chapterId, read = read, lastPageRead = 0,
                lastReadAt = if (read) System.currentTimeMillis() else 0L,
            )
        }
    }

    fun clearError() { _errorMessage.value = null }

    // ── Relink na jiný zdroj ────────────────────────────────────────────────────
    // Nabídka se ukáže po selhání refreshe (mrtvá doména/zdroj nedá 404, ale
    // UnknownHost/timeout - proto flag nestaví jen isNotFoundError větev). ComicK je
    // metadatový katalog bez vlastních stránek - přesouvat ho jinam nemá význam.
    private val _relinkOffered = MutableStateFlow(false)
    val relinkOffered: StateFlow<Boolean> = _relinkOffered.asStateFlow()

    /**
     * Zdroj odpověděl, ale žádnou čitelnou kapitolu nemá (typicky titul, který MangaDex jen odkazuje na web
     * vydavatele). Bez vysvětlení by seznam zůstal prázdný a nebylo by poznat, jestli se ještě načítá.
     */
    val sourceHasNoChapters: StateFlow<Boolean> = combine(
        manga, _rawChapters, _isRefreshing, _errorMessage,
    ) { m, chapters, refreshing, error ->
        m != null && hasNoReadableChapters(m.sourceId, m.lastChapterRefreshAt, chapters.size, refreshing, error != null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _relinkSearching = MutableStateFlow(false)
    val relinkSearching: StateFlow<Boolean> = _relinkSearching.asStateFlow()

    private val _relinkCandidates = MutableStateFlow<List<RelinkCandidate>>(emptyList())
    val relinkCandidates: StateFlow<List<RelinkCandidate>> = _relinkCandidates.asStateFlow()

    /** Název cílového zdroje po úspěšném přesunu - screen na to zavře sheet a ukáže potvrzení. */
    private val _relinkApplied = MutableStateFlow<String?>(null)
    val relinkApplied: StateFlow<String?> = _relinkApplied.asStateFlow()

    private var relinkJob: Job? = null

    fun startRelinkSearch() {
        val m = manga.value ?: return
        // origin muze byt null - zdroj mohl z appky zmizet uplne (CrossSourceSearch pak
        // konzervativne preskoci jazykovy filtr a adult zdroje vylouci, viz jeho doc).
        val origin = sourceManager.getByIdSync(m.sourceId)
        if (relinkJob?.isActive == true) return
        _relinkCandidates.value = emptyList()
        _relinkSearching.value = true
        relinkJob = viewModelScope.launch {
            val favorites = settings.favoriteSourceIds.first()
            // Párovací klíče VŠECH uložených kapitol (ne filtrovaného výpisu z UI).
            val knownNumbers = _rawChapters.first()
                .filter { !it.isFallbackSource }
                .mapTo(HashSet()) { chapterMatchKey(it.chapterNumber) }
            try {
                crossSourceSearch.seeds(m, origin).collect { seed ->
                    val collision = repository.getMangaBySourceAndUrl(seed.source.id, seed.manga.url)
                        ?.takeIf { it.id != mangaId } != null
                    val matched = seed.chapters.count { chapterMatchKey(it.chapterNumber) in knownNumbers }
                    _relinkCandidates.value = (_relinkCandidates.value + RelinkCandidate(
                        source = seed.source,
                        manga = seed.manga,
                        chapters = seed.chapters,
                        matchedChapterCount = matched,
                        isFavorite = seed.source.id in favorites,
                        alreadyInLibrary = collision,
                    )).sortedWith(compareBy({ it.alreadyInLibrary }, { -it.matchedChapterCount }, { !it.isFavorite }))
                }
            } finally {
                _relinkSearching.value = false
            }
        }
    }

    fun cancelRelinkSearch() {
        relinkJob?.cancel()
        _relinkSearching.value = false
    }

    fun applyRelink(candidate: RelinkCandidate) {
        if (candidate.alreadyInLibrary) return
        viewModelScope.launch {
            relinkJob?.cancel()
            _relinkSearching.value = false
            val ok = try {
                repository.relinkMangaToSource(mangaId, candidate.manga, candidate.chapters)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("detail:relink")
                false
            }
            if (ok) {
                _relinkOffered.value = false
                _relinkCandidates.value = emptyList()
                _relinkApplied.value = candidate.source.name
                // refreshChapters() čte `manga.value` - ten se po změně sourceId dozvedi az
                // s dalsi emisi z observeMangaById, takze by mohl jet stale na MRTVY zdroj
                // (a znovu nabidnout relink). Refresh běží proto na čerstvé entitě z DB.
                _isRefreshing.value = true
                try {
                    val fresh = repository.getManga(mangaId)
                    if (fresh != null) {
                        val sManga = SManga(fresh.sourceId, fresh.url, fresh.title, fresh.coverUrl, fresh.description, fresh.status, contentType = fresh.contentType)
                        repository.refreshChapters(mangaId, sManga)
                        repository.refreshMangaDetails(mangaId, sManga)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _errorMessage.value = appContext.getString(R.string.detail_error_refresh_failed, e.toFriendlyMessage())
                    _errorAction.value = e.toErrorAction()
                } finally {
                    _isRefreshing.value = false
                }
            } else {
                _errorMessage.value = appContext.getString(R.string.detail_relink_failed)
            }
        }
    }

    // ── Cross-source migration preserving full user state ─────────────────────
    private val _migrationState = MutableStateFlow<MangaMigrationState>(MangaMigrationState.Idle)
    val migrationState: StateFlow<MangaMigrationState> = _migrationState.asStateFlow()
    private var migrationJob: Job? = null

    fun resetMigrationState() {
        migrationJob?.cancel()
        _migrationState.value = MangaMigrationState.Idle
    }

    fun refererForSource(sourceId: String): String? = sourceManager.getByIdSync(sourceId)?.homepageUrl

    fun searchMigrationTargets(rawQuery: String) {
        val m = manga.value ?: return
        val q = rawQuery.trim()
        if (q.isEmpty()) return
        migrationJob?.cancel()
        _migrationState.value = MangaMigrationState.Searching
        migrationJob = viewModelScope.launch {
            val origin = sourceManager.getByIdSync(m.sourceId)
            val favorites = settings.favoriteSourceIds.first()
            val knownNumbers = _rawChapters.first()
                .filter { !it.isFallbackSource }
                .mapTo(HashSet()) { chapterMatchKey(it.chapterNumber) }
            val queryEntity = m.copy(title = q)
            val collected = mutableListOf<RelinkCandidate>()
            try {
                crossSourceSearch.seeds(queryEntity, origin, relaxedTitleMatch = true).collect { seed ->
                    if (seed.source.id == m.sourceId) return@collect
                    val matched = seed.chapters.count { chapterMatchKey(it.chapterNumber) in knownNumbers }
                    val candidate = RelinkCandidate(
                        source = seed.source,
                        manga = seed.manga,
                        chapters = seed.chapters,
                        matchedChapterCount = matched,
                        isFavorite = seed.source.id in favorites,
                        alreadyInLibrary = false,
                    )
                    collected.add(candidate)
                    val sorted = collected.sortedWith(compareBy({ -it.matchedChapterCount }, { !it.isFavorite }, { it.source.name }))
                    _migrationState.value = MangaMigrationState.Results(sorted)
                }
                if (collected.isEmpty()) {
                    _migrationState.value = MangaMigrationState.Results(emptyList())
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _migrationState.value = MangaMigrationState.Error(e.toFriendlyMessage())
            }
        }
    }

    fun executeMigration(
        candidate: RelinkCandidate,
        markBelowMaxRead: Boolean,
        removeOldFromLibrary: Boolean,
    ) {
        migrationJob?.cancel()
        _migrationState.value = MangaMigrationState.Migrating
        migrationJob = viewModelScope.launch {
            val result = repository.migrateManga(
                oldMangaId = mangaId,
                target = candidate.manga,
                markBelowMaxRead = markBelowMaxRead,
                removeOldFromLibrary = removeOldFromLibrary,
                prefetchedChapters = candidate.chapters,
            )
            _migrationState.value = result.fold(
                onSuccess = { MangaMigrationState.Done(it) },
                onFailure = { MangaMigrationState.Error(it.toFriendlyMessage()) },
            )
        }
    }

    fun consumeRelinkApplied() { _relinkApplied.value = null }

    fun setReaderDirection(direction: String?) {
        viewModelScope.launch { repository.setMangaReaderDirection(mangaId, direction) }
    }

    // ── Auto-stahování (#32) ──────────────────────────────────────────────────
    fun toggleAutoDownload() {
        viewModelScope.launch { repository.setAutoDownload(mangaId, !autoDownload.value) }
    }

    // ── Hromadné označení rozsahu ─────────────────────────────────────────────
    fun markAllOlderAsRead(chapter: ChapterEntity) = viewModelScope.launch {
        repository.markChaptersRead(
            repository.getAllChapters(mangaId)
                .filter { it.chapterNumber <= chapter.chapterNumber }
                .map { it.id },
        )
    }

    fun markAllNewerAsUnread(chapter: ChapterEntity) = viewModelScope.launch {
        repository.markChaptersUnread(
            repository.getAllChapters(mangaId)
                .filter { it.chapterNumber >= chapter.chapterNumber }
                .map { it.id },
        )
    }

    // ── Poznámky (#27) ────────────────────────────────────────────────────────
    fun saveNote(content: String) {
        viewModelScope.launch { notesRepository.saveNote(mangaId, content) }
    }

    // ── Hodnocení (#41) ───────────────────────────────────────────────────────
    fun setRating(rating: Int) {
        viewModelScope.launch {
            repository.setRating(mangaId, rating)
            val m = manga.value ?: return@launch
            try { aniListRepository.updateScore(mangaId, m.title, rating * 20) } catch (e: Exception) { e.report("detail:anilist:updateScore") }
            // Jiyu 0-100 -> Comick 1-10 int (zaokrouhleno).
            pushComickRating((rating / 10f).roundToInt().coerceIn(1, 10), clear = false)
        }
    }

    fun clearRating() {
        viewModelScope.launch {
            repository.setRating(mangaId, null)
            pushComickRating(null, clear = true)
        }
    }


    // ── Tagy (#26) ────────────────────────────────────────────────────────────
    fun addTag(tag: String) {
        val trimmed = tag.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch { notesRepository.addTag(mangaId, trimmed) }
    }

    fun removeTag(tag: String) {
        viewModelScope.launch { notesRepository.removeTag(mangaId, tag) }
    }
}

/** `true` = zdroj odpověděl jednoznačným "nenalezeno" (HTTP 404/410, viz `bodyOrThrow`). */
internal fun isNotFoundError(e: Throwable): Boolean = e.isHttpNotFound()

/**
 * Vybere kapitolu pro tlačítko "Pokračovat". Bez historie = nejnižší kapitola.
 * S historií: rozčtená kapitola (read=false) se resumeuje na ní samé (lastPageRead),
 * dočtená (read=true) přeskočí na PRVNÍ nepřečtenou za ní - poslední přečtená už
 * číst znovu nedává smysl (audit importu: ComicK "continue 132" ukazoval Jiyu
 * "Pokračovat 131" - remote progress.number je poslední přečtená, ne další).
 * Když za ní nic nepřečteného není, vrátí se poslední kapitola (dočtená série).
 */
/** Strukturální fingerprint kapitoly pro distinctUntilChanged - bez read stavů. */
private data class ChapterStructureKey(
    val id: String,
    val number: Float,
    val volume: String?,
    val scanlator: String?,
    val name: String,
    val pageCount: Int,
    val dateUpload: Long,
)

internal fun pickContinueChapter(rawChs: List<ChapterEntity>, lastReadId: String?): ChapterEntity? {
    if (rawChs.isEmpty()) return null
    // Jen EN-oteviratelne radky (resolver na ne-EN odpovi errorem); fallback na plny
    // seznam u titulu, co EN radky nema vubec.
    val chs = rawChs.englishOnlyChapters().ifEmpty { rawChs }
    if (lastReadId == null) return chs.firstStoryChapter()
    var last = chs.find { it.id == lastReadId }
    if (last == null) {
        // lastReadId ukazuje na radek, ktery zobrazovany seznam nema - typicky stary
        // zapis z doby pred EN preferenci (ne-EN varianta cisla, kterou EN filtr ted
        // skryva). Namapovat podle cisla na EN radek tehoz cisla misto padu na
        // minByOrNull = kapitola 1/0 (hlaseno: "cetl do 8, knihovna ukazuje 0").
        // Cislo 0 nededuplikujeme - vice bezciselnych kapitol jsou odlisne entity.
        val stored = rawChs.find { it.id == lastReadId }
        if (stored != null && stored.chapterNumber != 0f) {
            last = chs.firstOrNull { it.chapterNumber == stored.chapterNumber }
        }
    }
    if (last == null) return chs.firstStoryChapter()
    if (!last.read) return last
    val candidates = chs.filter { !it.read && it.chapterNumber > last.chapterNumber }
    val nextNum = candidates.minOfOrNull { it.chapterNumber } ?: return last
    val block = candidates.filter { it.chapterNumber == nextNum }
    // Vic verzi tehoz cisla (ruzne scanlacni skupiny) - drzet se skupiny, kterou
    // uzivatel cetl; neni-li u ciloveho cisla, prvni dostupna verze (stejna
    // lepivost jako adjacentChapterIndex v ctecce).
    val lastGroup = last.scanlationGroup?.trim()?.lowercase()?.ifBlank { null }
    return block.firstOrNull {
        lastGroup != null && it.scanlationGroup?.trim()?.lowercase() == lastGroup
    } ?: block.first()
}

private fun isStoryZeroChapter(name: String): Boolean {
    val low = name.trim().lowercase()
    if (low.startsWith("ex:") || low.startsWith("ex ") || low.startsWith("extra")) return false
    return low.contains("prologue") || low.contains("prolog") ||
        low.contains("oneshot") || low.contains("one-shot")
}

private fun List<ChapterEntity>.firstStoryChapter(): ChapterEntity? {
    if (isEmpty()) return null
    if (any { it.chapterNumber >= 1f }) {
        val main = filter { ch ->
            ch.chapterNumber >= 1f || (ch.chapterNumber == 0f && isStoryZeroChapter(ch.name))
        }
        if (main.isNotEmpty()) {
            return main.minByOrNull { it.chapterNumber }
        }
    }
    return minByOrNull { it.chapterNumber }
}

/** Prázdný seznam kapitol je potvrzený stav, ne načítání ani chyba. ComicK nemá vlastní kapitoly nikdy - je to
 *  jen katalog, a jinam se nepřesouvá. */
internal fun hasNoReadableChapters(
    sourceId: String,
    lastChapterRefreshAt: Long,
    chapterCount: Int,
    refreshing: Boolean,
    hasError: Boolean,
): Boolean = sourceId != "comick" && lastChapterRefreshAt > 0L && chapterCount == 0 && !refreshing && !hasError

/** Rozhodnuti, jestli se ma pri otevreni detailu spustit tichy background refresh
 *  seznamu kapitol (JIYU-23). Refresh skipujeme, kdyz: neni internet, titul jeste
 *  nema zadne kapitoly (prazdny stav resi instant-open blok v init - ten ukazuje
 *  chybu uzivateli, protoze bez cache neni co ukazat), nebo je seznam cerstvy
 *  (nekdo - updater/manualni pull/predchozi auto-refresh - ho stahnul pred mene
 *  nez [CHAPTER_LIST_STALE_MS]). lastChapterRefreshAt = 0 znamena "nikdy
 *  neprobehl uspesny refresh" -> vzdy stale. */
internal fun shouldAutoRefreshChapterList(
    lastChapterRefreshAt: Long,
    online: Boolean,
    hasChapters: Boolean,
    now: Long = System.currentTimeMillis(),
): Boolean {
    if (!online || !hasChapters) return false
    return now - lastChapterRefreshAt > CHAPTER_LIST_STALE_MS
}

/** Stale prah pro tichy refresh seznamu kapitol pri otevreni detailu. 2 hodiny:
 *  kratke proti periodickemu updateru (12 h vychozi), aby aktivne cteny titul mel
 *  nove kapitoly bez manualniho pullu, ale dost dlouhe, aby typicke cteni
 *  (otevreni detailu parokrat za sezení) nespoustelo fetch pokazde. */
internal const val CHAPTER_LIST_STALE_MS = 2 * 60 * 60 * 1000L
