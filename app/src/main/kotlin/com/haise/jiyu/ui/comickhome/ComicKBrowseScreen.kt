package com.haise.jiyu.ui.comickhome

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Velocity
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comick.ComicKGenreOption
import com.haise.jiyu.source.comick.ComicKSearchFilters
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.components.buildHighlightedTitle
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.Pink
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.choiceShape
import compose.icons.TablerIcons
import compose.icons.tablericons.ArrowLeft
import compose.icons.tablericons.Filter
import compose.icons.tablericons.Search
import compose.icons.tablericons.X

/**
 * ComicK "Procházet" se všemi filtry, které má web (žánry, tagy, demografie,
 * typ/původ, status, content rating, min. počet kapitol, rok vydání, řazení) -
 * viz [ComicKBrowseViewModel]/[com.haise.jiyu.source.comick.ComicKSource.searchAdvanced].
 * Nahrazuje pro ComicK mód GlobalSearchScreen (cross-source hledání tam pro
 * jediný aktivní zdroj nedávalo smysl).
 */
@Composable
fun ComicKBrowseScreen(
    onBack: () -> Unit,
    onOpenManga: (String) -> Unit,
    viewModel: ComicKBrowseViewModel = hiltViewModel(),
) {
    val query by viewModel.query.collectAsStateWithLifecycle()
    val filters by viewModel.filters.collectAsStateWithLifecycle()
    val genreOptions by viewModel.genreOptions.collectAsStateWithLifecycle()
    val results by viewModel.results.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val resultsGeneration by viewModel.resultsGeneration.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val hasMore by viewModel.hasMore.collectAsStateWithLifecycle()
    val loadMoreError by viewModel.loadMoreError.collectAsStateWithLifecycle()
    val openingManga by viewModel.openingManga.collectAsStateWithLifecycle()
    val openError by viewModel.openError.collectAsStateWithLifecycle()
    val showAdultContent by viewModel.showAdultContent.collectAsStateWithLifecycle()
    val searchHistory by viewModel.searchHistory.collectAsStateWithLifecycle()

    var showFilterSheet by remember { mutableStateOf(false) }
    var searchFieldFocused by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val focusManager = LocalFocusManager.current

    // Zobrazi se, kdyz je pole zaostrene A prazdne A neco v historii je - jakmile
    // uzivatel zacne psat, prepne se zpet na dosavadni zive filtrovani vysledku
    // (uzivatelsky pozadavek: "jak to ma ComicK" - viz jejich vlastni "Recent" seznam).
    val showHistory = searchFieldFocused && query.isBlank() && searchHistory.isNotEmpty()

    LaunchedEffect(Unit) {
        viewModel.ensureCatalogLoaded()
    }

    LaunchedEffect(openError) {
        openError?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearOpenError()
        }
    }

    val listState = rememberLazyListState()
    LaunchedEffect(resultsGeneration) {
        if (resultsGeneration > 0) listState.scrollToItem(0)
    }
    LaunchedEffect(listState, results.size, hasMore, loading, loadMoreError) {
        if (!hasMore || loading || loadMoreError != null || results.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            val info = listState.layoutInfo
            val total = info.totalItemsCount
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            total > 0 && lastVisible >= total - 6
        }
            .distinctUntilChanged()
            .filter { it }
            .collect {
                viewModel.loadMore()
            }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState, Modifier.padding(bottom = dockContentBottomPadding(8.dp))) },
        topBar = {
            Row(
                modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(TablerIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back), tint = TextPrimary)
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clip(RoundedCornerShape(50.dp))
                        .background(Color.White.copy(alpha = 0.06f))
                        .border(1.dp, if (query.isNotEmpty()) Violet.copy(alpha = 0.5f) else Color.White.copy(alpha = 0.08f), RoundedCornerShape(50.dp))
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(TablerIcons.Search, contentDescription = null, tint = TextSecondary.copy(alpha = 0.6f), modifier = Modifier.size(16.dp))
                    BasicTextField(
                        value = query,
                        onValueChange = { viewModel.setQuery(it) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary, fontSize = 14.sp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {
                            viewModel.search()
                            focusManager.clearFocus()
                        }),
                        decorationBox = { inner ->
                            Box(modifier = Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                if (query.isEmpty()) {
                                    Text(stringResource(R.string.comick_browse_search_placeholder), color = TextSecondary.copy(alpha = 0.5f), fontSize = 14.sp)
                                }
                                inner()
                            }
                        },
                        modifier = Modifier.weight(1f).onFocusChanged { searchFieldFocused = it.isFocused },
                    )
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setQuery(""); viewModel.search() }) {
                            Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_clear), tint = TextSecondary, modifier = Modifier.size(15.dp))
                        }
                    }
                }
                IconButton(onClick = { showFilterSheet = true }) {
                    Box {
                        Icon(
                            TablerIcons.Filter,
                            contentDescription = stringResource(R.string.comick_browse_filters),
                            tint = if (filters.isActive) Violet else TextSecondary,
                        )
                        if (filters.isActive) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .align(Alignment.TopEnd)
                                    .clip(CircleShape)
                                    .background(Pink),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().screenCanvas().padding(innerPadding)) {
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            when {
                showHistory -> LazyColumn(
                    contentPadding = PaddingValues(top = 4.dp, bottom = dockContentBottomPadding()),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item {
                        Text(
                            text = stringResource(R.string.comick_browse_search_history),
                            color = Violet,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        )
                    }
                    items(searchHistory, key = { it }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                    viewModel.useHistoryItem(item)
                                    focusManager.clearFocus()
                                }
                                .padding(horizontal = 20.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(TablerIcons.Search, contentDescription = null, tint = TextSecondary.copy(alpha = 0.6f), modifier = Modifier.size(15.dp))
                            Text(
                                text = item,
                                color = TextPrimary,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f).padding(start = 12.dp),
                            )
                            IconButton(onClick = { viewModel.removeHistoryItem(item) }) {
                                Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_remove), tint = TextSecondary, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
                loading && results.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { JiyuLoadingIndicator() }
                error != null && results.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                        Text(stringResource(R.string.comick_home_load_failed), color = TextSecondary, fontSize = 14.sp)
                        Text(error ?: "", color = TextSecondary.copy(alpha = 0.6f), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp, bottom = 16.dp))
                        OutlinedButton(onClick = { viewModel.search() }) { Text(stringResource(R.string.common_retry), color = Violet) }
                    }
                }
                results.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.comick_home_empty), color = TextSecondary, fontSize = 14.sp)
                }
                // Seznam misto mrizky obalek (uzivatelsky pozadavek "jak to ma ComicK
                // Search" - foto/nazev/pocet kapitol na radek, bez cisla poradi a bez
                // popisku, co ma jejich verze navic) - viz ComicKSearchResultRow nize.
                else -> Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 10.dp, bottom = dockContentBottomPadding()),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(results, key = { it.sourceId + it.url }) { manga ->
                            ComicKSearchResultRow(
                                manga = manga,
                                highlightQuery = query,
                                onClick = { viewModel.openManga(manga, onOpenManga) },
                            )
                        }
                        if (loadMoreError != null) {
                            item(key = "footer_error") {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                                ) {
                                    Text(loadMoreError ?: stringResource(R.string.comick_home_load_failed), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                                    OutlinedButton(onClick = { viewModel.retryLoadMore() }) { Text(stringResource(R.string.common_retry), color = Violet) }
                                }
                            }
                        } else if (loading && !refreshing) {
                            item(key = "footer_loading") {
                                Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                    JiyuLoadingIndicator(size = 24.dp, strokeWidth = 2.dp)
                                }
                            }
                        }
                    }
                    if (refreshing) {
                        LinearProgressIndicator(
                            color = Violet,
                            trackColor = Color.Transparent,
                            modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter),
                        )
                    }
                }
            }
            if (openingManga != null) {
                Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)), contentAlignment = Alignment.Center) {
                    JiyuLoadingIndicator()
                }
            }
        }
    }

    if (showFilterSheet) {
        ComicKFilterSheet(
            initial = filters,
            genreOptions = genreOptions,
            showAdultContent = showAdultContent,
            onDismiss = { showFilterSheet = false },
            onApply = { newFilters ->
                viewModel.applyFilters(newFilters)
                showFilterSheet = false
            },
            onClear = {
                viewModel.clearFilters()
                showFilterSheet = false
            },
        )
    }
}

