package com.haise.jiyu.ui.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListPrefetchScope
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.NestedPrefetchScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import coil.request.ImageRequest
import com.haise.jiyu.R
import com.haise.jiyu.translate.TranslatedBlock
import com.haise.jiyu.util.PageSlicePlan
import com.haise.jiyu.util.PageSliceRequest
import compose.icons.TablerIcons
import compose.icons.tablericons.AlertCircle
import compose.icons.tablericons.ArrowLeft
import compose.icons.tablericons.ArrowRight
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// ── Vertikální webtoon reader ────────────────────────────────────────────────
//
// Souvislý scroll přes JEDEN nebo VÍCE segmentů (kapitol) - viz [WebtoonSegment]. Mimo
// "Nekonečné čtení" je `segments` vždy jednoprvkový a chová se přesně jako dřívější plochý
// seznam `pages` (viz historie souboru). Se zapnutým nastavením ViewModel postupně přidává
// další segmenty na konec ([ReaderViewModel.appendNextWebtoonSegment]) - tenhle Composable je
// jen vykresluje jako jeden souvislý LazyColumn s tenkou "hranicí kapitoly" kartou mezi nimi.

private data class SegmentRange(val chapterId: String, val startFlat: Int, val pageCount: Int)

@Composable
fun WebtoonReader(
    segments: List<WebtoonSegment>,
    /** Kapitola, vuci ktere je [initialPage] lokalni index - typicky aktivni/aktualni
     *  kapitola. Bez nej se initialPage chybně bral jako PLOCHY index LazyColumnu a po
     *  config-change restore dopadl do prvniho segmentu (audit: rotace v nekonecnem
     *  webtoonu skocila o kapitoly zpet a prepsala jim progress). */
    initialChapterId: String? = null,
    initialPage: Int,
    initialScrollOffset: Int = 0,
    onNeedMoreSegments: () -> Unit = {},
    /** Zpetna varianta [onNeedMoreSegments] - scroll k ZACATKU prvniho segmentu
     *  pozada o prepend predchozi kapitoly (ReaderViewModel.prependPreviousWebtoonSegment). */
    onNeedPrevSegments: () -> Unit = {},
    onVisibleChapterChanged: (chapterId: String, localIndex: Int, localOffset: Int) -> Unit = { _, _, _ -> },
    translateMode: Boolean,
    // Klíčovaná chapterId, ne plochá jako u ReaderPageru/MangaPageCurlReaderu - viz komentář
    // u ReaderViewModel._translatedPagesByChapter (kolize indexů mezi segmenty, nahlášeno v auditu).
    translatedPagesByChapter: Map<String, Map<Int, List<TranslatedBlock>>>,
    textScale: Float,
    tapZoneGrid: TapZoneGrid = TapZoneGrid(),
    longTapZoneGrid: TapZoneGrid = TapZoneGrid(TapZoneGrid.DEFAULT_LONG_TAP_GRID),
    tapZonesEnabled: Boolean = true,
    onShowPanel: () -> Unit,
    onNavigatePrev: () -> Unit = {},
    onNavigateNext: () -> Unit = {},
    onToggleTranslate: () -> Unit = {},
    onToggleBookmark: () -> Unit = {},
    onToggleAutoScroll: () -> Unit = {},
    onToggleIncognito: () -> Unit = {},
    onPageDimensions: (Int, Int) -> Unit = { _, _ -> },
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    autoScrollActive: Boolean = false,
    autoScrollSpeed: Float = 1.0f,
    controlsVisible: Boolean = false,
    scrollSpeedMultiplier: Float = 1.0f,
    cropBorders: Boolean = false,
    volumeKeysNav: Boolean = true,
    flippedBubbles: Set<String> = emptySet(),
    // chapterId v callbacku - kazdy segment ma vlastni pageIndex/bubbleIndex
    // prostor, takze bez nej by tap na bublinu v odscrollanem segmentu psal do
    // aktualni kapitoly (audit RD-4/RD-10).
    onToggleBubbleFlip: (chapterId: String, pageIndex: Int, bubbleIndex: Int) -> Unit = { _, _, _ -> },
    onEditBubble: (chapterId: String, pageIndex: Int, originalText: String, currentText: String, offsetXDp: Float, offsetYDp: Float, centerX: Float, centerY: Float) -> Unit = { _, _, _, _, _, _, _, _ -> },
    /** Per-chapter stránky s NEÚSPĚŠNÝM překladem (viz ReaderViewModel.translateFailedPages) -
     *  klíčované chapterId stejně jako translatedPagesByChapter (lokální indexy per segment). */
    translateFailedPagesByChapter: Map<String, Set<Int>> = emptyMap(),
    translateNoTextPagesByChapter: Map<String, Set<Int>> = emptyMap(),
    /** (chapterId, lokální index) -> retry překladu stránky (ReaderViewModel.retranslatePage). */
    onRetranslatePage: (chapterId: String, pageIndex: Int) -> Unit = { _, _ -> },
    /** (chapterId, lokální index) -> obrázek se načetl nad failed stránkou - auto retry
     *  (viz ReaderViewModel.autoRetranslateOnImageReady). */
    onImageReadyRetryFailed: (chapterId: String, pageIndex: Int) -> Unit = { _, _ -> },
    /** Stránka definitivně selhala (retry vyčerpány) - cross-source donor splice
     *  (viz ReaderViewModel.onPagePermanentlyFailed). */
    onPagePermanentlyFailed: (chapterId: String, pageIndex: Int) -> Unit = { _, _ -> },
    // True po dobu, co ViewModel stahuje a připojuje další segment (viz
    // ReaderViewModel.appendNextWebtoonSegment) - bez indikace uživatel na konci
    // poslední stránky jen marně swipoval, než fetch doběhl (live audit: ~28 s
    // "mrtvého" scrollu na pomalém zdroji).
    isAppendingNextChapter: Boolean = false,
    /** Zpetna symetrie [isAppendingNextChapter] - indikace nad prvnim segmentem
     *  po dobu stahovani predchozi kapitoly (prepend). */
    isPrependingPrevChapter: Boolean = false,
    /** Průběžný report pozice pro edge scrubber: (flat index první viditelné položky,
     *  celkový počet položek seznamu). Volá se ze stejného snapshotFlow jako
     *  [onVisibleChapterChanged] - zdarma, žádný druhý sběr scrollu. */
    onScrollPositionChanged: (firstFlatIndex: Int, totalItems: Int) -> Unit = { _, _ -> },
    /** Požadavek na okamžitý skok na frakci (0f..1f) celého proudu - viz ReaderEdgeScrubber.
     *  Po obsloužení se zavolá [onScrubConsumed]. */
    scrubToFraction: Float? = null,
    onScrubConsumed: () -> Unit = {},
    /** Požadavek na skok na LOKALNI index stranky v ramci aktualne viditelne kapitoly
     *  (slider v dolnim panelu). Bez nej byl slider ve webtoon rezimu mrtvy - jumpToPage
     *  kanal konzumovaly jen paged ctecky. Po obslouzeni se zavola [onJumpConsumed]. */
    jumpToPage: Int? = null,
    onJumpConsumed: () -> Unit = {},
    // Viz RetryableAsyncImage.referer.
    referer: String? = null,
    /** Stavová karta chybějící logické kapitoly na konci proudu (JIYU-30) - nikdy silent-skip. */
    endGap: GapInterstitialState? = null,
    onSkipEndGap: () -> Unit = {},
    onStayAtEndGap: () -> Unit = {},
    /** True při úsporném režimu nebo zpoplatněné síti s Wi-Fi-only prefetchem (READER-07). */
    limitPrefetch: Boolean = false,
) {
    val appContext = LocalContext.current.applicationContext
    val currentLimitPrefetch by androidx.compose.runtime.rememberUpdatedState(limitPrefetch)
    // Vlastni prefetch strategie misto vychoziho (ta sklada jen ~1 polozku dopredu):
    // slozeni WebtoonPage spousti PageSlicer.plan() + Coil load, takze kdyz se sklada
    // az tesne pred viditelnym okrajem, stranka pri plynulem scrollu jeste neni hotova
    // a blikne indikator i kdyz jsou bajty davno v disk cache. V beznem rezimu sklada
    // 5 dopredu / 4 zpet; v omezenem rezimu (baterie/RAM nebo zpoplatnena sit s WiFi-only,
    // READER-07) dynamicky stahne okno na 1/1 bez resetu LazyListState.
    val listState = rememberLazyListState(
        prefetchStrategy = rememberWebtoonPrefetchStrategy {
            currentLimitPrefetch || com.haise.jiyu.util.DeviceResourcePolicy.isSavingResources(appContext)
        },
    )
    val scope = rememberCoroutineScope()

    // Pinch-to-zoom stav pro celý souvislý pás - na rozdíl od MangaReaderu (jedna
    // stránka na obrazovku) se tu nezoomuje jednotlivá stránka, ale celý viditelný
    // výřez LazyColumn (kolem jeho středu, viz graphicsLayer níž). Dokud je scale > 1,
    // LazyColumn si drží svou scroll pozici beze změny (userScrollEnabled = false) a
    // tažení prstem místo scrollování posouvá jen panOffset - přesně stejný vzor jako
    // v ReaderPager.kt, jen aplikovaný na celý scrollovací kontejner místo jedné stránky.
    var scale by rememberSaveable { mutableStateOf(1f) }
    var panOffset by rememberSaveable(stateSaver = OffsetSaver) { mutableStateOf(Offset.Zero) }

    /**
     * Posun obsahu při zoomu webtoon pásu. Horizontálně stačí čistý pan (pás je jen
     * širší než obrazovka), vertikálně se ale `panOffset.y` drží jen v mezích
     * zvětšeného viewportu a přesahy jdou do scrollu LazyColumn - bez toho by čistý
     * `graphicsLayer.translationY` posunul vykreslenou vrstvu mimo oblast, kterou
     * LazyColumn složil, a za jejím okrajem svítila černá (LazyColumn drží jen
     * stránky u viditelného okna, ne celou kapitolu jako bitmapu). Scroll jde přes
     * `scope.launch`, protože gesture callbacky (`awaitPointerEventScope`) suspend
     * volání mimo vlastní scope zakazují.
     */
    fun applyZoomPan(delta: Offset, viewport: IntSize) {
        val maxPanX = viewport.width * (scale - 1f) / 2f
        val maxPanY = viewport.height * (scale - 1f) / 2f
        var panY = panOffset.y + delta.y
        val overflow = when {
            panY > maxPanY -> panY - maxPanY
            panY < -maxPanY -> panY + maxPanY
            else -> 0f
        }
        if (overflow != 0f) {
            panY -= overflow
            scope.launch { listState.scroll { scrollBy(-overflow) } }
        }
        panOffset = Offset(
            x = (panOffset.x + delta.x).coerceIn(-maxPanX, maxPanX),
            y = panY,
        )
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // Uzsi typ nez Exception zamerne - viz stejne misto v ReaderPager.kt.
        try { focusRequester.requestFocus() } catch (_: IllegalStateException) { }
    }

    // Ploche mapovani (globalni index v LazyColumn) -> (chapterId, lokalni index v ramci
    // segmentu) - mezi kazdou dvojici segmentu je NAVIC jedna "hranice kapitoly" polozka
    // (viz stavba LazyColumn nize), ktera do zadneho segmentu nepatri (mapFlatIndex ji
    // preskoci - vraci null).
    // Zacatek offsetu: kdyz je aktivni isPrependingPrevChapter, na flat indexu 0 lezi
    // loading radek "prepending_prev_chapter" (viz stavba LazyColumn nize), ktery do
    // zadneho segmentu nepatri a VSECHNY stranky posouva o +1 - bez toho by mapFlatIndex
    // behem prependu hlasil lokalni indexy o jednu vedle (off-by-one zapisy do progress).
    val segmentRanges = remember(segments, isPrependingPrevChapter) {
        var offset = if (isPrependingPrevChapter) 1 else 0
        segments.mapIndexed { idx, seg ->
            val range = SegmentRange(seg.chapterId, offset, seg.pages.size)
            offset += seg.pages.size
            if (idx != segments.lastIndex) offset += 1
            range
        }
    }
    val lastPageFlatIndex = remember(segmentRanges) {
        segmentRanges.lastOrNull()?.let { it.startFlat + it.pageCount - 1 } ?: 0
    }
    fun mapFlatIndex(flatIdx: Int): Pair<String, Int>? {
        for (r in segmentRanges) {
            val local = flatIdx - r.startFlat
            if (local in 0 until r.pageCount) return r.chapterId to local
        }
        return null
    }

    // Zabráníme náhodnému otevření panelu při scrollování ve webtoon módu.
    // Po ukončení scrollu čekáme 150 ms, než přijmeme další tap jako záměrný.
    var wasRecentlyScrolling by remember { mutableStateOf(false) }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            wasRecentlyScrolling = true
        } else {
            delay(150L)
            wasRecentlyScrolling = false
        }
    }

    // Dokud probiha programove obnoveni pozice (scrollToItem nize), snapshotFlow pod tim
    // NESMI zapisovat do DB - jinak by se ulozena pozice cteni pri kazdem otevreni kapitoly
    // vynulovala, presne to hlasil uzivatel ("vzdy se otevre od zacatku").
    //
    // `isRestoringPosition` se musi nastavit na true PRI KAZDE ZMENE PRVNIHO segmentu (tedy
    // pri kazdem PLNEM prechodu na jinou "otevrenou" kapitolu), ne pri kazde zmene `segments` -
    // "Nekonecne cteni" prubezne PRIDAVA dalsi segmenty na konec BEZE ZMENY prvniho, a to
    // nesmi zpusobit skok zpatky na zacatek prvniho segmentu (proto klic jen na
    // `segments.firstOrNull()?.chapterId`, ne na cely seznam).
    //
    // VYJIMKA - prepend predchozi kapitoly (nekonecne cteni zpet): prvni segment se zmeni,
    // ale puvodni prvni v seznamu zustava. Pozici drzi LazyColumn sama pres klice polozek
    // a obnoveni z DB se NESMI spustit - skocilo by na `initialPage` uprostred cteni.
    // Poznani: predchozi prvni segment je v novem seznamu porad pritomen.
    // rememberSaveable: po config-change (rotace) se bez ulozeni vynulovaly a restore
    // se spustil znovu - se starym plochym pouzitim initialPage to hodilo do prvniho
    // segmentu a snapshotFlow pak pres switchActiveSegment prepsal progress JINE
    // kapitoly (audit). S ulozenym lastFirstSegmentId se restore na config-change
    // preskoci (LazyListState obnovi pozici sam) a ridi se jen skutecna zmena
    // otevrene kapitoly / process-death rebuild segmentu.
    var isRestoringPosition by rememberSaveable { mutableStateOf(true) }
    var lastFirstSegmentId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(segments.firstOrNull()?.chapterId) {
        val prepended = lastFirstSegmentId != null &&
            segments.any { it.chapterId == lastFirstSegmentId }
        if (!prepended) {
            isRestoringPosition = true
            // initialPage je LOKALNI index v kapitole initialChapterId - prevest na
            // plochy index pres jeji segment range (startFlat uz zahrnuje boundary
            // itemy i prepend loading radek). Kdyz jeji segment v seznamu neni,
            // fallback na prvni segment (jednosegmentove otevreni).
            val targetRange = segmentRanges.firstOrNull { it.chapterId == initialChapterId }
                ?: segmentRanges.firstOrNull()
            if (targetRange != null && targetRange.pageCount > 0) {
                val target = (targetRange.startFlat + initialPage)
                    .coerceIn(targetRange.startFlat, targetRange.startFlat + targetRange.pageCount - 1)
                // scrollToItem() hned po prvnim slozeni LazyColumn muze tise selhat a skoncit
                // na indexu 0 - stranky jsou obrazky s neznamou vyskou predem, takze prvni
                // layout pruchod jeste nemusi byt "usazeny" (overeno zive). Opakuje se tedy,
                // dokud se skutecne netrefi, nebo dokud to po par pokusech nevzda.
                for (attempt in 0 until 8) {
                    listState.scrollToItem(target, initialScrollOffset)
                    if (listState.firstVisibleItemIndex == target && listState.firstVisibleItemScrollOffset == initialScrollOffset) break
                    if (attempt < 7) delay(150L)
                }
            }
            isRestoringPosition = false
        } else {
            // Skip-vetev (prepend/config-change): LazyListState pozici drzi sam, ale
            // pokud se config-change stihl uprostred predchoziho restore, zustal by
            // ulozeny flag true navzdy a report pozice by nikdy neobnovil zapis.
            isRestoringPosition = false
        }
        lastFirstSegmentId = segments.firstOrNull()?.chapterId
    }

    LaunchedEffect(listState, segments) {
        snapshotFlow {
            listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
        }.collect { (idx, offset) ->
            // Report pro edge scrubber i behem obnovy pozice - linka se hned nastavi
            // na ulozenou pozici, ne az po prvnim uzivatelskem scrollu.
            onScrollPositionChanged(idx, listState.layoutInfo.totalItemsCount)
            if (isRestoringPosition) return@collect
            mapFlatIndex(idx)?.let { (chapterId, localIdx) ->
                onVisibleChapterChanged(chapterId, localIdx, offset)
            }
            // Nekonecne cteni - jakmile se priblizime ke konci POSLEDNIHO nacteneho segmentu,
            // ViewModel potichu stahne a prileji dalsi kapitolu (viz appendNextWebtoonSegment) -
            // pokud uz zadna neni/neni zapnute, je to no-op.
            // Práh držen znatelne pred koncem - fetch segmentu na pomalem zdroji trva
            // i desitky sekund, 3 stranky rezervy nestacily a scroll dorazil na konec
            // driv, nez novy obsah dorazil (live audit).
            if (idx >= lastPageFlatIndex - APPEND_PREFETCH_DISTANCE) onNeedMoreSegments()
            // Symetricky zpet - u ZACATKU prvniho segmentu se dolnatahne predchozi
            // kapitola (prepend). Ne behem obnovy pozice - index 0 pri prvnim
            // slozeni by jinak hned tahol predchozi kapitolu porad znovu.
            if (!isRestoringPosition && idx <= PREPEND_PREFETCH_DISTANCE) onNeedPrevSegments()
        }
    }

    // Po dobehnuti obnovy pozice muze prvni viditelna polozka byt porad uplne nahore
    // (otevreni na str. 0) - snapshotFlow vyse ale nereemituje, protoze se
    // (idx, offset) nezmenil; prepend trigger se proto zkontroluje jeste jednou zvlast.
    LaunchedEffect(isRestoringPosition) {
        if (!isRestoringPosition &&
            listState.firstVisibleItemIndex <= PREPEND_PREFETCH_DISTANCE
        ) {
            onNeedPrevSegments()
        }
    }

    // Okamzity skok na frakci celeho proudu (edge scrubber). scrollToItem je instant -
    // pri drag streamu (~60 pozadavku/s) kazda nova hodnota zrusi predchozi efekt
    // a list skace primo na prst; cokoli animovaneho by za prstem zustavalo pozadu.
    // Progress zapis bezi dal pres snapshotFlow vyse - stejne jako u normalniho scrollu.
    LaunchedEffect(scrubToFraction) {
        val fraction = scrubToFraction ?: return@LaunchedEffect
        // RD-23: scrub vydany behem 8-pokusoveho restore loopu vyse by dalsi iteraci
        // scrollToItem prepsal - pocka se na dokonceni obnovy pozice, pak se aplikuje.
        while (isRestoringPosition) delay(50L)
        val total = listState.layoutInfo.totalItemsCount
        if (total > 1) {
            listState.scrollToItem((fraction * (total - 1)).toInt().coerceIn(0, total - 1))
        }
        onScrubConsumed()
    }

    // Skok na PLOCHY index polozky v celem proudu (slider v dolnim panelu i horni
    // lista cisli flat - stejny prostor jako webtoonFlatIndex/webtoonItemCount).
    LaunchedEffect(jumpToPage) {
        val page = jumpToPage ?: return@LaunchedEffect
        // RD-23 - viz scrubToFraction vyse (skok behem obnovy pozice by se prepsal).
        while (isRestoringPosition) delay(50L)
        // PLOCHY index - stejny prostor jako webtoonItemCount/webtoonFlatIndex, ktere
        // hlasi slider, horni lista i edge scrubber (drive se hodnota chapala jako
        // LOKALNI index ve viditelnem segmentu: slider "5 / 237" pres cely proud, ale
        // skok se jen clampnul na konec prave viditelne kapitoly - audit #17).
        listState.scrollToItem(page.coerceIn(0, lastPageFlatIndex))
        onJumpConsumed()
    }

    val flingBehavior = ScrollableDefaults.flingBehavior()
    val speedFling = remember(scrollSpeedMultiplier, flingBehavior) {
        object : FlingBehavior {
            override suspend fun ScrollScope.performFling(initialVelocity: Float): Float =
                with(flingBehavior) { performFling(initialVelocity * scrollSpeedMultiplier) }
        }
    }

    val maxFlatIndex = remember(segments) {
        (segmentRanges.lastOrNull()?.let { it.startFlat + it.pageCount - 1 } ?: 0).coerceAtLeast(0)
    }

    // Zaklad pro +/-1 navigaci tap zonami/klavesami - `firstVisibleItemIndex` se
    // prepina az v pulce animace, takze rychle tapy pocitane z nej dopadly na
    // STEJNY cil a sezraly se. LazyColumn nema ekvivalent PagerState.targetPage,
    // takze si cil bezici animace drzime sami a dalsi tap z nej odstepuje.
    var webtoonNavTarget by remember { mutableStateOf<Int?>(null) }
    // Append segmentu zmeni `maxFlatIndex` na novou hodnotu - closury gesto-bloku by
    // jinak cetly stale a tap navigace by se po appendu clampovala na stary konec.
    val latestMaxFlatIndex by rememberUpdatedState(maxFlatIndex)
    // Cte se az v TiledWebtoonPage (snapshotFlow), aby zmena posunu nerecomposovala stranky.
    val zoomTransform: () -> Any = remember { { scale to panOffset } }
    fun webtoonNavStep(delta: Int) {
        val target = ((webtoonNavTarget ?: listState.firstVisibleItemIndex) + delta)
            .coerceIn(0, latestMaxFlatIndex)
        webtoonNavTarget = target
        scope.launch {
            try {
                listState.animateScrollToItem(target)
            } finally {
                // Nuluj jen kdyz mezitim neprisel novejsi cil (dalsi tap); preruseni
                // uzivatelovym swipen animaci zrusi a finally ji taky uklidi.
                if (webtoonNavTarget == target) webtoonNavTarget = null
            }
        }
    }

    // Placeholder vyska pro nenactene stranky (viz WebtoonPage): fixni 0.7 minej
    // realny pomer stranek (VIZBIG ~0.66, barevne/dvoustranky i 1.4), takze se celkova
    // vyska listu menila podkladama podkladama, jak se obrazky donacitaly - podklad
    // se ted odvozuje z medianu SKUTECNE namerenych pomeru v teto kapitole. Manga zdroje
    // maji pomer stranek dost konzistentni, takze median se ustali po par strankach.
    val pageAspectSamples = remember { mutableStateListOf<Float>() }
    val placeholderAspectRatio by remember {
        derivedStateOf { medianPlaceholderAspect(pageAspectSamples) }
    }

    val scrollDensity = LocalDensity.current
    LaunchedEffect(autoScrollActive, autoScrollSpeed, listState, scale, controlsVisible) {
        if (!autoScrollActive || scale > 1f || controlsVisible) return@LaunchedEffect
        var lastFrameNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastFrameNanos != 0L && !listState.isScrollInProgress && scale <= 1f && !controlsVisible) {
                    val dtSec = ((frameNanos - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.0, 0.05)
                    val pxPerSec = 140f * autoScrollSpeed.coerceIn(0.25f, 3.0f) * scrollDensity.density
                    listState.dispatchRawDelta((pxPerSec * dtSec).toFloat())
                }
                lastFrameNanos = frameNanos
            }
        }
    }

    LazyColumn(
        state = listState,
        flingBehavior = speedFling,
        // Dokud je zoomováno, tažení prstem ovládá jen panOffset (viz pointerInput
        // níž) - normální scroll by se s panováním jinak přetahoval o stejné gesto.
        userScrollEnabled = scale <= 1f,
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val action = resolveReaderKeyAction(
                    key = event.key,
                    isShiftPressed = event.isShiftPressed,
                    reverseLayout = false,
                    volumeKeysNav = volumeKeysNav,
                    isWebtoon = true,
                ) ?: return@onKeyEvent false
                when (action) {
                    ReaderKeyAction.SCROLL_UP, ReaderKeyAction.PREV_PAGE -> webtoonNavStep(-1)
                    ReaderKeyAction.SCROLL_DOWN, ReaderKeyAction.NEXT_PAGE -> webtoonNavStep(+1)
                    ReaderKeyAction.PREV_CHAPTER -> onNavigatePrev()
                    ReaderKeyAction.NEXT_CHAPTER -> onNavigateNext()
                    ReaderKeyAction.ZOOM_IN -> scale = (scale + 0.5f).coerceIn(1f, 5f)
                    ReaderKeyAction.ZOOM_OUT -> {
                        val ns = (scale - 0.5f).coerceIn(1f, 5f)
                        scale = ns
                        if (ns <= 1f) panOffset = Offset.Zero
                    }
                    ReaderKeyAction.ZOOM_RESET -> { scale = 1f; panOffset = Offset.Zero }
                    ReaderKeyAction.TOGGLE_BOOKMARK -> onToggleBookmark()
                    ReaderKeyAction.TOGGLE_TRANSLATE -> onToggleTranslate()
                    ReaderKeyAction.TOGGLE_AUTO_SCROLL -> onToggleAutoScroll()
                    ReaderKeyAction.TOGGLE_INCOGNITO -> onToggleIncognito()
                    ReaderKeyAction.TOGGLE_PANEL -> onShowPanel()
                }
                true
            }
            // Vlastni pinch-zoom detekce misto `detectTransformGestures` - ta v Compose
            // Foundation počítá pan/zoom už z JEDNOHO prstu (jednoprstový tah = pan se
            // zoom=1f) a jakmile překročí touch slop, VŽDY zkonzumuje position change,
            // takže by tím zkonzumovala i každé jednoprstové táhnutí určené pro scroll
            // LazyColumn (přesně stejný nález jako u MangaPageCurlReader.kt s curl
            // gestem). Tahle verze čeká, dokud nejsou dole aspoň 2 prsty, než začne
            // cokoliv číst nebo konzumovat - jednoprstové scrollování tak projde
            // nedotčené k LazyColumn.
            .pointerInput(Unit) {
                detectTwoFingerPinchZoom(
                    onGestureEnd = {
                        // Snap zbytkoveho zoomu pod ~10% na 1f - jinak by pinch mohl
                        // nechat treba scale = 1.003 (vizualne 1x) a `scale <= 1f`
                        // gaty (userScrollEnabled, zoomActive) by pak nastejno
                        // vyply scroll i tap handling bez indikace proc.
                        if (scale < 1.1f) { scale = 1f; panOffset = Offset.Zero }
                    },
                ) { zoomChange, panChange ->
                    val newScale = (scale * zoomChange).coerceIn(1f, 5f)
                    scale = newScale
                    if (newScale > 1f) applyZoomPan(panChange, size) else panOffset = Offset.Zero
                }
            }
            // Jednoprsty PAN pri zoomu - scroll LazyColumn je pri scale>1f vypnuty
            // (userScrollEnabled), takze jednoprsty tah je volny a muze rovnou
            // posouvat zvetseny obsah. Pri scale<=1f se vetev ani nemountuje.
            .then(
                if (scale > 1f) {
                    Modifier.pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            applyZoomPan(dragAmount, size)
                        }
                    }
                } else Modifier
            )
            .pointerInput(tapZonesEnabled, tapZoneGrid, longTapZoneGrid) {
                detectTapGestures(
                    onLongPress = { offset ->
                        val longAction = tapZoneAction(offset, size, true, longTapZoneGrid)
                        when (longAction) {
                            TapZoneAction.SHOW_PANEL -> onShowPanel()
                            TapZoneAction.PREV_PAGE -> webtoonNavStep(-1)
                            TapZoneAction.NEXT_PAGE -> webtoonNavStep(+1)
                            TapZoneAction.PREV_CHAPTER -> onNavigatePrev()
                            TapZoneAction.NEXT_CHAPTER -> onNavigateNext()
                            TapZoneAction.TOGGLE_TRANSLATE -> onToggleTranslate()
                            TapZoneAction.TOGGLE_BOOKMARK -> onToggleBookmark()
                            TapZoneAction.TOGGLE_AUTO_SCROLL -> onToggleAutoScroll()
                            TapZoneAction.NONE -> {}
                        }
                    },
                    onTap = { offset ->
                        val action = tapZoneAction(offset, size, tapZonesEnabled, tapZoneGrid)
                        // Potlačení náhodného otevření panelu při scrollu
                        if (action == TapZoneAction.SHOW_PANEL && wasRecentlyScrolling) return@detectTapGestures
                        when (action) {
                            TapZoneAction.SHOW_PANEL -> onShowPanel()
                            TapZoneAction.PREV_PAGE -> webtoonNavStep(-1)
                            TapZoneAction.NEXT_PAGE -> webtoonNavStep(+1)
                            TapZoneAction.PREV_CHAPTER -> onNavigatePrev()
                            TapZoneAction.NEXT_CHAPTER -> onNavigateNext()
                            TapZoneAction.TOGGLE_TRANSLATE -> onToggleTranslate()
                            TapZoneAction.TOGGLE_BOOKMARK -> onToggleBookmark()
                            TapZoneAction.TOGGLE_AUTO_SCROLL -> onToggleAutoScroll()
                            TapZoneAction.NONE -> {}
                        }
                    },
                )
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = panOffset.x
                translationY = panOffset.y
            },
    ) {
        // Indikace stahovani PREDCHOZI kapitoly uplne nahore - klicovana polozka,
        // takze LazyColumn pri jejim vlozeni/odstraneni drzi pozici zbytku pres
        // klice (zadny skok obsahu).
        if (isPrependingPrevChapter) {
            item(key = "prepending_prev_chapter") {
                PrevChapterLoadingRow()
            }
        }
        segments.forEachIndexed { segIdx, seg ->
            webtoonSegmentItems(
                segment = seg,
                listState = listState,
                zoomActive = scale > 1f,
                zoomTransform = zoomTransform,
                translateMode = translateMode,
                translatedPagesByChapter = translatedPagesByChapter,
                textScale = textScale,
                cropBorders = cropBorders,
                flippedBubbles = flippedBubbles,
                onToggleBubbleFlip = onToggleBubbleFlip,
                onEditBubble = onEditBubble,
                translateFailedPages = translateFailedPagesByChapter[seg.chapterId] ?: emptySet(),
                translateNoTextPages = translateNoTextPagesByChapter[seg.chapterId] ?: emptySet(),
                onRetranslatePage = { index -> onRetranslatePage(seg.chapterId, index) },
                onImageReadyRetryFailed = { index -> onImageReadyRetryFailed(seg.chapterId, index) },
                onPagePermanentlyFailed = { index -> onPagePermanentlyFailed(seg.chapterId, index) },
                // Per-segment referer - při cross-edition přechodu má navazující segment
                // jinou domovskou URL než právě aktivní kapitola (zabrání 403 při prefetchi).
                referer = seg.referer ?: referer,
                placeholderAspectRatio = placeholderAspectRatio,
                colorFilter = colorFilter,
                onPageDimensions = onPageDimensions,
                onPageAspectMeasured = { ratio ->
                    pageAspectSamples.add(ratio)
                    // Strop na pocet vzorku - u dlouhe kapitoly by seznam rostl bez
                    // meze; stare stranky (recompose po odscrollovani) navic hlasí
                    // pomer znovu, takze staci poslednich par desitek.
                    while (pageAspectSamples.size > MAX_ASPECT_SAMPLES) pageAspectSamples.removeAt(0)
                },
            )
            if (segIdx != segments.lastIndex) {
                val nextSeg = segments.getOrNull(segIdx + 1)
                val editionChanged = seg.editionId != null && nextSeg?.editionId != null &&
                    seg.editionId != nextSeg.editionId
                item(key = "boundary:${seg.chapterId}") {
                    ChapterBoundaryCard(
                        finishedChapterName = seg.chapterName,
                        nextChapterName = nextSeg?.chapterName,
                        nextEditionLabel = if (editionChanged) nextSeg?.editionTitle else null,
                        onNavigatePrev = onNavigatePrev,
                        onNavigateNext = onNavigateNext,
                    )
                }
            }
        }
        if (isAppendingNextChapter) {
            item(key = "appending_next_chapter") {
                NextChapterLoadingRow()
            }
        } else if (endGap != null) {
            item(key = "end_gap:${endGap.anchorChapterId}:${endGap.missingFrom}:${endGap.missingTo}") {
                UnavailableGapBoundaryCard(
                    gap = endGap,
                    onSkip = onSkipEndGap,
                    onStay = onStayAtEndGap,
                )
            }
        }
    }
}

