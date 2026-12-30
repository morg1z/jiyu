package com.haise.jiyu.ui.reader

import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.translate.GlossaryRepository
import com.haise.jiyu.data.tracking.TrackerSyncCoordinator
import com.haise.jiyu.data.repository.HistoryRepository
import android.content.Context
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.repeatOnLifecycle
import coil.Coil
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.util.SleepTimerManager
import com.haise.jiyu.work.AutoDeleteWorker
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.repository.englishOnlyChapters
import com.haise.jiyu.data.repository.isEnglishChapter
import com.haise.jiyu.ui.resolver.ChapterRange
import com.haise.jiyu.ui.resolver.RESOLUTION_FRESH_MS
import com.haise.jiyu.ui.resolver.deriveGroupSignals
import com.haise.jiyu.ui.resolver.isGenericGroupToken
import com.haise.jiyu.ui.resolver.normalizeGroupToken
import com.haise.jiyu.ui.resolver.rankCandidates
import com.haise.jiyu.util.toFriendlyMessage
import com.haise.jiyu.data.repository.preferEnglishChapters
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.settings.ReadingDirection
import com.haise.jiyu.settings.ReadingMode
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.translate.TranslateRepository
import com.haise.jiyu.translate.normalizeOriginal
import com.haise.jiyu.translate.TranslatedBlock
import com.haise.jiyu.util.ChapterStorage
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.haise.jiyu.util.ErrorReporter
import com.haise.jiyu.util.LazyPageUrl
import com.haise.jiyu.util.report
import com.haise.jiyu.util.toErrorAction

/**
 * Progress překladu kapitoly. [ocrStage] = úvodní OCR fáze před vlastním překladem
 * (counter done/total pak počítá rozpoznané stránky, ne přeložené) - bez odlišení
 * fáze progress UI "zamrzalo" na poslední emitované stránce po celou dobu OCR
 * (hlášené "zmrzlé 14/24" u Vagabond ch7).
 */
data class TranslationProgress(val done: Int, val total: Int, val ocrStage: Boolean = false)

/** Jak dlouho po poslednim cteni jeste ma smysl obnovovat presnou stranku/scroll - viz [ReaderViewModel.loadChapter]. */
private const val POSITION_FRESHNESS_MS = 10L * 24 * 60 * 60 * 1000

/**
 * Strop na stažení seznamu stránek kapitoly (repository.getChapterPages) - beze stropu umí
 * RetryInterceptor × CloudflareInterceptor (viz AppModule.kt) v nejhorším případě viset i přes
 * minutu BEZE JAKÉKOLI výjimky (retry opakuje celý interceptor řetězec včetně interaktivního
 * Cloudflare řešení), takže appka jinak zůstane trvale na "načítání" bez chybové hlášky - přesně
 * to uživatel hlásil ("kapitola se někdy nenačte správně").
 */
private const val CHAPTER_LOAD_TIMEOUT_MS = 45_000L

/** Kolikrat appendNextWebtoonSegment zkusi fetch stranek dalsi kapitoly, nez se vzdá - viz retry smycka (dead-end fix). */
private const val APPEND_FETCH_ATTEMPTS = 3
private const val APPEND_RETRY_DELAY_MS = 2_000L

/** Kolik stranek pred koncem posledniho segmentu se v paged nekonecnem cteni
 *  spusti appendNextWebtoonSegment - viz [ReaderViewModel.onPagedFlatPageChanged]. */
private const val PAGED_APPEND_PREFETCH_DISTANCE = 4

/** Kolik stranek od ZACATKU prvniho segmentu se v paged nekonecnem cteni
 *  spusti prependPreviousWebtoonSegment - viz [ReaderViewModel.onPagedFlatPageChanged]. */
private const val PAGED_PREPEND_PREFETCH_DISTANCE = 4

/**
 * JIYU-27: TTL zamítnutí donoru obsahovou verifikací - zamítnutí je většinou trvalé
 * (donor řeže jinak), ale host/donor zdroj se může změnit i uprostřed dlouhé čtecí session
 * (scanlator doplní stránky, zdrojové přesměrování). 30min je kompromis: nekonečné retry
 * by znamenalo donor sweep při každém selhání stránky, žádné TTL zase zamítnutí navěky.
 */
private const val DONOR_REJECT_TTL_MS = 30L * 60 * 1000

/**
 * JIYU-27: TTL donor-kandidát cache - pozitivní i negativní záznamy expirují. 15 minut:
 * kratší než reject TTL, protože absence donoru je typicky přechodná (zdroj down, síť),
 * zatímco obsahové zamítnutí je spíš trvalá vlastnost dvojice zdrojů.
 */
private const val DONOR_CACHE_TTL_MS = 15L * 60 * 1000

/** Timestamped záznam donor-kandidát cache (JIYU-27) - null pages = negativní odpověď s vlastní expirací. */
private data class DonorCacheEntry(val pages: Pair<com.haise.jiyu.source.MangaSource, List<com.haise.jiyu.source.Page>>?, val at: Long)


/** Kolik stránek dopředu drží omezený (úsporný/zpoplatněná síť) prefetch - viz [ReaderViewModel.prefetchNextPage]. */
private const val LIMITED_PREFETCH_AHEAD = 3

/** Minimální odstup mezi force refreshi page listu jedné kapitoly - viz [ReaderViewModel.refreshSameSourcePages]. */
private const val PAGES_REFRESH_WINDOW_MS = 120_000L

private const val TAG = "ReaderPrefetch"

