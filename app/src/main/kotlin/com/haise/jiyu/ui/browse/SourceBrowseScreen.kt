package com.haise.jiyu.ui.browse

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import com.haise.jiyu.ui.components.plainCombinedClickable
import compose.icons.TablerIcons
import compose.icons.tablericons.*

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImagePainter
import coil.compose.SubcomposeAsyncImage
import coil.compose.SubcomposeAsyncImageContent
import coil.request.ImageRequest
import com.haise.jiyu.R
import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SManga
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.theme.GlowCyan
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.StyleTogglePencil
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.CatalogSegments
import com.haise.jiyu.ui.theme.themedSurface
import com.haise.jiyu.ui.theme.violetGlow
import com.haise.jiyu.ui.theme.screenTitleStyle
import com.haise.jiyu.settings.StylePages

/** Obsah jednoho zdroje - Populární/Nejnovější, hledání v rámci zdroje, mřížka výsledků. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceBrowseScreen(
    onBack: () -> Unit,
    onOpenManga: (String) -> Unit,
    onOpenSourceWeb: (String) -> Unit = {},
    viewModel: SourceBrowseViewModel = hiltViewModel(),
) {
    val source            by viewModel.source.collectAsStateWithLifecycle()
    val privacyTracker    = com.haise.jiyu.ui.security.LocalPrivacySessionTracker.current
    LaunchedEffect(privacyTracker, source?.isAdult) {
        if (source?.isAdult == true) privacyTracker?.enterNsfwScope("source_browse_nsfw")
        else privacyTracker?.exitNsfwScope("source_browse_nsfw")
    }
    androidx.compose.runtime.DisposableEffect(privacyTracker) {
        onDispose { privacyTracker?.exitNsfwScope("source_browse_nsfw") }
    }
    val results           by viewModel.results.collectAsStateWithLifecycle()
    val loading           by viewModel.loading.collectAsStateWithLifecycle()
    val error             by viewModel.error.collectAsStateWithLifecycle()
    val errorAction       by viewModel.errorAction.collectAsStateWithLifecycle()
    val openingManga      by viewModel.openingManga.collectAsStateWithLifecycle()
    val openError         by viewModel.openError.collectAsStateWithLifecycle()
    val hasMore           by viewModel.hasMore.collectAsStateWithLifecycle()
    val loadMoreError     by viewModel.loadMoreError.collectAsStateWithLifecycle()
    val loadMoreErrorAction by viewModel.loadMoreErrorAction.collectAsStateWithLifecycle()
    val activeFilter      by viewModel.activeFilter.collectAsStateWithLifecycle()
    // Po návratu z webu zdroje (přihlášení / akce) se načtení zopakuje.
    var openedSourceWeb by remember { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        if (openedSourceWeb) {
            openedSourceWeb = false
            if (loadMoreError != null && results.isNotEmpty()) viewModel.retryLoadMore()
            else viewModel.retry()
        }
    }
    var knownTags by remember(source?.id) { mutableStateOf<List<FilterTag>?>(null) }
    // rememberSaveable - rotace by jinak smazala rozpsany dotaz (audit).
    var query by rememberSaveable { mutableStateOf("") }
    // Deeplink z detailu (autor/tag fallback) - dotaz dorazi az z korutiny viewmodelu,
    // proto stateflow + sync do pole, kdyz je pole zatim prazdne.
    val prefilledQuery by viewModel.prefilledQuery.collectAsStateWithLifecycle()
    LaunchedEffect(prefilledQuery) {
        val prefilled = prefilledQuery
        if (!prefilled.isNullOrBlank() && query.isBlank()) query = prefilled
    }
    val listState = rememberLazyGridState()
    var showFilterSheet by remember { mutableStateOf(false) }
    // Picker otevreny primo z horizontalni tag listy (ne z filter sheetu) - Apply
    // se aplikuje OKAMZITE pres setFilters, protoze zadny pending kontext sheetu
    // nad tim nestoji (audit item 7: lista i picker sdili synchronizovany stav).
    var showTagPickerDirect by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val focusManager = LocalFocusManager.current

    // Reaktivní spouštěč stránkování: klíčuje se i na `results.size`, `hasMore`, `loading` a `loadMoreError`,
    // takže po dotažení malé stránky nebo po ručním retry se znovu vyhodnotí i bez odscrollování nahoru,
    // a při chybě stránkování (`loadMoreError != null`) nespamuje server ve smyčce.
    LaunchedEffect(listState, results.size, hasMore, loading, loadMoreError) {
        if (!hasMore || loading || loadMoreError != null || results.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            total > 0 && lastVisible >= total - 5
        }
            .distinctUntilChanged()
            .filter { it }
            .collect {
                viewModel.loadMore()
            }
    }

    LaunchedEffect(openError) {
        openError?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearOpenError()
        }
    }

    // Header (zpet/nazev/filtr, hledani, Popularni/Nejnovejsi) uz neni ve fixnim
    // topBar slotu Scaffoldu - je to prvni polozka mrizky/sloupce, takze odjede
    // pryc se scrollem stejne jako obsah pod nim (viz ComicK Domu, stejna zmena).
    val headerContent: @Composable () -> Unit = {
        SourceBrowseHeader(
            sourceName = source?.name ?: "",
            onBack = onBack,
            activeFilter = activeFilter,
            onOpenFilterSheet = { showFilterSheet = true },
            // Zdroj bez jakehokoli podporovaneho filtru - ikona Filtrovat by
            // otevrela prazdny sheet (hlasene "filtry = proste nic").
            showFilter = source?.let {
                it.supportsTagFilter || it.supportsStatusFilter || it.supportsYearFilter ||
                    it.availableSorts.size > 1
            } ?: true,
            query = query,
            // Hledani se spousti JEN potvrzenim (IME Search) - live debounce predtim
            // odstartoval dotaz uz po 1-3 smazanych pismenech a pri preklopeni stavu
            // (vysledky -> prazdne/error) se field z kompozice ztratil: klavesnice se
            // zavrela a query se poslalo bez potvrzeni (hlaseny bug). Prazdne pole =
            // navrat na popularni vypis, proto se search("") vola i pri vymazani.
            onQueryChange = { query = it; if (it.isBlank()) viewModel.search("") },
            onSearchSubmit = {
                viewModel.search(query)
                focusManager.clearFocus()
            },
            showLatest = activeFilter.sortBy == "latest",
            onSetShowLatest = { viewModel.setShowLatest(it) },
            showSortToggle = source?.availableSorts?.containsAll(listOf("popular", "latest")) != false,
        )
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState, Modifier.padding(bottom = dockContentBottomPadding(8.dp))) },
    ) { innerPadding ->
    Box(modifier = Modifier.fillMaxSize().screenCanvas().padding(innerPadding)) {
        // ── Results area ─────────────────────────────────────────────────────
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

        // JEDEN grid pro vsechny stavy - header je vzdycky item(0) na stejne
        // pozici kompozice, takze search field prezije preklopeni loading/error/
        // empty <-> results. Drive byly stavy 4 ruzne vetve "when" (Column vs
        // grid): pri prechodu Compose TextField zahodil a znovu vytvoril jinde,
        // cimz ztratil fokus a klavesnice se zavrela uprostred psani (hlaseny bug).
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 110.dp),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = dockContentBottomPadding()),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
            state = listState,
        ) {
            item(span = { GridItemSpan(maxLineSpan) }, key = "header") {
                Box(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        headerContent()
                        // Tag/žánrová lišta je dostupná v OBOU stylech (audit uživatele:
                        // classic ji neměl vůbec, přestože jde o funkcionalitu, ne vizuál).
                        if (source?.supportsTagFilter == true && query.isBlank()) {
                            GenreBar(
                                source = source ?: return@Column,
                                tags = knownTags, filter = activeFilter,
                                onLoaded = { knownTags = it },
                                onChange = viewModel::setFilters,
                                onOpenPicker = { showTagPickerDirect = true },
                            )
                        }
                    }
                }
            }

            when {
                loading && results.isEmpty() -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "state") {
                        Box(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 420.dp),
                            contentAlignment = Alignment.Center,
                        ) { JiyuLoadingIndicator() }
                    }
                }
                error != null -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "state") {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 420.dp).padding(32.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text("( ⚠ )", fontSize = 40.sp, color = GlowViolet.copy(alpha = 0.5f))
                            Text(
                                text = stringResource(R.string.source_browse_load_failed),
                                style = MaterialTheme.typography.titleMedium,
                                color = TextSecondary,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                            Text(
                                text = error ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary.copy(alpha = 0.6f),
                                modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
                            )
                            OutlinedButton(onClick = { viewModel.retry() }) {
                                Text(stringResource(R.string.common_retry), color = Violet)
                            }
                            // Akce podle typu chyby (Vyřešit ověření Cloudflare, nová adresa zdroje...).
                            val action = errorAction
                            if (action != null) {
                                OutlinedButton(
                                    onClick = {
                                        if (action is com.haise.jiyu.util.ErrorAction.OpenSourceWeb) {
                                            openedSourceWeb = true
                                            onOpenSourceWeb(action.url)
                                        } else {
                                            viewModel.performErrorAction()
                                        }
                                    },
                                    modifier = Modifier.padding(top = 8.dp),
                                ) {
                                    Text(
                                        when (action) {
                                            is com.haise.jiyu.util.ErrorAction.SolveCloudflare ->
                                                stringResource(R.string.error_action_solve_cloudflare)
                                            is com.haise.jiyu.util.ErrorAction.UseNewDomain ->
                                                stringResource(R.string.error_action_use_new_domain, action.host)
                                            is com.haise.jiyu.util.ErrorAction.OpenSourceWeb ->
                                                stringResource(R.string.error_action_open_web)
                                        },
                                        color = GlowViolet,
                                    )
                                }
                            }
                        }
                    }
                }
                results.isEmpty() -> {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "state") {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 420.dp),
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text("( ˘•ω•˘ )", fontSize = 36.sp, color = GlowViolet.copy(alpha = 0.5f))
                            Text(
                                text = stringResource(R.string.source_browse_no_results),
                                style = MaterialTheme.typography.titleMedium,
                                color = TextSecondary,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                        }
                    }
                }
                else -> {
                    items(results, key = { it.sourceId + it.url }) { manga ->
                        val isOpening = openingManga?.let { it.sourceId == manga.sourceId && it.url == manga.url } == true
                        BrowseMangaCard(manga = manga, isLoading = isOpening, referer = source?.homepageUrl, onClick = {
                            viewModel.openManga(manga, onOpenManga)
                        }, onCoverMissing = { viewModel.fetchCoverIfMissing(manga) })
                    }
                    if (loadMoreError != null) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "footer_error") {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                            ) {
                                Text(
                                    text = loadMoreError ?: stringResource(R.string.source_browse_load_failed),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary,
                                    modifier = Modifier.padding(bottom = 10.dp),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(onClick = { viewModel.retryLoadMore() }) {
                                        Text(stringResource(R.string.common_retry), color = Violet)
                                    }
                                    val action = loadMoreErrorAction
                                    if (action != null) {
                                        OutlinedButton(
                                            onClick = {
                                                if (action is com.haise.jiyu.util.ErrorAction.OpenSourceWeb) {
                                                    openedSourceWeb = true
                                                    onOpenSourceWeb(action.url)
                                                } else {
                                                    viewModel.performLoadMoreErrorAction()
                                                }
                                            },
                                        ) {
                                            Text(
                                                when (action) {
                                                    is com.haise.jiyu.util.ErrorAction.SolveCloudflare ->
                                                        stringResource(R.string.error_action_solve_cloudflare)
                                                    is com.haise.jiyu.util.ErrorAction.UseNewDomain ->
                                                        stringResource(R.string.error_action_use_new_domain, action.host)
                                                    is com.haise.jiyu.util.ErrorAction.OpenSourceWeb ->
                                                        stringResource(R.string.error_action_open_web)
                                                },
                                                color = GlowViolet,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    } else if (hasMore || loading) {
                        item(span = { GridItemSpan(maxLineSpan) }, key = "footer") {
                            Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                JiyuLoadingIndicator(size = 24.dp, strokeWidth = 2.dp)
                            }
                        }
                    }
                }
            }
        }
    }
    }

    // ── Filter bottom sheet ──────────────────────────────────────────────────
    if (showFilterSheet) {
        // Partial expansion (ne fullscreen): sheet se otevre jako spodni panel nad
        // castecne viditelnou obrazovkou zdroje a tazenim jde roztahnout - audit
        // uzivatele, referencni chovani Kotatsu.
        val filterSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        BrowseFilterSheet(
            current = activeFilter,
            source = source,
            cachedTags = knownTags,
            onTagsLoaded = { knownTags = it },
            sheetState = filterSheetState,
            onDismiss = { showFilterSheet = false },
            onApply = { newFilter ->
                viewModel.setFilters(newFilter)
                showFilterSheet = false
            },
        )
    }

    // Picker z horizontalni listy - okamzita aplikace (zadny pending kontext).
    val directSource = source
    if (showTagPickerDirect && directSource != null) {
        val directSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        TagPickerSheet(
            source = directSource,
            cachedTags = knownTags,
            onTagsLoaded = { knownTags = it },
            selectedIds = activeFilter.genres + activeFilter.tags,
            excludedIds = activeFilter.excludeGenres + activeFilter.excludeTags,
            knownLabels = emptyMap(),
            sheetState = directSheetState,
            onDismiss = { showTagPickerDirect = false },
            onApply = { genres, exclGenres, tags, exclTags, _ ->
                viewModel.setFilters(activeFilter.copy(
                    genres = genres, excludeGenres = exclGenres,
                    tags = tags, excludeTags = exclTags,
                ))
                showTagPickerDirect = false
            },
        )
    }
}

@Composable
private fun GenreBar(
    source: MangaSource,
    tags: List<FilterTag>?,
    filter: MangaFilter,
    onLoaded: (List<FilterTag>) -> Unit,
    onChange: (MangaFilter) -> Unit,
    onOpenPicker: () -> Unit,
) {
    // Keep expensive taxonomies off the initial listing path. The picker shares this result.
    // Vyjmka: kdyz uz jsou nejake tagy/zanry APLIKOVANE, taxonomii nacteme hned -
    // horizontalni lista je musi podle auditu zobrazit jako prvni se zaskrtavanim.
    var requested by remember(source.id) { mutableStateOf(false) }
    val hasSelection = filter.genres.isNotEmpty() || filter.tags.isNotEmpty()
    if ((requested || hasSelection) && tags == null) {
        LaunchedEffect(source.id) {
            try {
                val loaded = source.getAvailableTags()
                if (loaded.isNotEmpty()) onLoaded(loaded) else requested = false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                requested = false
            }
        }
    }
    val genres = remember(tags) { tags.orEmpty().filter { it.kind != "tag" }.distinctBy { it.id } }
    // Pozadavek na zobrazeni listy nesmi skryt tlacitko pro otevreni pickeru - zdroj
    // muze mit jen tagy bez zanru a picker je jedina cesta k nim. Lista se proto
    // vykresluje vzdy (obsahuje aspon picker-open chip).

    // Synchronizovany stav (audit item 7): vybrane tagy/zanry jsou v liste PRVNI,
    // vizualne odlisene a se zaskrtavanim; klepnutim se rovnou odeberou. Vyber sdili
    // stejny aplikovany stav jako sheet - lista ukazuje vzdy APLIKOVANE filtry,
    // ne pending vybery ze sheetu (ktere zatim nic nefiltruji).
    val selectedIds = (filter.genres + filter.tags).toSet()
    val byId = remember(tags) { tags.orEmpty().associateBy { it.id } }
    val selectedTags = remember(tags, selectedIds) {
        selectedIds.mapNotNull { byId[it] }.distinctBy { it.id }
    }
    val unselectedGenres = remember(genres, selectedIds) { genres.filter { it.id !in selectedIds } }

    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // Tlacitko Žánry/Tagy na zacatku - rovnou otevre kompletni vyber (audit).
        item(key = "__open_picker") {
            androidx.compose.material3.FilterChip(
                selected = false,
                onClick = onOpenPicker,
                label = { Text(stringResource(R.string.source_browse_tags_picker_open)) },
                leadingIcon = { Icon(TablerIcons.Filter, null, modifier = Modifier.size(14.dp)) },
            )
        }
        if (tags == null) {
            item(key = "__load") {
                androidx.compose.material3.FilterChip(
                    selected = requested, onClick = { requested = true },
                    label = { Text(stringResource(R.string.source_browse_section_genres)) },
                    leadingIcon = { if (requested) JiyuLoadingIndicator(size = 16.dp) else Icon(TablerIcons.Plus, null) },
                )
            }
        } else {
            // Nejprve vybrane (libovolneho kindu - tagy i zanry) se zaskrtavanim.
            items(selectedTags, key = { "sel:${it.id}" }) { tag ->
                androidx.compose.material3.FilterChip(
                    selected = true,
                    onClick = {
                        // Odstraneni primo z listy - aplikuje se okamzite (chipy nemaji
                        // pending stav, na rozdil od sheet workflow).
                        onChange(filter.copy(
                            genres = filter.genres - tag.id,
                            tags = filter.tags - tag.id,
                            excludeGenres = filter.excludeGenres - tag.id,
                            excludeTags = filter.excludeTags - tag.id,
                        ))
                    },
                    label = { Text(tag.label) },
                    leadingIcon = { Icon(TablerIcons.Check, null, modifier = Modifier.size(14.dp)) },
                )
            }
            items(unselectedGenres, key = { it.id }) { genre ->
                androidx.compose.material3.FilterChip(
                    selected = false,
                    onClick = {
                        val selected = if (source.supportsMultiSelectFilters) filter.genres + genre.id else listOf(genre.id)
                        onChange(filter.copy(genres = selected, excludeGenres = filter.excludeGenres - genre.id))
                    },
                    label = { Text(genre.label) },
                )
            }
        }
    }
}

@Composable
private fun SourceBrowseHeader(
    sourceName: String,
    onBack: () -> Unit,
    activeFilter: MangaFilter,
    onOpenFilterSheet: () -> Unit,
    showFilter: Boolean,
    query: String,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    showLatest: Boolean,
    onSetShowLatest: (Boolean) -> Unit,
    showSortToggle: Boolean = true,
) {
    Column(modifier = Modifier.statusBarsPadding()) {
        // ── Top bar ─────────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(TablerIcons.ArrowBack, contentDescription = stringResource(R.string.common_back), tint = TextSecondary)
            }
            Text(
                text = sourceName,
                style = screenTitleStyle(fontSize = 20.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 4.dp).weight(1f),
            )
            if (showFilter) {
                IconButton(onClick = onOpenFilterSheet) {
                    Icon(
                        imageVector = TablerIcons.Filter,
                        contentDescription = stringResource(R.string.source_browse_filters),
                        tint = if (activeFilter != MangaFilter()) Violet else TextSecondary,
                    )
                }
            }
            StyleTogglePencil(StylePages.CATALOG, tint = TextSecondary)
        }

        // ── Hledání v rámci zdroje ────────────────────────────────────────────
        // Search se spusti az IME Search akci (ne na kazde pismeno) - X smaze
        // dotaz a vrati popularni vypis (vola onQueryChange("")), stejne jako
        // u ComicK browse.
        TextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text(stringResource(R.string.source_browse_search_placeholder, sourceName), color = TextSecondary) },
            singleLine = true,
            leadingIcon = { Icon(TablerIcons.Search, contentDescription = null, tint = TextSecondary) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_clear), tint = TextSecondary)
                    }
                }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearchSubmit() }),
            colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                focusedTextColor = TextPrimary,
                unfocusedTextColor = TextPrimary,
                cursorColor = Violet,
            ),
            modifier = Modifier.fillMaxWidth().themedSurface(RoundedCornerShape(16.dp)),
        )

        // ── Popular / Latest toggle ───────────────────────────────────────────
        // U zdroje, který obě záložky neumí seřadit jinak, by přepínač jen ukazoval totéž (viz supportsSortOrder).
        if (query.isBlank() && showSortToggle) {
            // Jednotne kompaktni segmenty v obou stylech (drive classic fallback byla
            // velka Material Buttons ~48dp - 33%+ vyssi nez referencni prepinac).
            CatalogSegments(
                showLatest, onSetShowLatest, Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun BrowseMangaCard(manga: SManga, isLoading: Boolean = false, referer: String? = null, onClick: () -> Unit, onCoverMissing: () -> Unit) {
    // Karta se zkomponuje jen kdyz je (blizko) ve viewportu LazyVerticalGrid - staci tedy
    // spustit dotazeni tady, zadne rucni sledovani scrollu netreba. Klic je sourceId+url,
    // aby se pri odscrollovani a navratu nespustilo znovu (fetchCoverIfMissing si navic
    // sam hlida rozpracovane pozadavky, tohle je jen prvni bariera).
    LaunchedEffect(manga.sourceId, manga.url) {
        if (manga.coverUrl.isNullOrBlank()) onCoverMissing()
    }

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessHigh,
        ),
        label = "browse_card_scale",
    )

    Box(
        modifier = Modifier
            .aspectRatio(0.74f)
            .scale(scale)
            .violetGlow(radius = 14f, alpha = 0.12f)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, GlowCyan.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .plainCombinedClickable(interaction) { if (!isLoading) onClick() },
    ) {
        val coverContext = LocalContext.current
        SubcomposeAsyncImage(
            model = remember(manga.coverUrl, referer) {
                ImageRequest.Builder(coverContext)
                    .data(manga.coverUrl)
                    .apply { if (!referer.isNullOrBlank()) addHeader("Referer", referer) }
                    .build()
            },
            contentDescription = manga.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        ) {
            val state = painter.state
            if (manga.coverUrl.isNullOrBlank() || state is AsyncImagePainter.State.Error) {
                Box(
                    modifier = Modifier.fillMaxSize().background(Color(0xFF0D1526)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        TablerIcons.Book,
                        contentDescription = null,
                        tint = TextSecondary.copy(alpha = 0.3f),
                        modifier = Modifier.size(40.dp),
                    )
                }
            } else {
                SubcomposeAsyncImageContent()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xEA070B14)),
                    )
                )
        )

        Text(
            text = manga.title,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 14.sp,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 7.dp, vertical = 6.dp),
        )

        if (isLoading) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                JiyuLoadingIndicator(size = 28.dp, strokeWidth = 3.dp)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowseFilterSheet(
    cachedTags: List<FilterTag>?,
    onTagsLoaded: (List<FilterTag>) -> Unit,
    current: MangaFilter,
    source: MangaSource?,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    onApply: (MangaFilter) -> Unit,
) {
    var selectedStatus by remember { mutableStateOf(current.status) }
    var yearText by remember { mutableStateOf(current.year?.toString() ?: "") }
    var selectedSort by remember { mutableStateOf(current.sortBy) }
    var sortAscending by remember { mutableStateOf(current.sortAscending) }
    var sortDropdownExpanded by remember { mutableStateOf(false) }
    var selectedGenres by remember { mutableStateOf(current.genres) }
    var excludedGenres by remember { mutableStateOf(current.excludeGenres) }
    var selectedTags by remember { mutableStateOf(current.tags) }
    var excludedTags by remember { mutableStateOf(current.excludeTags) }
    var selectedDemographic by remember { mutableStateOf(current.demographic) }
    var selectedTypes by remember { mutableStateOf(current.comicTypes) }
    var minChaptersText by remember { mutableStateOf(current.minChapters?.toString() ?: "") }
    var selectedCreatedRange by remember { mutableStateOf(current.createdRangeDays) }
    var createdRangeExpanded by remember { mutableStateOf(false) }
    var showTagPicker by remember { mutableStateOf(false) }
    // Labely vybranych tagu se dohledaji az kdyz uzivatel otevre picker (getAvailableTags
    // muze delat network) - do te doby se ve shrnuti zobrazi jen pocet, ne jmena.
    var selectedTagLabels by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    // Chipy jen pro stavy, ktere zdroj umí server-side aplikovat (viz
    // MangaSource.availableStatuses) - napr. web bez hiatus varianty chip
    // schova, misto aby tiše filtroval "vsechno".
    val statuses = listOf(
        null to stringResource(R.string.common_all),
        "ongoing" to stringResource(R.string.source_browse_status_ongoing),
        "completed" to stringResource(R.string.source_browse_status_completed),
        "hiatus" to stringResource(R.string.source_browse_status_hiatus),
        "cancelled" to stringResource(R.string.source_browse_status_cancelled),
    ).filter { it.first == null || source == null || it.first in source.availableStatuses }
    val demographics = source?.availableDemographics.orEmpty()
    val comicTypes = source?.availableComicTypes.orEmpty()
    val createdRanges = source?.availableCreatedRanges.orEmpty()
    val availableSorts = source?.availableSorts
    val sorts = listOf(
        "popular" to stringResource(R.string.source_browse_popular),
        "popular_today" to stringResource(R.string.source_browse_sort_popular_today),
        "popular_week" to stringResource(R.string.source_browse_sort_popular_week),
        "popular_month" to stringResource(R.string.source_browse_sort_popular_month),
        "latest" to stringResource(R.string.source_browse_latest),
        "rating" to stringResource(R.string.source_browse_sort_rating),
        "title" to stringResource(R.string.source_browse_sort_title),
    ).filter { availableSorts == null || it.first in availableSorts }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        // Tematicka NightBlue misto hardcoded 0xFF111B35 (audit: sheet mel vyrazne
        // jiny odstin nez zbytek appky). Scrollovatelny obsah - pri partial vysce
        // sheetu se jinak presecny obsah orizl bez moznosti dojet na Apply.
        containerColor = NightBlue,
    ) {
        // Akcni tlacitka (Reset/Apply) jsou připnuta na spodku sheetu MIMO scroll
        // oblast - pri dlouhem obsahu je uzivatel nemusi hledat scrollem (audit).
        Column(modifier = Modifier.padding(bottom = 16.dp)) {
        Column(
            modifier = Modifier
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Text(
                stringResource(R.string.source_browse_filters),
                style = MaterialTheme.typography.titleLarge.copy(color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold),
                modifier = Modifier.padding(bottom = 12.dp),
            )

            if (source != null) {
                val buildCurrentFilter = {
                    MangaFilter(
                        status = selectedStatus,
                        year = yearText.toIntOrNull(),
                        sortBy = selectedSort,
                        genres = selectedGenres,
                        excludeGenres = excludedGenres,
                        tags = selectedTags,
                        excludeTags = excludedTags,
                        demographic = selectedDemographic,
                        comicTypes = selectedTypes,
                        minChapters = minChaptersText.toIntOrNull(),
                        createdRangeDays = selectedCreatedRange,
                        sortAscending = sortAscending,
                    )
                }
                SavedFilterPresetsBar(
                    scopeKey = "source:${source.id}",
                    canSaveCurrent = buildCurrentFilter() != MangaFilter(),
                    onBuildFilterJson = { encodeMangaFilter(buildCurrentFilter()) },
                    onApply = { preset ->
                        decodeMangaFilter(preset.filterJson)?.let { restored ->
                            selectedStatus = restored.status
                            yearText = restored.year?.toString() ?: ""
                            selectedSort = restored.sortBy
                            sortAscending = restored.sortAscending
                            selectedGenres = restored.genres
                            excludedGenres = restored.excludeGenres
                            selectedTags = restored.tags
                            excludedTags = restored.excludeTags
                            selectedDemographic = restored.demographic
                            selectedTypes = restored.comicTypes
                            minChaptersText = restored.minChapters?.toString() ?: ""
                            selectedCreatedRange = restored.createdRangeDays
                        }
                    },
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }

            // Stav vydávání ukazujeme jen u zdroje, co filtr.status skutečně
            // aplikuje (server-side) - jinde by chipy nic nedělaly (hlášený
            // bug: filtry zobrazují možnosti, které zdroj ignoruje).
            if (source?.supportsStatusFilter == true) {
                Text(stringResource(R.string.source_browse_status_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    statuses.forEach { (value, label) ->
                        val selected = selectedStatus == value
                        androidx.compose.material3.FilterChip(
                            selected = selected,
                            onClick = { selectedStatus = value },
                            label = { Text(label, fontSize = 12.sp, color = if (selected) Violet else TextSecondary) },
                            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                                containerColor = Color.Transparent,
                                selectedContainerColor = Violet.copy(alpha = 0.3f),
                                selectedLabelColor = Violet,
                            ),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            if (source?.supportsTagFilter == true) {
                Text(stringResource(R.string.source_browse_tags_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                OutlinedButton(
                    onClick = { showTagPicker = true },
                    border = androidx.compose.foundation.BorderStroke(1.dp, Violet.copy(alpha = 0.5f)),
                ) {
                    val total = selectedGenres.size + excludedGenres.size + selectedTags.size + excludedTags.size
                    Text(
                        // "Žádné" čteno jako "žádné tagy neexistují" - ve skutečnosti
                        // picker nabízí stovky (hlášený bug). Label tedy říká AKCI.
                        if (total == 0) stringResource(R.string.source_browse_tags_pick)
                        else stringResource(R.string.source_browse_tags_selected_count, total),
                        color = Color.White,
                    )
                }
            }

            // Demografická skupina - jen zdroje s availableDemographics (ComicKArt).
            if (demographics.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.source_browse_demographic_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    demographics.forEach { tag ->
                        val selected = tag.id in selectedDemographic
                        androidx.compose.material3.FilterChip(
                            selected = selected,
                            onClick = {
                                // JIYU-64: bez multi podpory radio-semantika - zdroj s firstOrNull
                                // by jinak tise zahazoval vsechny vybrane krome prvni.
                                selectedDemographic = when {
                                    selected -> selectedDemographic - tag.id
                                    source?.supportsMultiSelectFilters == true -> selectedDemographic + tag.id
                                    else -> listOf(tag.id)
                                }
                            },
                            label = { Text(tag.label, fontSize = 12.sp, color = if (selected) Violet else TextSecondary) },
                            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                                containerColor = Color.Transparent,
                                selectedContainerColor = Violet.copy(alpha = 0.3f),
                                selectedLabelColor = Violet,
                            ),
                        )
                    }
                }
            }

            // Typ komiksu (země původu) - jen zdroje s availableComicTypes.
            if (comicTypes.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.source_browse_type_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    comicTypes.forEach { tag ->
                        val selected = tag.id in selectedTypes
                        androidx.compose.material3.FilterChip(
                            selected = selected,
                            onClick = {
                                selectedTypes = when {
                                    selected -> selectedTypes - tag.id
                                    source?.supportsMultiSelectFilters == true -> selectedTypes + tag.id
                                    else -> listOf(tag.id)
                                }
                            },
                            label = { Text(tag.label, fontSize = 12.sp, color = if (selected) Violet else TextSecondary) },
                            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
                                containerColor = Color.Transparent,
                                selectedContainerColor = Violet.copy(alpha = 0.3f),
                                selectedLabelColor = Violet,
                            ),
                        )
                    }
                }
            }

            // Minimální počet kapitol - jen zdroje s supportsMinChaptersFilter.
            if (source?.supportsMinChaptersFilter == true) {
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.source_browse_min_chapters_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                OutlinedTextField(
                    value = minChaptersText,
                    onValueChange = { if (it.length <= 4 && it.all { c -> c.isDigit() }) minChaptersText = it },
                    placeholder = { Text(stringResource(R.string.source_browse_min_chapters_placeholder), color = TextSecondary) },
                    singleLine = true,
                    modifier = Modifier.width(140.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Violet,
                        unfocusedBorderColor = TextSecondary.copy(alpha = 0.3f),
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        cursorColor = Violet,
                    ),
                )
            }

            // "Přidáno před X dny" - jen zdroje s availableCreatedRanges.
            if (createdRanges.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.source_browse_created_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                Box {
                    OutlinedButton(
                        onClick = { createdRangeExpanded = true },
                        border = androidx.compose.foundation.BorderStroke(1.dp, Violet.copy(alpha = 0.5f)),
                    ) {
                        Text(
                            createdRanges.firstOrNull { it.id.toIntOrNull() == selectedCreatedRange }?.label
                                ?: stringResource(R.string.common_all),
                            color = Color.White,
                        )
                    }
                    DropdownMenu(
                        expanded = createdRangeExpanded,
                        onDismissRequest = { createdRangeExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.common_all)) },
                            onClick = { selectedCreatedRange = null; createdRangeExpanded = false },
                        )
                        createdRanges.forEach { range ->
                            DropdownMenuItem(
                                text = { Text(range.label) },
                                onClick = { selectedCreatedRange = range.id.toIntOrNull(); createdRangeExpanded = false },
                            )
                        }
                    }
                }
            }

            if (source?.supportsYearFilter == true) {
                Spacer(Modifier.height(16.dp))
                Text(stringResource(R.string.source_browse_year_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                OutlinedTextField(
                    value = yearText,
                    onValueChange = { if (it.length <= 4 && it.all { c -> c.isDigit() }) yearText = it },
                    placeholder = { Text(stringResource(R.string.source_browse_year_placeholder), color = TextSecondary) },
                    singleLine = true,
                    modifier = Modifier.width(140.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Violet,
                        unfocusedBorderColor = TextSecondary.copy(alpha = 0.3f),
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        cursorColor = Violet,
                    ),
                )
            }

            Spacer(Modifier.height(16.dp))
            if (sorts.size > 1) {
                Text(stringResource(R.string.source_browse_sort_label), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        OutlinedButton(
                            onClick = { sortDropdownExpanded = true },
                            border = androidx.compose.foundation.BorderStroke(1.dp, Violet.copy(alpha = 0.5f)),
                        ) {
                            Text(sorts.firstOrNull { it.first == selectedSort }?.second ?: stringResource(R.string.source_browse_popular), color = Color.White)
                        }
                        DropdownMenu(
                            expanded = sortDropdownExpanded,
                            onDismissRequest = { sortDropdownExpanded = false },
                        ) {
                            sorts.forEach { (value, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = { selectedSort = value; sortDropdownExpanded = false },
                                )
                            }
                        }
                    }
                    // Směr řazení - jen zdroje s podporou asc/desc (ComicKArt order_direction).
                    if (source?.supportsSortDirection == true) {
                        OutlinedButton(
                            onClick = { sortAscending = !sortAscending },
                            border = androidx.compose.foundation.BorderStroke(1.dp, Violet.copy(alpha = 0.5f)),
                        ) {
                            Text(
                                if (sortAscending) stringResource(R.string.source_browse_sort_asc)
                                else stringResource(R.string.source_browse_sort_desc),
                                color = Color.White,
                            )
                        }
                    }
                }
            }

        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
                OutlinedButton(
                    onClick = { onApply(MangaFilter()) },
                    modifier = Modifier.weight(1f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, TextSecondary.copy(alpha = 0.4f)),
                ) {
                    Text(stringResource(R.string.source_browse_reset), color = TextSecondary)
                }
                Button(
                    onClick = {
                        onApply(MangaFilter(
                            status = selectedStatus,
                            year = yearText.toIntOrNull(),
                            sortBy = selectedSort,
                            genres = selectedGenres,
                            excludeGenres = excludedGenres,
                            tags = selectedTags,
                            excludeTags = excludedTags,
                            demographic = selectedDemographic,
                            comicTypes = selectedTypes,
                            minChapters = minChaptersText.toIntOrNull(),
                            createdRangeDays = selectedCreatedRange,
                            sortAscending = sortAscending,
                        ))
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Violet),
                ) {
                    Text(stringResource(R.string.source_browse_apply))
                }
        }
        }
    }

    if (showTagPicker && source != null) {
        val tagSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
        TagPickerSheet(
            source = source,
            cachedTags = cachedTags,
            onTagsLoaded = onTagsLoaded,
            selectedIds = selectedGenres + selectedTags,
            excludedIds = excludedGenres + excludedTags,
            knownLabels = selectedTagLabels,
            sheetState = tagSheetState,
            onDismiss = { showTagPicker = false },
            onApply = { genres, exclGenres, tags, exclTags, labels ->
                selectedGenres = genres
                excludedGenres = exclGenres
                selectedTags = tags
                excludedTags = exclTags
                selectedTagLabels = labels
                showTagPicker = false
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
/**
 * JIYU-64: cyklus vyberu polozky v tag pickeru. Ciste rozhodovaci (testovatelne):
 * - bez exclude podpory klasicky toggle; navic u zdroje bez multi-select podpory
 *   (MangaSource.supportsMultiSelectFilters=false) plati radio-semantika v ramci
 *   rozmeru - pridani polozky vyradi ostatni vybrane STEJNEHO rozmeru (kind).
 *   Jinak by UI slibovalo kombinaci, kterou zdroj s `genres.firstOrNull()` tiše
 *   zahodi krome prvni polozky,
 * - s exclude podporou 3-stav: off -> zahrnout -> vyloucit -> off (vzor webu).
 *   Exclude zdroje jsou v praxi vzdy multi, proto se replacement neaplikuje.
 *
 * @param dimensionOf rozmer polozky (FilterTag.kind); null kind = jeden plochy rozmer.
 */