private fun LazyListScope.webtoonSegmentItems(
    segment: WebtoonSegment,
    listState: androidx.compose.foundation.lazy.LazyListState,
    zoomActive: Boolean,
    zoomTransform: () -> Any,
    translateMode: Boolean,
    translatedPagesByChapter: Map<String, Map<Int, List<TranslatedBlock>>>,
    textScale: Float,
    cropBorders: Boolean,
    flippedBubbles: Set<String>,
    onToggleBubbleFlip: (chapterId: String, pageIndex: Int, bubbleIndex: Int) -> Unit,
    onEditBubble: (chapterId: String, pageIndex: Int, originalText: String, currentText: String, offsetXDp: Float, offsetYDp: Float, centerX: Float, centerY: Float) -> Unit,
    translateFailedPages: Set<Int>,
    translateNoTextPages: Set<Int> = emptySet(),
    onRetranslatePage: (pageIndex: Int) -> Unit,
    onImageReadyRetryFailed: (pageIndex: Int) -> Unit = {},
    onPagePermanentlyFailed: (pageIndex: Int) -> Unit,
    referer: String?,
    placeholderAspectRatio: Float,
    colorFilter: androidx.compose.ui.graphics.ColorFilter?,
    onPageDimensions: (Int, Int) -> Unit,
    onPageAspectMeasured: (Float) -> Unit,
) {
    val chapterTranslations = translatedPagesByChapter[segment.chapterId] ?: emptyMap()
    // Flip set je globalni s klicem "$chapterId:..." - pro tenhle segment se
    // projektuje na plochy "pageIndex:bubbleIndex" a callbacky se obali o
    // chapterId segmentu (audit RD-4/RD-10).
    val segmentFlipped = flippedKeysForChapter(flippedBubbles, segment.chapterId)
    itemsIndexed(segment.pages, key = { i, _ -> "${segment.chapterId}:$i" }) { index, pageUrl ->
        val itemKey = "${segment.chapterId}:$index"
        // READER-07: předkomponované položky mimo viewport mají isVisible=false, takže
        // neběží jejich nekonečné Lottie animace ani během retry prodlevy.
        val isVisible by remember(listState, itemKey) {
            derivedStateOf { listState.layoutInfo.visibleItemsInfo.any { it.key == itemKey } }
        }
        WebtoonPage(
            pageUrl = pageUrl,
            pageIndex = index,
            isVisible = isVisible,
            zoomActive = zoomActive,
            zoomTransform = zoomTransform,
            translateMode = translateMode,
            translatedBlocks = chapterTranslations[index] ?: emptyList(),
            textScale = textScale,
            cropBorders = cropBorders,
            flippedBubbles = segmentFlipped,
            onToggleBubbleFlip = { pi, bi -> onToggleBubbleFlip(segment.chapterId, pi, bi) },
            onEditBubble = { pi, ot, ct, x, y, cx, cy -> onEditBubble(segment.chapterId, pi, ot, ct, x, y, cx, cy) },
            translationFailed = index in translateFailedPages,
            translationNoText = index in translateNoTextPages,
            onRetranslate = { onRetranslatePage(index) },
            onImageReadyRetryFailed = { onImageReadyRetryFailed(index) },
            onPermanentFailure = { onPagePermanentlyFailed(index) },
            referer = referer,
            colorFilter = colorFilter,
            onPageDimensions = onPageDimensions,
            placeholderAspectRatio = placeholderAspectRatio,
            onPageAspectMeasured = onPageAspectMeasured,
        )
    }
}