@HiltViewModel
class ReaderViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    @param:ApplicationContext private val context: Context,
    private val repository: MangaRepository,
    private val translateRepository: TranslateRepository,
    private val settings: SettingsRepository,
    private val historyRepository: HistoryRepository,
    private val trackerSyncCoordinator: TrackerSyncCoordinator,
    private val glossaryRepository: GlossaryRepository,
    // Nullable: glosářové návrhy jsou nadstavba - bez repozitáře (ruční konstrukce v testech)
    // se prostě nezobrazí. Hilt produkci naplní.
    private val glossarySuggestionRepository: com.haise.jiyu.translate.GlossarySuggestionRepository? = null,
    private val sleepTimerManager: SleepTimerManager,
    private val networkMonitor: com.haise.jiyu.util.NetworkMonitor,
    private val errorActionHandler: com.haise.jiyu.source.ErrorActionHandler,
    private val translateQueue: com.haise.jiyu.translate.TranslateQueue,
    private val sourceManager: com.haise.jiyu.source.SourceManager,
    private val pageGapFiller: com.haise.jiyu.source.PageGapFiller,
    private val comicKResolver: com.haise.jiyu.source.comick.ComicKChapterResolver,
    private val canonicalChapterAnalyzer: com.haise.jiyu.data.repository.CanonicalChapterAnalyzer,
    // Nullable ze stejného důvodu jako glossarySuggestionRepository.
    private val authRepository: com.haise.jiyu.auth.AuthRepository? = null,
    private val pageImageSource: com.haise.jiyu.util.PageImageSource? = null,
) : ViewModel() {

    // Navigation převádí text "null" v odkazu na skutečný null, takže jiyu://…?chapterId=null z cizí
    // appky nebo QR kódu projde i jako "povinný" argument. Neznámé id smí skončit prázdnou
    // obrazovkou, ne pádem.
    private val chapterEntityId: String = savedStateHandle.get<String>("chapterId").orEmpty()

    /** Akce k selhání načtení kapitoly (Vyřešit ověření, nová adresa) - viz [com.haise.jiyu.util.ErrorAction]. */
    private val _chapterErrorAction = MutableStateFlow<com.haise.jiyu.util.ErrorAction?>(null)
    val chapterErrorAction: StateFlow<com.haise.jiyu.util.ErrorAction?> = _chapterErrorAction.asStateFlow()

    /** Zdroj vydal jen ukázku kapitoly (viz [com.haise.jiyu.util.ChapterPreviewOnlyException]) - UI to vysvětlí. */
    private val _chapterPreviewOnly = MutableStateFlow(false)
    val chapterPreviewOnly: StateFlow<Boolean> = _chapterPreviewOnly.asStateFlow()

    /** Provede nabízenou akci a při úspěchu načte kapitolu znovu. */
    fun performChapterErrorAction() {
        val action = _chapterErrorAction.value ?: return
        viewModelScope.launch {
            val retry = errorActionHandler.perform(action)
            _chapterErrorAction.value = null
            if (retry) launchLoadChapter(currentChapter?.id ?: chapterEntityId)
        }
    }
    private val startIncognito: Boolean = savedStateHandle["incognito"] ?: false
    private val startPageOverride: Int = savedStateHandle["page"] ?: -1
    private var startPageOverrideConsumed = false
    private var currentChapter: ChapterEntity? = null
    private var currentManga: MangaEntity? = null
    private var allChapters: List<ChapterEntity> = emptyList()

    private val _allChaptersFlow = MutableStateFlow<List<ChapterEntity>>(emptyList())
    val allChaptersFlow: StateFlow<List<ChapterEntity>> = _allChaptersFlow.asStateFlow()

    private val _jumpToPage = MutableStateFlow<Int?>(null)
    val jumpToPage: StateFlow<Int?> = _jumpToPage.asStateFlow()
    fun jumpToPage(pageIndex: Int) { _jumpToPage.value = pageIndex }
    fun clearJump() { _jumpToPage.value = null }

    private val _pages = MutableStateFlow<List<String>>(emptyList())
    val pages: StateFlow<List<String>> = _pages.asStateFlow()

    // Referer hlavicka pro stahovani obrazku aktualni kapitoly - viz
    // MangaRepository.sourceHomepage. Jeden referer pro celou kapitolu (ne per-stranka),
    // protoze vsechny stranky kapitoly patri stejnemu zdroji.
    private val _pageReferer = MutableStateFlow<String?>(null)
    val pageReferer: StateFlow<String?> = _pageReferer.asStateFlow()

    private val _comickUnavailable = MutableStateFlow(false)
    val comickUnavailable: StateFlow<Boolean> = _comickUnavailable.asStateFlow()

    private val _chapterComments = MutableStateFlow<List<com.haise.jiyu.source.comments.ChapterComment>>(emptyList())
    val chapterComments: StateFlow<List<com.haise.jiyu.source.comments.ChapterComment>> = _chapterComments.asStateFlow()

    private val _commentsLoading = MutableStateFlow(false)
    val commentsLoading: StateFlow<Boolean> = _commentsLoading.asStateFlow()

    /** true, pokud AKTUALNI zdroj kapitoly komentare vubec poskytuje (viz MangaSource.
     * supportsChapterComments) - ridi, jestli se tlacitko "Komentare" v ctecce vubec zobrazi. */
    private val _commentsSupported = MutableStateFlow(false)
    val commentsSupported: StateFlow<Boolean> = _commentsSupported.asStateFlow()

    private var commentsJob: Job? = null

    fun loadChapterComments() {
        if (_chapterComments.value.isNotEmpty() || commentsJob?.isActive == true) return
        val chapter = currentChapter ?: return
        // coroutineContext.job = reference na sebe sama bez lateinit - drive `lateinit var job`
        // se mohla cist jeste neinicializovana, kdyby coroutine nabehla drive, nez launch()
        // vratil (audit - hypoteticky, ale levna pojistka).
        commentsJob = viewModelScope.launch {
            val self = coroutineContext.job
            _commentsLoading.value = true
            try {
                _chapterComments.value = repository.getChapterComments(chapter.sourceId, chapter.url)
            } catch (e: Exception) {
                e.report("reader:loadChapterComments")
            } finally {
                if (commentsJob === self) _commentsLoading.value = false
            }
        }
    }

    // Jednorazova hlaska "tahle kapitola byla dotazena z jineho zdroje" - viz
    // SourceResolverViewModel.resolveCompleteChapter a ChapterEntity.isFallbackSource.
    private val _fallbackNotice = MutableStateFlow<String?>(null)
    val fallbackNotice: StateFlow<String?> = _fallbackNotice.asStateFlow()
    fun clearFallbackNotice() { _fallbackNotice.value = null }

    /** true pokud je nastavený Supabase/Groq/Gemini klíč - jinak překlad jede jen přes on-device ML Kit. */
    val isApiKeyConfigured = translateRepository.isApiKeyConfigured

    /**
     * AI překlad přes proxy je jen pro přihlášené, odhlášený dostane tiše základní překlad - UI mu to
     * řekne. S vlastním AI serverem (BYOK) přihlášení nepotřebuje.
     */
    val basicTranslationOnly: StateFlow<Boolean> = combine(
        authRepository?.signedOut ?: flowOf(false),
        settings.byokEnabled,
        settings.byokBaseUrl,
    ) { signedOut, byokEnabled, byokUrl ->
        isApiKeyConfigured && signedOut && !(byokEnabled && byokUrl.isNotBlank())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _initialPage = MutableStateFlow(0)
    val initialPage: StateFlow<Int> = _initialPage.asStateFlow()

    private val _currentPage = MutableStateFlow(0)
    val currentPage: StateFlow<Int> = _currentPage.asStateFlow()

    // ── Mezichapterová navigace ──────────────────────────────────────────────
    private val _hasPrevChapter = MutableStateFlow(false)
    val hasPrevChapter: StateFlow<Boolean> = _hasPrevChapter.asStateFlow()

    private val _hasNextChapter = MutableStateFlow(false)
    val hasNextChapter: StateFlow<Boolean> = _hasNextChapter.asStateFlow()

    private val _chapterTitle = MutableStateFlow("")
    val chapterTitle: StateFlow<String> = _chapterTitle.asStateFlow()

    // ID aktualne otevrene kapitoly - seznam kapitol v horni liste na nej scrolluje
    // a zvyraznuje ho, viz ReaderTopBar.
    private val _currentChapterId = MutableStateFlow<String?>(null)
    val currentChapterId: StateFlow<String?> = _currentChapterId.asStateFlow()

    // Nazev titulu (ne kapitoly) - horni lista ho zobrazuje klikatelny, viz onOpenManga
    // v ReaderScreen.
    private val _mangaTitle = MutableStateFlow("")
    val mangaTitle: StateFlow<String> = _mangaTitle.asStateFlow()

    // ── Nastavení čtení ──────────────────────────────────────────────────────
    private val _mangaDirectionOverride = MutableStateFlow<String?>(null)

    /** Per-manga přepsání směru/režimu čtení (null/LTR/RTL/WEBTOON, viz MangaEntity.
     *  readerDirectionOverride) - sheet nastavení čtečky ho nabízí k přepnutí. */
    val mangaDirectionOverride: StateFlow<String?> = _mangaDirectionOverride.asStateFlow()

    /** Surový globální směr čtení (neefektivní - per-manga override řeší [reverseLayout]);
     *  pro výchozí volbu v sheetu nastavení čtečky. */
    val readingDirection: StateFlow<String> = settings.readingDirection
        .stateIn(viewModelScope, SharingStarted.Eagerly, ReadingDirection.LTR)

    val reverseLayout: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        settings.readingDirection,
        _mangaDirectionOverride,
    ) { globalDir, override ->
        when (override) {
            "RTL"     -> true
            "LTR"     -> false
            "WEBTOON" -> false
            else      -> globalDir == ReadingDirection.RTL
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _detectedReadingMode = MutableStateFlow(DetectedReadingMode.UNKNOWN)
    private val detectedPageDimensions = mutableListOf<Pair<Int, Int>>()

    fun reportPageDimensions(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (detectedPageDimensions.size >= 12) return
        detectedPageDimensions.add(width to height)
        val detected = DetectReaderModeUseCase.detect(detectedPageDimensions)
        if (detected != DetectedReadingMode.UNKNOWN) {
            _detectedReadingMode.value = detected
        }
    }

    val isWebtoonMode: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        settings.readingMode,
        _mangaDirectionOverride,
        _detectedReadingMode,
    ) { globalMode, override, detected ->
        when {
            override == "WEBTOON" -> true
            override != null -> false
            globalMode == ReadingMode.WEBTOON -> true
            globalMode == ReadingMode.AUTO -> detected == DetectedReadingMode.WEBTOON
            else -> false
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val readingMode: StateFlow<String> = settings.readingMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, ReadingMode.MANGA)

    val tapZonesEnabled: StateFlow<Boolean> = settings.tapZonesEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val tapZoneGrid: StateFlow<TapZoneGrid> = settings.tapZoneGrid
        .map { TapZoneGrid.deserialize(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, TapZoneGrid())

    val longTapZoneGrid: StateFlow<TapZoneGrid> = settings.longTapZoneGrid
        .map { TapZoneGrid.deserialize(it, TapZoneGrid.DEFAULT_LONG_TAP_GRID) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, TapZoneGrid(TapZoneGrid.DEFAULT_LONG_TAP_GRID))

    fun setTapZoneGrid(grid: TapZoneGrid) {
        viewModelScope.launch { settings.setTapZoneGrid(grid.serialize()) }
    }

    // ── Render-only Color Filters (global + per-manga override) ──────────────
    val globalColorFilter: StateFlow<ReaderColorFilterConfig> = settings.readerColorFilter
        .map { ReaderColorFilterConfig.deserialize(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ReaderColorFilterConfig.DEFAULT)

    private val mangaColorFilterOverrides: StateFlow<Map<String, String>> = settings.mangaColorFilterOverrides
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    fun setGlobalColorFilter(config: ReaderColorFilterConfig) {
        viewModelScope.launch { settings.setReaderColorFilter(config.serialize()) }
    }

    fun setMangaColorFilterOverride(config: ReaderColorFilterConfig?) {
        val mangaId = _currentMangaId.value ?: currentManga?.id ?: return
        viewModelScope.launch { settings.setMangaColorFilterOverride(mangaId, config?.serialize()) }
    }

    // ── Timed Auto-Scroll (Webtoon smooth scroll / Paged auto-advance) ───────
    private val _autoScrollActive = MutableStateFlow(false)
    val autoScrollActive: StateFlow<Boolean> = _autoScrollActive.asStateFlow()

    val autoScrollSpeed: StateFlow<Float> = settings.autoScrollSpeed
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    val autoScrollPageIntervalSec: StateFlow<Int> = settings.autoScrollPageIntervalSec
        .stateIn(viewModelScope, SharingStarted.Eagerly, 6)

    fun toggleAutoScroll() { _autoScrollActive.value = !_autoScrollActive.value }
    fun stopAutoScroll() { _autoScrollActive.value = false }
    fun setAutoScrollSpeed(speed: Float) { viewModelScope.launch { settings.setAutoScrollSpeed(speed) } }
    fun setAutoScrollPageIntervalSec(seconds: Int) { viewModelScope.launch { settings.setAutoScrollPageIntervalSec(seconds) } }

    fun toggleCurrentPageBookmark() {
        val chapter = currentChapter ?: return
        val mangaId = currentManga?.id ?: chapter.mangaId
        val pageIndex = _currentPage.value.coerceAtLeast(0)
        val pageUrl = _pages.value.getOrNull(pageIndex) ?: return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            repository.togglePageBookmark(
                mangaId = mangaId,
                chapterId = chapter.id,
                chapterName = chapter.name,
                pageIndex = pageIndex,
                pageUrl = pageUrl,
            )
        }
    }

    fun deleteBookmark(id: Long) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            repository.deleteBookmark(id)
        }
    }

    fun jumpToBookmark(bookmark: com.haise.jiyu.data.db.entity.PageBookmarkEntity) {
        if (bookmark.chapterId == _currentChapterId.value) {
            jumpToPage(bookmark.pageIndex)
        } else {
            pendingBookmarkPage = bookmark.pageIndex
            launchLoadChapter(bookmark.chapterId)
        }
    }

    private var pendingBookmarkPage: Int? = null

    val webtoonScrollSpeed: StateFlow<Float> = settings.webtoonScrollSpeed
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    val readerTextScale: StateFlow<Float> = settings.readerTextScale
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1f)

    /** JIYU-94: uživatelská volba chování zvukových efektů (SFX) při AI překladu. */
    val sfxTranslationMode: StateFlow<com.haise.jiyu.translate.SfxTranslationMode> = settings.sfxTranslationMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.translate.SfxTranslationMode.DEFAULT)

    /** JIYU-94: uživatelská volba chování textu přímo v kresbě / nápisů při AI překladu. */
    val artTextTranslationMode: StateFlow<com.haise.jiyu.translate.ArtTextTranslationMode> = settings.artTextTranslationMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.translate.ArtTextTranslationMode.DEFAULT)

    val doublePageSpread: StateFlow<Boolean> = settings.doublePageSpread
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val fullscreenEnabled: StateFlow<Boolean> = settings.fullscreenEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val readerTheme: StateFlow<String> = settings.readerTheme
        .stateIn(viewModelScope, SharingStarted.Eagerly, "dark")

    val oledMode: StateFlow<Boolean> = settings.oledMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val pageCurlEnabled: StateFlow<Boolean> = settings.pageCurlEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val curlStyle: StateFlow<String> = settings.curlStyle
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.CurlStyleSetting.CLASSIC)

    val pageScale: StateFlow<String> = settings.pageScale
        .stateIn(viewModelScope, SharingStarted.Eagerly, "fit_width")

    val autoNextChapter: StateFlow<Boolean> = settings.autoNextChapter
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** JIYU-123: nezavisly font noveloveho cteni - klic z UiFont katalogu. */
    val novelFont: StateFlow<String> = settings.novelFont
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.ui.theme.UiFont.SYSTEM.key)

    val novelAppearance: StateFlow<com.haise.jiyu.settings.NovelAppearance> = settings.novelAppearance
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.NovelAppearance())

    fun setNovelAppearance(appearance: com.haise.jiyu.settings.NovelAppearance) {
        viewModelScope.launch { settings.setNovelAppearance(appearance) }
    }

    val infiniteScrollEnabled: StateFlow<Boolean> = settings.infiniteScrollEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val cropBorders: StateFlow<Boolean> = settings.cropBorders
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val volumeKeysNav: StateFlow<Boolean> = settings.volumeKeysNav
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val keepScreenOn: StateFlow<Boolean> = settings.keepScreenOn
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val readerOrientation: StateFlow<String> = settings.readerOrientation
        .stateIn(viewModelScope, SharingStarted.Eagerly, "free")

    val skipReadChapters: StateFlow<Boolean> = settings.skipReadChapters
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Prefetch CELÉ kapitoly jen na nezpoplatněné síti (výchozí zapnuto) - viz
     * [shouldLimitPrefetch]. Na mobilních datech se místo ~5-15 MB předstahování
     * použije rolling +1 stránka jako v úsporném režimu.
     */
    private val prefetchPagesWifiOnly: StateFlow<Boolean> = settings.prefetchPagesWifiOnly
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /**
     * Reaktivní stav omezeného přednačítání pro UI čtečky (např. look-ahead okno ve
     * `WebtoonReader`, READER-07): true při úsporném režimu / nízké paměti nebo na
     * zpoplatněné síti se zapnutým `prefetchPagesWifiOnly`.
     */
    val limitPrefetch: StateFlow<Boolean> = combine(
        prefetchPagesWifiOnly,
        networkMonitor.unmeteredState,
    ) { wifiOnly, unmetered ->
        com.haise.jiyu.util.DeviceResourcePolicy.isSavingResources(context) ||
            (wifiOnly && !unmetered)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setReaderOrientation(orientation: String) { viewModelScope.launch { settings.setReaderOrientation(orientation) } }

    // ── Settery pro sheet nastavení čtečky ───────────────────────────────────
    // Všechny jen delegují na SettingsRepository (DataStore) - čtečka hodnoty čte zpět
    // přes StateFlow výše, takže změna se projeví okamžitě bez restartu kapitoly.

    /** Per-manga přepsání režimu/směru (null = globální výchozí) - stejný zápis jako
     *  MangaDetailViewModel.setReaderDirection, plus okamžitá aktualizace lokálního
     *  stavu, aby se čtečka přepnula bez čekání na re-emisi z DB. */
    fun setMangaReaderDirection(direction: String?) {
        _mangaDirectionOverride.value = direction
        val id = currentManga?.id ?: return
        viewModelScope.launch { repository.setMangaReaderDirection(id, direction) }
    }

    fun setReadingMode(mode: String) { viewModelScope.launch { settings.setReadingMode(mode) } }
    fun setReadingDirection(dir: String) { viewModelScope.launch { settings.setReadingDirection(dir) } }
    fun setPageScale(scale: String) { viewModelScope.launch { settings.setPageScale(scale) } }
    fun setDoublePageSpread(enabled: Boolean) { viewModelScope.launch { settings.setDoublePageSpread(enabled) } }
    fun setCropBorders(enabled: Boolean) { viewModelScope.launch { settings.setCropBorders(enabled) } }
    fun setOledMode(enabled: Boolean) { viewModelScope.launch { settings.setOledMode(enabled) } }
    fun setFullscreenEnabled(enabled: Boolean) { viewModelScope.launch { settings.setFullscreenEnabled(enabled) } }
    fun setWebtoonScrollSpeed(speed: Float) { viewModelScope.launch { settings.setWebtoonScrollSpeed(speed) } }
    fun setTapZonesEnabled(enabled: Boolean) { viewModelScope.launch { settings.setTapZonesEnabled(enabled) } }
    fun setVolumeKeysNav(enabled: Boolean) { viewModelScope.launch { settings.setVolumeKeysNav(enabled) } }
    fun setKeepScreenOn(enabled: Boolean) { viewModelScope.launch { settings.setKeepScreenOn(enabled) } }
    fun setSkipReadChapters(enabled: Boolean) { viewModelScope.launch { settings.setSkipReadChapters(enabled) } }
    fun setAutoNextChapter(enabled: Boolean) { viewModelScope.launch { settings.setAutoNextChapter(enabled) } }
    fun setInfiniteScrollEnabled(enabled: Boolean) { viewModelScope.launch { settings.setInfiniteScrollEnabled(enabled) } }
    fun setPageCurlEnabled(enabled: Boolean) { viewModelScope.launch { settings.setPageCurlEnabled(enabled) } }
    fun setCurlStyle(style: String) { viewModelScope.launch { settings.setCurlStyle(style) } }
    fun setReaderTheme(theme: String) { viewModelScope.launch { settings.setReaderTheme(theme) } }
    fun setReaderTextScale(scale: Float) { viewModelScope.launch { settings.setReaderTextScale(scale) } }

    // ── Přednačítání další kapitoly ──────────────────────────────────────────
    // ConcurrentHashMap - pise se z IO (preloadNextChapter, appendNextWebtoonSegment) a cte/maze z Main
    // (loadChapter); obycejna mapa dovolovala ConcurrentModificationException (audit nalez JIYU-UI-5).
    // Seznam URL stranek predstahovanych sousednich kapitol (next i prev) - loadChapter
    // z nej bere hotovy vysledek misto sitoveho fetchu (viz preloadNextChapter/preloadPrevChapter).
    private val adjacentChapterCache = ConcurrentHashMap<String, List<String>>()
    // Rozběhnuté přednačítací požadavky běží jako potomci viewModelScope (execute v
    // prefetchPagesFrom) - po odchodu ze čtečky se zruší s ním a dál nedrží sloty
    // hostitele ani nezdržují obálky/loga ve výpisu zdroje.
    private var preloadJob: Job? = null
    // Zpetna symetrie [preloadJob]/[preloadChapterId] - predstahovani predchozi kapitoly,
    // viz preloadPrevChapter (samostatne pole, aby prev/next preoady neutekly pres sebe).
    private var prevPreloadJob: Job? = null
    private var prevPreloadChapterId: String? = null
    // Kapitola, pro kterou preloadJob prave stahuje stranky - appendNextWebtoonSegment
    // se na ni pripoji (join) misto druheho paralelniho fetchu.
    private var preloadChapterId: String? = null
    private var spreadDetectJob: Job? = null

    // Jediné probíhající načtení kapitoly - rychlé přepínání (další/předchozí, skok) by jinak
    // nechalo běžet víc loadChapter najednou, které si mezi suspend body přepisují stejné StateFlow.
    private var loadJob: Job? = null

    // ── Přepínač zdrojů (agregovaný ComicK režim) - stav musí být deklarovaný
    // PŘED init blokem: launchLoadChapter z init běží na unconfined dispatcheru
    // eager už během konstrukce a pole deklarovaná až za init by tehdy byla null.
    private val _comickParent = MutableStateFlow<com.haise.jiyu.data.db.entity.MangaEntity?>(null)
    /** Non-null = kapitola patri agregovanemu ComicK titulu -> horni lista ukaze tlacitko prepinace. */
    val comickParent: StateFlow<com.haise.jiyu.data.db.entity.MangaEntity?> = _comickParent.asStateFlow()

    private val _sourceSwitchRows = MutableStateFlow<List<SourceSwitchRow>>(emptyList())
    val sourceSwitchRows: StateFlow<List<SourceSwitchRow>> = _sourceSwitchRows.asStateFlow()

    /** true = probiha prepinani (openPreview + hledani kapitoly) - sheet ukaze spinner na radce. */
    private val _sourceSwitching = MutableStateFlow(false)
    val sourceSwitching: StateFlow<Boolean> = _sourceSwitching.asStateFlow()

    /** true = na pozadi bezi sweep zdroju (stara cache) - sheet ukaze "hledam dalsi" stav. */
    private val _sourceScanning = MutableStateFlow(false)
    val sourceScanning: StateFlow<Boolean> = _sourceScanning.asStateFlow()

    private var rescanJob: Job? = null

    // ── Cross-edition navigace v kanonické grupě (JIYU-30) ───────────────────
    // Deklarace PŘED init blokem - viz poznámka výše u _comickParent (eager init
    // v JVM unit testech s UnconfinedTestDispatcher).
    private sealed interface CanonicalGroupContext {
        data object SingleEdition : CanonicalGroupContext
        data class MultiEdition(
            val canonicalId: String,
            val analysis: com.haise.jiyu.data.repository.LogicalChapters.Analysis,
            val editionsById: Map<String, MangaEntity>,
            val catalogsById: Map<String, EditionCatalog>,
        ) : CanonicalGroupContext
    }

    // Cache analýzy kanonické grupy per mangaId - všechny edice téže grupy sdílí
    // jeden objekt, takže CanonicalChapterAnalyzer.analyze běží nejvýše jednou za grupu.
    private val canonicalGroupCache = ConcurrentHashMap<String, CanonicalGroupContext>()
    // Kapitoly živé v aktivních segmentech nekonečného čtení (včetně cizích edic) -
    // switchActiveSegment, append/prepend i onPagePermanentlyFailed je najdou mimo allChapters.
    private val segmentChaptersById = ConcurrentHashMap<String, ChapterEntity>()
    // Domovská edice, ve které uživatel čtečku otevřel (preferuje návrat po dočasném můstku).
    private var homeEditionId: String? = null
    // Jednorázový banner přechodu edice připravený pro následující loadChapter.
    private var pendingCrossEditionNotice: String? = null

    /** Banner „Pokračuje v jiném vydání: <název>“ při přechodu edice v pageru / infinite paged. */
    private val _editionTransitionNotice = MutableStateFlow<String?>(null)
    val editionTransitionNotice: StateFlow<String?> = _editionTransitionNotice.asStateFlow()
    fun clearEditionTransitionNotice() { _editionTransitionNotice.value = null }

    /** Dialog při pokusu o přechod přes nedostupnou logickou kapitolu (Pager / tlačítka). */
    private val _unavailableGapPrompt = MutableStateFlow<GapInterstitialState?>(null)
    val unavailableGapPrompt: StateFlow<GapInterstitialState?> = _unavailableGapPrompt.asStateFlow()

    /** Stavová karta na konci nekonečného proudu (Webtoon / infinite paged) pro chybějící
     *  logickou kapitolu - nikdy tiše nepřeskakuje. */
    private val _webtoonEndGap = MutableStateFlow<GapInterstitialState?>(null)
    val webtoonEndGap: StateFlow<GapInterstitialState?> = _webtoonEndGap.asStateFlow()

    private fun launchLoadChapter(id: String, crossEditionNotice: String? = null) {
        pendingCrossEditionNotice = crossEditionNotice
        loadJob?.cancel()
        loadJob = viewModelScope.launch { loadChapter(id) }
    }
    private var novelPreloadJob: Job? = null
    private var mangaTranslatePreloadJob: Job? = null

    /** Indexy stránek AKTUÁLNÍ kapitoly, pro které už proběhl prefetch - viz reset v [loadChapter].
     *  ConcurrentHashMap-backed set - paralelni prefetch workery (PREFETCH_PARALLELISM) ho
     *  zapisuji z Dispatchers.IO a prefetchNextPage z Main; obycejny set by riskoval
     *  ConcurrentModificationException. */
    private val prefetchedPageIndices = ConcurrentHashMap.newKeySet<Int>()

    // Sekvencni prefetch cele kapitoly (viz startChapterPrefetch) - jeden job na kapitolu,
    // pri vymene kapitoly se zrusi a spusti novy.
    private var chapterPrefetchJob: Job? = null

    private val _webtoonScrollOffset = MutableStateFlow(0)
    val webtoonScrollOffset: StateFlow<Int> = _webtoonScrollOffset.asStateFlow()

    // ── Nekonečné čtení (webtoon segmenty) ───────────────────────────────────
    //
    // Mimo "Nekonečné čtení" má tenhle seznam vždy přesně JEDEN segment (aktuálně otevřenou
    // kapitolu - viz konec loadChapter) a chová se úplně stejně jako dřívější plochý seznam
    // `pages` předávaný do WebtoonReaderu. Se zapnutým nastavením appendNextWebtoonSegment()
    // přidává na konec DALŠÍ kapitolu (mísí se do souvislého scrollu) - vědomě se NEMAŽE
    // (viz dokumentace u onWebtoonVisibleChapterChanged, proč).
    private val _webtoonSegments = MutableStateFlow<List<WebtoonSegment>>(emptyList())
    val webtoonSegments: StateFlow<List<WebtoonSegment>> = _webtoonSegments.asStateFlow()

    // True po dobu, co appendNextWebtoonSegment stahuje stranky dalsi kapitoly -
    // WebtoonReader tim ukaze "Nacitam dalsi kapitolu" radek na konci listu misto
    // tiche slepe ulicky (live audit: ~28 s bez jakekoliv odezvy).
    private val _webtoonAppendingNext = MutableStateFlow(false)
    val webtoonAppendingNext: StateFlow<Boolean> = _webtoonAppendingNext.asStateFlow()
    private var appendingSegmentJob: Job? = null

    // Zpetna symetrie nekonecneho cteni - viz prependPreviousWebtoonSegment.
    private val _webtoonPrependingPrev = MutableStateFlow(false)
    val webtoonPrependingPrev: StateFlow<Boolean> = _webtoonPrependingPrev.asStateFlow()
    private var prependingSegmentJob: Job? = null

    // Stabilni identita otevreneho proudu nekonecneho cteni ("epoch" pro klice
    // ctecek). Nastavuje se JEN pri plnem otevreni kapitoly (loadChapter) -
    // append/prepend ho nemeni. Bez nej by prepend zmenil `segments.first()` a
    // paged ctecka by jako na novou kapitolu resetovala pozici na initialPage.
    private val _webtoonEpoch = MutableStateFlow<String?>(null)
    val webtoonEpoch: StateFlow<String?> = _webtoonEpoch.asStateFlow()

    // Scroll ve webtoon rezimu emituje pozici na kazdy pixel behem flingu - zapis do DB
    // na kazdou zmenu by appku zbytecne zatezoval. Misto toho se pri kazde zmene zrusi
    // predchozi cekajici zapis a naplanuje novy o 600 ms pozdeji, takze se skutecne
    // zapise az kdyz se scrollovani na chvili zastavi (presne tam, kde uzivatel realne
    // skoncil cteni), ne prubezne behem pohybu.
    private var scrollPersistJob: Job? = null
    // Posledni debounce-ovany offset cekajici na DB zapis - onCleared ho flushne,
    // jinak se poslednich ~600 ms scroll pozice pri killu/obrazovce-zpet ztratilo.
    private var pendingScrollPersist: Pair<String, Int>? = null

    /**
     * Joby běžících/čekajících [retranslatePage] per chapterId - viz komentář v
     * [retranslatePage].
     */
    private val retranslatePageJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    fun saveWebtoonScrollOffset(offset: Int) {
        val chapterId = currentChapter?.id ?: return
        if (incognitoMode.value) return
        // In-memory hodnota hned (pro restore po config-change) - do DB se zapise az
        // debounce-ovane nize; driv se _webtoonScrollOffset menil jen v loadChapter a
        // po rotaci se obnovoval stale pixel offset z doby otevreni kapitoly (audit).
        _webtoonScrollOffset.value = offset
        pendingScrollPersist = chapterId to offset
        scrollPersistJob?.cancel()
        scrollPersistJob = viewModelScope.launch {
            delay(600L)
            repository.updateScrollOffset(chapterId, offset, System.currentTimeMillis())
            pendingScrollPersist = null
        }
    }

    // ── Incognito mode (route flag + global setting + auto-NSFW) ─────────────
    private val _sessionIncognitoOverride = MutableStateFlow<Boolean?>(if (startIncognito) true else null)
    private val _globalIncognito = MutableStateFlow(false)
    private val _incognitoMode = MutableStateFlow(startIncognito)
    val incognitoMode: StateFlow<Boolean> = _incognitoMode.asStateFlow()

    private fun recomputeIncognito() {
        _incognitoMode.value = _sessionIncognitoOverride.value ?: _globalIncognito.value
    }

    private val _isNsfwContent = MutableStateFlow(false)
    val isNsfwContent: StateFlow<Boolean> = _isNsfwContent.asStateFlow()

    private val _showNsfwIncognitoPrompt = MutableStateFlow(false)
    val showNsfwIncognitoPrompt: StateFlow<Boolean> = _showNsfwIncognitoPrompt.asStateFlow()

    private val promptedNsfwMangaIds = mutableSetOf<String>()
    private var streakUpdated = false

    fun toggleIncognito() {
        _sessionIncognitoOverride.value = !_incognitoMode.value
        recomputeIncognito()
    }

    fun confirmNsfwIncognito(enable: Boolean) {
        _showNsfwIncognitoPrompt.value = false
        if (enable) {
            _sessionIncognitoOverride.value = true
            recomputeIncognito()
        } else if (!_incognitoMode.value) {
            if (!streakUpdated) {
                streakUpdated = true
                viewModelScope.launch { settings.updateReadingStreak() }
            }
            currentChapter?.let { ch ->
                viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    repository.recordChapterOpened(ch.id, ch.mangaId)
                }
            }
        }
    }

    // ── Session timer ────────────────────────────────────────────────────────
    private val sessionStartMs = System.currentTimeMillis()
    private val _sessionElapsed = MutableStateFlow(0L)
    val sessionElapsed: StateFlow<Long> = _sessionElapsed.asStateFlow()

    private val _isOfflineChapter = MutableStateFlow(false)
    val isOfflineChapter: StateFlow<Boolean> = _isOfflineChapter.asStateFlow()

    private val _isNovelSource = MutableStateFlow(false)
    val isNovelSource: StateFlow<Boolean> = _isNovelSource.asStateFlow()

    private val _novelText = MutableStateFlow("")
    val novelText: StateFlow<String> = _novelText.asStateFlow()

    private val _chapterIndex = MutableStateFlow(0)
    private val _chapterCount = MutableStateFlow(0)
    val chapterProgress: StateFlow<Float> = kotlinx.coroutines.flow.combine(_chapterIndex, _chapterCount) { idx, count ->
        if (count <= 1) 0f else idx.toFloat() / (count - 1).toFloat()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0f)

    private val _spreadPageIndices = MutableStateFlow<Set<Int>>(emptySet())
    val spreadPageIndices: StateFlow<Set<Int>> = _spreadPageIndices.asStateFlow()

    // ── Překlad ──────────────────────────────────────────────────────────────
    private val _translateMode = MutableStateFlow(false)
    val translateMode: StateFlow<Boolean> = _translateMode.asStateFlow()

    private val _translationProgress = MutableStateFlow<TranslationProgress?>(null)
    val translationProgress: StateFlow<TranslationProgress?> = _translationProgress.asStateFlow()

    /**
     * D1 - true dokud běží tichý prefetch překladu PŘÍŠTÍ kapitoly
     * ([preloadNextChapterMangaTranslation]). Dřív neviditelný feature: uživatel u konce
     * kapitoly nevěděl, že přechod bude seamless. UI zobrazí nenápadnou indikaci -
     * jen informativní stav, nic interaktivního.
     */
    private val _nextChapterPreloading = MutableStateFlow(false)
    val nextChapterPreloading: StateFlow<Boolean> = _nextChapterPreloading.asStateFlow()

    private val _translatedPages = MutableStateFlow<Map<Int, List<TranslatedBlock>>>(emptyMap())
    val translatedPages: StateFlow<Map<Int, List<TranslatedBlock>>> = _translatedPages.asStateFlow()

    /**
     * True, když AKTUÁLNÍ stránka obsahuje blok přeložený degradovaným záložním modelem
     * proxy (vyčerpaná denní kvóta primárního - viz TranslatedBlock.degraded). UI díky
     * tomu pozná, že kvalita překladu je dočasně omezená - flag přežívá i v cache,
     * takže varování se ukáže i po znovuotevření kapitoly.
     */
    val currentPageDegraded: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        _translatedPages, _currentPage,
    ) { pages, page -> pages[page]?.any { it.degraded } == true }
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), false)

    /**
     * PERZISTENTNÍ obdoba [_translatedPages] klíčovaná i podle kapitoly - jen pro
     * [WebtoonReader]. `_translatedPages` je plochá mapa jen podle indexu stránky V RÁMCI
     * AKTUÁLNÍ kapitoly - v běžném (stránkovaném) čtení je vždy jen jedna "aktuální"
     * kapitola, takže to stačí. Ve "Nekonečném čtení" ale LazyColumn drží (a prefetchuje)
     * stránky VÍCE kapitol současně, a lokální index se v každé kapitole čísluje znovu od 0 -
     * sdílená plochá mapa tak mohla ukázat bubliny JEDNÉ kapitoly na stránkách JINÉ (nahlášeno
     * v auditu, "cizí bubliny na cizích stránkách"). Tahle mapa se navíc (na rozdíl od
     * [_translatedPages]) NIKDY neresetuje při přechodu mezi segmenty - jako vedlejší efekt to
     * řeší i dřívější nález "scroll přes hranici kapitoly zahodí už hotový překlad".
     */
    // Max pocet kapitol drzenych v prekladove cache - viz putTranslatedPage (LRU evikce).
    private val MAX_TRANSLATED_CHAPTERS_CACHED = 12

    private val _translatedPagesByChapter = MutableStateFlow<Map<String, Map<Int, List<TranslatedBlock>>>>(emptyMap())
    val translatedPagesByChapter: StateFlow<Map<String, Map<Int, List<TranslatedBlock>>>> = _translatedPagesByChapter.asStateFlow()

    /**
     * Stránky, kde překlad SELHAL (OCR error/timeout, žádný provider v dávce
     * neodpověděl, přerušení dávky rate limitem) - klíčované stejně jako
     * [_translatedPagesByChapter] (chapterId -> lokální indexy stránek). Bez
     * odlišení od "stránky bez textu" čtenář nepoznal, že stránka 13 s reálným
     * dialogem zkrátka spadla a jde zkusit znovu - ukáže se retry chip.
     * Úspěšný překlad/emit stránku ze setu odebírá (viz putTranslatedPage).
     */
    private val _translateFailedPages = MutableStateFlow<Map<String, Set<Int>>>(emptyMap())
    val translateFailedPages: StateFlow<Map<String, Set<Int>>> = _translateFailedPages.asStateFlow()

    /** Stránky, kde OCR čistě doběhl bez nálezu textu (viz TranslateRepository.onPageNoText) -
     *  informativní chip, ne retry-error (ale retry u flaky OCR má smysl). */
    private val _translateNoTextPages = MutableStateFlow<Map<String, Set<Int>>>(emptyMap())
    val translateNoTextPages: StateFlow<Map<String, Set<Int>>> = _translateNoTextPages.asStateFlow()

    /** Označí stránku kapitoly jako neúspěšně přeloženou - viz [_translateFailedPages]. */
    private fun markTranslatePageFailed(chapterId: String, pageIndex: Int) {
        // update{} = atomicky read-modify-write: tyto funkce volaji i korutiny na
        // Dispatchers.IO (preloadCachedTranslations pri appendu webtoon segmentu),
        // zatimco jine zapisy jedou na Main - `value = value + x` by se dva kroky
        // mohl prolozit a jeden zapis prepsat druhy (audit #6).
        _translateFailedPages.update { m ->
            m + (chapterId to ((m[chapterId] ?: emptySet()) + pageIndex))
        }
    }

    /** Označí stránku jako "bez detekovaného textu" - viz [_translateNoTextPages]. */
    private fun markTranslatePageNoText(chapterId: String, pageIndex: Int) {
        _translateNoTextPages.update { m ->
            m + (chapterId to ((m[chapterId] ?: emptySet()) + pageIndex))
        }
    }

    /**
     * Zapíše do OBOU map najednou - viz komentář u [_translatedPagesByChapter]. Do ploché
     * mapy jen když [chapterId] odpovídá AKTUÁLNÍ kapitole: opožděný callback z jobu, který
     * mezitím zrušilo přepnutí kapitoly (loadChapter / segment v nekonečném čtení / změna
     * jazyka), se po cancel() ještě může vykonat (už byl naplánovaný na Main) a bez
     * kontroly by vykreslil bubliny staré kapitoly na stránku nové se stejným indexem.
     * Per-chapter mapa se plní vždy - je klíčovaná správně a WebtoonReader ji čte i pro
     * odscrollané segmenty.
     */
    private fun putTranslatedPage(chapterId: String, pageIndex: Int, blocks: List<TranslatedBlock>) {
        // Prázdný list pro dosud NEZÁZNAMENANOU stránku neukládat - znamená "stránka
        // bez bublin/keše s nulovým obsahem" a vepsaný záznam {index: []} by jen naplnil
        // mapu o nicneříkající položku (UI ji čte jako "stránka má překladová data").
        // Např. per-chapter swap při přepnutí segmentu by pak tvrdil, že kapitola
        // přeložená je.
        // ALE: prázdný list pro UŽ emitovanou stránku znamená odebrání - dedup přešité
        // webtoon bubliny (dropSliceBoundaryDuplicates) může přepisem zprázdnit
        // předchozí stránku, jejíž JEDINÝ blok byl fragment. Bez smazání by čtečka
        // držela starý záznam a kreslila duplicitu (audit RWS ch.215 - p231/p232).
        if (blocks.isEmpty()) {
            if (chapterId == _currentChapterId.value && pageIndex in _translatedPages.value) {
                _translatedPages.update { it - pageIndex }
            }
            _translatedPagesByChapter.update { byChapter ->
                val chMap = byChapter[chapterId] ?: return@update byChapter
                if (pageIndex !in chMap) byChapter
                else LinkedHashMap(byChapter).apply { this[chapterId] = chMap - pageIndex }
            }
            return
        }
        if (chapterId == _currentChapterId.value) {
            _translatedPages.update { it + (pageIndex to blocks) }
        }
        // Úspěšný (re)překlad stránky - případný dřívější fail flag zhasne, jinak by
        // retry chip visel i nad nově přeloženými bublinami.
        _translateFailedPages.update { m ->
            val failed = m[chapterId] ?: return@update m
            if (pageIndex !in failed) m else m + (chapterId to failed - pageIndex)
        }
        // Stejně zhasne no-text chip - stránka nakonec text má (flaky OCR se trefil).
        _translateNoTextPages.update { m ->
            val noText = m[chapterId] ?: return@update m
            if (pageIndex !in noText) m else m + (chapterId to noText - pageIndex)
        }
        _translatedPagesByChapter.update { byChapter ->
            val forChapter = (byChapter[chapterId] ?: emptyMap()) + (pageIndex to blocks)
            val merged = LinkedHashMap(byChapter)
            merged.remove(chapterId) // presun na konec = LRU poradi
            merged[chapterId] = forChapter
            // LRU strop (nekonecne cteni by mapu nechalo rust na kazdou prelozenou kapitolu =
            // desitky KB textu navrch a nikdy neumrely, audit). Kapitoly zive ve webtoon
            // segmentech + aktualni se drzi vzdy - pres strop se vyhazuji nejstarsi zbytek,
            // aby zpetna navigace do nedavno navstivene kapitoly stale nasla cache.
            val liveIds = _webtoonSegments.value.mapTo(HashSet()) { it.chapterId } + _currentChapterId.value
            while (merged.size > MAX_TRANSLATED_CHAPTERS_CACHED) {
                val victim = merged.keys.firstOrNull { it !in liveIds } ?: break
                merged.remove(victim)
            }
            merged
        }
    }

    // Stejná výchozí hodnota jako v SettingsRepository - než se nastavení načte, nesmí tu
    // chvíli platit jiný jazyk, než jaký uživatel uvidí ve čtečce.
    private val _sourceLanguage = MutableStateFlow("Auto")
    val sourceLanguage: StateFlow<String> = _sourceLanguage.asStateFlow()

    private val _targetLanguage = MutableStateFlow("Czech")
    val targetLanguage: StateFlow<String> = _targetLanguage.asStateFlow()

    private val _translationError = MutableStateFlow<String?>(null)
    val translationError: StateFlow<String?> = _translationError.asStateFlow()

    private val _batchTranslating = MutableStateFlow(false)
    val batchTranslating: StateFlow<Boolean> = _batchTranslating.asStateFlow()

    // ── Překlad light novel (prostý text) ────────────────────────────────────
    private val _novelTranslateMode = MutableStateFlow(false)
    val novelTranslateMode: StateFlow<Boolean> = _novelTranslateMode.asStateFlow()

    private val _novelTranslatedText = MutableStateFlow<String?>(null)
    val novelTranslatedText: StateFlow<String?> = _novelTranslatedText.asStateFlow()

    private val _novelTranslating = MutableStateFlow(false)
    val novelTranslating: StateFlow<Boolean> = _novelTranslating.asStateFlow()

    private var novelTranslationJob: Job? = null

    // ── Slovník AI překladu (rychlý přístup z čtečky) ────────────────────────
    private val _currentMangaId = MutableStateFlow<String?>(null)
    val mangaId: StateFlow<String?> = _currentMangaId.asStateFlow()

    val mangaColorFilterOverride: StateFlow<ReaderColorFilterConfig?> = kotlinx.coroutines.flow.combine(
        _currentMangaId,
        mangaColorFilterOverrides,
    ) { mangaId, map ->
        mangaId?.let { map[it] }?.let { ReaderColorFilterConfig.deserialize(it) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val effectiveColorFilter: StateFlow<ReaderColorFilterConfig> = kotlinx.coroutines.flow.combine(
        globalColorFilter,
        mangaColorFilterOverride,
    ) { global, override -> override ?: global }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ReaderColorFilterConfig.DEFAULT)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val mangaBookmarks: StateFlow<List<com.haise.jiyu.data.db.entity.PageBookmarkEntity>> = _currentMangaId
        .flatMapLatest { id -> if (id.isNullOrBlank()) flowOf(emptyList()) else repository.observeBookmarksForManga(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val isCurrentPageBookmarked: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(
        mangaBookmarks,
        _currentChapterId,
        _currentPage,
    ) { list, chId, pageIdx ->
        chId != null && list.any { it.chapterId == chId && it.pageIndex == pageIdx }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val glossary: StateFlow<List<GlossaryEntity>> = kotlinx.coroutines.flow.combine(
        _currentMangaId,
        _targetLanguage,
    ) { mangaId, lang -> mangaId to lang }
        .flatMapLatest { (mangaId, lang) ->
            if (mangaId == null) flowOf(emptyList())
            else glossaryRepository.observeForManga(mangaId).map { list -> list.filter { it.targetLanguage == lang } }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun addGlossaryEntry(sourceTerm: String, targetTerm: String, protectExact: Boolean = false) {
        val source = sourceTerm.trim()
        val target = targetTerm.trim()
        val mangaId = currentManga?.id ?: currentChapter?.mangaId ?: return
        if (source.isBlank() || target.isBlank()) return
        val lang = _targetLanguage.value
        viewModelScope.launch {
            glossaryRepository.addManual(mangaId, source, target, lang, protectExact)
            // Přijetí návrhu = ruční přidání stejného pojmu - návrh se consumuje bez ohledu
            // na to, jestli vznikl klepnutím na chip nebo napsáním z hlavy (idempotentní).
            glossarySuggestionRepository?.consumeIfSuggested(mangaId, source)
        }
    }

    /** Strojem navržené kandidáty do glosáře pro aktuální mangu - viz [GlossaryBottomSheet]. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val glossarySuggestions: StateFlow<List<com.haise.jiyu.data.db.entity.GlossarySuggestionEntity>> = _currentMangaId
        .flatMapLatest { mangaId ->
            if (mangaId == null || glossarySuggestionRepository == null) flowOf(emptyList())
            else glossarySuggestionRepository.observePending(mangaId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Trvale zamítne návrh - už se nenabídne (v1), viz GlossarySuggestionEntity. */
    fun dismissGlossarySuggestion(suggestion: com.haise.jiyu.data.db.entity.GlossarySuggestionEntity) {
        viewModelScope.launch { glossarySuggestionRepository?.dismiss(suggestion) }
    }

    /** Přepne [GlossaryEntity.protectExact] na existujícím záznamu - viz [GlossaryBottomSheet]. */
    fun toggleGlossaryProtectExact(entry: GlossaryEntity) {
        viewModelScope.launch { glossaryRepository.setProtectExact(entry, !entry.protectExact) }
    }

    fun removeGlossaryEntry(entry: GlossaryEntity) = viewModelScope.launch { glossaryRepository.delete(entry) }

    fun toggleNovelTranslate() {
        if (_novelTranslateMode.value) {
            _novelTranslateMode.value = false
            novelTranslationJob?.cancel()
            _novelTranslating.value = false
            return
        }
        // Pozor: tady záměrně NENÍ guard na isApiKeyConfigured - GoogleWeb úroveň v
        // translateNovelChapter je keyless, takže novely se překládají i bez LLM klíčů.
        _novelTranslateMode.value = true
        val chapterId = currentChapter?.id ?: return
        val text = _novelText.value
        if (text.isBlank()) return

        novelTranslationJob = viewModelScope.launch {
            // Text se předává i do cache probe - JIYU-12 validace identity obsahu: bez ní
            // by se po editaci kapitoly u zdroje servíroval překlad staré verze, přitom
            // čtečka má čerstvý text přímo v ruce (viz getCachedNovel dokumentace).
            val cached = translateRepository.getCachedNovel(chapterId, _targetLanguage.value, _sourceLanguage.value, text)
            if (cached != null) {
                _novelTranslatedText.value = cached
                preloadNextNovelChapter()
                return@launch
            }
            _novelTranslating.value = true
            try {
                val result = translateRepository.translateNovelChapter(
                    chapterId = chapterId,
                    mangaId = currentManga?.id ?: currentChapter?.mangaId ?: return@launch,
                    text = text,
                    targetLanguage = _targetLanguage.value,
                    sourceLanguage = _sourceLanguage.value,
                )
                if (result != null) {
                    _novelTranslatedText.value = result
                    preloadNextNovelChapter()
                } else {
                    _translationError.value = if (!translateRepository.isApiKeyConfigured &&
                        !translateRepository.onDeviceSupportsLanguage(_targetLanguage.value)
                    ) {
                        context.getString(R.string.reader_error_language_unsupported_offline)
                    } else {
                        context.getString(R.string.reader_error_translation_failed)
                    }
                    _novelTranslateMode.value = false
                }
            } catch (_: com.haise.jiyu.translate.RateLimitedException) {
                _translationError.value = context.getString(R.string.reader_error_rate_limited)
                _novelTranslateMode.value = false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _translationError.value = context.getString(R.string.reader_error_translation_failed)
                _novelTranslateMode.value = false
            } finally {
                _novelTranslating.value = false
            }
        }
    }

    /**
     * Zahodí cache a přeloží CELOU kapitolu novely znovu (viz [TranslateRepository.translateNovelChapter]'s
     * `forceRefresh`) - stejný důvod jako [retranslatePage] u manga stránek, jen novely tuhle
     * možnost dřív vůbec neměly (jediná cesta ven z jednou vadného překladu byla smazat data
     * appky). Spouští se jen v [novelTranslateMode] - přeložit znovu něco, co se ještě
     * nepřekládá, nedává smysl.
     */
    fun retranslateNovelChapter() {
        if (!_novelTranslateMode.value) return
        val chapterId = currentChapter?.id ?: return
        val mangaId = currentManga?.id ?: currentChapter?.mangaId ?: return
        val text = _novelText.value
        if (text.isBlank()) return
        novelTranslationJob?.cancel()
        novelTranslationJob = viewModelScope.launch {
            _novelTranslating.value = true
            try {
                val result = translateRepository.translateNovelChapter(
                    chapterId = chapterId,
                    mangaId = mangaId,
                    text = text,
                    targetLanguage = _targetLanguage.value,
                    sourceLanguage = _sourceLanguage.value,
                    forceRefresh = true,
                )
                if (result != null) {
                    _novelTranslatedText.value = result
                } else {
                    _translationError.value = context.getString(R.string.reader_error_translation_failed)
                }
            } catch (_: com.haise.jiyu.translate.RateLimitedException) {
                _translationError.value = context.getString(R.string.reader_error_rate_limited)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                _translationError.value = context.getString(R.string.reader_error_translation_failed)
            } finally {
                _novelTranslating.value = false
            }
        }
    }

    /**
     * Ruční oprava JEDNOHO přeloženého odstavce novely - stejný důvod jako [saveBubbleEdit] u
     * manga bublin, jen novely tuhle možnost dřív vůbec neměly (jediná cesta ven ze špatného
     * odstavce byla přeložit celou kapitolu znovu, viz [retranslateNovelChapter]). Identita
     * (uložený originalText) se dohledá pozičně z NEPŘELOŽENÉHO textu kapitoly - UI zná jen
     * index zobrazeného (přeloženého) odstavce, ne jeho originál.
     */
    fun saveNovelParagraphEdit(paragraphIndex: Int, newText: String) {
        val chapterId = currentChapter?.id ?: return
        val originalParagraphs = _novelText.value.split("\n").filter { it.isNotBlank() }
        val originalText = originalParagraphs.getOrNull(paragraphIndex) ?: return
        // JIYU-06: occurrence ordinal rozlisi duplicitni odstavce tehoz textu - novel
        // zdroj je deterministicky (parser, ne OCR), takze ordinal je stabilni identita.
        val ordinal = com.haise.jiyu.translate.occurrenceOrdinalOf(originalParagraphs, paragraphIndex).takeIf { it >= 0 }
        viewModelScope.launch {
            translateRepository.saveNovelParagraphEdit(chapterId, originalText, newText, _targetLanguage.value, ordinal)
            val trimmed = newText.trim()
            if (trimmed.isBlank()) return@launch
            val current = _novelTranslatedText.value ?: return@launch
            val translatedParagraphs = current.split("\n").toMutableList()
            if (paragraphIndex !in translatedParagraphs.indices) return@launch
            translatedParagraphs[paragraphIndex] = trimmed
            _novelTranslatedText.value = translatedParagraphs.joinToString("\n")
        }
    }

    // ── Sleep timer (#42) ────────────────────────────────────────────────────
    val sleepTimerRemaining: StateFlow<Int?> = sleepTimerManager.remainingSeconds

    private val _batchProgress = MutableStateFlow<TranslationProgress?>(null)
    val batchProgress: StateFlow<TranslationProgress?> = _batchProgress.asStateFlow()

    private val _showOriginal = MutableStateFlow(false)
    val showOriginal: StateFlow<Boolean> = _showOriginal.asStateFlow()

    // ── Viditelnost ovládacích prvků (auto-hide po 3s) ───────────────────────
    // Dřív žila jako rememberSaveable přímo v ReaderContent (Composable) - přesunuto sem,
    // aby ReaderContent zůstal čistě parametrický a auto-hide časovač šel testovat/sledovat
    // nezávisle na Compose lifecycle.
    private val _controlsVisible = MutableStateFlow(true)
    val controlsVisible: StateFlow<Boolean> = _controlsVisible.asStateFlow()
    private var controlsHideJob: Job? = null

    fun toggleControlsVisible() {
        _controlsVisible.value = !_controlsVisible.value
        scheduleControlsAutoHide()
    }

    private fun scheduleControlsAutoHide() {
        controlsHideJob?.cancel()
        if (_controlsVisible.value && !advancedSheetOpen && !edgeScrubActive && !sourceSheetOpen) {
            controlsHideJob = viewModelScope.launch {
                delay(5_000L)
                _controlsVisible.value = false
            }
        }
    }

    private var advancedSheetOpen = false
    private var edgeScrubActive = false
    private var sourceSheetOpen = false

    /**
     * Hold na auto-hide pro prepinac zdroju - stejny duvod jako
     * [onAdvancedSheetVisibilityChanged]: sheet se vsemi zdroji by se jinak zavrel
     * spolu s hornim/spodnim panelem po 5 s (nahlaseny bug).
     */
    fun onSourceSheetVisibilityChanged(visible: Boolean) {
        sourceSheetOpen = visible
        if (visible) controlsHideJob?.cancel() else scheduleControlsAutoHide()
    }

    /**
     * Stejny hold na auto-hide jako [onAdvancedSheetVisibilityChanged], jen pro edge
     * scrubber (ReaderEdgeScrubber) - jinak by se controls i scrubber schovaly uprostred
     * tazeni, pokud drag prekroci 5s auto-hide limit.
     */
    fun onEdgeScrubActive(active: Boolean) {
        edgeScrubActive = active
        if (active) controlsHideJob?.cancel() else scheduleControlsAutoHide()
    }

    /**
     * Pokud je otevreny "Dalsi moznosti" sheet ve spodni liste (preklad/jazyky/
     * orientace...), auto-hide se úplně zastaví - dřív zmizel i s otevřeným sheetem
     * po 3s bez ohledu na to, ze uzivatel s nim aktivne pracuje. Zavře se
     * jen explicitním tapnutím mimo (sheet's own dismiss).
     */
    fun onAdvancedSheetVisibilityChanged(visible: Boolean) {
        advancedSheetOpen = visible
        if (visible) {
            controlsHideJob?.cancel()
        } else {
            scheduleControlsAutoHide()
        }
    }

    // ── Tap-to-flip (bublina <-> originál) ───────────────────────────────────
    // Klíč "$chapterId:$pageIndex:$bubbleIndex" - chapterId je nutny od auditu RD-10:
    // v nekonecnem webtoon scrollu se pageIndex/bubbleIndex opakuje v KAZDEM segmentu,
    // takze plochy klic "3:1" flipoval bublinu zaroven na strance 3 aktualni kapitoly
    // i strance 3 predchozi/nasledujici. bubbleIndex je pozice bubliny v
    // cachovaném/deserializovaném seznamu TranslatedBlock pro danou stránku, což je
    // deterministické, dokud se stránka znovu nepřeloží (jiný počet/pořadí bublin by
    // pak ukazovalo špatnou bublinu jako "otočenou" - přijatelné riziko, protože
    // retranslate stejné stránky je vzácný).
    private val _flippedBubbles = MutableStateFlow<Set<String>>(emptySet())
    val flippedBubbles: StateFlow<Set<String>> = _flippedBubbles.asStateFlow()

    fun toggleBubbleFlip(chapterId: String, pageIndex: Int, bubbleIndex: Int) {
        val key = "$chapterId:$pageIndex:$bubbleIndex"
        _flippedBubbles.value = _flippedBubbles.value.let { current ->
            if (key in current) current - key else current + key
        }
    }

    /**
     * Uloží ruční opravu textu jedné bubliny a rovnou ji promitne do zobrazených bloků.
     *
     * Do stavu se zápis nepromitá znovu-načtením z databáze - stránka je už v paměti a opětovný
     * dotaz by jen zablikal. Mění se přesně ten jeden blok, podle stejné identity, jakou používá
     * napařování po přepočtu (původní text, viz [manualEditId]).
     *
     * Prázdný text opravu zruší, ale strojový překlad se vrátí až po znovunačtení stránky -
     * původní strojový text už v paměti není a tahat ho z cache kvůli tomu zvlášť nestojí za to.
     */
    fun saveBubbleEdit(chapterId: String, pageIndex: Int, originalText: String, text: String, offsetXDp: Float? = null, offsetYDp: Float? = null, centerX: Float? = null, centerY: Float? = null) {
        viewModelScope.launch {
            // TR-5: oprava se vaze na cilovy jazyk, ve kterem uzivatel prave cetl -
            // jinak by cesky edit prekryl i anglicky prepocet stejne bubliny.
            translateRepository.saveManualEdit(chapterId, pageIndex, originalText, text, _targetLanguage.value, offsetXDp, offsetYDp, centerX, centerY)
            // Bloky cteme z per-chapter mapy, ne z _translatedPages - v nekonecnem
            // webtoon scrollu muze editovana bublina patrit odscrollanemu segmentu
            // JINE kapitoly, nez je aktualni (audit RD-4); _translatedPages je vzdy
            // jen aktualni kapitola.
            val blocks = _translatedPagesByChapter.value[chapterId]?.get(pageIndex) ?: return@launch
            val trimmed = text.trim()
            if (trimmed.isBlank()) return@launch
            // JIYU-06: cilovy blok se vybere nearest-match podle pozice (geometricka
            // identita), ne podle samotneho textu - driv se prepisovaly VSECHNY
            // duplicitni repliky se stejnym textem na strance. Bez pozice (legacy
            // cesta) se vezme prvni kandidat - projekce je jen transient visual,
            // persistentni parovani resi repository presneji.
            val matching = blocks.filter { normalizeOriginal(it.originalText) == normalizeOriginal(originalText) }
            val targetBlock = if (centerX != null && centerY != null) {
                matching.minByOrNull { b ->
                    val bx = (b.leftF + b.rightF) / 2f - centerX
                    val by = (b.topF + b.bottomF) / 2f - centerY
                    bx * bx + by * by
                }
            } else matching.firstOrNull()
            val updated = blocks.map { block ->
                if (targetBlock != null && block === targetBlock) {
                    block.copy(
                        translatedText = trimmed,
                        displayText = trimmed,
                        isUntranslated = false,
                        offsetXDp = offsetXDp ?: block.offsetXDp,
                        offsetYDp = offsetYDp ?: block.offsetYDp,
                    )
                } else {
                    block
                }
            }
            putTranslatedPage(chapterId, pageIndex, updated)
        }
    }

    /**
     * Zahodí cache a přeloží CELOU stránku znovu (viz [TranslateRepository.translatePage]'s
     * `forceRefresh`) - spouští se z [BubbleEditDialog] tlačítkem "Přeložit stránku znovu",
     * pro případ, kdy jde o víc bublin naráz (zacyklení, špatný jazyk...), ne jen jednu, kterou
     * by šlo opravit ručně přes [saveBubbleEdit]. Ruční opravy na téhle stránce se aplikují
     * zpátky automaticky (viz [TranslateRepository.translatePage]'s `withManualEdits` na konci) -
     * naparovany podle textu A geometricke pozice (JIYU-06), takze preziji OCR prepocet, ktery
     * rozpozna stejny text na stejnem miste (s toleranci driftu); kdyz se OCR vystup zmeni
     * nad tuto toleranci, oprava zustane ulozena, ale nenaparuje se - konzervativni dormantni
     * degradace misto rizika nalepit cizi text na cizi bublinu.
     */
    /**
     * Automatický retry překladu stránky ve chvíli, kdy se její obrázek konečně načetl
     * (edge z RetryableAsyncImage.onLoadedChange ve čtečce). Scénář dead-page z validace:
     * bitmap load při hromadném překladu padne na přehlcené síti -> stránka označená jako
     * failed. Čtenář na ni později dorazí, obrázek se zobrazí (síť se mezitím vzpamatovala),
     * ale bez tohohle hooku by na ní visel retry chip a čekal na ruční klepnutí - přitom
     * selhání nikdy nebylo chybou překladu, jen dočasně mrtvou bitmapou.
     *
     * Session-guard: každá stránka dostane automatický retry jen JEDNOU za session. Bez něj
     * by trvale nepřeložitelná stránka (provider down) pálila kvótu řetězce providerů při
     * každém návratu na stránku - image-load edge se totiž opakuje při každém recompose
     * po odscrollnutí/vyřazení z paměťové cache. Manuální retry chipem guard nemá - vůle
     * uživatele je silnější signál.
     */
    private val autoRetriedFailedPages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun autoRetranslateOnImageReady(chapterId: String, pageIndex: Int) {
        if (pageIndex !in (_translateFailedPages.value[chapterId] ?: emptySet())) return
        if (!autoRetriedFailedPages.add("$chapterId:$pageIndex")) return
        retranslatePage(chapterId, pageIndex)
    }

    fun retranslatePage(chapterId: String, pageIndex: Int) {
        // Joby běžících/čekajících retranslatePage per chapterId (audit TR-6):
        // překlady se v TranslateRepository serializují per-chapter mutexem, takže
        // opakované klepnutí by se bez storna zařadilo do fronty a každý pokus by
        // znovu spálil OCR+API volání. Nový požadavek na stejnou kapitolu starý
        // zruší - čekající i běžící (OCR/API cesty jsou cancellable).
        val mangaId = findLoadedChapter(chapterId)?.mangaId
            ?: currentManga?.id ?: currentChapter?.mangaId ?: return
        // Stranky cilove kapitoly: pro aktualni z _pages, pro odscrollany webtoon
        // segment z jeho ulozeneho seznamu (audit RD-4 - _pages drzi jen aktualni
        // kapitolu, takze index z jineho segmentu by sil na cizi URL).
        val pageUrl = if (chapterId == _currentChapterId.value) {
            _pages.value.getOrNull(pageIndex)
        } else {
            _webtoonSegments.value.firstOrNull { it.chapterId == chapterId }?.pages?.getOrNull(pageIndex)
        } ?: return
        retranslatePageJobs[chapterId]?.cancel()
        val job = viewModelScope.launch {
            val blocks = translateRepository.translatePage(
                pageUrl = pageUrl,
                chapterId = chapterId,
                mangaId = mangaId,
                pageIndex = pageIndex,
                targetLanguage = _targetLanguage.value,
                sourceLanguage = _sourceLanguage.value,
                forceRefresh = true,
                sfxMode = sfxTranslationMode.value,
                // Dedup přešité bubliny může přepsat i PŘEDCHOZÍ stránku (poražený
                // fragment -> seamCover) - bez re-emise by čtečka držela starý overlay
                // a vykreslila duplicitní text (viz TranslateRepository.translatePage).
                onAdjacentPageRewritten = { idx, b -> putTranslatedPage(chapterId, idx, b) },
            )
            if (blocks.isNotEmpty()) putTranslatedPage(chapterId, pageIndex, blocks)
        }
        retranslatePageJobs[chapterId] = job
        // Odstanit jen SVOJÍ položku - po cancel a okamžitém novém tapu by jinak
        // starý job smazal záznam nového jobu a další cancel by ho už netrefil.
        job.invokeOnCompletion { retranslatePageJobs.remove(chapterId, job) }
    }

    fun clearTranslationError() { _translationError.value = null }

    /**
     * Konec odpočtu se ohlašuje tudy, ne callbackem - předávaná lambda `{ activity.finish() }`
     * držela naživu celou Activity, viz [SleepTimerManager].
     */
    val sleepTimerFinished: SharedFlow<Unit> = sleepTimerManager.finished

    fun startSleepTimer(minutes: Int) = sleepTimerManager.start(minutes)

    fun cancelSleepTimer() = sleepTimerManager.cancel()

    private var translationJob: Job? = null
    // Kapitola, pro kterou bezi translationJob - pro handoff do TranslateQueue pri
    // odchodu appky do pozadi (viz handoffTranslationToBackground).
    private var translationJobChapterId: String? = null
    private var batchJob: Job? = null
    // Kapitoly, ktere si pozadaly o batch zatimco bezel jiny (nekonecne cteni -
    // uzivatel tapne "Prelozit vse" na dvou segmentech za sebou) - spusti se, az
    // predchozi doběhne. Set, ne jednoslot: druhy/dalsi pozadavek by se jinak tise
    // prepsal a tap se ztratil bez jakekoli odezvy (audit #18).
    private val pendingBatchChapterIds = LinkedHashSet<String>()
    // Kapitola, na kterou bezi prave aktivni batchJob - pro rozliseni "double-tap na
    // stejnou kapitolu" (ignorovat) od "zadost pro jinou" (zaradit jako pending).
    private var activeBatchChapterId: String? = null

    // ── Handoff překladu do pozadí ─────────────────────────────────────────
    // Kapitoly, jejichž rozjetý překlad jsme při ON_STOP (appka v pozadí) předali do
    // TranslateQueue - TranslateChapterWorker běží jako foreground service s notifikací,
    // takže překlad doběhne i po zavření čtečky / minimalizaci / kill procesu. Dokončené
    // stránky píše do translated_page, odkud si je čtečka po návratu znovu načte z cache.
    // handedOffPageJob/handedOffBatchJob si pamatují, JAKÝ druh jobu se má při návratu
    // do popředí znovu spustit interaktivně (kvůli přesnému progress UI).
    private var handedOffChapterIds: List<String> = emptyList()
    private var handedOffPageJob = false
    private var handedOffBatchJob = false
    private val processLifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            flushReadingClockForBackground()
            handoffTranslationToBackground()
        }
        override fun onStart(owner: LifecycleOwner) {
            restartReadingClockForForeground()
            resumeTranslationInForeground()
        }
    }
    private var lastPageChangeMs = 0L

    // Deklarace MUSI byt pred `init` (viz nize) - jinak by je init blok videl jako null.
    private val pageProgressEvents = Channel<PageProgressEvent>(Channel.UNLIMITED)

    /** Kapitoly, u kterych uz tato relace dosla na posledni stranku - trackery a auto-delete jen jednou. */
    private val markedReadChapterIds = mutableSetOf<String>()

    /** Kapitoly s uz zapsanou cteci session v teto relaci ctecky - JIYU-22 eventova
     *  historie zapisuje JEDEN radek za session (driv per-page upsert na PK chapterId). */
    private val historyRecordedChapterIds = mutableSetOf<String>()

    /**
     * Kapitoly dočtené v téhle relaci, jejichž smazání (autoDeleteDelayDays == 0) čeká na OPUŠTĚNÍ
     * čtečky nebo přepnutí kapitoly. Dřív se soubory mazaly hned po dosažení poslední stránky, tedy
     * zatímco je uživatel pořád viděl (file:// stránky) - rotace nebo krok zpět pak ukázaly prázdno
     * (audit nalez JIYU-UI-4). Sahá na ně jen hlavní vlákno (konzument událostí + loadChapter + onCleared).
     */
    private val chaptersPendingAutoDelete = mutableSetOf<String>()

    init {
        // Překlad přežije minimalizaci: ON_STOP předá rozjeté joby TranslateQueue,
        // ON_START je pro aktuální kapitolu vrátí do interaktivního režimu.
        // Na JVM unit testech LifecycleRegistry.addObserver hází NPE - mainLooper
        // neexistuje - a ProcessLifecycleOwner muze chybet uplne. Observer se jen
        // neregistruje a handoff se netestuje, zbytek ViewModelu zustane funkcni.
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(processLifecycleObserver)
        }
        scheduleControlsAutoHide()
        // Jediny konzument udalosti o postupu cteni - viz onPageChanged. Chyba jedne udalosti
        // nesmi zastavit zpracovani dalsich (ani shodit appku).
        viewModelScope.launch {
            for (event in pageProgressEvents) {
                try {
                    processPageProgress(event)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.report("reader:pageProgress")
                }
            }
        }
        launchLoadChapter(chapterEntityId)
        viewModelScope.launch {
            _sourceLanguage.value = settings.sourceLanguage.first()
            _targetLanguage.value = settings.targetLanguage.first()
        }
        // Reader-open prefetch rescue modelu (first-chapter race, cast B): uzivatel,
        // ktery uz nekdy prekladal, dostane 21MB model na pozadí jeste behem cteni
        // neprelozene kapitoly - kdyz pak preklad zapne, await v TranslateRepository
        // uz nemusi cekat. Gate na unmetered: mobilni data si download zada az skutecne
        // pouziti (await s timeouts stropem), ne spekulativne. Gate na hasUsedTranslation:
        // ctenari, co preklad nikdy nezapnuli, za model neplati daty vubec.
        viewModelScope.launch {
            // runCatching: kdyz nastaveni nejde precist, prefetch proste nebezi - 21MB
            // download nesmi zacit na nejistote (jde o uzivatelska data).
            runCatching {
                if (!settings.hasUsedTranslation.first()) return@launch
                if (!networkMonitor.isUnmetered) return@launch
                translateRepository.prefetchRapidOcrModelIfUseful(_sourceLanguage.value)
            }
        }
        // Globalni inkognito se sleduje od startu; serie cteni se aktualizuje az v loadChapter
        // (jakmile je znamy stav globalniho i auto-NSFW inkognita), aby zadny anonymni rezim
        // nezapsal stopu.
        viewModelScope.launch {
            settings.globalIncognito.collect {
                _globalIncognito.value = it
                recomputeIncognito()
            }
        }
        // repeatOnLifecycle(STARTED) na ProcessLifecycleOwner - bez tohohle tikal ticker i po
        // zaminimalizovani appky, protoze viewModelScope zije, dokud existuje ViewModel (cela
        // obrazovka), ne dokud je appka v popredi (nahlaseno v auditu).
        viewModelScope.launch {
            ProcessLifecycleOwner.get().lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    delay(1000)
                    _sessionElapsed.value = System.currentTimeMillis() - sessionStartMs
                }
            }
        }
    }

    // ── Načítání kapitoly ────────────────────────────────────────────────────

    /**
     * Obnovení překladu po reopenu kapitoly (A1.4). Bez něj se "Přeložit kapitolu" po
     * zavření čtečky resetovalo na OFF a uživatel se vracel k originálům, i když byl
     * překlad kompletně zkasírovaný - hlášené "překlad zmizel".
     *
     * Pravidla (viz repair plan):
     * - NOVÁ kapitola začíná OFF jako dosud - obnova jen když uživatel překlad v minulosti
     *   zapnul, což dokazuje existence cache překladu pro aktuální jazykový pár (cache bez
     *   zapnutého překladu vzniknout nemůže). Pozitivní záměr se proto vůbec neukládá.
     * - Explicitní vypnutí přepínačem se persistuje (settings klíč per chapterId) a obnovu
     *   zablokuje - vůle uživatele je silnější než evidence cache.
     * - Cache musí existovat v AKTUÁLNÍ PIPELINE_VERSION a jazykovém páru - jinak by
     *   reopen po invalidaci cache (pipeline bump) nebo přepnutí jazyka tiše spálil kvótu
     *   za retranslaci, o kterou uživatel v téhle konfiguraci nikdy nežádal.
     * - Obnova znamená ON + startChapterTranslation: zkasírované stránky se ukážou okamžitě
     *   z cache-hitů (žádná API cena) a nezikasírované zbytky se dopočítají - kontinuita
     *   stavu, ve kterém čtenář kapitolu opustil.
     */
    private fun maybeRestoreTranslateMode(chapter: com.haise.jiyu.data.db.entity.ChapterEntity) {
        if (_isNovelSource.value) return // novely mají vlastní _novelTranslateMode režim
        if (_pages.value.isEmpty()) return
        // Pozn.: záměrně negateujeme na isApiKeyConfigured - keyless lanes (GT/ML Kit/
        // ovh_direct) překládají bez klíče a zkasírované stránky se zobrazí tak jako tak.
        viewModelScope.launch {
            if (settings.isChapterTranslateDisabled(chapter.id)) return@launch
            val hasCache = translateRepository.hasCachedChapterTranslation(
                chapter.id, _targetLanguage.value, _sourceLanguage.value,
            )
            if (!hasCache) return@launch
            // Pozdní zápis jen když je pořád otevřená tahle kapitola - loadChapter se může
            // překlopit (rychlé prev/next) a jinak by se obnovil překlad pro cizí kapitolu.
            if (_currentChapterId.value != chapter.id) return@launch
            if (_translateMode.value) return@launch // uživatel/hover stihl zapnout sám
            _translateMode.value = true
            startChapterTranslation()
        }
    }

    private suspend fun loadChapter(id: String) {
        val crossNotice = pendingCrossEditionNotice
        pendingCrossEditionNotice = null
        _editionTransitionNotice.value = crossNotice
        _unavailableGapPrompt.value = null
        _webtoonEndGap.value = null
        _loading.value = true
        _chapterErrorAction.value = null
        _chapterPreviewOnly.value = false
        _pages.value = emptyList()
        prefetchedPageIndices.clear()
        chapterPrefetchJob?.cancel()
        chapterPrefetchJob = null
        _translatedPages.value = emptyMap()
        _chapterComments.value = emptyList()
        _commentsSupported.value = false
        commentsJob?.cancel()
        commentsJob = null
        // Reset i flag - finally zruseneho jobu ho pod `commentsJob === self` uz
        // nevycisti (pole je null), takze by v nove kapitole visel vlecny spinner.
        _commentsLoading.value = false
        // Klíč je "$pageIndex:$bubbleIndex" bez chapterId - stránkování se v každé kapitole
        // čísluje znovu od 0, takže bez resetu by "otočená" bublina 3:2 z minulé kapitoly
        // zůstala otočená i na stránce 3 v nové kapitole, i když jde o úplně jinou bublinu.
        _flippedBubbles.value = emptySet()
        _translateMode.value = false
        // Bez tohohle by rozjeté "Přeložit vše" z PŘEDCHOZÍ kapitoly dál běželo ve stejném
        // viewModelScope a jeho onPageReady zapisoval bloky staré kapitoly do
        // _translatedPages, které si teď čte UI nové kapitoly - špatný překlad na špatné
        // stránce. _batchTranslating navíc zůstávalo true a blokovalo nové "Přeložit vše"
        // na nové kapitole, dokud starý job nedoběhl sám.
        cancelActiveTranslation()
        _novelTranslateMode.value = false
        _novelTranslatedText.value = null
        novelTranslationJob?.cancel()
        novelTranslationJob = null
        _novelTranslating.value = false

        val chapter = repository.getChapter(id) ?: run { _loading.value = false; return }
        currentChapter = chapter
        // Po proces-deathu (Android zabil appku na pozadi, typicky po delsim
        // spanku telefonu) se VM vytvori znovu a init cte chapterId ze
        // savedStateHandle - bez aktualizace by se otevřela PUVODNI kapitola z nav
        // argumentu a ctenare to hodilo o kapitoly zpet (nahlaseno: "vrati me o
        // 1-4 kapitoly zpatky"). Presnou stranku pak doplni lastPageRead/scroll
        // offset z DB, ktery se zapisuje debounce-ovane pri listovani.
        savedStateHandle["chapterId"] = chapter.id
        _commentsSupported.value = repository.sourceSupportsChapterComments(chapter.sourceId)
        // ComicK rodic pro prepinac zdroju v horni liste (uzivatelsky pozadavek:
        // rucni prepnuti na jiny zdroj, kde kapitoly jsou). null u bezneho
        // neagregovaneho titulu = tlacitko se neukaze.
        _comickParent.value = repository.comickParentForResolvedChapter(chapter.id)
        _sourceSwitchRows.value = emptyList()
        // Hlaska se MUSI vycistit i pro ne-fallback kapitolu - jinak by po prechodu
        // z fallback kapitoly na normalni zustala viset navzdy (audit - stale notice).
        _fallbackNotice.value = if (chapter.isFallbackSource) {
            context.getString(R.string.reader_fallback_source_notice)
        } else null
        _chapterTitle.value = chapter.name
        _currentChapterId.value = chapter.id
        // Presna pozice (stranka + scroll) se pamatuje jen POSITION_FRESHNESS_MS od posledniho
        // cteni - starsi otevreme rovnou od zacatku kapitoly, viz [POSITION_FRESHNESS_MS].
        val overridePage = when {
            pendingBookmarkPage != null -> pendingBookmarkPage.also { pendingBookmarkPage = null }
            !startPageOverrideConsumed && startPageOverride >= 0 -> {
                startPageOverrideConsumed = true
                startPageOverride
            }
            else -> null
        }
        val positionIsFresh = System.currentTimeMillis() - chapter.lastReadAt <= POSITION_FRESHNESS_MS
        _initialPage.value = overridePage ?: if (positionIsFresh) chapter.lastPageRead.coerceAtLeast(0) else 0
        _currentPage.value = _initialPage.value
        _webtoonScrollOffset.value = if (overridePage == null && positionIsFresh) chapter.lastScrollOffset else 0
        detectedPageDimensions.clear()
        _detectedReadingMode.value = DetectedReadingMode.UNKNOWN

        // Vicejazycne agregatory (ComicK, comickart): bez prefer-EN filtru by
        // navigace/next+prev a nekonecny proud skakaly do cizojazycne verze
        // tehoz cisla kapitoly (nhlaseno uzivatelem u Sato-san). Filtrovany radek
        // muze byt i otevrena kapitola sama - guard pod nim ji v takovem pripade
        // dosadi zpet, aby indexOfFirst nikdy nevracel -1.
        val dedupedChapters = repository.getAllChapters(chapter.mangaId).preferEnglishChapters()
        // Navigace prev/next a nekonecny proud stejne jako detail seznam jen pres
        // EN-oteviratelne radky (resolver na ne-EN odpovi errorem); fallback na
        // plny seznam, kdyby titul EN kapitoly nemel vubec (cela rada v jinem
        // jazyce - pak nechame navigaci zit).
        val loadedChapters = dedupedChapters.englishOnlyChapters().ifEmpty { dedupedChapters }
        // Ochrana proti relinku: kdyz refresh/migrace mezi getChapter a getAllChapters
        // nahradil otevrenou kapitolu entitou s jinym id, dosadime ji zpet na jeji
        // misto v DESC poradi. Bez tohohle indexOfFirst vracel -1 -> navigace byla
        // mrtva a davno navigatePrev hodil ctenare na allChapters[0] (ch1 -> ~200).
        allChapters = if (loadedChapters.any { it.id == chapter.id }) {
            loadedChapters
        } else {
            ErrorReporter.breadcrumb(
                "reader:chapterMissing:loadChapter",
                "chapterId=${chapter.id} mangaId=${chapter.mangaId} listSize=${loadedChapters.size} - inserted back",
            )
            loadedChapters.insertSortedDesc(chapter)
        }
        _allChaptersFlow.value = allChapters
        _chapterCount.value = allChapters.size
        _chapterIndex.value = chapterIndexOrTrace(chapter.id, "loadChapter").coerceAtLeast(0)
        segmentChaptersById.clear()
        segmentChaptersById[chapter.id] = chapter

        val mangaForDir = repository.getManga(chapter.mangaId)
        currentManga = mangaForDir
        _currentMangaId.value = mangaForDir?.id
        _mangaTitle.value = mangaForDir?.title ?: ""
        _mangaDirectionOverride.value = mangaForDir?.readerDirectionOverride
        if (homeEditionId == null) homeEditionId = chapter.mangaId
        val globalInc = settings.globalIncognito.firstOrNull() ?: _globalIncognito.value
        _globalIncognito.value = globalInc
        recomputeIncognito()
        val sourceIsAdult = com.haise.jiyu.util.runCatchingCancellable {
            sourceManager.getById(chapter.sourceId)?.isAdult == true
        }.getOrDefault(false)
        val isNsfw = com.haise.jiyu.security.ScreenshotPolicyEvaluator.isMangaNsfw(
            mangaForDir,
            sourceIsAdult,
        )
        _isNsfwContent.value = isNsfw
        val autoMode = settings.autoIncognitoNsfw.firstOrNull() ?: com.haise.jiyu.settings.AutoIncognitoNsfw.OFF
        val mangaKey = mangaForDir?.id ?: chapter.mangaId
        val effectiveBeforePrompt = _sessionIncognitoOverride.value ?: globalInc
        val askingNsfw = isNsfw && !effectiveBeforePrompt &&
            autoMode == com.haise.jiyu.settings.AutoIncognitoNsfw.ASK &&
            promptedNsfwMangaIds.add(mangaKey)
        if (isNsfw && !effectiveBeforePrompt && autoMode == com.haise.jiyu.settings.AutoIncognitoNsfw.ALWAYS) {
            _sessionIncognitoOverride.value = true
            recomputeIncognito()
        } else if (askingNsfw) {
            _showNsfwIncognitoPrompt.value = true
        }
        val effectiveIncognito = _incognitoMode.value
        if (!streakUpdated && !effectiveIncognito && !askingNsfw) {
            streakUpdated = true
            viewModelScope.launch { settings.updateReadingStreak() }
        }
        ensureCanonicalGroupLoaded(mangaForDir)
        updateNavState()

        // Rozbehla detekce dvoustran z PREDCHOZI kapitoly nesmi po prepnuti zapsat do noveho stavu.
        spreadDetectJob?.cancel()
        // Predchozi docetene kapitoly cekajici na smazani (auto-delete 0 dni) se ted, po opusteni,
        // smazou - jen ne ta, kterou prave otevirame.
        chaptersPendingAutoDelete.remove(chapter.id)
        flushPendingAutoDelete()
        if (chapter.sourceId == "comick") {
            // ComicK je zatim jen metadatovy katalog - nikdy nedokaze poskytnout stranky kapitoly.
            // Blokujeme na urovni ctecky (nejen v detailu titulu), aby se nezobrazoval prazdny/chybovy stav.
            //
            // Kapitola uz ale muze byt drive resolvovana na realnou kapitolu jineho zdroje
            // (fallbackChapterId - viz SourceResolverViewModel.selectCandidate /
            // MangaRepository.propagateReadProgressToLinkedChapters). V takovem pripade se
            // preskoci cely "Najit zdroj" wall a nacte se rovnou resolved cil - toto je
            // i cesta, kterou jede "Pokracovat ve cteni" (lastReadChapterId ComicK titulu
            // vzdy ukazuje na ComicK kapitolu).
            val resolved = chapter.fallbackChapterId
                ?.let { repository.getChapter(it) }
                ?.takeIf { it.sourceId != "comick" }
            if (resolved != null) {
                loadChapter(resolved.id)
                return
            }
            _pages.value = emptyList()
            _isOfflineChapter.value = false
            _isNovelSource.value = false
            _spreadPageIndices.value = emptySet()
            _comickUnavailable.value = true
        } else if (chapter.downloadStatus == DownloadStatus.DOWNLOADED && chapter.localPath != null) {
            _comickUnavailable.value = false
            // Stranky jsou lokalni, referer nepouzivaji - ale drzime ho na zdroji kapitoly,
            // aby nikdy nezustal viset z predchozi (audit: stale referer z cache cesty).
            _pageReferer.value = repository.sourceHomepage(chapter.sourceId)
            val pageUrls = withContext(kotlinx.coroutines.Dispatchers.IO) { ChapterStorage.listPageUrls(context, chapter.localPath) }
            _pages.value = pageUrls
            _isOfflineChapter.value = true
            // Detect landscape pages for smart spread grouping - mimo Main (BitmapFactory + u SAF
            // ContentResolver blokuje kazdou stranku), audit nalez JIYU-UI-2.
            detectSpreadPages(pageUrls)
        } else {
            _comickUnavailable.value = false
            _isOfflineChapter.value = false
            _spreadPageIndices.value = emptySet()
            // Referer se nastavuje pro KAZDOU online cestu - i tu, kde stranky prisly
            // z adjacentChapterCache. Drive se nastavoval az ve vetvi rucniho fetchu, takze
            // preloadnuta kapitola jela se stale/null refererem a u hotlink-chranenych
            // CDN se stranky vracely jako 403 (cerne stranky - viz audit).
            _pageReferer.value = repository.sourceHomepage(chapter.sourceId)
            val cached = adjacentChapterCache.remove(chapter.id)
            if (cached != null) {
                _isNovelSource.value = false
                _novelText.value = ""
                _pages.value = cached
            } else {
                val manga = repository.getManga(chapter.mangaId)
                if (manga != null) {
                    // withTimeoutOrNull - viz CHAPTER_LOAD_TIMEOUT_MS dokumentace: bez tohohle
                    // stropu umi zdroj chraneny Cloudflare (RetryInterceptor okolo
                    // CloudflareInterceptor, AppModule.kt) viset beze jakekoli vyjimky i pres
                    // minutu, appka by pak zustala trvale na "nacitani".
                    val rawPages = try {
                        kotlinx.coroutines.withTimeoutOrNull(CHAPTER_LOAD_TIMEOUT_MS) {
                            repository.getChapterPages(chapter.sourceId, chapter.url, manga.url)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.report("reader:loadChapter:getChapterPages")
                        _chapterErrorAction.value = e.toErrorAction()
                        _chapterPreviewOnly.value = e is com.haise.jiyu.util.ChapterPreviewOnlyException
                        null
                    }
                    val isNovel = rawPages?.any { it.imageUrl == "novel://text" } ?: false
                    _isNovelSource.value = isNovel
                    when {
                        rawPages == null -> {
                            // Vyjimka (nahlasena vyse) nebo vyprseni CHAPTER_LOAD_TIMEOUT_MS -
                            // prazdny seznam stranek uz UI zobrazi jako "Kapitolu se nepodařilo
                            // načíst.", misto vecneho viseni na "nacitani".
                            _novelText.value = ""
                            _pages.value = emptyList()
                        }
                        isNovel -> {
                            _novelText.value = rawPages.firstOrNull()?.url ?: ""
                            _pages.value = emptyList()
                        }
                        else -> {
                            _novelText.value = ""
                            _pages.value = rawPages.map { pageDisplayUrl(it, chapter.sourceId) }
                        }
                    }
                }
            }
        }
        // Pozice obnovena z lastPageRead muze byt za koncem noveho seznamu stranek
        // (re-scrape s mene strankami, orezane extras, relink na zdroj s jinou
        // paginaci). Bez clampu by out-of-range index hned vyhodnotil reachedEnd=true
        // -> kapitola by se sama oznacila jako prectena a spustila tracker sync i
        // pripadnou auto-delete registraci, ani ze by uzivatel stranku videl (audit
        // RD-5). Novel/offline-error cesty maji _pages prazdne - tam je index jedno.
        if (_pages.value.isNotEmpty()) {
            val clampedPage = _initialPage.value.coerceIn(0, _pages.value.size - 1)
            if (clampedPage != _initialPage.value) {
                _initialPage.value = clampedPage
                _currentPage.value = clampedPage
            }
        }
        // Usporny rezim NEBO zpoplatnena sit (viz shouldLimitPrefetch): jen stranka dopredu
        // pri kazdem otoceni. Normalni rezim: sekvencni prefetch cele kapitoly 0->N jednou za kapitolu.
        if (shouldLimitPrefetch()) {
            Log.d(TAG, "prefetch: OMEZENY rezim (saving=${com.haise.jiyu.util.DeviceResourcePolicy.isSavingResources(context)}, unmetered=${networkMonitor.isUnmetered}, wifiOnly=${prefetchPagesWifiOnly.value}) - jen +$LIMITED_PREFETCH_AHEAD dopredu")
            prefetchNextPage(_initialPage.value)
        } else {
            startChapterPrefetch()
        }
        // Otevreni rovnou u okraje kapitoly (resume posledni stranky / prvni) - bez
        // otoceni se onPageChanged nezavola, takze sousedni kapitolu predstahnout hned.
        if (_pages.value.isNotEmpty()) {
            if (_initialPage.value <= 2 && _hasPrevChapter.value) preloadPrevChapter()
            if (_initialPage.value >= _pages.value.size - 3 && _hasNextChapter.value) preloadNextChapter()
        }
        maybeRestoreTranslateMode(chapter)
        lastPageChangeMs = System.currentTimeMillis()
        _loading.value = false
        // "Naposledy ctena kapitola" se zapise uz pri OTEVRENI, ne az pri prvnim otoceni
        // stranky - pristavaci stranka snapshotFlow neemituje, takze preskoceni na jinou
        // kapitolu + odchod bez otoceni nechal "Pokracovat" trvale na predchozi kapitole
        // (hlaseno: skok z kap.0 na kap.5 a domu stale ukazovalo 0). Pod inkognitem se
        // jako vsude nezapisuje nic.
        if (!incognitoMode.value && !_showNsfwIncognitoPrompt.value) {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                repository.recordChapterOpened(chapter.id, chapter.mangaId)
            }
        }
        // Kazde plne nacteni kapitoly (jumpToChapter/navigateNext/navigatePrev/pocatecni otevreni)
        // zacina cerstvym jednosegmentovym seznamem - i pri zapnutem "Nekonecnem cteni" se dalsi
        // segmenty pridavaji az prubezne za cteni (viz appendNextWebtoonSegment), ne predem.
        appendingSegmentJob?.cancel()
        prependingSegmentJob?.cancel()
        // Oba flagy resetovat - zruseni jobu pred jeho startem na IO dispatcheru by
        // nechalo _webtoonAppendingNext zasekle na true ("Nacitam dalsi kapitolu" chip
        // na nove kapitole navzdy, audit #25).
        _webtoonAppendingNext.value = false
        _webtoonPrependingPrev.value = false
        _webtoonSegments.value = listOf(
            WebtoonSegment(
                chapterId = chapter.id,
                chapterName = chapter.name,
                pages = _pages.value,
                editionId = chapter.mangaId,
                editionTitle = mangaForDir?.let(::formatEditionDisplayLabel),
                referer = _pageReferer.value,
            ),
        )
        _webtoonEpoch.value = chapter.id
    }

    /**
     * Detekce širších-než-vyšších stránek pro dvoustránkový spread ([_spreadPageIndices]) -
     * vytaženo z loadChapter, spouští se i při přepnutí "aktivní" kapitoly na jiný segment
     * v nekonečném čtení ([switchActiveSegment]), jinak by se do nového segmentu promitly
     * indexy z předchozí kapitoly. Mimo Main (BitmapFactory + u SAF ContentResolver blokuje
     * každou stránku), audit nález JIYU-UI-2.
     */
    private fun detectSpreadPages(pageUrls: List<String>) {
        spreadDetectJob?.cancel()
        spreadDetectJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val spread = pageUrls.mapIndexedNotNull { idx, url ->
                ensureActive()
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                try {
                    if (url.startsWith("content://")) {
                        context.contentResolver.openInputStream(android.net.Uri.parse(url))?.use {
                            android.graphics.BitmapFactory.decodeStream(it, null, opts)
                        }
                    } else {
                        android.graphics.BitmapFactory.decodeFile(url.removePrefix("file://"), opts)
                    }
                } catch (e: Exception) {
                    e.report("reader:spreadDetect:decodeBounds")
                }
                if (opts.outWidth > 0 && opts.outWidth > opts.outHeight * 1.2f) idx else null
            }.toSet()
            _spreadPageIndices.value = spread
        }
    }

    /**
     * indexOfFirst kapitoly v [allChapters] s vystopováním: když tam není
     * (refresh/migrace/relink mezi getChapter a getAllChapters ji nahradil
     * jiným id), zanechá Crashlytics breadcrumb. Právě tahle situace způsobila
     * hlášený skok ch1 → ~200 a předtím proběhla potichu - po tomto je vidět,
     * kde a jak často se děje.
     */
    private fun chapterIndexOrTrace(chapterId: String, where: String): Int {
        val idx = allChapters.indexOfFirst { it.id == chapterId }
        if (idx < 0) {
            ErrorReporter.breadcrumb(
                "reader:chapterMissing:$where",
                "chapterId=$chapterId mangaId=${currentChapter?.mangaId} listSize=${allChapters.size}",
            )
        }
        return idx
    }

    /**
     * Vloží kapitolu na její místo v seznamu seřazeném DESC podle
     * `chapterNumber` (stejné pořadí jako `ChapterDao`). Používá se, když se
     * otevřená kapitola v čerstvě načteném seznamu nenajde - migrace/relink
     * ji nahradil entitou s jiným id, ale pořadí zůstává podle čísla kapitoly.
     */
    private fun List<ChapterEntity>.insertSortedDesc(chapter: ChapterEntity): List<ChapterEntity> {
        val pos = indexOfFirst { it.chapterNumber < chapter.chapterNumber }
            .takeIf { it >= 0 } ?: size
        return toMutableList().apply { add(pos, chapter) }
    }

    /**
     * Index sousedni kapitoly o [direction] od [fromIdx] v [allChapters] (seznam je
     * DESC: -1 = dalsi/novejsi cislo, +1 = predchozi/starsi). Preskakuje vsechny
     * radky se STEJNYM cislem kapitoly - vicenasobne verze od ruznych scanlacnich
     * skupin jsou jedna logicka kapitola; bez dedupu "dalsi kapitola" prochazela
     * 3x stejne cislo (hlaseno: 4 kliknuti na postup o jednu kapitolu v
     * agregovanem ComicK rezimu).
     *
     * V bloku tehoz cisla preferuje radek se stejnou scanlacni skupinou jako
     * vychozi kapitola ("drz se vybraneho prekladatele"); jeho skupina cilove
     * cislo nema-li, vezme se prvni dostupna verze (fallback na jinou skupinu).
     *
     * [unreadOnly] (nastaveni "preskocit prectene") preskoci cela cisla, jejichz
     * NEJAKA verze uz je prectena - prectenost se hodnoti na urovni cisla, ne
     * radku, jinak by se neprectena duplikatni verze dala znovu otevrit.
     *
     * Cislo 0 znamena "zdroj cislo neudelil" - kazdy takovy radek je samostatna
     * kapitola a dedup se na nej nevztahuje (stejna konvence jako
     * preferEnglishChapters/chapterKey).
     *
     * @return index v [allChapters], nebo -1 kdyz zadny cil neexistuje.
     */
    /** Zobrazovaný popisek edice (název + zdroj pro rozlišení stejně pojmenovaných vydání). */
    private fun formatEditionDisplayLabel(manga: MangaEntity): String =
        formatEditionLabel(manga.title, sourceNameOf(manga.sourceId))

    private fun editionLabelFor(editionId: String): String? {
        val group = canonicalGroupCache[editionId] as? CanonicalGroupContext.MultiEdition
        group?.catalogsById?.get(editionId)?.displayLabel?.let { return it }
        return currentManga?.takeIf { it.id == editionId }?.let(::formatEditionDisplayLabel)
    }

    /**
     * Dohledá entitu kapitoly v aktuální edici, v živých segmentech nekonečného čtení
     * nebo v katalogu kanonické grupy (pro cross-edition přepínání segmentů a retry).
     */
    private fun findLoadedChapter(chapterId: String): ChapterEntity? {
        allChapters.firstOrNull { it.id == chapterId }?.let { return it }
        segmentChaptersById[chapterId]?.let { return it }
        val activeMangaId = currentChapter?.mangaId ?: currentManga?.id
        val group = activeMangaId?.let { canonicalGroupCache[it] } as? CanonicalGroupContext.MultiEdition
        group?.catalogsById?.values?.forEach { cat ->
            cat.chapters.firstOrNull { it.id == chapterId }?.let { return it }
        }
        return null
    }

    /**
     * Jednorázová analýza kanonické grupy přes [CanonicalChapterAnalyzer] s cache per manga
     * (všechny edice téže grupy sdílí stejnou instanci). Titul bez grupy (<= 1 edice) se
     * nacachuje jako [CanonicalGroupContext.SingleEdition] bez spuštění analýzy = současné
     * chování beze změny.
     *
     * Neobalujeme vlastním `withContext(Dispatchers.IO)`: Room DAO dotazy i
     * `CanonicalChapterAnalyzer.analyze` už běží na IO vláknech samy, takže zbytečný
     * přepínač dispatcheru by jen zdržoval start a rozbíjel determinismus `loadChapter`
     * v unit testech na `UnconfinedTestDispatcher`.
     */
    private suspend fun ensureCanonicalGroupLoaded(manga: MangaEntity?) {
        val m = manga ?: return
        if (canonicalGroupCache.containsKey(m.id)) return
        val editions = try {
            repository.getCanonicalEditions(m.id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("reader:canonicalEditions")
            emptyList()
        }
        if (editions.size <= 1) {
            canonicalGroupCache[m.id] = CanonicalGroupContext.SingleEdition
            return
        }
        val analysis = try {
            canonicalChapterAnalyzer.analyze(m.id)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("reader:canonicalAnalysis")
            null
        }
        if (analysis == null) {
            canonicalGroupCache[m.id] = CanonicalGroupContext.SingleEdition
            return
        }
        val catalogs = LinkedHashMap<String, EditionCatalog>(editions.size)
        for (ed in editions) {
            val chapters = if (ed.id == currentChapter?.mangaId && allChapters.isNotEmpty()) {
                allChapters
            } else {
                val raw = try {
                    repository.getAllChapters(ed.id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.report("reader:canonicalEditionChapters")
                    emptyList()
                }
                val deduped = raw.preferEnglishChapters()
                deduped.englishOnlyChapters().ifEmpty { deduped }
            }
            catalogs[ed.id] = EditionCatalog(
                editionId = ed.id,
                title = ed.title,
                sourceId = ed.sourceId,
                displayLabel = formatEditionDisplayLabel(ed),
                chapters = chapters,
            )
        }
        val ctx = CanonicalGroupContext.MultiEdition(
            canonicalId = m.canonicalId,
            analysis = analysis,
            editionsById = editions.associateBy { it.id },
            catalogsById = catalogs,
        )
        for (ed in editions) {
            canonicalGroupCache[ed.id] = ctx
        }
    }

    /**
     * Vyhodnotí další/předchozí krok z kapitoly [chapter] přes čistou logiku
     * [resolveNavigationWithSkipRead]. Pro aktuální edici vždy podkládá živé
     * [allChapters], aby seděly i po případném relink-doplnění v [loadChapter].
     */
    private fun resolveNavigationFor(
        chapter: ChapterEntity,
        direction: NavDirection,
        unreadOnly: Boolean,
        excludedChapterIds: Set<String> = emptySet(),
    ): NavigationStep {
        val group = canonicalGroupCache[chapter.mangaId] as? CanonicalGroupContext.MultiEdition
        val catalogs = if (group != null) {
            val activeId = currentChapter?.mangaId
            if (activeId != null && allChapters.isNotEmpty() && activeId in group.catalogsById) {
                val existing = group.catalogsById.getValue(activeId)
                if (existing.chapters !== allChapters) {
                    group.catalogsById + (activeId to existing.copy(chapters = allChapters))
                } else {
                    group.catalogsById
                }
            } else {
                group.catalogsById
            }
        } else {
            emptyMap()
        }
        val chapterList = catalogs[chapter.mangaId]?.chapters
            ?: if (chapter.mangaId == currentChapter?.mangaId) allChapters else emptyList()
        return resolveNavigationWithSkipRead(
            currentChapter = chapter,
            direction = direction,
            analysis = group?.analysis,
            editions = catalogs,
            currentEditionChapters = chapterList,
            isOnline = networkMonitor.isOnline,
            unreadOnly = unreadOnly,
            preferredEditionId = homeEditionId,
            sessionReadIds = markedReadChapterIds,
            excludedChapterIds = excludedChapterIds,
        )
    }

    private fun NavigationStep.UnavailableGap.toInterstitialState(anchorChapterId: String): GapInterstitialState =
        GapInterstitialState(
            anchorChapterId = anchorChapterId,
            missingFrom = missingFrom,
            missingTo = missingTo,
            direction = direction,
            skipTargetChapterId = skipTarget?.id,
            skipTargetName = skipTarget?.name,
            skipEditionLabel = skipEditionLabel,
            unavailableOffline = unavailableOffline,
            offlineEditionLabel = offlineEditionLabel,
        )

    private fun updateNavState() {
        val chapter = currentChapter ?: return
        val idx = chapterIndexOrTrace(chapter.id, "updateNavState")
        // allChapters je DESC (nejnovější první)
        // prev = starší = vyšší index; next = novější = nižší index
        // idx == -1 = aktualni kapitola uz v seznamu neni (refresh/migrace mezi
        // getChapter a getAllChapters ji nahradil jinym id) - bez podminky by se
        // prev chapalo jako target=0 a skocilo na NEJNOVEJSI kapitolu.
        if (idx < 0) {
            _hasPrevChapter.value = false
            _hasNextChapter.value = false
            return
        }
        _hasPrevChapter.value =
            resolveNavigationFor(chapter, NavDirection.PREV, unreadOnly = false) !is NavigationStep.NoTarget
        _hasNextChapter.value =
            resolveNavigationFor(chapter, NavDirection.NEXT, unreadOnly = false) !is NavigationStep.NoTarget
    }

    fun jumpToChapter(chapterId: String) {
        findLoadedChapter(chapterId)?.let { homeEditionId = it.mangaId }
        launchLoadChapter(chapterId)
    }

    fun navigateNext() = navigateDirection(NavDirection.NEXT)

    fun navigatePrev() = navigateDirection(NavDirection.PREV)

    private fun navigateDirection(direction: NavDirection) {
        val chapter = currentChapter ?: return
        val where = if (direction == NavDirection.NEXT) "navigateNext" else "navigatePrev"
        val idx = chapterIndexOrTrace(chapter.id, where)
        // idx == -1 = aktualni kapitola se v allChapters nenachazi (mezitim
        // probehla migrace/relink entit) - bez guardu by target=0 hodil na
        // allChapters[0], tedy NEJNOVEJSI kapitolu (hlaseny skok ch1 -> ch ~200).
        if (idx < 0) return
        when (val step = resolveNavigationFor(chapter, direction, unreadOnly = skipReadChapters.value)) {
            is NavigationStep.SameEdition -> launchLoadChapter(step.chapter.id)
            is NavigationStep.CrossEdition -> launchLoadChapter(
                id = step.chapter.id,
                crossEditionNotice = context.getString(R.string.reader_cross_edition_continue, step.editionLabel),
            )
            is NavigationStep.UnavailableGap -> {
                _unavailableGapPrompt.value = step.toInterstitialState(chapter.id)
            }
            NavigationStep.NoTarget -> Unit
        }
    }

    /** Uživatel v dialogu nedostupné mezery zvolil „Zůstat“. */
    fun dismissGapPrompt() {
        _unavailableGapPrompt.value = null
    }

    /** Uživatel v dialogu nedostupné mezery explicitně potvrdil přeskočení na další dostupnou kapitolu. */
    fun confirmSkipGapPrompt() {
        val gap = _unavailableGapPrompt.value ?: return
        _unavailableGapPrompt.value = null
        val targetId = gap.skipTargetChapterId ?: return
        val notice = gap.skipEditionLabel?.let {
            context.getString(R.string.reader_cross_edition_continue, it)
        }
        launchLoadChapter(targetId, crossEditionNotice = notice)
    }

    /** Uživatel v mezerové kartě na konci webtoon proudu zvolil „Zůstat“. */
    fun acknowledgeStayAtWebtoonEndGap() {
        _webtoonEndGap.update { it?.copy(stayAcknowledged = true) }
    }

    /**
     * Uživatel v mezerové kartě nekonečného proudu (Webtoon / infinite paged)
     * explicitně potvrdil přeskočení na další dostupnou logickou kapitolu.
     */
    fun confirmSkipWebtoonEndGap() {
        val gap = _webtoonEndGap.value ?: return
        val targetId = gap.skipTargetChapterId ?: return
        _webtoonEndGap.value = null
        val targetChapter = findLoadedChapter(targetId)
        if (infiniteScrollEnabled.value && targetChapter != null) {
            val anchor = findLoadedChapter(gap.anchorChapterId) ?: currentChapter ?: return
            appendSegmentFromStep(anchor, targetChapter, crossEditionStep = null)
        } else {
            val notice = gap.skipEditionLabel?.let {
                context.getString(R.string.reader_cross_edition_continue, it)
            }
            launchLoadChapter(targetId, crossEditionNotice = notice)
        }
    }

    // ── Čtení ────────────────────────────────────────────────────────────────

    private fun preloadNextChapter() {
        val chapter = currentChapter ?: return
        val idx = chapterIndexOrTrace(chapter.id, "preloadNextChapter")
        if (idx < 0) return
        val nextChapter = when (val step = resolveNavigationFor(chapter, NavDirection.NEXT, unreadOnly = false)) {
            is NavigationStep.SameEdition -> step.chapter
            is NavigationStep.CrossEdition -> step.chapter
            is NavigationStep.UnavailableGap, NavigationStep.NoTarget -> return
        }
        if (nextChapter.sourceId == "comick" && nextChapter.fallbackChapterId.isNullOrBlank()) return
        if (adjacentChapterCache.containsKey(nextChapter.id)) return
        if (preloadChapterId == nextChapter.id) return // in-flight - dalsi otoceni ho nesmi restartovat
        if (nextChapter.downloadStatus == DownloadStatus.DOWNLOADED) return
        preloadJob?.cancel()
        preloadChapterId = nextChapter.id
        preloadJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val manga = repository.getManga(nextChapter.mangaId) ?: return@launch
                val rawPages = InteractiveChallengePolicy.suppressed {
                    repository.getChapterPages(nextChapter.sourceId, nextChapter.url, manga.url)
                }
                val urls = rawPages.map { pageDisplayUrl(it, nextChapter.sourceId) }.filter { it.isNotBlank() }
                if (urls.isNotEmpty()) {
                    adjacentChapterCache[nextChapter.id] = urls
                    // Samotny seznam URL nestaci - bez predstazenych obrazku zacinala kazda
                    // dalsi kapitola studenym stahovanim (live audit "cekani na dalsi page").
                    prefetchChapterStart(urls, nextChapter.sourceId)
                }
            } catch (e: Exception) {
                e.report("reader:preloadNextChapterPages")
            } finally {
                // Znicit jen kdyz nikdo mezitim nezadal preloadovat jinou kapitolu - identity
                // guard: preloadChapterId muze ukazovat na NOVEJSI job a ten nesmime
                // odpojit (append by pak joinoval mrtvy job misto ziveho).
                if (preloadChapterId == nextChapter.id) preloadChapterId = null
            }
        }
    }

    /**
     * Zpětná symetrie [preloadNextChapter] - předstáhne PŘEDCHOZÍ kapitolu, když se
     * čtenář blíží začátku aktuální. Bez ní každý návrat o kapitolu zpět čekal na
     * síťový fetch seznamu stránek i studené obrázky ("seka se").
     * Předstahuje KONEC kapitoly - přeskočení o kapitolu zpět přistane na její
     * poslední přečtené stránce (lastPageRead dočtené kapitoly).
     */
    private fun preloadPrevChapter() {
        val chapter = currentChapter ?: return
        val idx = chapterIndexOrTrace(chapter.id, "preloadPrevChapter")
        if (idx < 0) return
        val prevChapter = when (val step = resolveNavigationFor(chapter, NavDirection.PREV, unreadOnly = false)) {
            is NavigationStep.SameEdition -> step.chapter
            is NavigationStep.CrossEdition -> step.chapter
            is NavigationStep.UnavailableGap, NavigationStep.NoTarget -> return
        }
        if (prevChapter.sourceId == "comick" && prevChapter.fallbackChapterId.isNullOrBlank()) return
        if (adjacentChapterCache.containsKey(prevChapter.id)) return
        if (prevPreloadChapterId == prevChapter.id) return // in-flight
        if (prevChapter.downloadStatus == DownloadStatus.DOWNLOADED) return
        prevPreloadJob?.cancel()
        prevPreloadChapterId = prevChapter.id
        prevPreloadJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val manga = repository.getManga(prevChapter.mangaId) ?: return@launch
                val rawPages = InteractiveChallengePolicy.suppressed {
                    repository.getChapterPages(prevChapter.sourceId, prevChapter.url, manga.url)
                }
                val urls = rawPages.map { pageDisplayUrl(it, prevChapter.sourceId) }.filter { it.isNotBlank() }
                if (urls.isNotEmpty()) {
                    adjacentChapterCache[prevChapter.id] = urls
                    prefetchChapterPages(urls.takeLast(NEXT_CHAPTER_PREFETCH_PAGES), prevChapter.sourceId)
                }
            } catch (e: Exception) {
                e.report("reader:preloadPrevChapterPages")
            } finally {
                if (prevPreloadChapterId == prevChapter.id) prevPreloadChapterId = null
            }
        }
    }

    /**
     * Má se předstahování omezit na rolling +1 stránku ([prefetchNextPage]) místo celokapitolového
     * prefetchu? Úsporný režim (baterie/málo RAM) NEBO zpoplatněná síť při zapnutém
     * "prefetch jen na WiFi" (výchozí) - předstahování celé kapitoly je ~5-15 MB dat, která
     * čtenář třeba ani nedočte.
     */
    private fun shouldLimitPrefetch(): Boolean =
        com.haise.jiyu.util.DeviceResourcePolicy.isSavingResources(context) ||
            (prefetchPagesWifiOnly.value && !networkMonitor.isUnmetered)

    /**
     * Provede Coil prefetch request pod sdíleným per-URL zámkem [PageImageSource.withUrlLock],
     * aby se stejná stránka nestahovala dvakrát souběžně z `PageSlicer.plan()` a prefetch
     * workeru (READER-03).
     */
    private suspend fun executePrefetchRequest(
        imageLoader: coil.ImageLoader,
        url: String,
        request: coil.request.ImageRequest,
    ): coil.request.ImageResult =
        pageImageSource?.withUrlLock(url) { imageLoader.execute(request) }
            ?: imageLoader.execute(request)

    /**
     * Spustí prefetch CELÉ kapitoly najednou - [PREFETCH_PARALLELISM] paralelních workerů
     * nad frontou v pořadí [prefetchOrder] (dopředu od aktuální pozice, zpětně nakonec).
     * Dřívější verze stahovala SEKVENČNĚ 0..N - jedna stránka po druhé, takže se kapitola
     * na pomalém CDN naplnila až po desítkách sekund a každé otočení před doběhnutím
     * prefetchu znamenalo čekání na síť (live audit proti Kotatsu).
     *
     * Stránku okolo aktuální pozice (currentPage ±1) přeskakuje, protože ji načítá
     * zobrazovací cesta pageru - prefetch by ji jinak stahoval duplicitně vedle rozjetého
     * zobrazovacího requestu. Kontrola se dělá DYNAMICKY uvnitř workeru (čte live
     * _currentPage), ne jednorázově při startu - když čtenář přeskočí dopředu, workery
     * si aktuální stránku nechají ujít a nevypálí na ni druhý download.
     *
     * Selhání jednotlivé stránky ji vrátí do fronty a po dokončení průchodu se nevyřízené
     * po [PREFETCH_RETRY_DELAY_MS] zkusi znovu - celkem max [PREFETCH_MAX_PASSES] průchodů.
     * Stažená data zůstávají v disk cache pod klíčem URL (disk drží RAW bajty), takže se
     * zobrazení v plné velikosti čte z disku bez sítě. Lokální soubory (offline stažené
     * kapitoly) se přeskočí - už jsou na disku.
     *
     * V úsporném režimu (šetření baterie / málo paměti) místo toho běží jen [prefetchNextPage]
     * na každé otočení stránky, aby se nestahovalo něco, co čtenář třeba neotevře.
     * Totéž platí na zpoplatněné síti při zapnutém "prefetch jen na WiFi" (viz [shouldLimitPrefetch]).
     */
    private fun startChapterPrefetch(centerIndex: Int = _currentPage.value) {
        chapterPrefetchJob?.cancel()
        chapterPrefetchJob = viewModelScope.launch {
            val pages = _pages.value.toList()
            if (pages.isEmpty()) return@launch
            val imageLoader = Coil.imageLoader(context)
            // Zbývající indexy jako SET, ne fixní fronta - každý pick bere stránku
            // NEJBLÍŽ DOPŘEDU od živé pozice čtenáře (_currentPage), takže skok
            // scrubberem/rychlý scroll okamžitě přeorientuje vlnu místo aby dojížděla
            // pořadím z okamžiku otevření kapitoly (dřív se po skoku stránky pod
            // novou pozicí čekalo na konec staré fronty = "kousek nenačtený").
            val remaining = ConcurrentHashMap.newKeySet<Int>()
            remaining += 0 until pages.size
            remaining -= prefetchedPageIndices
            Log.d(TAG, "prefetch start: kapitola=${pages.size} stranek, k_stazeni=${remaining.size}, center=$centerIndex")
            for (pass in 1..PREFETCH_MAX_PASSES) {
                if (remaining.isEmpty()) break
                val failed = java.util.concurrent.ConcurrentLinkedQueue<Int>()
                val sawRateLimit = java.util.concurrent.atomic.AtomicBoolean(false)
                val maxRetryAfterMs = java.util.concurrent.atomic.AtomicLong(0)
                kotlinx.coroutines.coroutineScope {
                    repeat(PREFETCH_PARALLELISM) {
                        launch(kotlinx.coroutines.Dispatchers.IO) {
                            while (true) {
                                ensureActive()
                                val center = _currentPage.value
                                // Stejné pořadí jako prefetchOrder (dopředu vzestupně, zpět
                                // od nejbližší), ale přepočítané při KAŽDÉM výběru z živé
                                // pozice - skok čtenáře okamžitě přeorientuje frontu.
                                val index = nextPrefetchIndex(remaining, center, pages.size)
                                    ?: break
                                if (!remaining.remove(index)) continue
                                if (index in prefetchedPageIndices) continue
                                val url = pages.getOrElse(index) { "" }
                                if (url.isBlank()) continue
                                // Stranka na kterou se zrovna kouka (a jeji soused v pageru) -
                                // zobrazovaci cesta ji drzi sama, duplicitni fetch je zbytecny.
                                if (kotlin.math.abs(index - _currentPage.value) <= 1) {
                                    prefetchedPageIndices += index
                                    continue
                                }
                                if (url.startsWith("/") || url.startsWith("file://")) {
                                    prefetchedPageIndices += index
                                    continue
                                }
                                prefetchedPageIndices += index
                                // buildPageImageRequest (ne rucne stavany request) - musi sedet
                                // se skutecnym zobrazovacim requestem, jinak si Coil spocita jiny
                                // cache klic a stranka se pri zobrazeni stahne znovu.
                                // size(PREFETCH_DECODE_SIZE): disk cache uklada RAW bajty pod
                                // klicem URL, do memory cache pribude jen mala bitmapa.
                                val request = buildPageImageRequest(context, url, _pageReferer.value, cropBorders.value)
                                    .newBuilder()
                                    .size(PREFETCH_DECODE_SIZE)
                                    .build()
                                val result = executePrefetchRequest(imageLoader, url, request)
                                if (result is coil.request.ErrorResult) {
                                    prefetchedPageIndices -= index
                                    failed += index
                                    val cause = result.throwable
                                    if (cause is com.haise.jiyu.source.SourceRateLimitedException) {
                                        sawRateLimit.set(true)
                                        maxRetryAfterMs.accumulateAndGet(cause.retryAfterMs, ::maxOf)
                                        // Worker se na chvíli odmlčí - v rate-limit okně další
                                        // requesty jen prodlužují ban, zobrazovací cesta stránky
                                        // pod prstem má přednost.
                                        delay(pageAutoRetryDelayMs(cause))
                                    }
                                }
                            }
                        }
                    }
                }
                if (failed.isEmpty()) break
                remaining += failed
                Log.d(TAG, "prefetch pass $pass: ${failed.size} selhalo (429=${sawRateLimit.get()}), zbyva=${remaining.size}")
                // Po 429 další průchod rozespat aspoň na RATE_LIMIT_MIN_DELAY_MS
                // (Retry-After často chybí), jinak klasický krátký delay.
                delay(
                    if (sawRateLimit.get()) maxOf(maxRetryAfterMs.get(), RATE_LIMIT_MIN_DELAY_MS)
                    else PREFETCH_RETRY_DELAY_MS,
                )
            }
            if (remaining.isEmpty()) {
                Log.d(TAG, "prefetch hotovo: vsechny stranky v cache")
            } else {
                Log.w(TAG, "prefetch vzdal: ${remaining.size} stranek se nepovedlo ani po $PREFETCH_MAX_PASSES pruchodech")
            }
        }
    }

    /**
     * Předstáhne zadané stránky sousední kapitoly, jejíž seznam URL už známe (viz
     * preloadNextChapter / preloadPrevChapter / appendNextWebtoonSegment), ale její
     * obrázky ještě nejsou v disk cache. Bez toho přechod na sousední díl vždycky
     * studeně čekal na síť - stránky se stahovaly až po přepnutí.
     *
     * Bezpečné opakování: jede jen přes Coil requesty se STEJNÝM builderem jako display
     * cesta (disk cache klíč URL), takže stránky, co už stažené jsou, se jen potvrdí z disku.
     * V omezeném režimu (úsporný / zpoplatněná síť - viz [shouldLimitPrefetch]) se přeskočí
     * - další kapitola je bonus, ne nutnost.
     */
    private fun prefetchChapterPages(urls: List<String>, sourceId: String) {
        if (shouldLimitPrefetch()) return
        val imageLoader = Coil.imageLoader(context)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val referer = repository.sourceHomepage(sourceId)
            // Davky po 3 - dřívější `urls.forEach { launch }` pustil všechny stránky
            // najednou: na pomalém hostu sežraly celý dispatcher pool (10 slotů/host)
            // a ZOBRAZOVACÍ request čekal za nimi ve frontě až po 120s timeouty -
            // "stránka se načítá donekonečna". Display requesty mají dnes vlastní
            // dispatcher (PageDisplayImageLoader), ale davkovani stejne nechavame -
            // burst ~12 soubezných requestů na jeden host provokuje rate-limity.
            urls.chunked(3).forEach { batch ->
                ensureActive()
                kotlinx.coroutines.coroutineScope {
                    batch.forEach { url ->
                        if (url.isBlank() || url.startsWith("/") || url.startsWith("file://")) return@forEach
                        launch {
                            val request = buildPageImageRequest(context, url, referer, cropBorders.value)
                                .newBuilder()
                                .size(PREFETCH_DECODE_SIZE)
                                .build()
                            executePrefetchRequest(imageLoader, url, request)
                        }
                    }
                }
            }
        }
    }

    private fun prefetchChapterStart(urls: List<String>, sourceId: String) =
        prefetchChapterPages(urls.take(NEXT_CHAPTER_PREFETCH_PAGES), sourceId)

    /**
     * Úsporný režim - místo sekvenčního prefetchu celé kapitoly (viz [startChapterPrefetch])
     * předstáhne jen krátké okno stránek dopředu při každém otočení stránky. Okno je
     * [LIMITED_PREFETCH_AHEAD] stránek, ne jedna - webtoon viewport drží několik stránek
     * najednou, takže +1 znamenalo nenačtený kousek hned po prvním scrollu.
     */
    private fun prefetchNextPage(currentIndex: Int) {
        val pages = _pages.value
        for (index in (currentIndex + 1)..(currentIndex + LIMITED_PREFETCH_AHEAD)) {
            if (index >= pages.size) break
            if (index in prefetchedPageIndices) continue
            val url = pages[index]
            if (url.isBlank() || url.startsWith("/") || url.startsWith("file://")) continue
            prefetchedPageIndices += index
            val request = buildPageImageRequest(context, url, _pageReferer.value, cropBorders.value)
                .newBuilder()
                .size(PREFETCH_DECODE_SIZE)
                .build()
            viewModelScope.launch {
                if (executePrefetchRequest(Coil.imageLoader(context), url, request) is coil.request.ErrorResult) {
                    prefetchedPageIndices -= index
                }
            }
        }
    }

    /**
     * "Nekonečné čtení" (viz [infiniteScrollEnabled]) - přilepí DALŠÍ kapitolu (tu, co následuje
     * za POSLEDNÍM aktuálně přidaným segmentem, ne nutně za `currentChapter` - viz
     * [onWebtoonVisibleChapterChanged]) na konec [_webtoonSegments], takže čtečka
     * pokračuje plynule dál bez viditelného přepnutí. Volají ho [WebtoonReader]
     * (ke konci scrollu), paged čtečky přes [onPagedFlatPageChanged] a curl čtečka
     * přes `onNeedMorePages` - přestože nese "Webtoon" v názvu, je režimově neutrální.
     */
    fun appendNextWebtoonSegment() {
        if (!infiniteScrollEnabled.value) return
        if (appendingSegmentJob?.isActive == true) return
        val segments = _webtoonSegments.value
        val lastChapterId = segments.lastOrNull()?.chapterId ?: return
        // Za tímto segmentem už visí stavová karta nedostupné mezery - nesmíme
        // ji při dalším scrollu přepisovat ani tiše přeskakovat.
        if (_webtoonEndGap.value?.anchorChapterId == lastChapterId) return
        val lastChapter = findLoadedChapter(lastChapterId) ?: run {
            chapterIndexOrTrace(lastChapterId, "appendNextWebtoonSegment")
            return
        }
        when (val step = resolveNavigationFor(lastChapter, NavDirection.NEXT, unreadOnly = false)) {
            is NavigationStep.SameEdition ->
                appendSegmentFromStep(lastChapter, step.chapter, crossEditionStep = null)
            is NavigationStep.CrossEdition ->
                appendSegmentFromStep(lastChapter, step.chapter, crossEditionStep = step)
            is NavigationStep.UnavailableGap -> {
                _webtoonEndGap.value = step.toInterstitialState(lastChapter.id)
            }
            NavigationStep.NoTarget -> Unit
        }
    }

    private fun appendSegmentFromStep(
        anchorChapter: ChapterEntity,
        nextChapter: ChapterEntity,
        crossEditionStep: NavigationStep.CrossEdition?,
        excludedChapterIds: Set<String> = emptySet(),
    ) {
        if (_webtoonSegments.value.any { it.chapterId == nextChapter.id }) return
        _webtoonAppendingNext.value = true
        appendingSegmentJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val self = coroutineContext.job
            var retryOtherEdition: NavigationStep.CrossEdition? = null
            val nextExcluded = excludedChapterIds + nextChapter.id
            try {
                var pages: List<String>? = null
                // Az 3 pokusy - driv jeden neuspesny/timeoutnuty fetch znamenal tichy
                // dead-end: scroll stal na posledni strance a dalsi pokus se spustil
                // az nahodnym swiipem (live audit: ~28 s "zasekleho" scrollu na pomalem
                // zdroji). Bezpecne opakovatelne - jen nacita seznam stranek.
                for (attempt in 1..APPEND_FETCH_ATTEMPTS) {
                    // Kdyz bezi preloadNextChapter pro TUTO kapitolu, pockame na jeho
                    // vysledek misto druheho paralelniho fetchu - driv se stejny request
                    // poslal dvakrat a append cekal ~dvojnasob.
                    if (preloadChapterId == nextChapter.id) {
                        preloadJob?.join()
                    }
                    pages = adjacentChapterCache.remove(nextChapter.id)
                        ?: kotlinx.coroutines.withTimeoutOrNull(CHAPTER_LOAD_TIMEOUT_MS) {
                            fetchChapterPagesForSegment(nextChapter)
                        }
                    if (!pages.isNullOrEmpty()) break
                    if (attempt < APPEND_FETCH_ATTEMPTS) delay(APPEND_RETRY_DELAY_MS)
                }
                if (pages.isNullOrEmpty()) {
                    // Pokud selhal fetch cross-edition kapitoly (zdroj nedostupný / výpadek
                    // sítě během načítání), zkusíme případnou další edici z grupy, jinak
                    // degradujeme gracefuly na stavovou mezeru (nikdy tiché přeskočení).
                    if (crossEditionStep != null) {
                        when (
                            val fallback = resolveNavigationFor(
                                chapter = anchorChapter,
                                direction = NavDirection.NEXT,
                                unreadOnly = false,
                                excludedChapterIds = nextExcluded,
                            )
                        ) {
                            is NavigationStep.CrossEdition -> retryOtherEdition = fallback
                            is NavigationStep.UnavailableGap -> {
                                _webtoonEndGap.value = fallback.toInterstitialState(anchorChapter.id).copy(
                                    unavailableOffline = !networkMonitor.isOnline,
                                    offlineEditionLabel = if (!networkMonitor.isOnline) crossEditionStep.editionLabel else fallback.offlineEditionLabel,
                                )
                            }
                            else -> Unit
                        }
                    }
                    return@launch
                }
                segmentChaptersById[nextChapter.id] = nextChapter
                val editionLabel = crossEditionStep?.editionLabel ?: editionLabelFor(nextChapter.mangaId)
                val newSegment = WebtoonSegment(
                    chapterId = nextChapter.id,
                    chapterName = nextChapter.name,
                    pages = pages,
                    editionId = nextChapter.mangaId,
                    editionTitle = editionLabel,
                    referer = repository.sourceHomepage(nextChapter.sourceId),
                )
                _webtoonEndGap.value = null
                // update {}, ne value = value + x: predchozi a dalsi kapitola se pripojuji soubezne a jedna by
                // druhou prepsala (audit READER-05).
                _webtoonSegments.update { it + newSegment }
                // LazyColumn komponuje jen ~1-2 stranky predem - rychly scroll by drive
                // dojel na nepreddstazene stranky a kazda dalsi cekala na sit.
                prefetchChapterStart(pages, nextChapter.sourceId)
                // Prelozene stranky z Room cache naplnit rovnou do per-chapter mapy -
                // bez toho by se do napojene kapitoly s drivejssim prekladem doscrollovalo
                // a overlay se objevil az po znovuspusteni prekladu, i kdyz bloky v DB
                // davno jsou (jen kdyz je preklad rezim aktivni, jinak je to zbytecna prace).
                if (_translateMode.value) {
                    preloadCachedTranslations(nextChapter.id, pages)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("reader:infiniteScroll:appendNextSegment")
            } finally {
                if (appendingSegmentJob === self) appendingSegmentJob = null
                _webtoonAppendingNext.value = false
                retryOtherEdition?.let { alt ->
                    appendSegmentFromStep(anchorChapter, alt.chapter, alt, nextExcluded)
                }
            }
        }
    }

    /**
     * Zpetna varianta [appendNextWebtoonSegment] - prilepi PREDCHOZI kapitolu (tu, co v
     * DESC seznamu lezi ZA prvni aktualne znamou kapitolou) na ZACATEK [_webtoonSegments],
     * takze "Nekonecne cteni" pokracuje plynule i pri cteni zpatky pres hranici kapitoly.
     * Volaji WebtoonReader (scroll k zacatku), paged ctecky pres [onPagedFlatPageChanged]
     * a curl ctecka pres `onNeedPrevPages` (tah pred prvni stranku).
     *
     * Posun indexu vlozeneho obsahu kompenzuji ctecky samy - LazyColumn drzi viditelnou
     * pozici pres klice polozek, paged ctecky si po prependu posunou plochy index o
     * velikost noveho segmentu (viz ReaderPager/MangaPageCurlReader).
     */
    fun prependPreviousWebtoonSegment() {
        if (!infiniteScrollEnabled.value) return
        if (prependingSegmentJob?.isActive == true) return
        val segments = _webtoonSegments.value
        val firstChapterId = segments.firstOrNull()?.chapterId ?: return
        val firstChapter = findLoadedChapter(firstChapterId) ?: run {
            chapterIndexOrTrace(firstChapterId, "prependPreviousWebtoonSegment")
            return
        }
        val step = resolveNavigationFor(firstChapter, NavDirection.PREV, unreadOnly = false)
        val prevChapter = when (step) {
            is NavigationStep.SameEdition -> step.chapter
            is NavigationStep.CrossEdition -> step.chapter
            // U nedostupné mezery při prependu zastavíme (nikdy potichu nepřeskakovat).
            is NavigationStep.UnavailableGap, NavigationStep.NoTarget -> return
        }
        if (segments.any { it.chapterId == prevChapter.id }) return
        val crossEditionLabel = (step as? NavigationStep.CrossEdition)?.editionLabel
            ?: editionLabelFor(prevChapter.mangaId)
        _webtoonPrependingPrev.value = true
        prependingSegmentJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val self = coroutineContext.job
            try {
                // Kdyz uz preloadPrevChapter pro tuto kapitolu bezi, pripojit se na nej
                // (stejny pattern jako appendNextWebtoonSegment nad preloadJob) a vzit
                // hotovy seznam z adjacentChapterCache misto druheho paralelniho fetchu.
                if (prevPreloadChapterId == prevChapter.id) {
                    prevPreloadJob?.join()
                }
                var pages: List<String>? = adjacentChapterCache.remove(prevChapter.id)
                // Stejna retry politika jako appendNextWebtoonSegment - neuspesny fetch
                // nesmi zustat tichym dead-endem na zacatku proudu.
                if (pages == null) {
                    for (attempt in 1..APPEND_FETCH_ATTEMPTS) {
                        pages = kotlinx.coroutines.withTimeoutOrNull(CHAPTER_LOAD_TIMEOUT_MS) {
                            fetchChapterPagesForSegment(prevChapter)
                        }
                        if (!pages.isNullOrEmpty()) break
                        if (attempt < APPEND_FETCH_ATTEMPTS) delay(APPEND_RETRY_DELAY_MS)
                    }
                }
                if (pages.isNullOrEmpty()) return@launch
                segmentChaptersById[prevChapter.id] = prevChapter
                val newSegment = WebtoonSegment(
                    chapterId = prevChapter.id,
                    chapterName = prevChapter.name,
                    pages = pages,
                    editionId = prevChapter.mangaId,
                    editionTitle = crossEditionLabel,
                    referer = repository.sourceHomepage(prevChapter.sourceId),
                )
                _webtoonSegments.update { listOf(newSegment) + it }
                prefetchChapterStart(pages, prevChapter.sourceId)
                if (_translateMode.value) {
                    preloadCachedTranslations(prevChapter.id, pages)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("reader:infiniteScroll:prependPrevSegment")
            } finally {
                if (prependingSegmentJob === self) prependingSegmentJob = null
                _webtoonPrependingPrev.value = false
            }
        }
    }

    /**
     * Naplni [_translatedPagesByChapter] z Room cache pro napojeny segment - viz
     * [appendNextWebtoonSegment]. Stranky bez zaznamu preskoci; putTranslatedPage
     * se postara o flat mapu jen pro aktualni kapitolu.
     */
    private suspend fun preloadCachedTranslations(chapterId: String, pages: List<String>) {
        val target = _targetLanguage.value
        val source = _sourceLanguage.value
        val sfxMode = sfxTranslationMode.value
        for ((index, url) in pages.withIndex()) {
            if (_webtoonSegments.value.none { it.chapterId == chapterId }) return
            translateRepository.getCachedPage(chapterId, index, target, source, pageUrl = url, sfxMode = sfxMode)
                ?.let { putTranslatedPage(chapterId, index, it) }
        }
    }

    /**
     * Page → URL pro Coil. Když zdroj vrátil jen virtuální `Page.url` (lazy
     * resolver přes `getImageUrl` - MangaHome chapterfun, FanFox, EHentai...),
     * zabalí se do `jiyu_lazy` markeru, který v místě fetchu rozbalí
     * [com.haise.jiyu.source.LazyPageFetcher] - jinak by Coil stáhl HTML/JS místo
     * obrázku a stránka zůstala černá (ověřeno na zařízení u MangaHome).
     * U zdrojů bez lazy resolveru je marker no-op (`getImageUrl` vrátí `page.url`).
     */
    private fun pageDisplayUrl(page: Page, sourceId: String): String =
        LazyPageUrl.displayUrlFor(page, sourceId)

    // ── Cross-source doplnění mrtvé stránky ("gap fill" za běhu) ──────────────
    //
    // Stránka, která je v seznamu, ale její obsah je mrtvý/poškozený (404 na CDN,
    // useknutý upload), projde detekcí PageGapDetector (ta chytá jen díry v
    // číslování URL) a dopadne na trvalou chybu RetryableAsyncImage. Čtečka ji po
    // vyčerpání retry nahlásí sem a my ji zkusíme doplnit z jiného zdroje: stejná
    // donor discovery jako PageGapFiller (CrossSourceSearch seeds + shoda čísla
    // kapitoly), donor page na stejném indexu se splícne do _pages/_webtoonSegments
    // a Coil ji načte se správným refererem donorova zdroje (LazyPageUrl marker).

    // donor lookup je drahý (cross-source sweep) - jednou na kapitolu, výsledek
    // (i negativní) se kešuje. Mutex serializuje souběžná selhání více stránek.
    private val donorMutex = kotlinx.coroutines.sync.Mutex()
    // JIYU-27: timestamped entries - negativní cache (null = donor nenalezen/zdroj nedostupný)
    // dřív platila po celý život ViewModelu, takže přechodný výpadek donor zdroje znamenal
    // žádnou další šanci po zbytek (potenciálně hodinové) čtecí session. TTL je kratší než
    // u zamítnutí obsahem, protože absence donoru je typicky přechodný stav.
    private val donorCache = HashMap<String, DonorCacheEntry>()


    // JIYU-26: donor zamítnutý obsahovou verifikací (sousední stránky nesedí =
    // donor řeže jinak) - pro kapitolu se už nezkouší znova. Kapitola-id z viewModelScope,
    // single-threaded, bez zámku. Klíč "chapterId|donorSourceId".
    // JIYU-27: hodnota je čas zamítnutí, ne pouhá přítomnost - TTL znamená, že zamítnutí
    // neplatí po celý život ViewModelu (dlouhá čtecí session může trvat hodiny a donor
    // se mezitím může změnit - scanlator doplní chybějící stránky, zdroj se uzdraví).
    private val donorRejected = HashMap<String, Long>()

    // Same-source refresh page listu (JIYU-24) - okno proti flakiness/offline masovému
    // selhání: pri vypadku site by jinak KAZDA selhavsi stranka spustila vlastni fetch.
    private val pagesRefreshMutex = kotlinx.coroutines.sync.Mutex()
    private val lastPagesRefreshAt = HashMap<String, Long>()

    /** Stránka definitivně selhala (retries vyčerpány) - nejdřív obnovit URL ze stejného
     *  zdroje (expirované signatury), teprve pak zkusit doplnit z jiného zdroje. */
    fun onPagePermanentlyFailed(chapterId: String, pageIndex: Int) {
        val chapter = findLoadedChapter(chapterId) ?: return
        if (chapter.sourceId == "comick") return
        viewModelScope.launch {
            if (!refreshSameSourcePages(chapter, pageIndex)) {
                val (donorSource, donorPages) = donorFor(chapter) ?: return@launch
                val donorPage = donorPages.getOrNull(pageIndex) ?: return@launch
                if (!verifyDonorSplice(chapter, pageIndex, donorPages, donorSource)) return@launch
                spliceDonorPage(chapterId, pageIndex, donorPage, donorSource.id)
            }
        }
    }

    /**
     * JIYU-24: force-refetch page listu ze STEJNÉHO zdroje a splice všech změněných URL.
     * Podepsané CDN URL (comix tokeny, expiring signatury) po čase umřou - retry stejné
     * adresy je pak k ničemu, ale zdroj sám žije a čerstvý fetch vrací nové signatury.
     * Same-source shoda je kvalitnější než donor (stejná scanlace/řez stránek), proto
     * běží před donor fallbackem.
     *
     * Splícují se všechny změněné pozice najednou - preventivně se opraví i stránky,
     * které by selhaly až za chvíli. Pozice už nahrazené DONOREM se zachovají (pozná se
     * podle lazy markeru cizího zdroje) - donor je závaznější náhrada než zdroj, co už
     * jednou stránku nedoručil.
     *
     * Bržděno oknem [PAGES_REFRESH_WINDOW_MS] na kapitolu - při výpadku sítě/zdroje by
     * jinak každá selhávající stránka spustila vlastní (u WebView zdrojů drahý) fetch.
     * V okně se čte obyčejná cache - po nedávném force refreshi už drží čerstvá data.
     *
     * @return true = URL na [failedIndex] se změnila (a splice proběhl) - donor netřeba.
     */
    private suspend fun refreshSameSourcePages(chapter: ChapterEntity, failedIndex: Int): Boolean {
        val now = System.currentTimeMillis()
        val force = pagesRefreshMutex.withLock {
            val last = lastPagesRefreshAt[chapter.id] ?: 0L
            if (now - last >= PAGES_REFRESH_WINDOW_MS) {
                lastPagesRefreshAt[chapter.id] = now
                true
            } else {
                false
            }
        }
        val manga = repository.getManga(chapter.mangaId) ?: return false
        val fresh = runCatching {
            repository.getChapterPages(chapter.sourceId, chapter.url, manga.url, force)
        }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return false

        var indexFixed = false
        for (i in fresh.indices) {
            val freshDisplay = pageDisplayUrl(fresh[i], chapter.sourceId)
            if (freshDisplay.isBlank()) continue
            if (spliceFreshUrlIfChanged(chapter.id, i, freshDisplay, chapter.sourceId) && i == failedIndex) {
                indexFixed = true
            }
        }
        return indexFixed
    }

    /**
     * Přepíše URL na pozici [pageIndex] za [freshDisplay] v `_pages` i webtoon segmentu
     * kapitoly - ale jen když se liší od současné a současná není donor splice (lazy
     * marker cizího zdroje). @return true = aspoň jeden kontejner se změnil.
     */
    private fun spliceFreshUrlIfChanged(
        chapterId: String,
        pageIndex: Int,
        freshDisplay: String,
        sourceId: String,
    ): Boolean {
        fun isDonorSplice(url: String): Boolean {
            // substring misto android.net.Uri - ten je v JVM unit testech nedostupny
            // (stejny duvod jako '#' string check v spliceDonorPage). '#' v query
            // musi byt validne percent-encoded, prvni vyskyt je vzdy zacatek fragmentu.
            val marked = LazyPageUrl.decodeFragment(url.substringAfter('#', "")) ?: return false
            return marked.first != sourceId
        }
        var changed = false
        if (_currentChapterId.value == chapterId && pageIndex in _pages.value.indices) {
            val cur = _pages.value[pageIndex]
            if (cur != freshDisplay && !isDonorSplice(cur)) {
                _pages.value = _pages.value.toMutableList().also { it[pageIndex] = freshDisplay }
                changed = true
            }
        }
        _webtoonSegments.update { segments -> segments.map { seg ->
            if (seg.chapterId != chapterId || pageIndex !in seg.pages.indices) {
                seg
            } else {
                val cur = seg.pages[pageIndex]
                if (cur != freshDisplay && !isDonorSplice(cur)) {
                    changed = true
                    seg.copy(pages = seg.pages.toMutableList().also { it[pageIndex] = freshDisplay })
                } else {
                    seg
                }
            }
        } }
        return changed
    }

    /**
     * JIYU-26: ověří same-index donor splice porovnáním ŽIVÉ sousední stránky hosta
     * s donor stranou na téže pozici (viz PageGapFiller.verifyDonorNeighbor). Zkouší
     * postupně sousedy i±1, i±2, i±3 - první průkazný rozhodne:
     * - shoda (true) = donor řeže stejně, splice povolen,
     * - mismatch (false) = donor pro kapitolu zavržen (cache - neověřuje se znovu),
     * - neprůkazno u všech = konzervativní zamítnutí BEZ cache (může být flaky síť).
     */
    private suspend fun verifyDonorSplice(
        chapter: ChapterEntity,
        pageIndex: Int,
        donorPages: List<Page>,
        donorSource: MangaSource,
    ): Boolean {
        val donorSourceId = donorSource.id
        val rejectKey = "${chapter.id}|$donorSourceId"
        // JIYU-27 TTL: expirované zamítnutí se smaže a donor dostane novou šanci -
        // zdrojová strana se mezitím mohla změnit. Bez TTL by jedno zamítnutí platilo
        // po celou (potenciálně hodinovou) čtecí session.
        donorRejected[rejectKey]?.let { rejectedAt ->
            if (System.currentTimeMillis() - rejectedAt > DONOR_REJECT_TTL_MS) donorRejected.remove(rejectKey)
        }
        if (rejectKey in donorRejected) return false

        val hostSource = sourceManager.getById(chapter.sourceId) ?: return false
        val hostPages: List<String> = if (_currentChapterId.value == chapter.id) {
            _pages.value
        } else {
            _webtoonSegments.value.firstOrNull { it.chapterId == chapter.id }?.pages
        } ?: return false

        for (distance in 1..3) {
            for (neighborIdx in listOf(pageIndex - distance, pageIndex + distance)) {
                if (neighborIdx !in hostPages.indices) continue
                val displayUrl = hostPages[neighborIdx]
                if (displayUrl.isBlank()) continue
                // Soused, co už je sám donor splajch (lazy marker cizího zdroje),
                // nedokazuje nic o hostovi - donor-vs-donor shoda je prázdný důkaz.
                val lazyMark = LazyPageUrl.decodeFragment(displayUrl.substringAfter('#', ""))
                if (lazyMark != null && lazyMark.first != chapter.sourceId) continue
                // Rekonstrukce Page: lazy zdroje potřebují url před '#' a imageUrl=null
                // (profileOf zavolá getImageUrl), direct zdroje stáhnou imageUrl rovnou.
                val hostPage = if (lazyMark != null) {
                    Page(index = neighborIdx, url = displayUrl.substringBefore('#'))
                } else {
                    Page(index = neighborIdx, url = displayUrl, imageUrl = displayUrl)
                }
                val donorNeighbor = donorPages.getOrNull(neighborIdx) ?: continue
                when (pageGapFiller.verifyDonorNeighbor(hostSource, hostPage, donorSource, donorNeighbor)) {
                    true -> return true
                    false -> {
                        donorRejected[rejectKey] = System.currentTimeMillis()
                        if (com.haise.jiyu.BuildConfig.DEBUG) Log.i(TAG,
                            "donor $donorSourceId pro ${chapter.id} zamitnut - soused $neighborIdx nesedi")
                        return false
                    }
                    null -> Unit // neprukazne - zkusit dalsiho souseda
                }
            }
        }
        if (com.haise.jiyu.BuildConfig.DEBUG) Log.i(TAG,
            "donor $donorSourceId pro ${chapter.id} neoveritelny - zadny pouzitelny soused")
        return false
    }

    private suspend fun donorFor(chapter: ChapterEntity): Pair<MangaSource, List<Page>>? =
        donorMutex.withLock {
            donorCache[chapter.id]?.let { entry ->
                if (System.currentTimeMillis() - entry.at <= DONOR_CACHE_TTL_MS) return@withLock entry.pages
                donorCache.remove(chapter.id)
            }
            val manga = repository.getManga(chapter.mangaId)
            val source = sourceManager.getById(chapter.sourceId)
            // MangaSource objekt se drzi cele - donor nemusi byt zaregistrovany v manageru
            // (dynamicke zdroje) a relookup by byl zbytecny (JIYU-26 verifikace ho potrebuje).
            val result = if (manga != null && source != null) {
                pageGapFiller.donorPagesFor(source, chapter.url, manga.url)
            } else null
            donorCache[chapter.id] = DonorCacheEntry(result, System.currentTimeMillis())
            result
        }

    /** Přepíše URL stránky všude, kde žije - _pages (klasický/aktivní) i segment webtoon/infinite režimu.
     *  Donor URL se VŽDY zabalí do LazyPageUrl markeru donorova zdroje - fetcher je pak
     *  resolvuje a stahuje se SPRÁVNÝM refererem donorova zdroje (host referer by na
     *  hotlink CDN skončil 403). Výjimka: URL nesoucí fragment (scrambled) - dvojitý
     *  marker by fragment rozbil, tak se vezme raw (scrambled zdroje referer typicky
     *  nepotřebují). */
    private fun spliceDonorPage(chapterId: String, pageIndex: Int, donorPage: Page, donorSourceId: String) {
        val raw = donorPage.imageUrl?.takeIf { it.isNotBlank() } ?: donorPage.url
        if (raw.isBlank()) return
        // Fragment (scrambled i jiny marker) nese payload, co by dvojity '#' rozbil -
        // takovou URL spliznout raw. '#' zachyti oboji bez android.net.Uri (unit testy).
        val replacement =
            if (raw.contains('#')) raw
            else LazyPageUrl.encode(donorSourceId, donorPage.index, raw)
        if (com.haise.jiyu.BuildConfig.DEBUG) Log.i(TAG,
            "donor splice: $chapterId page $pageIndex -> $donorSourceId")
        if (_currentChapterId.value == chapterId && pageIndex in _pages.value.indices) {
            _pages.value = _pages.value.toMutableList().also { it[pageIndex] = replacement }
        }
        _webtoonSegments.update { segments -> segments.map { seg ->
            if (seg.chapterId != chapterId || pageIndex !in seg.pages.indices) seg
            else seg.copy(pages = seg.pages.toMutableList().also { it[pageIndex] = replacement })
        } }
    }

    /** Sdílená logika stažení stránek jedné kapitoly (offline i online) - viz stejné větvení v loadChapter. */
    private suspend fun fetchChapterPagesForSegment(chapter: ChapterEntity): List<String>? {
        val effective = if (chapter.sourceId == "comick") {
            chapter.fallbackChapterId
                ?.let { repository.getChapter(it) }
                ?.takeIf { it.sourceId != "comick" }
                ?: return null
        } else {
            chapter
        }
        if (effective.downloadStatus == DownloadStatus.DOWNLOADED && effective.localPath != null) {
            return ChapterStorage.listPageUrls(context, effective.localPath).takeIf { it.isNotEmpty() }
        }
        val manga = repository.getManga(effective.mangaId) ?: return null
        val rawPages = repository.getChapterPages(effective.sourceId, effective.url, manga.url)
        return rawPages.map { pageDisplayUrl(it, effective.sourceId) }.filter { it.isNotBlank() }
            .takeIf { it.isNotEmpty() }
    }

    /**
     * Přepne "aktivní" kapitolu ([currentChapter] + `_pages` + titulka/nav/prefetch)
     * na segment [chapterId], pokud už jiná není aktivní - sdílené jádro pro oba
     * nekonečné režimy (webtoon scroll i plochý paged pager).
     * [prefetchCenter] = lokální index stránky v segmentu, od kterého se restartuje
     * prefetch. @return true = kapitola se opravdu přepnula.
     */
    private fun switchActiveSegment(chapterId: String, prefetchCenter: Int): Boolean {
        if (chapterId == _currentChapterId.value) return false
        val chapter = findLoadedChapter(chapterId) ?: return false
        val segment = _webtoonSegments.value.firstOrNull { it.chapterId == chapterId } ?: return false
        val previousEditionId = currentChapter?.mangaId
        // Rozjeté překladové joby (translationJob i batchJob) sevědomě NEZRUŠUJEME -
        // jejich zápisy jdou přes putTranslatedPage, která je klíčovaná chapterId,
        // takže bezpečně doběhnou "na pozadí" pro původní kapitolu; zrušení by zabilo
        // "Přeložit vše" předchozí kapitoly jen proto, že uživatel doscrolloval do
        // napojené (audit překladu Vagabond ch2: batch umřel při překročení do ch3).
        // Nová kapitola si překlad spustí sama (translateAllPages se zařadí za
        // běžící batch, viz pendingBatchChapterId). Progress ukazatele se navíc
        // píšou jen pro AKTIVNÍ kapitolu (guard v startChapterTranslation/
        // translateAllPages), takže cizí průběh pod novým titulkem nesvítí.
        // Jiné joby patří PŘEDCHOZÍ kapitole a ruší se: detekce dvoustran by jinak
        // přepsala _spreadPageIndices nové a načtené komentáře by zůstaly viset -
        // jejich guard `isNotEmpty()` v loadChapterComments by pak u nové kapitoly
        // odmítl načíst její.
        commentsJob?.cancel()
        commentsJob = null
        _chapterComments.value = emptyList()
        _commentsLoading.value = false
        spreadDetectJob?.cancel()
        spreadDetectJob = null
        currentChapter = chapter
        if (chapter.mangaId != previousEditionId) {
            // Přechod do jiné edice kanonické grupy (JIYU-30): přepnout aktivní edici
            // (currentManga, allChapters), aby progress, historie, slovník i tlačítka
            // patřily skutečně čtené entitě (nikdy automatický přesun progressu - JIYU-36).
            val group = canonicalGroupCache[chapter.mangaId] as? CanonicalGroupContext.MultiEdition
            val newManga = group?.editionsById?.get(chapter.mangaId)
            if (newManga != null) {
                currentManga = newManga
                _currentMangaId.value = newManga.id
                _mangaTitle.value = newManga.title
            } else {
                _currentMangaId.value = chapter.mangaId
            }
            val editionChapters = group?.catalogsById?.get(chapter.mangaId)?.chapters
            if (editionChapters != null) {
                allChapters = if (editionChapters.any { it.id == chapter.id }) {
                    editionChapters
                } else {
                    editionChapters.insertSortedDesc(chapter)
                }
                _allChaptersFlow.value = allChapters
                _chapterCount.value = allChapters.size
            }
            // V nekonečném stránkovaném režimu není mezi segmenty ChapterBoundaryCard,
            // proto přechod edice signalizujeme horním bannerem.
            if (!isWebtoonMode.value && !segment.editionTitle.isNullOrBlank()) {
                _editionTransitionNotice.value = context.getString(
                    R.string.reader_cross_edition_continue,
                    segment.editionTitle,
                )
            }
        }
        _currentChapterId.value = chapter.id
        // Stejny zapis jako v loadChapter - nekonecne rezimy meni aktivni kapitolu
        // pres segmenty, ne pres loadChapter; bez tohohle by process-death obnova
        // ve webtoonu skocila zpet na kapitolu, se kterou se ctecka otevirala.
        savedStateHandle["chapterId"] = chapter.id
        _chapterTitle.value = chapter.name
        _chapterIndex.value = chapterIndexOrTrace(chapter.id, "switchActiveSegment").coerceAtLeast(0)
        updateNavState()
        // Fallback zdroj muze mit jinou domovku - referer MUSI prijit pred _pages,
        // jinak prvni image requesty nove kapitoly leti se starym a CDN vrati 403.
        _pageReferer.value = repository.sourceHomepage(chapter.sourceId)
        _pages.value = segment.pages
        // Plochou mapu naplnit z per-chapter mapy, ne prázdnou - tahle kapitola už mohla
        // být přeložená (uživatel scrolluje zpět na dřívější segment) a její bloky by
        // jinak pro ne-webtoon čtečky po přepnutí režimu zmizely.
        _translatedPages.value = _translatedPagesByChapter.value[chapter.id] ?: emptyMap()
        _flippedBubbles.value = emptySet()
        // _translateMode sevědomě ponecháváme - "číst s překladem" je kontinuální
        // záměr uživatele, ne per-kapitola stav: overlay nové kapitoly se ukáže, jakmile
        // pro ni bloky existují (Room cache přes preloadCachedTranslations při appendu,
        // nebo běžící/zařazený batch). Reset na false by po překročení hranice tichě
        // vypnul překlad uprostřed čtení (audit překladu Vagabond ch2→ch3).
        // suspend funkce - tahle metoda se volá z UI synchronně, takže přes launch.
        viewModelScope.launch {
            _commentsSupported.value = repository.sourceSupportsChapterComments(chapter.sourceId)
            // Nova kapitola v nekonecnem scrollu = novy seznam stranek - bez restartu
            // by sekvencni prefetch dal stahoval stranky PREDCHOZI kapitoly a tyhle
            // by se nikdy nepredstahly (audit). Reset fronty + restart pro tenhle
            // segment; centerIndex = prefetchCenter (pozice v novem segmentu).
            prefetchedPageIndices.clear()
            chapterPrefetchJob?.cancel()
            chapterPrefetchJob = null
            if (shouldLimitPrefetch()) prefetchNextPage(prefetchCenter)
            else startChapterPrefetch(prefetchCenter)
        }
        _isOfflineChapter.value = chapter.downloadStatus == DownloadStatus.DOWNLOADED && chapter.localPath != null
        // Indexy dvoustran patri KAPITOLE, pro kterou detekce bezela - bez vymazani by se
        // v paged nekonecnem rezimu promitly na segment jine kapitoly (skupiny [i,i+1]
        // by parovaly cizi stranky). U stazene kapitoly se pro ni detekce rovnou
        // rozběhne znovu (online stranky detekci nikdy nemely - je to jen lokalni
        // BitmapFactory nad soubory).
        _spreadPageIndices.value = emptySet()
        if (_isOfflineChapter.value) detectSpreadPages(segment.pages)
        // Stejna podminka jako v loadChapter - bez clearu by hlaska z fallback kapitoly
        // previsela i na normalnich segmentech (audit).
        _fallbackNotice.value = if (chapter.isFallbackSource) {
            context.getString(R.string.reader_fallback_source_notice)
        } else null
        return true
    }

    /**
     * Volá [WebtoonReader], jakmile se v souvislém "Nekonečném čtení" scrollu viditelná pozice
     * posune do JINÉ kapitoly, než je aktuálně sledovaná ([currentChapter]) - `localIndex`/
     * `localOffset` jsou pozice PŘEPOČÍTANÉ na tenhle konkrétní segment (ne globální index přes
     * všechny segmenty). Přepne "aktivní" kapitolu (název v horní liště, ukládání postupu,
     * spouštěč přednačítání) přes [switchActiveSegment] a znovu použije existující
     * [onPageChanged]/[saveWebtoonScrollOffset] - ty už samy o sobě ukládají postup a spouští
     * [preloadNextChapter] správně, jen potřebují mít [currentChapter]/`_pages` nastavené na
     * TUHLE kapitolu.
     *
     * Vědomě NEMAŽE starší segmenty z [_webtoonSegments] (i když se čtenář o pár kapitol
     * dostane dál) - LazyColumn je virtualizovaný (dávno odscrollované položky se nedrží
     * složené) a přehled URL adres je zanedbatelně malý, takže by mazání jen riskovalo bug
     * (viz git historie - dřívější verze mazala první segment a tím měnila jeho identitu,
     * což omylem znovu spustilo obnovu pozice ve WebtoonReaderu a způsobilo skok scrollu).
     * Totéž platí pro paged pager - `HorizontalPager` virtualizuje taky (beyondViewportPageCount).
     */
    fun onWebtoonVisibleChapterChanged(chapterId: String, localIndex: Int, localOffset: Int) {
        val chapterSwitched = switchActiveSegment(chapterId, localIndex)
        // onPageChanged JEN kdyz se skutecne zmenil index stranky (nebo kapitola) - snapshotFlow
        // ve WebtoonReaderu emituje na kazdy PIXEL scrollu a driv se tu na kazdy emitovalo
        // PageProgressEvent do UNLIMITED channelu: ~4 DB zapisy (updateReadProgress,
        // propagate, updateLastReadChapter, history) na pixel = DB psala nonstop
        // behem celeho scrollovani (audit).
        if (chapterSwitched || localIndex != _currentPage.value) onPageChanged(localIndex)
        saveWebtoonScrollOffset(localOffset)
    }

    /**
     * "Nekonečné čtení" ve STRÁNKOVANÝCH režimech (pager i curl) - `MangaReader`/
     * `MangaPageCurlReader` dostanou seskládanou listu stránek přes všechny napojené
     * segmenty a hlásí PLOCHÝ index (přes všechny kapitoly). Tady se převede na
     * (segment, lokální index), přepne aktivní kapitolu stejně jako ve webtoonu a
     * u konce posledního segmentu se rozběhne [appendNextWebtoonSegment].
     */
    fun onPagedFlatPageChanged(flatIndex: Int) {
        val segments = _webtoonSegments.value
        var offset = 0
        for ((i, segment) in segments.withIndex()) {
            val local = flatIndex - offset
            if (local !in 0 until segment.pages.size) {
                offset += segment.pages.size
                continue
            }
            val switched = switchActiveSegment(segment.chapterId, local)
            if (switched || local != _currentPage.value) onPageChanged(local)
            // Docteni posledniho znameho segmentu -> dolnatahni dalsi kapitolu.
            // Bezne no-op pocity (vypnute nastaveni / neni dalsi / append uz leti)
            // resi appendNextWebtoonSegment sam. Prah ~4 stranky pred koncem - fetch
            // na pomalem zdroji trva desitky sekund.
            if (i == segments.lastIndex && local >= segment.pages.size - PAGED_APPEND_PREFETCH_DISTANCE) {
                appendNextWebtoonSegment()
            }
            // Symetricky zpet: blizko ZACATKU prvniho segmentu se dolnatahne
            // PREDCHOZI kapitola - po prependu swipe/tah zpet pokracuje plynule
            // do ni misto narazeni na hrany proudu.
            if (i == 0 && local <= PAGED_PREPEND_PREFETCH_DISTANCE) {
                prependPreviousWebtoonSegment()
            }
            return
        }
    }

    /**
     * Warmuje Room cache (TranslatedNovelEntity, viz TranslateRepository.getCachedNovel)
     * překladem DALŠÍ kapitoly light novel na pozadí, jakmile se dokončí překlad AKTUÁLNÍ
     * kapitoly (viz volání v toggleNovelTranslate) - když uživatel přejde na další kapitolu
     * a zapne překlad, najde ho hotový okamžitě. Nezasahuje do _novelTranslatedText/
     * _novelTranslating (ty patří AKTUÁLNÍ kapitole) - jde jen o zápis do cache, žádný
     * viditelný UI stav pro tuhle kapitolu. Řízeno nastavením (SettingsRepository.
     * preloadNextNovelChapter), výchozí zapnuto. Zrušeno (viz loadChapter), jakmile
     * uživatel odejde jinam, než přednačítání stihne doběhnout.
     */
    private fun preloadNextNovelChapter() {
        val chapter = currentChapter ?: return
        val idx = chapterIndexOrTrace(chapter.id, "preloadNextNovelChapter")
        if (idx < 0) return
        val nextChapter = when (val step = resolveNavigationFor(chapter, NavDirection.NEXT, unreadOnly = false)) {
            is NavigationStep.SameEdition -> step.chapter
            is NavigationStep.CrossEdition -> step.chapter
            is NavigationStep.UnavailableGap, NavigationStep.NoTarget -> return
        }
        val targetLanguage = _targetLanguage.value
        val sourceLanguage = _sourceLanguage.value

        novelPreloadJob?.cancel()
        novelPreloadJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (!settings.preloadNextNovelChapter.first()) return@launch
            if (translateRepository.getCachedNovel(nextChapter.id, targetLanguage, sourceLanguage) != null) return@launch
            try {
                val manga = repository.getManga(nextChapter.mangaId) ?: return@launch
                val rawPages = InteractiveChallengePolicy.suppressed {
                    repository.getChapterPages(nextChapter.sourceId, nextChapter.url, manga.url)
                }
                if (rawPages.none { it.imageUrl == "novel://text" }) return@launch
                val text = rawPages.firstOrNull()?.url?.takeIf { it.isNotBlank() } ?: return@launch
                translateRepository.translateNovelChapter(
                    chapterId = nextChapter.id,
                    mangaId = nextChapter.mangaId,
                    text = text,
                    targetLanguage = targetLanguage,
                    sourceLanguage = sourceLanguage,
                )
            } catch (e: Exception) {
                e.report("reader:preloadNextChapterNovelTranslation")
            }
        }
    }

    /**
     * Stejná myšlenka jako [preloadNextNovelChapter], ale pro manga/manhwa/manhua - warmuje
     * Room cache ([TranslatedPageDao] přes [TranslateRepository.translateChapter]) překladem
     * DALŠÍ kapitoly na pozadí, jakmile dokončí překlad AKTUÁLNÍ kapitoly.
     *
     * Na rozdíl od novely (jen text) tohle stáhne CELOU další kapitolu obrázků + spustí OCR
     * na zařízení pro každou stránku - výrazně dražší na data i baterii, proto:
     * - samostatný přepínač (SettingsRepository.preloadNextChapterManga), ne sdílený s novelou
     * - respektuje [SettingsRepository.preloadNextChapterWifiOnly] (výchozí zapnuto) - na
     *   mobilních datech se nespustí, dokud si to uživatel vědomě nezapne v nastavení.
     */
    private fun preloadNextChapterMangaTranslation() {
        val chapter = currentChapter ?: return
        val idx = chapterIndexOrTrace(chapter.id, "preloadNextChapterMangaTranslation")
        if (idx < 0) return
        val nextChapter = when (val step = resolveNavigationFor(chapter, NavDirection.NEXT, unreadOnly = false)) {
            is NavigationStep.SameEdition -> step.chapter
            is NavigationStep.CrossEdition -> step.chapter
            is NavigationStep.UnavailableGap, NavigationStep.NoTarget -> return
        }
        val targetLanguage = _targetLanguage.value
        val sourceLanguage = _sourceLanguage.value

        mangaTranslatePreloadJob?.cancel()
        mangaTranslatePreloadJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            if (!settings.preloadNextChapterManga.first()) return@launch
            if (settings.preloadNextChapterWifiOnly.first() && !networkMonitor.isUnmetered) return@launch
            // Kvóta: když primární provider cooluje, prefetch by přeložil celou další
            // kapitolu přes levné záložní modely a výsledek trvale cachoval degradovaný
            // - vzácný záložní rozpočet je pro AKTUÁLNÍ čtení důležitější (viz
            // TranslateRepository.hasPrimaryProviderCapacity).
            if (!translateRepository.hasPrimaryProviderCapacity(targetLanguage)) return@launch
            try {
                val manga = repository.getManga(nextChapter.mangaId) ?: return@launch
                val rawPages = InteractiveChallengePolicy.suppressed {
                    repository.getChapterPages(nextChapter.sourceId, nextChapter.url, manga.url)
                }
                if (rawPages.any { it.imageUrl == "novel://text" }) return@launch // novela - viz preloadNextNovelChapter
                val urls = rawPages.map { pageDisplayUrl(it, nextChapter.sourceId) }.filter { it.isNotBlank() }
                if (urls.isEmpty()) return@launch
                _nextChapterPreloading.value = true
                try {
                    translateRepository.translateChapter(
                        pages = urls,
                        chapterId = nextChapter.id,
                        mangaId = nextChapter.mangaId,
                        targetLanguage = targetLanguage,
                        sourceLanguage = sourceLanguage,
                        sfxMode = sfxTranslationMode.value,
                    ) { _, _ -> } // jen zápis do cache, žádný viditelný UI stav pro tuhle kapitolu
                } finally {
                    _nextChapterPreloading.value = false
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("reader:preloadNextChapterTranslation")
            }
        }
    }

    /**
     * JIYU-22: aktivni cas cteni je lifecycle-aware. Kdyz appka odejde na pozadi uprostred
     * stranky, bez flushu by se cas v pozadi pripocital k dalsimu otoceni (az do 3min capu
     * na epizodu). Flush zapocita cas do okamziku pozadi (ten je realny) a vynuluje hodiny;
     * restart pri navratu je nastartuje znovu, takze delta pristiho otoceni meri jen cas
     * v popredi. Zapis respektuje inkognito stejne jako processPageProgress.
     * Viditelne pro testy - JVM harness neregistruje lifecycle observer, vola je primo.
     */
    internal fun flushReadingClockForBackground() {
        val last = lastPageChangeMs
        if (last <= 0) return
        lastPageChangeMs = 0L
        val pending = minOf(System.currentTimeMillis() - last, 3 * 60_000L)
        if (pending <= 0) return
        if (incognitoMode.value) return
        val mangaId = currentChapter?.mangaId ?: return
        viewModelScope.launch {
            settings.addReadingTime(pending)
            repository.addMangaReadingTime(mangaId, pending)
        }
    }

    /** Protejsek [flushReadingClockForBackground] - po navratu do popredi hodiny nastartuje
     *  od NOW, takze delta pristiho otoceni stranky pocita jen cas straveny v popredi. */
    internal fun restartReadingClockForForeground() {
        if (currentChapter != null) lastPageChangeMs = System.currentTimeMillis()
    }

    /**
     * Progress z light-novel ctecky (audit RD-6): NovelContent hlasi index odstavce,
     * pixel offset polozky a celkovy pocet odstavcu. Jde pres stejny sekveneni kanal
     * jako strankovani mange (pageProgressEvents -> processPageProgress), takze
     * novela se konecne oznaci prectenou na poslednim odstavci, dostane historii,
     * tracker sync i auto-delete registraci. `index` = lastPageRead, `itemOffset`
     * = lastScrollOffset -> oboje se pri otevreni kapitoly obnovi jako pozice.
     */
    fun onNovelProgressChanged(index: Int, itemOffset: Int, totalItems: Int) {
        // Stejny guard jako ve webtoonu - snapshotFlow hlasi i offset (pixel) zmeny,
        // takze event se posila jen pri zmene indexu odstavce.
        if (index != _currentPage.value) {
            _currentPage.value = index
            val now = System.currentTimeMillis()
            val deltaMs = if (lastPageChangeMs > 0) minOf(now - lastPageChangeMs, 3 * 60_000L) else 0L
            lastPageChangeMs = now
            val chapter = currentChapter ?: return
            pageProgressEvents.trySend(
                PageProgressEvent(
                    index = index,
                    pageCount = totalItems,
                    chapter = chapter,
                    manga = currentManga,
                    incognito = incognitoMode.value,
                    now = now,
                    deltaMs = deltaMs,
                ),
            )
        }
        // updateScrollOffset je debounce-ovany (600 ms) uz uvnitr - viz
        // saveWebtoonScrollOffset; nazev je historicky, funkce je obecna
        // (chapterId + offset), pro novelu pouzita taky.
        saveWebtoonScrollOffset(itemOffset)
    }

    fun onPageChanged(index: Int) {
        _currentPage.value = index
        // Normalni rezim: sekvencni prefetch kapitoly bezi sam od loadChapter, otočení
        // stranky netreba reagovat. V omezenem rezimu (usporny / zpoplatnena sit - viz
        // shouldLimitPrefetch) se misto toho predstahuje +1.
        if (shouldLimitPrefetch()) prefetchNextPage(index)

        val total = _pages.value.size
        if (total > 0 && index >= total - 3 && _hasNextChapter.value) preloadNextChapter()
        // Zpetna symetrie - blizko zacatku predstahnout predchozi kapitolu, aby navrat
        // netrhal na sitovy fetch (viz preloadPrevChapter).
        if (total > 0 && index <= 2 && _hasPrevChapter.value) preloadPrevChapter()

        // Čas od poslední stránky — max 3 min (filtrace idle)
        val now = System.currentTimeMillis()
        val deltaMs = if (lastPageChangeMs > 0) minOf(now - lastPageChangeMs, 3 * 60_000L) else 0L
        lastPageChangeMs = now

        val chapter = currentChapter ?: return
        // Udalosti se zpracovavaji POSTUPNE jednim konzumentem (viz init) - drive kazde otoceni
        // stranky spustilo vlastni coroutine a jejich poradi nebylo zaruceno, takze starsi index
        // mohl dobehnout posledni a vratit postup zpet (audit nalez JIYU-UI-3).
        pageProgressEvents.trySend(
            PageProgressEvent(
                index = index,
                pageCount = _pages.value.size,
                chapter = chapter,
                manga = currentManga,
                incognito = incognitoMode.value,
                now = now,
                deltaMs = deltaMs,
            ),
        )
    }

    private class PageProgressEvent(
        val index: Int,
        val pageCount: Int,
        val chapter: ChapterEntity,
        val manga: MangaEntity?,
        val incognito: Boolean,
        val now: Long,
        val deltaMs: Long,
    )

    private suspend fun processPageProgress(event: PageProgressEvent) {
        val chapter = event.chapter
        val chapterId = chapter.id
        val manga = event.manga
        val incognito = event.incognito
        val reachedEnd = event.index >= event.pageCount - 1

        // Inkognito nezapisuje NIC. Dřív vynechávalo jen historii a trackery, ale postup
        // čtení, "naposledy čteno" a čas čtení se ukládaly dál - kapitola se tedy
        // po anonymním přečtení tvářila jako přečtená a čas naskočil do Statistik.
        // Název "Číst anonymně" tím sliboval víc, než dělal.
        var firstTimeRead = false
        // Comick katalogove rodice objeveni propagaci - pushneme je az pri dokonceni
        // kapitoly (firstTimeRead), pod inkognitem se nezapisuje nic, takze prazdne.
        var comickTargets: List<com.haise.jiyu.data.repository.ComickProgressTarget> = emptyList()
        if (!incognito) {
            firstTimeRead = reachedEnd && markedReadChapterIds.add(chapterId)
            // `read` se v ramci relace nikdy nesnizuje: dřív krok zpět z posledni stranky zapsal
            // read = false a dočtená kapitola se tvářila jako nepřečtená.
            val read = reachedEnd || chapterId in markedReadChapterIds || chapter.read
            repository.updateReadProgress(chapterId, read = read, lastPageRead = event.index, lastReadAt = event.now, pageCount = event.pageCount)
            // ComicK metadatova kapitola, ktera na tuhle (realnou resolved) kapitolu
            // presmerovava, dostane stejny postup - jinak by se po docteni resolved
            // kapitoly "precteno" na ComicK titulu nikdy neprojevilo (a naopak driv
            // se oznacilo prectenou uz pri vyberu zdroje, tj. hned po otevreni).
            comickTargets = repository.propagateReadProgressToLinkedChapters(chapterId, read = read, lastPageRead = event.index, lastReadAt = event.now, pageCount = event.pageCount)
            repository.updateLastReadChapter(chapter.mangaId, chapterId)
            if (event.deltaMs > 0) {
                settings.addReadingTime(event.deltaMs)
                repository.addMangaReadingTime(chapter.mangaId, event.deltaMs)
            }
            // JIYU-22: jeden event za session - opakovane otaceni stranek uz nezapisuje
            // (driv per-page upsert, ktery by s eventovou tabulkou spamoval radky).
            if (manga != null && historyRecordedChapterIds.add(chapterId)) {
                historyRepository.record(
                    ReadHistoryEntity(
                        chapterId = chapterId,
                        mangaId = chapter.mangaId,
                        mangaTitle = manga.title,
                        coverUrl = manga.coverUrl ?: _comickParent.value?.coverUrl,
                        chapterName = chapter.name,
                        readAt = System.currentTimeMillis(),
                    )
                )
            }
        }

        // Jen poprve za relaci (a nikdy pod inkognitem: kapitola se neoznacila prectenou, takze by
        // automaticke mazani sahalo na stazene soubory kvuli necemu, co se "nestalo"). Dřív se pri
        // kazdem navratu na posledni stranku znovu volaly vsechny ctyri trackery.
        if (firstTimeRead) {
            registerAutoDelete(chapter)
            if (manga != null) {
                viewModelScope.launch { trackerSyncCoordinator.syncReadProgress(manga, chapter) }
            }
            // Resolved kapitoly patri realnemu zdroji bez comickHid - remote progress
            // na Comick katalog pushuje tato vetev (jinak by "two-way" Comick sync
            // progress nikdy neposlal).
            if (comickTargets.isNotEmpty()) {
                viewModelScope.launch { trackerSyncCoordinator.syncComickParentProgress(comickTargets) }
            }
        }

        // Home-screen widgety: docteni kapitoly je nizkofrekvencni smysluplny event pro
        // refresh (systemovy 30min hint OEM optimalizace casto ignoruji - widget by jinak
        // ukazoval zastaraly progress, nahlaseno v auditu widgetu).
        if (reachedEnd && !incognito) {
            com.haise.jiyu.widget.refreshWidgetsAsync(context, viewModelScope)
        }
    }

    // ── Překlad ──────────────────────────────────────────────────────────────

    fun setSourceLanguage(lang: String) {
        _sourceLanguage.value = lang
        viewModelScope.launch { settings.setSourceLanguage(lang) }
        // Rozjetý překlad drží jazykový pár zachycený při startu - bez zrušení by po
        // vymazání map dál zapisoval výsledky ve STARÉM jazyce (a jeho `finally` by mohl
        // znovu zapnout translateMode podle nich).
        cancelActiveTranslation()
        _translatedPages.value = emptyMap()
        // I perzistentní by-chapter mapa - jinak by kapitola navštívená PŘED změnou jazyka
        // (a tedy ve WebtoonReaderu dál "živá" v paměti) ukazovala překlad ve starém jazyce.
        _translatedPagesByChapter.value = emptyMap()
        _translateMode.value = false
    }

    fun setTargetLanguage(lang: String) {
        _targetLanguage.value = lang
        viewModelScope.launch { settings.setTargetLanguage(lang) }
        cancelActiveTranslation()
        _translatedPages.value = emptyMap()
        _translatedPagesByChapter.value = emptyMap()
        _translateMode.value = false
    }

    /**
     * Změna uživatelského režimu SFX (JIYU-94).
     *
     * Přepnutí mezi `ANNOTATE` a `TRANSLATE` sdílí tentýž `::sfx` cache prostor a mění
     * jen vizuální prezentaci v `BubbleOverlayLayer` (žádné nové API volání ani mazání
     * paměti). Přechod `KEEP_ORIGINAL` -> `ANNOTATE`/`TRANSLATE` potřebuje data z `::sfx`
     * cache / nový překlad, takže při zapnutém překladu čistě reloaduje kapitolu.
     */
    fun setSfxTranslationMode(mode: com.haise.jiyu.translate.SfxTranslationMode) {
        val previous = sfxTranslationMode.value
        viewModelScope.launch { settings.setSfxTranslationMode(mode) }
        if (previous.translatesSfx != mode.translatesSfx) {
            val wasActive = _translateMode.value
            val hadRunningJob = translationJob?.isActive == true
            if (mode.translatesSfx) {
                cancelActiveTranslation()
                _translatedPages.value = emptyMap()
                _translatedPagesByChapter.value = emptyMap()
                if (wasActive) {
                    _translateMode.value = true
                    startChapterTranslation(sfxModeOverride = mode)
                }
            } else if (hadRunningJob) {
                cancelActiveTranslation()
                if (wasActive) startChapterTranslation(sfxModeOverride = mode)
            }
        }
    }

    /** Změna režimu textu v kresbě / nápisů (JIYU-94) — čistě render-time, okamžitý efekt bez API. */
    fun setArtTextTranslationMode(mode: com.haise.jiyu.translate.ArtTextTranslationMode) {
        viewModelScope.launch { settings.setArtTextTranslationMode(mode) }
    }

    fun toggleTranslate() {
        when {
            translationJob?.isActive == true -> {
                translationJob?.cancel()
                translationJob = null
                translationJobChapterId?.let(translateQueue::cancel)
                translationJobChapterId = null
                _translationProgress.value = null
            }
            !_translateMode.value -> {
                _translateMode.value = true
                _translationError.value = null
                // Zopakovatelné zapnutí maže případný dřívější explicitní opt-out (A1.4).
                currentChapter?.id?.let { id ->
                    viewModelScope.launch { settings.setChapterTranslateDisabled(id, false) }
                }
                startChapterTranslation()
            }
            else -> {
                _translateMode.value = false
                // Explicitní vypnutí persistovat - jinak by ho existence cache při reopenu
                // přehlasila a překlad by se znovu zapnul proti vůli uživatele (A1.4).
                currentChapter?.id?.let { id ->
                    viewModelScope.launch { settings.setChapterTranslateDisabled(id, true) }
                }
                // Job už nemusí běžet (handoff do pozadí / dokončená kapitola) - stop
                // přepínače má zastavit i zařazenou práci pro tuto kapitolu.
                currentChapter?.id?.let(translateQueue::cancel)
            }
        }
    }

    private fun startChapterTranslation(
        sfxModeOverride: com.haise.jiyu.translate.SfxTranslationMode? = null,
    ) {
        // Stejná kapitola může být zařazená v TranslateQueue (handoff po ON_STOP, nebo
        // "přeložit dalších N" z detailu) - přebíráme ji do interaktivního režimu,
        // jinak by worker i tento job překládali zbylé stránky dvakrát.
        currentChapter?.id?.let(translateQueue::cancel)
        // Nastavit synchronně PŘED launch - coroutine by to vyzvedla až později a
        // handoff při okamžitém ON_STOP by kapitolu přehlédl.
        translationJobChapterId = currentChapter?.id
        val effectiveSfxMode = sfxModeOverride ?: sfxTranslationMode.value
        // Jednorazovy signal "uzivatel preklada" - gate reader-open prefetchu modelu.
        viewModelScope.launch { settings.setHasUsedTranslation() }
        translationJob = viewModelScope.launch {
            val pages = _pages.value
            val lang = _targetLanguage.value
            val chapterId = currentChapter?.id ?: return@launch
            val mangaId = currentManga?.id ?: currentChapter?.mangaId ?: ""

            var done = 0
            // onPageReady se může zavolat pro tu samou stránku podruhé - webtoon dedup
            // přešité bubliny přepíše už emitovaného souseda (viz dropSliceBoundaryDuplicates
            // v translateChapter). Progress ale počítá jen první emit na stránku.
            val emittedPages = mutableSetOf<Int>()
            _translationProgress.value = TranslationProgress(done, pages.size)
            try {
                // translateChapter dávkuje víc stránek do jednoho API volání (viz
                // TranslateRepository.translateChapter) - onPageReady se ale volá pro
                // KAŽDOU stránku zvlášť, takže postupné zobrazování zůstává stejné jako
                // dřív, jen s méně požadavky a bez umělé prodlevy mezi každou stránkou.
                translateRepository.translateChapter(
                    pages = pages,
                    chapterId = chapterId,
                    mangaId = mangaId,
                    targetLanguage = lang,
                    sourceLanguage = _sourceLanguage.value,
                    sfxMode = effectiveSfxMode,
                    onOcrProgress = { ocrDone, ocrTotal ->
                        // Úvodní OCR fáze - counter teď počítá rozpoznané stránky,
                        // ne přeložené (jinak progress "zmrzl" celou dobu OCR).
                        if (chapterId == _currentChapterId.value) {
                            _translationProgress.value = TranslationProgress(ocrDone, ocrTotal, ocrStage = true)
                        }
                    },
                    onPageFailed = { pageIndex -> markTranslatePageFailed(chapterId, pageIndex) },
                    onPageNoText = { pageIndex -> markTranslatePageNoText(chapterId, pageIndex) },
                ) { pageIndex, blocks ->
                    putTranslatedPage(chapterId, pageIndex, blocks)
                    if (emittedPages.add(pageIndex)) done++
                    // Job muze dobihat pod jinou kapitolou (nekonecne cteni neprekopava
                    // translationJob - viz onWebtoonVisibleChapterChanged) - progress
                    // ukazovat jen pro tu, kterou UI prave zobrazuje.
                    if (chapterId == _currentChapterId.value) {
                        _translationProgress.value = TranslationProgress(done, pages.size)
                    }
                }
                preloadNextChapterMangaTranslation()
            } catch (_: com.haise.jiyu.translate.RateLimitedException) {
                // Dávka se přerušila uprostřed - stránky, co se nestihly emitovat,
                // označ jako selhané (jsou uncached, další běh je zkusí znovu) - bez
                // toho by po obnovení kvóty byly k nerozeznání od "bez textu".
                pages.indices.forEach { if (it !in emittedPages) markTranslatePageFailed(chapterId, it) }
                _translationError.value = context.getString(R.string.reader_error_rate_limited)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Bez tohohle výjimka utekla z viewModelScope.launch a shodila appku.
                e.report("reader:translateChapter")
                pages.indices.forEach { if (it !in emittedPages) markTranslatePageFailed(chapterId, it) }
                _translationError.value = context.getString(R.string.reader_error_translation_failed)
            } finally {
                if (translationJobChapterId == chapterId) translationJobChapterId = null
                if (chapterId == _currentChapterId.value) _translationProgress.value = null
            }
        }
    }

    // ── Hromadný překlad všech stránek + přepínač originál/překlad ──────────

    fun translateAllPages() {
        // Bezi-li batch JINE kapitoly (nekonecne cteni ho nechava dobehnout na pozadi -
        // viz onWebtoonVisibleChapterChanged), pozadavek teto kapitoly se zaradi a
        // spusti se, az ten predchozi doběhne - paralelni dva batchy by zdvojnasobily
        // tlak na API/rate limity a hlavne by se vzajemne prebijely o ukazatele.
        if (_batchTranslating.value) {
            if (currentChapter?.id != activeBatchChapterId) {
                currentChapter?.id?.let(pendingBatchChapterIds::add)
            }
            return
        }
        _batchTranslating.value = true
        _showOriginal.value = false
        // "Přeložit vše" je explicitní zapnutí překladu - maže opt-out obnovy jako toggle (A1.4).
        currentChapter?.id?.let { id ->
            viewModelScope.launch { settings.setChapterTranslateDisabled(id, false) }
        }
        // Vycistit predchozi hlasku - jinak by ji nize v `finally` mohla omylem "prezit" i
        // stara/nesouvisejici chyba a potlacit spravnou hlasku pro TENHLE pokus.
        _translationError.value = null
        batchJob = viewModelScope.launch {
            val pages = _pages.value
            val lang = _targetLanguage.value
            val chapterId = currentChapter?.id ?: run { _batchTranslating.value = false; return@launch }
            // Stejný důvod jako ve startChapterTranslation - přebíráme kapitolu z fronty
            // do interaktivního režimu, ne dvojběh s workerem.
            translateQueue.cancel(chapterId)
            activeBatchChapterId = chapterId
            val mangaId = currentManga?.id ?: currentChapter?.mangaId ?: ""

            var done = 0
            // Dedup přešité webtoon bubliny reemituje předchozí stránku (seamCover
            // přepis) - bez téhle množiny by progress počítal takovou re-emisi jako
            // novou stránku a přetekl přes total (viz stejný fix o kus výš).
            val emittedPages = mutableSetOf<Int>()
            _batchProgress.value = TranslationProgress(done, pages.size)
            try {
                // translateChapter si samo ověří Room cache per stránku (viz
                // TranslateRepository.translateChapter) - stránka s dřívějším neúspěšným
                // pokusem (prázdný seznam v paměti, ale nic v cache) se tak automaticky
                // zkusí znovu, stejně jako dřívější isNullOrEmpty() kontrola zajišťovala.
                translateRepository.translateChapter(
                    pages = pages,
                    chapterId = chapterId,
                    mangaId = mangaId,
                    targetLanguage = lang,
                    sourceLanguage = _sourceLanguage.value,
                    sfxMode = sfxTranslationMode.value,
                    onOcrProgress = { ocrDone, ocrTotal ->
                        if (chapterId == _currentChapterId.value) {
                            _batchProgress.value = TranslationProgress(ocrDone, ocrTotal, ocrStage = true)
                        }
                    },
                    onPageFailed = { pageIndex -> markTranslatePageFailed(chapterId, pageIndex) },
                    onPageNoText = { pageIndex -> markTranslatePageNoText(chapterId, pageIndex) },
                ) { pageIndex, blocks ->
                    putTranslatedPage(chapterId, pageIndex, blocks)
                    if (emittedPages.add(pageIndex)) done++
                    // Stejny guard jako u translationProgress - batch muze dobihat pod
                    // jinou kapitolou, prubeh se pak nesmi kreslit pod cizim titulkem.
                    if (chapterId == _currentChapterId.value) {
                        _batchProgress.value = TranslationProgress(done, pages.size)
                    }
                }
                preloadNextChapterMangaTranslation()
            } catch (_: com.haise.jiyu.translate.RateLimitedException) {
                // Dalsi pokusy by stejne selhaly na stejnem limitu - nema smysl
                // prohanet zbytek davky, jen ukazat srozumitelnou hlasku. Neemitované
                // stránky označ jako selhané - po obnovení kvóty jdou zkusit znovu.
                pages.indices.forEach { if (it !in emittedPages) markTranslatePageFailed(chapterId, it) }
                _translationError.value = context.getString(R.string.reader_error_rate_limited)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("reader:translateAllPages")
                pages.indices.forEach { if (it !in emittedPages) markTranslatePageFailed(chapterId, it) }
            } finally {
                if (chapterId == _currentChapterId.value) _batchProgress.value = null
                activeBatchChapterId = null
                _batchTranslating.value = false
                // Zarazene pozadavky z jinych kapitol (translateAllPages nad
                // _batchTranslating guardem) - spustit jen pozadavek pro AKTUALNI
                // kapitolu, ostatni jsou zastarale pozadavky z kapitol, na kterych
                // uzivatel uz neni (stejna semantika jako driv, jen bez ztraty fronty).
                if (pendingBatchChapterIds.remove(_currentChapterId.value)) {
                    pendingBatchChapterIds.clear()
                    translateAllPages()
                } else {
                    pendingBatchChapterIds.clear()
                }
                // translateMode=true prepina UI z tlacitka "Prelozit vse" na prepinac
                // Original/Preklad (viz ReaderControls - tlacitko se renderuje jen
                // "else if (!translateMode)") - jakmile jednou zustane true bez skutecneho
                // prekladu, uzivatel nema ZADNOU cestu zpet ke spusteni prekladu znovu.
                //
                // Drivejsi kod ho tady nastavoval BEZPODMINECNE, i po RateLimitedException
                // nebo po davce, kde vsechny stranky skoncily s prazdnym vysledkem (napr.
                // vypadek/omezeni site na pozadi, kdyz appka byla minimalizovana - viz
                // uzivatelska zpetna vazba "vybehnu na Instagram, dole to ukaze uz
                // prelozene, ale nikde nic neni prelozeno a nemuzu dat prelozit znovu").
                // Kontrola podle skutecneho obsahu _translatedPages misto slepe duvery
                // v to, ze smycka dobehla - true jen kdyz aspon JEDNA stranka opravdu ma
                // neprazdny (ne-SFX) preklad, jinak zustane tlacitko k dispozici a uzivatel
                // dostane konkretni hlasku misto tiseho "hotovo" bez obsahu.
                //
                // Hodnotit jen kdyz job stale patri AKTIVNI kapitole - po prepnuti
                // segmentu/kapitoly (nebo zruseni) by opozdeny finally stareho jobu
                // mohl preklopit _translateMode/_translationError pro kontext, ktereho
                // se uz netyka (obsah plochy mapy se hodi k jeho chapterId, ne k novemu).
                if (chapterId == _currentChapterId.value) {
                    val hasAnyTranslation = _translatedPages.value.values.any { blocks ->
                        blocks.any { !it.isSfx || it.sfxTranslated }
                    }
                    if (hasAnyTranslation) {
                        _translateMode.value = true
                    } else if (_translationError.value == null) {
                        _translationError.value = if (!translateRepository.isApiKeyConfigured &&
                            !translateRepository.onDeviceSupportsLanguage(_targetLanguage.value)
                        ) {
                            context.getString(R.string.reader_error_language_unsupported_offline)
                        } else {
                            context.getString(R.string.reader_error_translation_failed)
                        }
                    }
                }
            }
        }
    }

    fun cancelBatchTranslation() {
        batchJob?.cancel()
        batchJob = null
        // Kapitola zařazená do pozadí (handoff/detail) by se jinak znovu rozběhla
        // workerem, i když uživatel překlad právě explicitně zastavil.
        activeBatchChapterId?.let(translateQueue::cancel)
        pendingBatchChapterIds.forEach(translateQueue::cancel)
        handedOffChapterIds.forEach(translateQueue::cancel)
        handedOffChapterIds = emptyList()
        activeBatchChapterId = null
        pendingBatchChapterIds.clear()
        _batchTranslating.value = false
        _batchProgress.value = null
    }

    /**
     * Appka odchází do pozadí (ProcessLifecycle ON_STOP): rozjeté překladové joby ve
     * `viewModelScope` by v backgrounded procesu mohly vymrznout na síťové restrikci nebo
     * umřít s procesem. Předáme je `TranslateQueue` -> `TranslateChapterWorker` běží jako
     * foreground service, píše výsledky průběžně do `translated_page` (cache-skip už
     * hotových stránek) a přežije i kill procesu. Pamatujeme si, co se má při návratu
     * do popředí interaktivně obnovit ([resumeTranslationInForeground]).
     */
    private fun handoffTranslationToBackground() {
        val ids = buildList {
            if (translationJob?.isActive == true) translationJobChapterId?.let(::add)
            if (batchJob?.isActive == true) activeBatchChapterId?.let { if (it !in this) add(it) }
            pendingBatchChapterIds.forEach { if (it !in this) add(it) }
        }
        if (ids.isEmpty()) return
        handedOffPageJob = translationJob?.isActive == true
        handedOffBatchJob = batchJob?.isActive == true || pendingBatchChapterIds.isNotEmpty()
        handedOffChapterIds = ids
        translateQueue.enqueue(ids, _targetLanguage.value, _sourceLanguage.value, sfxTranslationMode.value)
        translationJob?.cancel()
        translationJob = null
        translationJobChapterId = null
        batchJob?.cancel()
        batchJob = null
        activeBatchChapterId = null
        pendingBatchChapterIds.clear()
        _translationProgress.value = null
        _batchProgress.value = null
        _batchTranslating.value = false
    }

    /**
     * Návrat do popředí (ProcessLifecycle ON_START): pro AKTUÁLNÍ kapitolu zrušíme
     * zařazený worker a interaktivní job naváže tam, kde cache skončila - dostaneme zpět
     * živé progress UI a okamžité overlaye. Ostatní předané kapitoly (např. z nekonečného
     * čtení) necháváme doběhnout workerem - uživatel je právě nečte.
     */
    private fun resumeTranslationInForeground() {
        val ids = handedOffChapterIds
        if (ids.isEmpty()) return
        handedOffChapterIds = emptyList()
        val resumePage = handedOffPageJob
        val resumeBatch = handedOffBatchJob
        handedOffPageJob = false
        handedOffBatchJob = false
        val current = _currentChapterId.value
        ids.forEach { id ->
            if (id != current) return@forEach
            translateQueue.cancel(id)
            if (resumeBatch) translateAllPages()
            else if (resumePage && _translateMode.value) startChapterTranslation()
        }
    }

    /**
     * Zruší OBA rozjeté překlady aktuální kapitoly (jednotlivý i "Přeložit vše") a uklidí
     * jejich ukazatele průběhu - volá se při každém odchodu z kapitoly (loadChapter,
     * přepnutí segmentu v nekonečném čtení) i při změně jazykového páru, protože joby si
     * při startu zachytily kapitolu i jazyk a pozdní zápisy by jinak dopadly do stavu,
     * který už patří novému kontextu (viz [putTranslatedPage]).
     */
    private fun cancelActiveTranslation() {
        translationJob?.cancel()
        translationJob = null
        translationJobChapterId = null
        _translationProgress.value = null
        cancelBatchTranslation()
    }

    // ── Přepínač zdrojů (agregovaný ComicK režim) ─────────────────────────
    //
    // Uzivatelsky pozadavek: v horni liste ctecky tlacitko, co otevre seznam vsech
    // zdroju, kde se kapitoly titulu nasly, a rucne prepne na jiny. Kandidati se
    // ctou ze source_resolution cache (zapisuje ji resolver po sweepu) - prepinac
    // tak vetsinou netreba sit vubec; pri starem/chybejicim zaznamu se sweep
    // pusti na pozadi a radky se doplni prubezne (viz rescanSourceCandidates).

    /** Jeden radek v prepinaci zdroju - viz [openSourceSwitcher]. */
    data class SourceSwitchRow(
        val sourceId: String,
        val sourceName: String,
        val mangaUrl: String,
        val mangaTitle: String,
        val coverUrl: String?,
        val minChapter: Float?,
        val maxChapter: Float?,
        val chapterCount: Int,
        /** Aktualne cteny zdroj - radka je oznacena a kliknuti se ignoruje. */
        val isCurrent: Boolean,
        /** Aktualni cislo kapitoly lezi v zaznamenanem rozsahu zdroje (odhad - diry uvnitr rozsahu se z cache nepoznaji). */
        val hasCurrentChapter: Boolean,
    )

    /** Otevreni sheetu prepinace: cache do radku hned, pri starem/chybejicim zaznamu sweep na pozadi. */
    fun openSourceSwitcher() {
        val parent = _comickParent.value ?: return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val currentNumber = currentChapter?.chapterNumber
            val resolution = repository.getSourceResolution(parent.id)
            val cached = com.haise.jiyu.data.repository.SourceResolutionCodec
                .decode(resolution?.candidatesJson ?: "[]")
            _sourceSwitchRows.value = cached.map { it.toRow(currentNumber) }
            // Sweep jen kdyz: zadny zaznam, cache vyprsela (RESOLUTION_FRESH_MS),
            // zadni zapamatovani kandidati, NEBO ComicK pribyl o kapitolu oproti
            // dobe resolvovani (comicKLastChapter) - nove kapitoly = nove sance, ze
            // se titul objevil i na jinych zdrojich. Jiny pripad = radky z cache
            // staci a sit se necha v klidu (uzivatelsky pozadavek "ne od znova").
            val comicKMax = repository.getAllChapters(parent.id)
                .englishOnlyChapters()
                .maxOfOrNull { it.chapterNumber }
            val comicKGrew = resolution != null &&
                comicKMax != null && comicKMax > resolution.comicKLastChapter + 0.01f
            // "" = resoluce vznikla fast-pathem a kandidatsky sweep jeste nikdy
            // nedobehl -> jednou doskenovat. EMPTY_RESULT ("none") = sweep probehl
            // a nic nenasel -> vysledek drzet. "[]"/jine prazdne = starsi
            // dvojznacny zaznam z doby pred sentinelem -> jednou doskenovat a
            // prepsat bud skutecnymi kandidaty, nebo EMPTY_RESULT (uzivatelsky
            // pozadavek "ne od znova" - po doskenovani se uz sweep neopakuje).
            val json = resolution?.candidatesJson.orEmpty()
            val needsScan = resolution != null &&
                (json.isBlank() ||
                    (cached.isEmpty() && json != com.haise.jiyu.data.repository.SourceResolutionCodec.EMPTY_RESULT))
            val stale = resolution == null ||
                System.currentTimeMillis() - resolution.resolvedAt >= RESOLUTION_FRESH_MS
            if (stale || needsScan || comicKGrew) rescanSourceCandidates(parent)
        }
    }

    /** Full sweep zdroju na pozadi - radky se do _sourceSwitchRows pridavaji prubezne. */
    private fun rescanSourceCandidates(parent: com.haise.jiyu.data.db.entity.MangaEntity) {
        if (rescanJob?.isActive == true) return
        rescanJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _sourceScanning.value = true
            try {
                val currentNumber = currentChapter?.chapterNumber
                val allComicKChapters = repository.getAllChapters(parent.id).englishOnlyChapters()
                val signals = deriveGroupSignals(
                    allComicKChapters,
                    ::normalizeGroupToken,
                    ::isGenericGroupToken,
                )
                val found = mutableListOf<com.haise.jiyu.source.comick.ResolvedCandidate>()
                comicKResolver.findCandidatesFlow(
                    comicKMangaId = parent.id,
                    comicKMangaUrl = parent.url,
                    comicKTitle = parent.title,
                    comicKContentType = parent.contentType,
                    requestedChapterNumber = currentNumber,
                    priorityGroupTokens = signals.preferredTokens,
                ).collect { candidate ->
                    found += candidate
                    // Prubezne radit podle stejneho klice jako resolver screen -
                    // sheet se vyplnuje zive, jak zdroje odpovidaji.
                    val total = allComicKChapters.map { kotlin.math.floor(it.chapterNumber).toInt() }.distinct().size
                    val range = allComicKChapters.map { it.chapterNumber }
                        .let { if (it.isEmpty()) null else ChapterRange(it.min(), it.max()) }
                    _sourceSwitchRows.value = rankCandidates(
                        found.toList(), total,
                        isPreferredGroup = { c -> signals.preferredTokens.any { t -> sourceMatchesToken(sourceNameOf(c.source.id), t) } },
                        comicKRange = range,
                    ).map { it.toRow(currentNumber) }
                }
                // Vysledky sweepu zapsat do source_resolution - dalsi otevreni
                // sheetu i otevirani kapitol zase jedou z cache bez site.
                // Zapisuje se VZDY - i prazdny vysledek ("[]") a marker bez
                // resolved zdroje. Bez toho by titul bez nalezenych zdroju pri
                // kazdem otevreni sheetu spoustel cely sweep dokola, protoze
                // "sken doběhl, nic nenasel" by slo poznat jen ze zaznamu.
                val existing = repository.getSourceResolution(parent.id)
                repository.upsertSourceResolution(
                    com.haise.jiyu.data.db.entity.SourceResolutionEntity(
                        comickMangaId = parent.id,
                        resolvedMangaId = existing?.resolvedMangaId
                            ?: found.firstOrNull()
                                ?.let { repository.mangaId(it.source.id, it.manga.url) }
                                ?: "",
                        candidatesJson = if (found.isEmpty()) {
                            com.haise.jiyu.data.repository.SourceResolutionCodec.EMPTY_RESULT
                        } else {
                            com.haise.jiyu.data.repository.SourceResolutionCodec.encode(
                                found.map { with(com.haise.jiyu.data.repository.SourceResolutionCodec) { it.toCached() } }
                            )
                        },
                        comicKLastChapter = allComicKChapters.maxOfOrNull { it.chapterNumber } ?: 0f,
                        resolvedLastChapter = found.firstOrNull()?.maxChapterNumber
                            ?: existing?.resolvedLastChapter ?: 0f,
                        resolvedAt = System.currentTimeMillis(),
                    )
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("reader:sourceRescan")
            } finally {
                _sourceScanning.value = false
            }
        }
    }

    private fun sourceNameOf(sourceId: String): String =
        sourceManager.getByIdSync(sourceId)?.name ?: sourceId

    /** Stejna fuzzy shoda jako SourceResolverViewModel.sourceNameMatchesPreferredGroup - top-level verze. */
    private fun sourceMatchesToken(sourceName: String, token: String): Boolean {
        val normalized = normalizeGroupToken(sourceName)
        return normalized.isNotEmpty() && (normalized.contains(token) || token.contains(normalized))
    }

    private fun com.haise.jiyu.data.repository.CachedSourceCandidate.toRow(currentNumber: Float?) =
        SourceSwitchRow(
            sourceId = sourceId,
            sourceName = sourceNameOf(sourceId),
            mangaUrl = mangaUrl,
            mangaTitle = mangaTitle,
            coverUrl = coverUrl,
            minChapter = minChapter,
            maxChapter = maxChapter,
            chapterCount = chapterCount,
            isCurrent = repository.mangaId(sourceId, mangaUrl) == currentChapter?.mangaId,
            hasCurrentChapter = currentNumber == null ||
                (minChapter != null && maxChapter != null &&
                    currentNumber >= minChapter - 0.01f && currentNumber <= maxChapter + 0.01f),
        )

    private fun com.haise.jiyu.source.comick.ResolvedCandidate.toRow(currentNumber: Float?) =
        SourceSwitchRow(
            sourceId = source.id,
            sourceName = source.name,
            mangaUrl = manga.url,
            mangaTitle = manga.title,
            coverUrl = manga.coverUrl,
            minChapter = minChapterNumber,
            maxChapter = maxChapterNumber,
            chapterCount = matchedChapterCount,
            isCurrent = repository.mangaId(source.id, manga.url) == currentChapter?.mangaId,
            hasCurrentChapter = currentNumber == null || hasRequestedChapter,
        )

    /** Rucni prepnuti na jiny zdroj - najde stejne cislo kapitoly a nacte ji. */
    fun switchSource(row: SourceSwitchRow) {
        val parent = _comickParent.value ?: return
        val targetNumber = currentChapter?.chapterNumber ?: return
        if (row.isCurrent || _sourceSwitching.value) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _sourceSwitching.value = true
            try {
                val smanga = com.haise.jiyu.source.SManga(
                    sourceId = row.sourceId,
                    url = row.mangaUrl,
                    title = row.mangaTitle,
                    coverUrl = row.coverUrl,
                )
                val cachedChapters = comicKResolver.getCachedChapters(parent.id, row.sourceId)
                val mangaId = if (!cachedChapters.isNullOrEmpty()) {
                    repository.seedPreview(smanga, cachedChapters)
                } else {
                    repository.openPreview(smanga)
                }
                val chapters = repository.getAllChapters(mangaId).englishOnlyChapters()
                // PRESNA shoda jako resolver (abs < 0.01), zadny minByOrNull -
                // "nejblizsi" by skocila na jinou kapitolu a link/setFallback pod
                // tim by ji navic natrvalo nalinkoval na ComicK radek cile
                // (stejny bug jako "kap.62 -> kap.61" v resolveru).
                val best = chapters.firstOrNull { kotlin.math.abs(it.chapterNumber - targetNumber) < 0.01f }
                if (best == null) {
                    _fallbackNotice.value = context.getString(R.string.resolver_chapter_missing_after_select)
                    return@launch
                }
                // Pamet volby: resolvedMangaId na ComicK entite + resolution zaznam
                // (dalsi otevreni kapitol i prepinace vidi novy zdroj hned).
                repository.setResolvedManga(parent.id, mangaId)
                val existing = repository.getSourceResolution(parent.id)
                if (existing != null) {
                    repository.upsertSourceResolution(
                        existing.copy(
                            resolvedMangaId = mangaId,
                            resolvedLastChapter = chapters.maxOfOrNull { it.chapterNumber }
                                ?: existing.resolvedLastChapter,
                            resolvedAt = System.currentTimeMillis(),
                        )
                    )
                } else {
                    // Aktualni radky sheetu persistovat jako kandidaty - jsou to
                    // realne vysledky sweepu, takze dalsi otevreni sheetu nemusi
                    // hledat znovu ("[]" by se totiz cetlo jako dvojznacny zaznam
                    // a spustilo zbytecny rescan).
                    repository.upsertSourceResolution(
                        com.haise.jiyu.data.db.entity.SourceResolutionEntity(
                            comickMangaId = parent.id,
                            resolvedMangaId = mangaId,
                            candidatesJson = com.haise.jiyu.data.repository.SourceResolutionCodec.encode(
                                _sourceSwitchRows.value.map {
                                    com.haise.jiyu.data.repository.CachedSourceCandidate(
                                        sourceId = it.sourceId,
                                        mangaUrl = it.mangaUrl,
                                        mangaTitle = it.mangaTitle,
                                        coverUrl = it.coverUrl,
                                        minChapter = it.minChapter,
                                        maxChapter = it.maxChapter,
                                        chapterCount = it.chapterCount,
                                    )
                                }
                            ),
                            // Skutecne max ComicK titulu, ne 0f - s nulou by
                            // openSourceSwitcher vzdy vycislil "ComicK pribyla kapitola"
                            // a freshness gate pro rucne prepnuty titul netiskla
                            // (rescan pri kazdem otevreni sheetu, audit #4).
                            comicKLastChapter = repository.getAllChapters(parent.id)
                                .filter { it.isEnglishChapter() }
                                .maxOfOrNull { it.chapterNumber } ?: 0f,
                            resolvedLastChapter = chapters.maxOfOrNull { it.chapterNumber } ?: 0f,
                            resolvedAt = System.currentTimeMillis(),
                        )
                    )
                }
                // Nalinkovat ComicK kapitolu se stejnym cislem na novy cil (fallback
                // link + "Pokracovat" ukotveni, stejne jako resolver selectCandidate).
                repository.getAllChapters(parent.id)
                    .firstOrNull { kotlin.math.abs(it.chapterNumber - targetNumber) < 0.01f && it.isEnglishChapter() }
                    ?.let {
                        repository.setChapterFallbackTarget(it.id, best.id)
                        repository.updateLastReadChapter(parent.id, it.id)
                    }
                _sourceSwitchRows.value = _sourceSwitchRows.value.map {
                    it.copy(isCurrent = it.sourceId == row.sourceId && it.mangaUrl == row.mangaUrl)
                }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    jumpToChapter(best.id)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("reader:switchSource")
                _fallbackNotice.value = e.toFriendlyMessage()
            } finally {
                _sourceSwitching.value = false
            }
        }
    }

    fun toggleShowOriginal() {
        _showOriginal.value = !_showOriginal.value
    }

    // ── Feature C: Smart offline deletion ───────────────────────────────────

    private suspend fun registerAutoDelete(chapter: ChapterEntity) {
        if (!settings.autoDeleteRead.first()) return
        val delayDays = settings.autoDeleteDelayDays.first()
        if (delayDays > 0) {
            // Plánuj přes WorkManager — viewModelScope se zruší při opuštění čtečky
            AutoDeleteWorker.schedule(context, chapter.id, delayDays.toLong())
        } else {
            chaptersPendingAutoDelete += chapter.id
        }
    }

    /** Okamžité smazání čekajících kapitol přes WorkManager (přežije zrušení viewModelScope); worker znovu ověří `read && DOWNLOADED`. */
    private fun flushPendingAutoDelete() {
        if (chaptersPendingAutoDelete.isEmpty()) return
        chaptersPendingAutoDelete.forEach { AutoDeleteWorker.schedule(context, it, 0L) }
        chaptersPendingAutoDelete.clear()
    }

    override fun onCleared() {
        // Čtečka skončila (ne rotace - ta ViewModel nečistí): odpočet už nemá koho ukončit.
        sleepTimerManager.cancel()
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.removeObserver(processLifecycleObserver)
        }
        // Rozjeté překlady předat do TranslateQueue, ne zahodit - viewModelScope umírá
        // s obrazovkou, ale práce má doběhnout na pozadí (notifikace + Room cache).
        handoffTranslationToBackground()
        flushPendingAutoDelete()
        // Flush debounce-ovaneho scroll offsetu mimo viewModelScope, ale bez blokování
        // hlavního vlákna (dřívější runBlocking v onCleared uměl zaseknout animaci návratu
        // ze čtečky při souběžném SQLite zápisu).
        pendingScrollPersist?.let { (chapterId, offset) ->
            scrollPersistJob?.cancel()
            val savedAt = System.currentTimeMillis()
            scrollPersistScope.launch {
                runCatching { repository.updateScrollOffset(chapterId, offset, savedAt) }
            }
            pendingScrollPersist = null
        }
        pageProgressEvents.close()
        super.onCleared()
    }

    private companion object {
        val scrollPersistScope = kotlinx.coroutines.CoroutineScope(
            Dispatchers.IO + kotlinx.coroutines.SupervisorJob()
        )
    }
}