internal fun cycleTagSelection(
    selected: Set<String>,
    excluded: Set<String>,
    id: String,
    dimensionOf: (String) -> String?,
    canExclude: Boolean,
    multiSelect: Boolean,
): Pair<Set<String>, Set<String>> {
    if (!canExclude) {
        if (id in selected) return (selected - id) to excluded
        val base = if (multiSelect) {
            selected
        } else {
            val dim = dimensionOf(id)
            selected.filterNot { dimensionOf(it) == dim }.toSet()
        }
        return (base + id) to excluded
    }
    return when {
        id in selected -> (selected - id) to (excluded + id)
        id in excluded -> selected to (excluded - id)
        else -> (selected + id) to excluded
    }
}

@Composable
private fun TagPickerSheet(
    cachedTags: List<FilterTag>?,
    onTagsLoaded: (List<FilterTag>) -> Unit,
    source: MangaSource,
    selectedIds: List<String>,
    excludedIds: List<String>,
    knownLabels: Map<String, String>,
    sheetState: androidx.compose.material3.SheetState,
    onDismiss: () -> Unit,
    // (genres, excludeGenres, tags, excludeTags, labels) - split podle FilterTag.kind
    // dela uz picker (zna allTags); u zdroju bez kindu vse spadne do "genres".
    onApply: (List<String>, List<String>, List<String>, List<String>, Map<String, String>) -> Unit,
) {
    val allTags = cachedTags
    var loadFailed by remember { mutableStateOf(false) }
    var loadedEmpty by remember { mutableStateOf(false) }
    var retryNonce by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(selectedIds.toSet()) }
    var excluded by remember { mutableStateOf(excludedIds.toSet()) }
    val canExclude = source.supportsExcludeTags

    LaunchedEffect(source.id, retryNonce) {
        if (allTags != null) return@LaunchedEffect
        loadFailed = false
        loadedEmpty = false
        try {
            val loaded = source.getAvailableTags()
            if (loaded.isNotEmpty()) onTagsLoaded(loaded) else loadedEmpty = true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            loadFailed = true
        }
    }

    val (genreTags, freeTags) = remember(allTags, query) {
        val tags = allTags.orEmpty()
        val filtered = if (query.isBlank()) tags else tags.filter { it.label.contains(query, ignoreCase = true) }
        filtered.partition { it.kind != "tag" }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        // Tematicka barva misto hardcoded 0xFF111B35 (audit uzivatele - sheet byl
        // vyrazne jiny odstin modre nez zbytek appky). Sheet je zvyseny povrch =
        // NightBlue, stejne jako tracker/backup sheety.
        containerColor = NightBlue,
    ) {
        // POZOR: zadne fillMaxSize - tim byl sheet nucene fullscreen i s malo obsahem
        // a skipPartiallyExpanded se nedalo pouzit. Vyska je omezena na ~78% obrazovky
        // (audit uzivatele: 75-80% jako Kotatsu, nad ni zustava videt obrazovka zdroje);
        // pri malo tagach se sheet smrskne na obsah.
        val pickerMaxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.78f
        Column(modifier = Modifier.fillMaxWidth().heightIn(max = pickerMaxHeight).padding(horizontal = 20.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(R.string.source_browse_tags_search_placeholder), color = TextSecondary) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Violet,
                    unfocusedBorderColor = TextSecondary.copy(alpha = 0.3f),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    cursorColor = Violet,
                ),
            )
            if (canExclude) {
                Text(
                    stringResource(R.string.source_browse_tags_exclude_hint),
                    color = TextSecondary, fontSize = 11.sp,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            when {
                allTags == null && !loadFailed && !loadedEmpty -> {
                    Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        JiyuLoadingIndicator()
                    }
                }
                loadFailed -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxWidth().padding(32.dp),
                    ) {
                        Text(
                            stringResource(R.string.source_browse_tags_load_failed),
                            color = TextSecondary,
                            modifier = Modifier.padding(bottom = 12.dp),
                        )
                        OutlinedButton(onClick = { retryNonce++ }) {
                            Text(stringResource(R.string.common_retry), color = Violet)
                        }
                    }
                }
                loadedEmpty || allTags?.isEmpty() == true -> {
                    Text(
                        stringResource(R.string.source_browse_tags_empty),
                        color = TextSecondary,
                        modifier = Modifier.padding(32.dp),
                    )
                }
                else -> {
                    // JIYU-64: rozmer (kind) zna az nacteny seznam - nezname id
                    // spadaji do jednoho plochy rozmeru (zdroje bez kindu).
                    val multiSelect = source.supportsMultiSelectFilters
                    fun cycle(id: String) {
                        val byId = allTags.orEmpty().associateBy { it.id }
                        val (sel, exc) = cycleTagSelection(
                            selected, excluded, id,
                            dimensionOf = { byId[it]?.kind },
                            canExclude = canExclude,
                            multiSelect = multiSelect,
                        )
                        selected = sel; excluded = exc
                    }
                    // fill=false je zasadni: weight s defaultnim fill=true by seznam nafoukl
                    // na celou dostupnou vysku a sheet by byl zase fullscreen i s malo
                    // tagy. Takhle se sheet drzi na obsahu a roztahne az pri potrebe.
                    LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                        if (genreTags.isNotEmpty() && freeTags.isNotEmpty()) {
                            item(key = "hdr_genres") {
                                Text(stringResource(R.string.source_browse_section_genres),
                                    color = TextSecondary, fontSize = 12.sp,
                                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
                            }
                        }
                        items(genreTags, key = { "g:${it.id}" }) { tag ->
                            TagPickerRow(tag, tag.id in selected, tag.id in excluded) { cycle(tag.id) }
                        }
                        if (freeTags.isNotEmpty()) {
                            if (genreTags.isNotEmpty()) {
                                item(key = "hdr_tags") {
                                    Text(stringResource(R.string.source_browse_section_tags),
                                        color = TextSecondary, fontSize = 12.sp,
                                        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                                }
                            }
                            items(freeTags, key = { "t:${it.id}" }) { tag ->
                                TagPickerRow(tag, tag.id in selected, tag.id in excluded) { cycle(tag.id) }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = { selected = emptySet(); excluded = emptySet() },
                    modifier = Modifier.weight(1f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, TextSecondary.copy(alpha = 0.4f)),
                ) {
                    Text(stringResource(R.string.source_browse_reset), color = TextSecondary)
                }
                Button(
                    onClick = {
                        val byId = allTags.orEmpty().associateBy { it.id }
                        fun isTag(id: String) = byId[id]?.kind == "tag"
                        val labels = (allTags.orEmpty().associate { it.id to it.label }) + knownLabels
                        onApply(
                            selected.filter { !isTag(it) },
                            excluded.filter { !isTag(it) },
                            selected.filter { isTag(it) },
                            excluded.filter { isTag(it) },
                            labels.filterKeys { it in selected || it in excluded },
                        )
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(containerColor = Violet),
                ) {
                    Text(stringResource(R.string.source_browse_apply))
                }
            }
        }
    }
}

/** Jeden radek tag pickeru - zahrnuty (fialove) / vylouceny (cervene) / neutralni. */
@Composable
private fun TagPickerRow(
    tag: FilterTag,
    isSelected: Boolean,
    isExcluded: Boolean,
    onTap: () -> Unit,
) {
    // Audit uzivatele (item 7, reference Kotatsu): vybrany radek ma zvyraznene CELE
    // pozadi a zaskrtavaci ikonu VLEVO v akcentove barve (drive jen obarveny text a
    // tenka carecka vpravo, kterou si uzivatel s vyberem nespojil). Vyloucene tagy
    // zachovavaji cervenou strikethrough semantiku.
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                when {
                    isSelected -> Violet.copy(alpha = 0.18f)
                    isExcluded -> Color(0xFFFF5252).copy(alpha = 0.10f)
                    else -> Color.Transparent
                },
            )
            .clickable(onClick = onTap)
            .padding(horizontal = 10.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Fixni slot pro zaskrtavani - text neskače pri zmene vyberu.
        Box(modifier = Modifier.width(26.dp), contentAlignment = Alignment.CenterStart) {
            when {
                isSelected -> Icon(TablerIcons.Check, contentDescription = null, tint = Violet, modifier = Modifier.size(18.dp))
                isExcluded -> Icon(TablerIcons.X, contentDescription = null, tint = Color(0xFFFF5252), modifier = Modifier.size(18.dp))
            }
        }
        Text(
            tag.label,
            color = when {
                isSelected -> Violet
                isExcluded -> Color(0xFFFF5252)
                else -> TextPrimary
            },
            fontWeight = if (isSelected || isExcluded) FontWeight.Bold else FontWeight.Normal,
            textDecoration = if (isExcluded) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
            modifier = Modifier.weight(1f),
        )
    }
}