/** Jeden řádek výsledku hledání - foto/název/počet kapitol, jak to má ComicK Search,
 * jen bez pořadového čísla a bez úryvku popisu (uživatelský požadavek). */
@Composable
internal fun ComicKSearchResultRow(
    manga: SManga,
    highlightQuery: String = "",
    onClick: () -> Unit,
) {
    val highlightedTitle = remember(manga.title, highlightQuery) {
        buildHighlightedTitle(manga.title, highlightQuery)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick),
        verticalAlignment = Alignment.Top,
    ) {
        AsyncImage(
            model = manga.coverUrl,
            contentDescription = manga.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.width(64.dp).height(90.dp).clip(RoundedCornerShape(8.dp)),
        )
        Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
            Text(
                text = highlightedTitle,
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            manga.lastChapter?.let { last ->
                val count = if (last == last.toInt().toFloat()) last.toInt() else kotlin.math.ceil(last).toInt()
                Text(
                    text = pluralStringResource(R.plurals.detail_chapter_count, count, count),
                    color = TextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ComicKFilterSheet(
    initial: ComicKSearchFilters,
    genreOptions: List<ComicKGenreOption>,
    showAdultContent: Boolean,
    onDismiss: () -> Unit,
    onApply: (ComicKSearchFilters) -> Unit,
    onClear: () -> Unit,
) {
    var sortBy by remember { mutableStateOf(initial.sortBy) }
    var countries by remember { mutableStateOf(initial.countries.toSet()) }
    var demographics by remember { mutableStateOf(initial.demographics.toSet()) }
    var status by remember { mutableStateOf(initial.status) }
    var contentRating by remember { mutableStateOf(initial.contentRating) }
    var minChapters by remember { mutableStateOf(initial.minChapters?.toString() ?: "") }
    var yearFrom by remember { mutableStateOf(initial.yearFrom?.toString() ?: "") }
    var yearTo by remember { mutableStateOf(initial.yearTo?.toString() ?: "") }
    var genres by remember { mutableStateOf(initial.genres.toSet()) }
    var excludeGenres by remember { mutableStateOf(initial.excludeGenres.toSet()) }
    var tags by remember { mutableStateOf(initial.tags.toSet()) }
    var excludeTags by remember { mutableStateOf(initial.excludeTags.toSet()) }

    val buildCurrentFilters = {
        ComicKSearchFilters(
            genres = genres.toList(),
            excludeGenres = excludeGenres.toList(),
            tags = tags.toList(),
            excludeTags = excludeTags.toList(),
            demographics = demographics.toList(),
            countries = countries.toList(),
            status = status,
            contentRating = contentRating,
            minChapters = minChapters.toIntOrNull(),
            yearFrom = yearFrom.toIntOrNull(),
            yearTo = yearTo.toIntOrNull(),
            sortBy = sortBy,
        )
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NightBlue,
    ) {
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.85f)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.comick_browse_filters),
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onClear) {
                    Text(stringResource(R.string.comick_browse_clear_filters), color = TextSecondary, fontSize = 13.sp)
                }
            }
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 20.dp)
                    // Zabrani tomu, aby zbytkovy scroll/fling z okraje seznamu (dojel jsem
                    // uplne dolu/nahoru a hned smyknu opacne) propadl az na ModalBottomSheet
                    // a zavrel ho - znamy problem Compose Material3, uzivatelsky report.
                    .nestedScroll(sheetContentNestedScrollConnection),
            ) {
                item {
                    com.haise.jiyu.ui.browse.SavedFilterPresetsBar(
                        scopeKey = "comick",
                        canSaveCurrent = buildCurrentFilters().isActive,
                        onBuildFilterJson = { com.haise.jiyu.ui.browse.encodeComicKFilters(buildCurrentFilters()) },
                        onApply = { preset ->
                            com.haise.jiyu.ui.browse.decodeComicKFilters(preset.filterJson)?.let { restored ->
                                sortBy = restored.sortBy
                                countries = restored.countries.toSet()
                                demographics = restored.demographics.toSet()
                                status = restored.status
                                contentRating = restored.contentRating
                                minChapters = restored.minChapters?.toString() ?: ""
                                yearFrom = restored.yearFrom?.toString() ?: ""
                                yearTo = restored.yearTo?.toString() ?: ""
                                genres = restored.genres.toSet()
                                excludeGenres = restored.excludeGenres.toSet()
                                tags = restored.tags.toSet()
                                excludeTags = restored.excludeTags.toSet()
                            }
                        },
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                item { SheetDivider() }
                item { SheetSectionLabel(stringResource(R.string.comick_browse_sort)) }
                item {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            "follow" to stringResource(R.string.source_browse_popular),
                            "latest" to stringResource(R.string.source_browse_latest),
                            "rating" to stringResource(R.string.comick_browse_sort_rating),
                            "average_rating" to stringResource(R.string.comick_browse_sort_average),
                            "title" to stringResource(R.string.comick_browse_sort_title),
                        ).forEach { (value, label) ->
                            SheetChip(label, sortBy == value) { sortBy = value }
                        }
                    }
                    // Popisky u razeni - stejne vysvetlivky jako ma ComicKuv vlastni
                    // filtr u "Popular" (Bayesian vs Average rating), uzivatelsky pozadavek.
                    val sortCaption = when (sortBy) {
                        "rating"         -> stringResource(R.string.comick_browse_sort_rating_desc)
                        "average_rating" -> stringResource(R.string.comick_browse_sort_average_desc)
                        "latest"         -> stringResource(R.string.comick_browse_sort_latest_desc)
                        "follow"         -> stringResource(R.string.comick_browse_sort_follow_desc)
                        else             -> null
                    }
                    if (sortCaption != null) {
                        Text(sortCaption, color = TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                    }
                }
                item { SheetDivider() }
                item { SheetSectionLabel(stringResource(R.string.comick_browse_type)) }
                item {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            "jp" to stringResource(R.string.browse_source_type_manga),
                            "kr" to stringResource(R.string.browse_source_type_manhwa),
                            "cn" to stringResource(R.string.browse_source_type_manhua),
                            "others" to stringResource(R.string.comick_browse_type_others),
                        ).forEach { (value, label) ->
                            SheetChip(label, value in countries) {
                                countries = if (value in countries) countries - value else countries + value
                            }
                        }
                    }
                }
                item { SheetDivider() }
                item { SheetSectionLabel(stringResource(R.string.comick_browse_demographic)) }
                item {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(1 to "Shounen", 2 to "Josei", 3 to "Seinen", 4 to "Shoujo").forEach { (value, label) ->
                            SheetChip(label, value in demographics) {
                                demographics = if (value in demographics) demographics - value else demographics + value
                            }
                        }
                    }
                }
                item { SheetDivider() }
                item { SheetSectionLabel(stringResource(R.string.comick_browse_status)) }
                item {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            1 to stringResource(R.string.detail_status_ongoing),
                            2 to stringResource(R.string.detail_status_completed),
                            3 to stringResource(R.string.detail_status_cancelled),
                            4 to stringResource(R.string.detail_status_hiatus),
                        ).forEach { (value, label) ->
                            SheetChip(label, status == value) { status = if (status == value) null else value }
                        }
                    }
                }
                if (showAdultContent) {
                    item { SheetDivider() }
                    item { SheetSectionLabel(stringResource(R.string.comick_browse_content_rating)) }
                    item {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            listOf(
                                "safe" to stringResource(R.string.comick_browse_content_rating_safe),
                                "suggestive" to stringResource(R.string.comick_browse_content_rating_suggestive),
                                "erotica" to stringResource(R.string.comick_browse_content_rating_erotica),
                            ).forEach { (value, label) ->
                                SheetChip(label, contentRating == value) { contentRating = if (contentRating == value) null else value }
                            }
                        }
                    }
                }
                item { SheetDivider() }
                item { SheetSectionLabel(stringResource(R.string.comick_browse_min_chapters)) }
                item {
                    SheetNumberField(
                        value = minChapters,
                        onValueChange = { minChapters = it.filter(Char::isDigit) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item { SheetDivider() }
                item { SheetSectionLabel("${stringResource(R.string.comick_browse_year_from)} / ${stringResource(R.string.comick_browse_year_to)}") }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        SheetNumberField(
                            value = yearFrom,
                            onValueChange = { yearFrom = it.filter(Char::isDigit).take(4) },
                            modifier = Modifier.weight(1f),
                        )
                        SheetNumberField(
                            value = yearTo,
                            onValueChange = { yearTo = it.filter(Char::isDigit).take(4) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                item { SheetDivider() }
                item {
                    val counts = buildList {
                        if (genres.isNotEmpty()) add("+${genres.size}")
                        if (excludeGenres.isNotEmpty()) add("-${excludeGenres.size}")
                    }
                    SheetSectionLabel(
                        "${stringResource(R.string.detail_info_genres)}" + if (counts.isNotEmpty()) " (${counts.joinToString(" / ")})" else "",
                    )
                }
                item {
                    Text(
                        text = stringResource(R.string.comick_browse_tristate_hint),
                        color = TextSecondary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        genreOptions.filter { it.group == "Genre" }.forEach { g ->
                            val triState = when (g.slug) {
                                in genres -> 1
                                in excludeGenres -> -1
                                else -> 0
                            }
                            SheetChip(g.name, selected = triState == 1, excluded = triState == -1) {
                                val (nextInc, nextExc) = com.haise.jiyu.ui.browse.cycleTagSelection(
                                    selected = genres,
                                    excluded = excludeGenres,
                                    id = g.slug,
                                    dimensionOf = { null },
                                    canExclude = true,
                                    multiSelect = true,
                                )
                                genres = nextInc
                                excludeGenres = nextExc
                            }
                        }
                    }
                }
                item { SheetDivider() }
                item {
                    val counts = buildList {
                        if (tags.isNotEmpty()) add("+${tags.size}")
                        if (excludeTags.isNotEmpty()) add("-${excludeTags.size}")
                    }
                    SheetSectionLabel(
                        "${stringResource(R.string.comick_browse_tags)}" + if (counts.isNotEmpty()) " (${counts.joinToString(" / ")})" else "",
                    )
                }
                item {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 12.dp),
                    ) {
                        genreOptions.filter { it.group != "Genre" }.forEach { g ->
                            val triState = when (g.slug) {
                                in tags -> 1
                                in excludeTags -> -1
                                else -> 0
                            }
                            SheetChip(g.name, selected = triState == 1, excluded = triState == -1) {
                                val (nextInc, nextExc) = com.haise.jiyu.ui.browse.cycleTagSelection(
                                    selected = tags,
                                    excluded = excludeTags,
                                    id = g.slug,
                                    dimensionOf = { null },
                                    canExclude = true,
                                    multiSelect = true,
                                )
                                tags = nextInc
                                excludeTags = nextExc
                            }
                        }
                    }
                }
                item { Spacer(Modifier.height(72.dp)) }
            }
            Button(
                onClick = { onApply(buildCurrentFilters()) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(stringResource(R.string.comick_browse_apply))
            }
        }
    }
}