/** Indikace "stahuju se stranky dalsi kapitoly" na konci seznamu - viz isAppendingNextChapter. */
@Composable
private fun NextChapterLoadingRow() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
            color = Color.White.copy(alpha = 0.7f),
        )
        Text(
            text = stringResource(R.string.webtoon_loading_next_chapter),
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 13.sp,
        )
    }
}

/** Zpetna symetrie [NextChapterLoadingRow] - nad prvnim segmentem pri prependu. */
@Composable
private fun PrevChapterLoadingRow() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 32.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
            color = Color.White.copy(alpha = 0.7f),
        )
        Text(
            text = stringResource(R.string.webtoon_loading_prev_chapter),
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 13.sp,
        )
    }
}

/**
 * "Nekonečné čtení" (viz [WebtoonReader]) - tenká karta mezi dvěma souvisle napojenými
 * kapitolami. Slouží jednak jako vizuální oddělovač (kde končí jedna a začíná druhá), jednak
 * jako ruční zkratka - tlačítka volají STEJNÉ [onNavigatePrev]/[onNavigateNext], co používá
 * zbytek čtečky (spodní lišta), takže odpovídají kapitole, která právě skončila (viz
 * ReaderViewModel.onWebtoonVisibleChapterChanged - "aktivní" kapitola se aktualizuje dřív, než
 * se sem uživatel doscrolluje).
 */