/** Zabrani tomu, aby zbytkovy scroll/fling z okraje seznamu propadl az na
 * ModalBottomSheet a zavrel ho misto aby jen dosel na konec obsahu - viz
 * pouziti u [LazyColumn] v [ComicKFilterSheet]. Bezstavovy singleton, staci
 * jeden pro celý soubor. */
private val sheetContentNestedScrollConnection = object : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset = available
    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity = available
}

@Composable
private fun SheetSectionLabel(text: String) {
    Text(
        text = text,
        color = TextPrimary,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(bottom = 10.dp),
    )
}

/** Tenka oddelovaci cara mezi sekcemi filtru - dřív jednotlivé sekce (Typ,
 * Demografie, Žánry, Tagy...) plynule přecházely jedna do druhé jen mezerou,
 * takže dlouhá zeď stejně vypadajících pilulek (viz Žánry/Tagy) byla těžko
 * čitelná (uživatelský report se screenshotem "graficky to vypadá blbě"). */
@Composable
private fun SheetDivider() {
    HorizontalDivider(color = CardBorder.copy(alpha = 0.4f), modifier = Modifier.padding(vertical = 16.dp))
}

@Composable
private fun SheetChip(label: String, selected: Boolean, excluded: Boolean = false, onClick: () -> Unit) {
    val bg = when {
        excluded -> com.haise.jiyu.ui.theme.Danger.copy(alpha = 0.22f)
        selected -> Violet
        else -> Color.White.copy(alpha = 0.05f)
    }
    val borderColor = when {
        excluded -> com.haise.jiyu.ui.theme.Danger
        selected -> Violet
        else -> CardBorder
    }
    val textColor = when {
        excluded -> com.haise.jiyu.ui.theme.Danger
        selected -> Color.White
        else -> TextSecondary
    }
    Box(
        modifier = Modifier
            .clip(choiceShape)
            .background(bg)
            .border(1.dp, borderColor, choiceShape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(
            text = if (excluded) "− $label" else label,
            color = textColor,
            fontSize = 13.sp,
            fontWeight = if (selected || excluded) FontWeight.SemiBold else FontWeight.Normal,
            textDecoration = if (excluded) androidx.compose.ui.text.style.TextDecoration.LineThrough else androidx.compose.ui.text.style.TextDecoration.None,
        )
    }
}

@Composable
private fun SheetNumberField(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary, fontSize = 14.sp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