@Composable
private fun ChapterBoundaryCard(
    finishedChapterName: String,
    nextChapterName: String?,
    nextEditionLabel: String? = null,
    onNavigatePrev: () -> Unit,
    onNavigateNext: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 20.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF111B35).copy(alpha = 0.9f))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.webtoon_chapter_boundary_finished, finishedChapterName),
            color = Color.White.copy(alpha = 0.85f),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (nextChapterName != null) {
            Text(
                text = stringResource(R.string.webtoon_chapter_boundary_next, nextChapterName),
                color = Color.White.copy(alpha = 0.5f),
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (!nextEditionLabel.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .padding(top = 8.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF4A1580).copy(alpha = 0.85f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    text = stringResource(R.string.reader_cross_edition_continue, nextEditionLabel),
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(onClick = onNavigatePrev, modifier = Modifier.weight(1f)) {
                Icon(TablerIcons.ArrowLeft, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
                Text(stringResource(R.string.reader_prev_chapter_desc), fontSize = 12.sp)
            }
            OutlinedButton(onClick = onNavigateNext, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.reader_next_chapter_desc), fontSize = 12.sp)
                Icon(TablerIcons.ArrowRight, contentDescription = null, modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

/**
 * Stavový interstitial na konci webtoon proudu při chybějící logické kapitole (JIYU-30).
 * Čtečka nikdy tiše nepřeskočí na další kapitolu - jasně hlásí nedostupnost (včetně
 * offline důvodu) a dává uživateli explicitní volbu přeskočit nebo zůstat.
 */
@Composable
private fun UnavailableGapBoundaryCard(
    gap: GapInterstitialState,
    onSkip: () -> Unit,
    onStay: () -> Unit,
) {
    val headline = if (gap.isRange) {
        stringResource(R.string.reader_gap_missing_range, gap.missingFrom, gap.missingTo)
    } else {
        stringResource(R.string.reader_gap_missing_single, gap.missingFrom)
    }
    val description = when {
        gap.unavailableOffline && !gap.offlineEditionLabel.isNullOrBlank() ->
            stringResource(R.string.reader_gap_offline_edition, gap.offlineEditionLabel)
        gap.isRange ->
            stringResource(R.string.reader_gap_unavailable_range_desc)
        else ->
            stringResource(R.string.reader_gap_unavailable_desc)
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 20.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF111B35).copy(alpha = 0.95f))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                TablerIcons.AlertCircle,
                contentDescription = null,
                tint = Color(0xFFFFCA28),
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = headline,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = description,
            color = Color.White.copy(alpha = 0.7f),
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (!gap.skipEditionLabel.isNullOrBlank() && gap.skipTargetName != null) {
            Text(
                text = stringResource(R.string.reader_gap_skip_other_edition_hint, gap.skipEditionLabel),
                color = Color(0xFFB39DDB),
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (gap.stayAcknowledged) {
            if (gap.skipTargetChapterId != null && !gap.skipTargetName.isNullOrBlank()) {
                TextButton(onClick = onSkip, modifier = Modifier.padding(top = 6.dp)) {
                    Text(
                        text = stringResource(R.string.reader_gap_skip_to, gap.skipTargetName),
                        fontSize = 12.sp,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(onClick = onStay, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.reader_gap_stay), fontSize = 12.sp)
                }
                if (gap.skipTargetChapterId != null && !gap.skipTargetName.isNullOrBlank()) {
                    Button(onClick = onSkip, modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.reader_gap_skip_to, gap.skipTargetName),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WebtoonPage(
    pageUrl: String,
    pageIndex: Int,
    isVisible: Boolean = true,
    zoomActive: Boolean,
    zoomTransform: () -> Any,
    translateMode: Boolean,
    translatedBlocks: List<TranslatedBlock>,
    textScale: Float,
    cropBorders: Boolean = false,
    flippedBubbles: Set<String> = emptySet(),
    onToggleBubbleFlip: (pageIndex: Int, bubbleIndex: Int) -> Unit = { _, _ -> },
    onEditBubble: (pageIndex: Int, originalText: String, currentText: String, offsetXDp: Float, offsetYDp: Float, centerX: Float, centerY: Float) -> Unit = { _, _, _, _, _, _, _ -> },
    /** true = překlad stránky SELHAL (OCR error / provider nedal výsledek) - retry chip
     *  (viz ReaderViewModel.translateFailedPages); bez něj byla chyba k nerozeznání od
     *  legitimní "stránky bez textu" (hlášená str. 13 Vagabond ch7). */
    translationFailed: Boolean = false,
    /** true = OCR na stránce nenašlo žádný text (flaky false negative možný) - info chip. */
    translationNoText: Boolean = false,
    onRetranslate: () -> Unit = {},
    /** Obrázek řezu se právě načetl a stránka je translationFailed - auto retry překladu
     *  (session-once guard ve ViewModelu, viz dead-page validace C1b). */
    onImageReadyRetryFailed: () -> Unit = {},
    /** Stránka definitivně selhala (image retry vyčerpány / plan timeout / mrtvý řez) -
     *  volající zkusí donor splice z jiného zdroje. */
    onPermanentFailure: () -> Unit = {},
    referer: String? = null,
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    onPageDimensions: (Int, Int) -> Unit = { _, _ -> },
    placeholderAspectRatio: Float = WEBTOON_PLACEHOLDER_ASPECT_RATIO,
    onPageAspectMeasured: (Float) -> Unit = {},
) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    // `size` z onSizeChanged se nastaví, jakmile Compose obrázek ZALOŽÍ (i během
    // Loading/Error stavu Coilu) - samo o sobě tedy neříká nic o tom, jestli je stránka
    // vůbec vidět. imageLoaded sleduje AsyncImagePainter.State.Success (viz ReaderImage.kt),
    // bez něj bublina plavala nad bílým/rozbitým místem, když se stránka nestihla/nešla
    // načíst (viz shouldShowTranslationOverlay).
    var imageLoaded by remember(pageUrl) { mutableStateOf(false) }
    val density = LocalDensity.current
    val context = LocalContext.current

    // Extrémně vysoké stránky (> 8192 px): jediná bitmapa by byla ~96 MB a nad GPU
    // texture limit se ani nevykreslí - PageSlicer je rozdělí na řezy dekódované
    // po regionech v nativní kvalitě (viz PageSlicePlan.Tiled). Normální stránky
    // dostanou Single a jedou původní cestou beze změny.
    val pageSlicer = remember {
        EntryPointAccessors.fromApplication(
            context.applicationContext, PageSliceEntryPoint::class.java,
        ).pageSlicer()
    }
    var planRetryTrigger by remember(pageUrl) { mutableStateOf(0) }
    // Watchdog: plan() čeká na download/bounds decod a OkHttp call-timeout je 120 s,
    // takže na mrtvém spojení (nebo zaseklém decoderu) by tu stránka visela na
    // spinneru donekonečna bez únikové cesty. Po [PLAN_TIMEOUT_MS] se místo
    // spinneru ukáže error s tlačítkem "Zkusit znovu", které plán spustí znovu
    // (planCache/stripe mutex mezitím typicky dojede). Fallback na Single tu
    // naschvál NENÍ - u >8192px stránky by plný decode spadl na GPU texture
    // limit / OOM, přesně před čím řezy chrání.
    var planTimedOut by remember(pageUrl) { mutableStateOf(false) }
    val slicePlan by androidx.compose.runtime.produceState<PageSlicePlan?>(
        initialValue = null, pageUrl, cropBorders, referer, planRetryTrigger,
    ) {
        value = null
        planTimedOut = false
        val result = withTimeoutOrNull(PLAN_TIMEOUT_MS) { pageSlicer.plan(pageUrl, referer, cropBorders) }
        if (result == null) planTimedOut = true else value = result
    }
    val tiledPlan = slicePlan as? PageSlicePlan.Tiled

    // Plan timeout = stránka se nedaří ani naplánovat (mrtvé spojení / mrtvá stránka) -
    // nahlásit nahoru pro donor splice. Donor lookup běží na pozadí (≤20 s) a případný
    // splice změní pageUrl -> produceState se restartuje na donor URL. Ruční retry
    // chip mezitím zůstává dostupný, takže se nic neztratí.
    LaunchedEffect(planTimedOut) {
        if (planTimedOut) onPermanentFailure()
    }

    // U řezané stránky známe přesný poměr stran hned z plánu - žádný placeholder skok
    // a overlay má souřadný rámec dřív, než dojedou pixely řezů. imageLoaded nastaví až první
    // vykreslený řez - samotný plán ještě nic neukazuje a překlad by plaval nad prázdnem.
    LaunchedEffect(tiledPlan) {
        if (tiledPlan != null) onPageAspectMeasured(tiledPlan.aspect)
    }

    // Namereny sirka/vyska pomer realne stranky slouzi jako odhad vysky placeholdru
    // u dosud nenactenych stranek (viz placeholderAspectRatio vyse) - cim vernejsi
    // placeholder, tim mensi posuv obsahu, kdyz se stranka doloaduje.
    // Dead-page auto-retry - stejný mechanismus jako pager (viz MangaGroupContent):
    // selhání stránky při hromadném překladu bývá jen dočasně mrtvá bitmapa; jakmile se řez
    // zobrazí, zkusí se překlad sám (VM guard = max 1 auto pokus za session).
    LaunchedEffect(imageLoaded, translationFailed) {
        if (imageLoaded && translationFailed) onImageReadyRetryFailed()
    }
    LaunchedEffect(imageLoaded, size) {
        if (imageLoaded && size.width > 0 && size.height > 0) {
            onPageAspectMeasured(size.width.toFloat() / size.height.toFloat())
        }
    }

    // Přesný poměr stran z hlavičky souboru - PageSlicer decoduje bounds i pro
    // neřezané stránky, takže placeholder drží PŘESNOU výšku ještě před dojezdem
    // pixelů. Bez toho se stránka po doměření "srazila" na jinou výšku a kotva
    // LazyColumn posunula čtenáře (hlášené "scroll nahoru táhne o kousek dolů").
    // Single.aspect je poměr CEHÉHO obrázku - při zapnutém ořezu okrajů (cropBorders)
    // se zobrazí až oříznutá verze s jiným poměrem, takže tam zůstává medián
    // (u Tiled je aspect už content-rect po ořezu, tam sedí i s cropem).
    val planAspect = when (val p = slicePlan) {
        is PageSlicePlan.Tiled -> p.aspect
        is PageSlicePlan.Single -> if (cropBorders) null else p.aspect
        null -> null
    }

    // Dokud stránka nemá skutečný obrázek (a tedy ani vlastní výšku), Coilův placeholder
    // nemá žádný intrinsic rozměr a Box by se v LazyColumn (viz [WebtoonSegmentPages])
    // změřil na výšku 0 - takže nenačtená stránka nezabírala žádné místo, "zmizela" ze
    // scrollu (list rovnou skočil na další, už načtenou stránku) a loading indikátor
    // uvnitř RetryableAsyncImage neměl kam se vykreslit (nahlášeno: "jsem na page 1 a
    // najednou na page 8, page 2-7 chybí a není tam loading"). Vyhrazený poměr stran po
    // dobu načítání drží rozumnou výšku, než se nahradí SKUTEČNOU výškou obrázku.
    // fillMaxWidth (výška podle obsahu) jen když je obrázek OPRAVDU naměřený -
    // Coilův Success s painterem bez intrinsic rozměru by se jinak změřil na
    // nulovou výšku a celá stránka se zhroutila na 0px = neviditelná položka
    // bez jakéhokoli stavu (hlášeno: "page se nenačte a není tam ani loading").
    val pageModifier = if (imageLoaded && size.height > 0) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.fillMaxWidth().aspectRatio(planAspect ?: placeholderAspectRatio)
    }

    Box(modifier = pageModifier) {
        // slicePlan == null = plán se ještě počítá (decoduje jen hlavičku/bounds). Zatím
        // nesmíme spustit RetryableAsyncImage - pro vysokou stránku by Coil začal dekódovat
        // celou ~96 MB bitmapu dřív, než plán vrátí Tiled. Placeholder drží místo.
        if (tiledPlan != null) {
            TiledWebtoonPage(
                plan = tiledPlan,
                pageUrl = pageUrl,
                referer = referer,
                cropBorders = cropBorders,
                colorFilter = colorFilter,
                zoomActive = zoomActive,
                zoomTransform = zoomTransform,
                onSizeChanged = { size = it },
                onSliceShown = { imageLoaded = true },
                onPermanentFailure = onPermanentFailure,
            )
        } else if (slicePlan is PageSlicePlan.Single) {
            RetryableAsyncImage(
                url = pageUrl,
                contentDescription = stringResource(R.string.reader_page_content_desc, pageIndex + 1),
                contentScale = ContentScale.FillWidth,
                cropBorders = cropBorders,
                colorFilter = colorFilter,
                // fillMaxSize (ne jen fillMaxWidth) POUZE dokud platí vyhrazený poměr stran výš -
                // jinak by loading indikátor (matchParentSize v RetryableAsyncImage) zdědil
                // stejnou nulovou výšku, kterou má tenhle box vyřešit. Po načtení box zase
                // jen obaluje skutečný obrázek (fillMaxWidth, výška podle obsahu).
                modifier = if (imageLoaded) Modifier.fillMaxWidth() else Modifier.fillMaxSize(),
                imageModifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { size = it },
                onImageSize = { onPageDimensions(it.width.toInt(), it.height.toInt()) },
                onLoadedChange = { imageLoaded = it },
                // Crossfade fade-uje i disk-cache hity - u predstazenych stranek scrollu
                // "dolehal" obrazek ~300ms po zobrazeni boxu (viz ReaderPager).
                disableCrossfade = true,
                referer = referer,
                onPermanentFailure = onPermanentFailure,
                animateLoading = isVisible,
            )
        } else if (planTimedOut) {
            // Watchdog z produceState výše - plan() nedodal výsledek do
            // [PLAN_TIMEOUT_MS]. Retry spustí produceState znovu přes nový
            // planRetryTrigger (starý běžící plán mezitím může naplnit
            // planCache, takže druhý pokus typicky skončí hned).
            Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        TablerIcons.AlertCircle, contentDescription = null,
                        tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(32.dp),
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        stringResource(R.string.reader_page_load_failed),
                        color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp,
                    )
                    Spacer(Modifier.size(8.dp))
                    OutlinedButton(onClick = { planRetryTrigger++ }) {
                        Text(stringResource(R.string.common_retry))
                    }
                }
            }
        } else {
            // slicePlan == null = plán se ještě počítá (bounds/probe, případně download
            // zdroje pro řezy - trvá to i sekundy na pomalém CDN). Bez indikace tu visela
            // jen černá díra - před řezáním stránek tu běžel Lottie spinner od složení
            // (hlášeno: "část se nenačte, kolečko zmizí, musím čekat než se objeví").
            Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                ReaderPageLoadingIndicator(isPlaying = isVisible)
            }
        }
        // ContentScale.FillWidth nemá letterbox - vykreslený obrázek VŽDY přesně
        // odpovídá naměřenému `size` (žádné mezery po stranách/nahoře/dole na rozdíl
        // od MangaReaderu, kde se imageRect počítá přes imageDisplayRect), takže stačí
        // holý obdélník (0,0)..(šířka,výška) a stejný sdílený BubbleOverlayLayer jako
        // v MangaReaderu (ReaderPager.kt) - viz TranslationLayer.kt. Pro řezanou stránku
        // je `size` rozměr celého sloupce řezů = rozměr původní stránky.
        if (translateMode && size != IntSize.Zero &&
            shouldShowTranslationOverlay(hasBlocks = translatedBlocks.isNotEmpty(), imageLoaded = imageLoaded)
        ) {
            val imageRect = remember(size) {
                with(density) { Rect(0f, 0f, size.width.toDp().value, size.height.toDp().value) }
            }
            BubbleOverlayLayer(
                blocks = translatedBlocks,
                imageRect = imageRect,
                textScale = textScale,
                pageIndex = pageIndex,
                pageUrl = pageUrl,
                cropBorders = cropBorders,
                flippedBubbles = flippedBubbles,
                onToggleFlip = onToggleBubbleFlip,
                onEditBubble = onEditBubble,
            )
        }
        // Nad mrtvým/nesnaženým řezem chip neukazovat - retry překladu bez bitmapy je
        // marný a správný signál je image error UI (validace C1b dead pages).
        if (translateMode && imageLoaded && translationFailed) {
            TranslationFailedChip(
                onRetry = onRetranslate,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            )
        }
        if (translateMode && imageLoaded && translationNoText && !translationFailed) {
            TranslationNoTextChip(
                onRetry = onRetranslate,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            )
        }
    }
}

/**
 * Řezaná stránka s RUČNÍ virtualizací: vnořený `Column` v položce `LazyColumn` složí
 * všechny řezy najednou (samotný LazyColumn virtualizuje jen stránky, ne řezy), takže
 * bez viditelnostního gate by v paměti zůstala celá stránka - a ~96 MB bitmapa, před
 * kterou řezy chrání, by se vlastně dekódovala po kusech, ale najednou. Proto se z
 * pozice v okně spočítá rozsah viditelných řezů (+1 nahoru, +2 dolů - směrem čtení) a řezy mimo
 * něj jsou jen `Spacer` se správným poměrem stran - žádný decode, žádná bitmapa, jen
 * správná výška. Bitmapy odscrollovaných řezů uvolní Compose+GC hned, případně je krátce
 * podrží Coil memory cache (LRU).
 */
@Composable
private fun TiledWebtoonPage(
    plan: PageSlicePlan.Tiled,
    pageUrl: String,
    referer: String?,
    cropBorders: Boolean,
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    zoomActive: Boolean,
    zoomTransform: () -> Any,
    onSizeChanged: (IntSize) -> Unit,
    onSliceShown: () -> Unit,
    /** Trvale mrtvý řez = celá stránka je u zdroje poškozená - nahoru pro donor splice
     *  (granularita doplnění je stránka, ne řez - splice změní pageUrl a plán se přepočte). */
    onPermanentFailure: () -> Unit = {},
) {
    val view = androidx.compose.ui.platform.LocalView.current
    var visibleSlices by remember(plan) { mutableStateOf(0..0) }
    var lastCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    fun updateVisibleSlices(coords: LayoutCoordinates) {
        val bounds = coords.boundsInWindow()
        val range = visibleSliceRange(bounds.top, bounds.height, view.height.toFloat(), plan.slices.size)
        if (range != visibleSlices) visibleSlices = range
    }

    // Pinch-zoom posouvá stránku přes graphicsLayer předka - onGloballyPositioned na
    // transformace předků na starších Compose verzích nemusí dobíhat, takže se rozsah
    // přepočítá po každé změně přiblížení/posunu. Ne každý frame: zoom zůstává zapnutý i po
    // zvednutí prstů a smyčka by na stojící obrazovce držela CPU vzhůru za každou složenou
    // stránku (audit READER-01).
    LaunchedEffect(zoomActive, plan) {
        if (!zoomActive) return@LaunchedEffect
        snapshotFlow(zoomTransform).collect {
            // Callback framu běží PŘED jeho vykreslením - nová transformace platí až od dalšího.
            repeat(2) { withFrameNanos { } }
            lastCoords?.takeIf { it.isAttached }?.let(::updateVisibleSlices)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .onSizeChanged(onSizeChanged)
            // boundsInWindow → rozsah řezů ve viewportu. onGloballyPositioned se volá při
            // každém posunu, ale state se mění jen při překročení hranice řezu, takže
            // scroll nerecomposeuje každý frame.
            .onGloballyPositioned { coords ->
                lastCoords = coords
                updateVisibleSlices(coords)
            },
    ) {
        plan.slices.forEachIndexed { sliceIndex, rect ->
            val sliceAspect = rect.width().toFloat() / rect.height().toFloat()
            if (sliceIndex in visibleSlices) {
                WebtoonPageSlice(
                    pageUrl = pageUrl,
                    sliceIndex = sliceIndex,
                    sliceAspect = sliceAspect,
                    referer = referer,
                    cropBorders = cropBorders,
                    colorFilter = colorFilter,
                    onShown = onSliceShown,
                    onPermanentFailure = onPermanentFailure,
                )
            } else {
                // Mimo viewport: jen vyhrazené místo se správným poměrem - žádná bitmapa.
                androidx.compose.foundation.layout.Spacer(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(sliceAspect),
                )
            }
        }
    }
}

/**
 * Jeden řez extrémně vysoké stránky (viz [PageSlicePlan.Tiled]). Dekóduje se přes
 * [com.haise.jiyu.source.PageSliceFetcher] v nativní kvalitě; řez se sama drží
 * správnou výšku přes `aspectRatio`, takže se řezy skládají bez švů i před příchodem
 * pixelů. Chyba ukáže hubený řádek s "Zkusit znovu" jen pro tenhle řez.
 */
@Composable
private fun WebtoonPageSlice(
    pageUrl: String,
    sliceIndex: Int,
    sliceAspect: Float,
    referer: String?,
    cropBorders: Boolean,
    colorFilter: androidx.compose.ui.graphics.ColorFilter? = null,
    onShown: () -> Unit,
    onPermanentFailure: () -> Unit = {},
) {
    val context = LocalContext.current
    var retryTrigger by remember(sliceIndex) { mutableStateOf(0) }
    var isError by remember(sliceIndex) { mutableStateOf(false) }
    var errorCause by remember(sliceIndex) { mutableStateOf<Throwable?>(null) }
    var autoRetries by remember(sliceIndex) { mutableStateOf(0) }
    // decodeRegion hlubokého řezu v progresivním JPEG dekóduje všechna data nad sebou,
    // takže trvá i sekundy - bez indikace byl řez jen černá díra (hlášeno jako "část
    // stránky se nenačte, kolečko zmizí"). Lottie z RetryableAsyncImage tu nechceme
    // (animace v každém z ~15 řezů by žrala CPU), stačí tenký progress prstenec.
    var isLoading by remember(sliceIndex) { mutableStateOf(true) }
    // Stejná politika jako RetryableAsyncImage: tiché opakování s prodlevou podle typu
    // chyby (429 čeká na Retry-After, viz pageAutoRetryDelayMs), teprve pak tlačítko.
    LaunchedEffect(isError) {
        if (isError && autoRetries < pageAutoRetryCount(errorCause)) {
            delay(pageAutoRetryDelayMs(errorCause))
            autoRetries++
            isError = false
            retryTrigger++
        }
    }
    // Watchdog jako v RetryableAsyncImage - zaseknutý fetch řezu (mrtvé spojení /
    // fronta hostitele) by jinak visel jako trvalá černá díra uprostřed řezané
    // stránky do limitu OkHttp klienta.
    LaunchedEffect(isLoading, retryTrigger) {
        if (!isLoading) return@LaunchedEffect
        delay(PAGE_LOAD_WATCHDOG_MS)
        if (isLoading) {
            errorCause = PageLoadTimeoutException()
            isError = true
        }
    }
    // Trvale mrtvý řez hlásit nahoru - stránka se může doplnit z donor zdroje
    // (viz WebtoonPage.onPermanentFailure). Ruční "Zkusit znovu" může event vyvolat
    // znovu po dalším cyklu - donor URL se mezitím mohla objevit.
    val slicePermanentlyFailed = isError && autoRetries >= pageAutoRetryCount(errorCause)
    LaunchedEffect(slicePermanentlyFailed) {
        if (slicePermanentlyFailed) onPermanentFailure()
    }
    val request = remember(pageUrl, sliceIndex, referer, cropBorders, retryTrigger) {
        ImageRequest.Builder(context)
            .data(PageSliceRequest(pageUrl, sliceIndex, referer, cropBorders))
            .memoryCacheKey("pageSlice:$pageUrl:$sliceIndex:$cropBorders")
            .build()
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(sliceAspect),
    ) {
        AsyncImage(
            model = request,
            // Stejny duvod jako v RetryableAsyncImage - display loader s vlastnim
            // dispatcherem, aby rez necekal za prefetch frontou hostitele.
            imageLoader = com.haise.jiyu.util.PageDisplayImageLoader.get(context),
            contentDescription = null,
            contentScale = ContentScale.FillWidth,
            colorFilter = colorFilter,
            modifier = Modifier.fillMaxSize(),
            onState = { state ->
                isError = state is AsyncImagePainter.State.Error
                if (state is AsyncImagePainter.State.Error) errorCause = state.result.throwable
                isLoading = state is AsyncImagePainter.State.Loading || state is AsyncImagePainter.State.Empty
                if (state is AsyncImagePainter.State.Success) onShown()
            },
        )
        // Během čekání na auto-retry držet indikátor - jinak je řez černá díra.
        if ((isLoading && !isError) || (isError && autoRetries < pageAutoRetryCount(errorCause))) {
            Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = Color.White.copy(alpha = 0.5f),
                )
            }
        }
        if (isError && autoRetries >= pageAutoRetryCount(errorCause)) {
            Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
                // retryTrigger++ je povinný - bez něj se jen zhasne error stav, ale
                // request se NIKDY nezopakuje (request je remember na starý trigger)
                // a řez zůstane trvale prázdný bez indikátoru i bez tlačítka -
                // jediná záchrana byl restart kapitoly/aplikace (nahlášeno).
                OutlinedButton(onClick = { isError = false; autoRetries = 0; retryTrigger++ }) {
                    Icon(TablerIcons.AlertCircle, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
                    Text(stringResource(R.string.common_retry), fontSize = 12.sp)
                }
            }
        }
    }
}

/** Šířka/výška typické manga/manhwa stránky na výšku - jen provizorní odhad, než dorazí skutečný obrázek (viz [WebtoonPage]). */
private const val WEBTOON_PLACEHOLDER_ASPECT_RATIO = 0.7f

/**
 * Kolik maximálně smí čekat [WebtoonPage] na [com.haise.jiyu.util.PageSlicer.plan]
 * - plan na cache-miss čeká na download zdroje (OkHttp call-timeout 120 s), takže
 * na zdravém spojení je plán hotový řádově rychleji, ale na mrtvém/stuck může
 * viset až do limitu klienta. Po timeoutu stránka ukáže error + "Zkusit znovu"
 * místo nekonečného spinneru bez únikové cesty.
 */
private const val PLAN_TIMEOUT_MS = 60_000L

/**
 * Bezpecne meze pro odhad pomeru stranek z namerenych vzorku - stranka uzsi nez 0.5
 * je u mangy temer nemozna a nad 1.6 jde o zridkavy spread/ilustraci; bez oříznutí
 * by jedna siřená barevná stránka vychýlila placeholder vsem ostatním.
 */
private const val PLACEHOLDER_ASPECT_MIN = 0.5f
private const val PLACEHOLDER_ASPECT_MAX = 1.6f

/** Kolik stranek pred koncem posledniho segmentu se spusti dotaz na dalsi kapitolu - viz snapshotFlow ve [WebtoonReader]. */
private const val APPEND_PREFETCH_DISTANCE = 6

/**
 * Kolik položek od ZAČÁTKU proudu spustí prepend předchozí kapitoly (nekonečné čtení
 * zpět). Menší než dopředná rezerva - při scrollování nahoru se LazyColumn posune
 * po ~stránce naráz, takže několik položek rezervy na fetch stačí.
 */
private const val PREPEND_PREFETCH_DISTANCE = 3

/** Horni mez poctu vzorku pomeru stranek pro median placeholderu - viz pageAspectSamples ve [WebtoonReader]. */
private const val MAX_ASPECT_SAMPLES = 40

/**
 * Rozsah indexů řezů k dekódování: řezy protínající viewport + 1 rezerva nahoru a
 * +2 DOLŮ (viz [TiledWebtoonPage]). Asymetrie je schválná: čte se dolů a decodeRegion
 * hlubokého řezu v progresivním JPEG dekóduje všechna data nad sebou - s rezervou jen
 * +1 čtenář do černého řezu doscrolluje dřív, než decode doběhne (hlášeno: "část se
 * nenačte a musím čekat"). Každý řez navíc ~6 MB bitmapy (800x2048) - levné.
 * `pageTopInWindow` = y-souřadnice horního okraje stránky v okně
 * (záporná = stránka přečuhuje nad obrazovku). Stránka celá mimo viewport vrátí prázdný
 * rozsah - neviditelné řezy zůstávají jen vyhrazené místo (Spacer), žádný decode.
 * Internal pro JVM testy - čistá matematika bez Compose.
 */
internal fun visibleSliceRange(
    pageTopInWindow: Float,
    pageHeightPx: Float,
    viewportHeightPx: Float,
    sliceCount: Int,
): IntRange {
    if (pageHeightPx <= 0f || sliceCount <= 0) return IntRange.EMPTY
    val first = ((-pageTopInWindow / pageHeightPx) * sliceCount).toInt()
    val last = (((viewportHeightPx - pageTopInWindow) / pageHeightPx) * sliceCount).toInt()
    return (first - 1).coerceAtLeast(0)..(last + 2).coerceAtMost(sliceCount - 1)
}

/**
 * Odhad pomeru sirka/vyska pro placeholder nenactene stranky - median namerenych
 * vzorku (outlier dvoustrana/kratka ilustrace ho nevyhodi), orezany na sane meze,
 * fallback na fixni odhad dokud nic nenamereno. Viditelne v testech (internal).
 */
internal fun medianPlaceholderAspect(samples: List<Float>): Float {
    if (samples.isEmpty()) return WEBTOON_PLACEHOLDER_ASPECT_RATIO
    return samples.sorted()[samples.size / 2]
        .coerceIn(PLACEHOLDER_ASPECT_MIN, PLACEHOLDER_ASPECT_MAX)
}

// ── Look-ahead prefetch strategie LazyColumn ─────────────────────────────────

/** Kolik položek LazyColumn se komponuje dopředu za poslední viditelnou v běžném režimu. */
private const val WEBTOON_PREFETCH_AHEAD = 5

/** Kolik položek se drží složených ZA první viditelnou v běžném režimu. */
private const val WEBTOON_PREFETCH_BEHIND = 4

/** Konzervativní okno pro úsporný režim / mobilní data (READER-07). */
private const val WEBTOON_PREFETCH_LIMITED_AHEAD = 1
private const val WEBTOON_PREFETCH_LIMITED_BEHIND = 1

internal data class WebtoonPrefetchWindow(val ahead: Int, val behind: Int)

internal fun webtoonPrefetchWindow(limitPrefetch: Boolean): WebtoonPrefetchWindow =
    if (limitPrefetch) WebtoonPrefetchWindow(WEBTOON_PREFETCH_LIMITED_AHEAD, WEBTOON_PREFETCH_LIMITED_BEHIND)
    else WebtoonPrefetchWindow(WEBTOON_PREFETCH_AHEAD, WEBTOON_PREFETCH_BEHIND)

internal fun computeWebtoonPrefetchIndices(
    firstVisible: Int,
    lastVisible: Int,
    totalItems: Int,
    limitPrefetch: Boolean,
): List<Int> {
    if (totalItems <= 0 || firstVisible < 0 || lastVisible < firstVisible) return emptyList()
    val window = webtoonPrefetchWindow(limitPrefetch)
    val result = ArrayList<Int>(window.ahead + window.behind)
    val upper = minOf(lastVisible + window.ahead, totalItems - 1)
    for (i in (lastVisible + 1)..upper) result.add(i)
    val lower = maxOf(firstVisible - window.behind, 0)
    for (i in (firstVisible - 1) downTo lower) result.add(i)
    return result
}

/**
 * Prefetch strategie pro webtoon LazyColumn: v běžném režimu skládá 5 položek dopředu
 * a 4 zpět, v omezeném režimu (úsporný režim / zpoplatněná síť s Wi-Fi-only, READER-07)
 * zúží okno dynamicky na 1 dopředu / 1 zpět bez znovuvytváření `LazyListState`.
 */
@Composable
private fun rememberWebtoonPrefetchStrategy(
    isPrefetchLimited: () -> Boolean = { false },
): LazyListPrefetchStrategy = remember {
    object : LazyListPrefetchStrategy {
        override fun LazyListPrefetchScope.onScroll(
            delta: Float,
            layoutInfo: LazyListLayoutInfo,
        ) = scheduleAroundViewport(layoutInfo)

        override fun LazyListPrefetchScope.onVisibleItemsUpdated(
            layoutInfo: LazyListLayoutInfo,
        ) = scheduleAroundViewport(layoutInfo)

        override fun NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) {
            // Webtoon ctecka neni vnorena do jine lazy kolekce - vola se jen zvenku.
        }

        private fun LazyListPrefetchScope.scheduleAroundViewport(layoutInfo: LazyListLayoutInfo) {
            val visible = layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) return
            val indices = computeWebtoonPrefetchIndices(
                firstVisible = visible.first().index,
                lastVisible = visible.last().index,
                totalItems = layoutInfo.totalItemsCount,
                limitPrefetch = isPrefetchLimited(),
            )
            for (i in indices) schedulePrefetch(i)
        }
    }
}
