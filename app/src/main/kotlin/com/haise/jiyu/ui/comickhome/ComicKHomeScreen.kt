package com.haise.jiyu.ui.comickhome

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import com.haise.jiyu.ui.components.plainClickable
import com.haise.jiyu.ui.components.plainCombinedClickable
import com.haise.jiyu.util.filterAndPrioritizePrefixMatches
import com.haise.jiyu.util.relativeTimeLabel
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comick.ChapterUpdate
import com.haise.jiyu.source.comick.ReviewItem
import com.haise.jiyu.source.comick.TopFeed
import com.haise.jiyu.ui.components.FeatureTipSheet
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.theme.CompletedTitleStyle
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.GlowCyan
import com.haise.jiyu.ui.theme.LatestTitleStyle
import com.haise.jiyu.ui.theme.PopularTitleStyle
import com.haise.jiyu.ui.theme.ReviewsTitleStyle
import com.haise.jiyu.ui.theme.SectionTitleStyle
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.TrendingTitleStyle
import com.haise.jiyu.ui.theme.UpdatesTitleStyle
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.CatalogSegments
import com.haise.jiyu.ui.theme.GlassSegments
import com.haise.jiyu.ui.theme.useGlassStyle
import compose.icons.TablerIcons
import compose.icons.tablericons.ArrowLeft
import compose.icons.tablericons.Bolt
import compose.icons.tablericons.Book
import compose.icons.tablericons.CircleCheck
import compose.icons.tablericons.Clock
import compose.icons.tablericons.Flame
import compose.icons.tablericons.Search
import compose.icons.tablericons.Settings
import compose.icons.tablericons.Sun
import compose.icons.tablericons.X
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.haise.jiyu.ui.theme.sectionTitleTextStyle

@Composable
fun ComicKHomeScreen(
    onOpenManga: (String) -> Unit,
    onOpenBrowse: () -> Unit,
    onOpenSection: (section: String, window: String?, title: String) -> Unit,
    viewModel: ComicKHomeViewModel = hiltViewModel(),
    // Hledani primo na Domu (uzivatelsky pozadavek - lupa driv otevirala Prochazet
    // se vsemi filtry, coz uz dela samostatne tlacitko "Procházet" vedle "Domů";
    // lupa ma zustat na miste a jen pustit rychle hledani nazvu). Znovupouziva
    // ComicKBrowseViewModelu presne stejnou query/results/openManga logiku, jen
    // se vykresluje tady inline misto na vlastni obrazovce.
    searchViewModel: ComicKBrowseViewModel = hiltViewModel(),
) {
    val topFeed by viewModel.topFeed.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val showCompleted by viewModel.showCompleted.collectAsStateWithLifecycle()
    val popularNewWindow by viewModel.popularNewWindow.collectAsStateWithLifecycle()
    val mostRecentPopularWindow by viewModel.mostRecentPopularWindow.collectAsStateWithLifecycle()
    val openingManga by viewModel.openingManga.collectAsStateWithLifecycle()
    val openError by viewModel.openError.collectAsStateWithLifecycle()
    var showPreferences by remember { mutableStateOf(false) }
    var searchActive by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }

    val searchQuery by searchViewModel.query.collectAsStateWithLifecycle()
    val searchResults by searchViewModel.results.collectAsStateWithLifecycle()
    val searchLoading by searchViewModel.loading.collectAsStateWithLifecycle()
    val searchRefreshing by searchViewModel.refreshing.collectAsStateWithLifecycle()
    val searchHasMore by searchViewModel.hasMore.collectAsStateWithLifecycle()
    val searchLoadMoreError by searchViewModel.loadMoreError.collectAsStateWithLifecycle()
    val searchResultsGeneration by searchViewModel.resultsGeneration.collectAsStateWithLifecycle()
    val searchError by searchViewModel.error.collectAsStateWithLifecycle()
    val searchOpeningManga by searchViewModel.openingManga.collectAsStateWithLifecycle()
    val homeUpdates by viewModel.updates.collectAsStateWithLifecycle()

    // Okamžité 0ms lokální návrhy z už načteného Domů (/top + Aktualizace), než doběhne
    // 180ms debounce + ComicK search API - tituly začínající psaným textem vyskočí hned.
    // Pool se deduplikuje jen při změně feedu, ne při každém napsaném znaku.
    val localSuggestionPool = remember(topFeed, homeUpdates) {
        buildList {
            topFeed?.let { f ->
                addAll(f.recentlyAdded)
                addAll(f.completed)
                f.popularNew.values.forEach { addAll(it) }
                f.mostRecentPopular.values.forEach { addAll(it) }
                f.recentReviews.forEach { add(it.comic) }
            }
            homeUpdates.forEach { add(it.comic) }
        }.distinctBy { it.sourceId + it.url }
    }
    val localSuggestions = remember(searchActive, searchQuery, localSuggestionPool) {
        val trimmed = searchQuery.trim()
        if (!searchActive || trimmed.isEmpty()) {
            emptyList()
        } else {
            filterAndPrioritizePrefixMatches(localSuggestionPool, trimmed, maxRank = 2, limit = 12) { it.title }
        }
    }

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(openError) {
        openError?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearOpenError()
        }
    }

    val searchOpenError by searchViewModel.openError.collectAsStateWithLifecycle()
    LaunchedEffect(searchOpenError) {
        searchOpenError?.let {
            snackbarHostState.showSnackbar(it)
            searchViewModel.clearOpenError()
        }
    }

    LaunchedEffect(searchActive) {
        if (searchActive) searchFocusRequester.requestFocus()
    }

    fun openManga(manga: SManga) {
        viewModel.openManga(manga, onOpenManga)
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbarHostState, Modifier.padding(bottom = dockContentBottomPadding(8.dp))) },
    ) { innerPadding ->
        Box(
            modifier = Modifier.fillMaxSize().screenCanvas().padding(innerPadding),
        ) {
            if (searchActive) {
                val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val searchListState = rememberLazyListState()
                LaunchedEffect(searchResultsGeneration) {
                    if (searchResultsGeneration > 0) searchListState.scrollToItem(0)
                }
                LaunchedEffect(searchListState, searchResults.size, searchHasMore, searchLoading, searchLoadMoreError, searchQuery) {
                    if (searchQuery.isBlank() || !searchHasMore || searchLoading || searchLoadMoreError != null || searchResults.isEmpty()) return@LaunchedEffect
                    snapshotFlow {
                        val info = searchListState.layoutInfo
                        val total = info.totalItemsCount
                        val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
                        total > 0 && lastVisible >= total - 6
                    }
                        .distinctUntilChanged()
                        .filter { it }
                        .collect {
                            searchViewModel.loadMore()
                        }
                }
                val headerContent: @Composable () -> Unit = {
                    ComicKHomeHeader(
                        searchActive = true,
                        searchQuery = searchQuery,
                        searchFocusRequester = searchFocusRequester,
                        onBackFromSearch = {
                            searchActive = false
                            searchViewModel.clearInlineSearch()
                        },
                        onQueryChange = { searchViewModel.setQuery(it) },
                        onSearchSubmit = { searchViewModel.search() },
                        onClearQuery = { searchViewModel.clearInlineSearch() },
                        onSearchIconClick = {},
                        onTitleLongPress = {},
                        onOpenBrowse = onOpenBrowse,
                    )
                }
                // Vysledky hledani jsou kompaktni radky (nahled + nazev + pocet kapitol),
                // stejne jako na ComicK Prochazet (viz ComicKSearchResultRow) - ne mrizka
                // velkych karet, aby se dalo rychle prochazet vic shod najednou, stejne
                // jako to dela vyhledavaci napoveda primo na comick.io.
                LazyColumn(
                    state = searchListState,
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = dockContentBottomPadding()),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item { headerContent() }
                    val showingLocalPreview = searchResults.isEmpty() && localSuggestions.isNotEmpty() && searchError == null
                    if (searchRefreshing || (showingLocalPreview && searchLoading)) {
                        item(key = "search_refreshing_bar") {
                            LinearProgressIndicator(
                                color = Violet,
                                trackColor = Color.Transparent,
                                modifier = Modifier.fillMaxWidth().height(2.dp),
                            )
                        }
                    }
                    when {
                        searchQuery.isBlank() -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.comick_home_search_hint), color = TextSecondary, fontSize = 14.sp)
                            }
                        }
                        showingLocalPreview -> {
                            items(localSuggestions, key = { "local_" + it.sourceId + it.url }) { manga ->
                                ComicKSearchResultRow(
                                    manga = manga,
                                    highlightQuery = searchQuery,
                                    onClick = { searchViewModel.openManga(manga, onOpenManga) },
                                )
                            }
                        }
                        searchLoading && searchResults.isEmpty() -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) { JiyuLoadingIndicator() }
                        }
                        searchError != null && searchResults.isEmpty() -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 32.dp), contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                                    Text(stringResource(R.string.comick_home_load_failed), color = TextSecondary, fontSize = 14.sp)
                                    Text(searchError ?: "", color = TextSecondary.copy(alpha = 0.6f), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp, bottom = 16.dp))
                                    OutlinedButton(onClick = { searchViewModel.search() }) { Text(stringResource(R.string.common_retry), color = Violet) }
                                }
                            }
                        }
                        searchResults.isEmpty() -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.comick_home_empty), color = TextSecondary, fontSize = 14.sp)
                            }
                        }
                        else -> {
                            items(searchResults, key = { it.sourceId + it.url }) { manga ->
                                ComicKSearchResultRow(
                                    manga = manga,
                                    highlightQuery = searchQuery,
                                    onClick = { searchViewModel.openManga(manga, onOpenManga) },
                                )
                            }
                            if (searchLoadMoreError != null) {
                                item(key = "search_footer_error") {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                                    ) {
                                        Text(searchLoadMoreError ?: stringResource(R.string.comick_home_load_failed), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                                        OutlinedButton(onClick = { searchViewModel.retryLoadMore() }) { Text(stringResource(R.string.common_retry), color = Violet) }
                                    }
                                }
                            } else if (searchLoading && !searchRefreshing) {
                                item(key = "search_footer_loading") {
                                    Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                        JiyuLoadingIndicator(size = 24.dp, strokeWidth = 2.dp)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
            val headerContent: @Composable () -> Unit = {
                ComicKHomeHeader(
                    searchActive = false,
                    searchQuery = searchQuery,
                    searchFocusRequester = searchFocusRequester,
                    onBackFromSearch = {},
                    onQueryChange = {},
                    onSearchSubmit = {},
                    onClearQuery = {},
                    onSearchIconClick = { searchActive = true },
                    onTitleLongPress = { showPreferences = true },
                    onOpenBrowse = onOpenBrowse,
                )
            }
            when {
                loading -> Column(Modifier.fillMaxSize()) {
                    headerContent()
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            JiyuLoadingIndicator()
                            Text(stringResource(R.string.comick_home_loading), color = TextSecondary, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                }
                error != null -> Column(Modifier.fillMaxSize()) {
                    headerContent()
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
                            Text(stringResource(R.string.comick_home_load_failed), color = TextSecondary, fontSize = 14.sp)
                            Text(error ?: "", color = TextSecondary.copy(alpha = 0.6f), fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp, bottom = 16.dp))
                            OutlinedButton(onClick = { viewModel.retry() }) { Text(stringResource(R.string.common_retry), color = Violet) }
                        }
                    }
                }
                else -> {
                    val feed = topFeed
                    if (feed == null) {
                        Column(Modifier.fillMaxSize()) {
                            headerContent()
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.comick_home_empty), color = TextSecondary, fontSize = 14.sp)
                            }
                        }
                    } else {
                        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                        val updates by viewModel.updates.collectAsStateWithLifecycle()
                        val updatesOrder by viewModel.updatesOrder.collectAsStateWithLifecycle()
                        val updatesLoading by viewModel.updatesLoading.collectAsStateWithLifecycle()
                        val updatesHasMore by viewModel.updatesHasMore.collectAsStateWithLifecycle()
                        val updatesError by viewModel.updatesError.collectAsStateWithLifecycle()
                        val updatesLoadMoreError by viewModel.updatesLoadMoreError.collectAsStateWithLifecycle()
                        val homeListState = rememberLazyListState()

                        // Aktualizace na Domu uz nejsou oreznuty nahled s "Zobrazit vse" -
                        // uzivatelsky pozadavek: maji se nacitat vsechny, rovnou tady dole,
                        // stejne jako na vlastni zalozce Aktualizace.
                        LaunchedEffect(homeListState, updates.size, updatesHasMore, updatesLoading, updatesLoadMoreError) {
                            if (!updatesHasMore || updatesLoading || updatesLoadMoreError != null || updates.isEmpty()) return@LaunchedEffect
                            snapshotFlow {
                                val info = homeListState.layoutInfo
                                val total = info.totalItemsCount
                                val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
                                total > 0 && lastVisible >= total - 4
                            }
                                .distinctUntilChanged()
                                .filter { it }
                                .collect {
                                    viewModel.loadMoreUpdates()
                                }
                        }

                        LazyColumn(state = homeListState, contentPadding = PaddingValues(bottom = dockContentBottomPadding())) {
                            item { headerContent() }
                            item {
                                val recentlyAddedLabel = stringResource(R.string.comick_home_recently_added)
                                val completedLabel = stringResource(R.string.comick_home_completed)
                                ToggleSection(
                                    leftLabel = recentlyAddedLabel,
                                    rightLabel = completedLabel,
                                    rightSelected = showCompleted,
                                    onToggle = { viewModel.setShowCompleted(it) },
                                    comics = if (showCompleted) feed.completed else feed.recentlyAdded,
                                    onOpenManga = ::openManga,
                                    onViewAll = { onOpenSection(if (showCompleted) "completed" else "recently_added", null, if (showCompleted) completedLabel else recentlyAddedLabel) },
                                )
                            }
                            item {
                                val label = stringResource(R.string.comick_home_popular_new)
                                WindowSection(
                                    title = label,
                                    titleStyle = PopularTitleStyle,
                                    window = popularNewWindow,
                                    onWindowChange = { viewModel.setPopularNewWindow(it) },
                                    comics = feed.popularNew[popularNewWindow].orEmpty(),
                                    onOpenManga = ::openManga,
                                    onViewAll = { onOpenSection("popular_new", popularNewWindow, label) },
                                )
                            }
                            item {
                                val label = stringResource(R.string.comick_home_most_recent_popular)
                                WindowSection(
                                    title = label,
                                    titleStyle = TrendingTitleStyle,
                                    window = mostRecentPopularWindow,
                                    onWindowChange = { viewModel.setMostRecentPopularWindow(it) },
                                    comics = feed.mostRecentPopular[mostRecentPopularWindow].orEmpty(),
                                    onOpenManga = ::openManga,
                                    onViewAll = { onOpenSection("most_recent_popular", mostRecentPopularWindow, label) },
                                )
                            }
                            item {
                                val label = stringResource(R.string.comick_home_recent_reviews)
                                ReviewSection(
                                    reviews = feed.recentReviews,
                                    onOpenManga = ::openManga,
                                    onViewAll = { onOpenSection("recent_reviews", null, label) },
                                )
                            }
                            item {
                                UpdatesFeedHeader(
                                    order = updatesOrder,
                                    onOrderChange = { viewModel.setUpdatesOrder(it) },
                                    onOpenPreferences = { showPreferences = true },
                                )
                            }
                            if (updatesError != null) {
                                item {
                                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                                        Text(stringResource(R.string.comick_home_load_failed), color = TextSecondary, fontSize = 13.sp)
                                        Text(updatesError ?: "", color = TextSecondary.copy(alpha = 0.6f), fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp, bottom = 8.dp))
                                        OutlinedButton(onClick = { viewModel.retryUpdates() }) { Text(stringResource(R.string.common_retry), color = Violet) }
                                    }
                                }
                            } else if (updates.isEmpty() && !updatesLoading) {
                                item {
                                    Text(
                                        stringResource(R.string.comick_home_empty),
                                        color = TextSecondary,
                                        fontSize = 13.sp,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                    )
                                }
                            } else {
                                items(
                                    updates.chunked(2),
                                    key = { pair -> pair.joinToString("|") { it.chapter.sourceId + it.chapter.url } },
                                ) { rowItems ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        rowItems.forEach { update ->
                                            UpdateGridCard(update = update, onClick = { openManga(update.comic) }, modifier = Modifier.weight(1f))
                                        }
                                        if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                            if (updatesLoadMoreError != null) {
                                item(key = "updates_footer_error") {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    ) {
                                        Text(updatesLoadMoreError ?: stringResource(R.string.comick_home_load_failed), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
                                        OutlinedButton(onClick = { viewModel.retryLoadMoreUpdates() }) { Text(stringResource(R.string.common_retry), color = Violet) }
                                    }
                                }
                            } else if (updatesLoading) {
                                item {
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
            if (openingManga != null || searchOpeningManga != null) {
                Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)), contentAlignment = Alignment.Center) {
                    JiyuLoadingIndicator()
                }
            }
        }
    }

    // Jednorazovy tip "dlouhy stisk na nazev ComicK = filtry" - nezavisly flag
    // na onboardingu, ukaze se i uzivatelum na starsi verzi. Pocka na odklepnuti
    // browse tipu z MainScreen (jinak by se dva sheety skladali pres sebe).
    val comickFilterTipShown by viewModel.comickFilterTipShown.collectAsStateWithLifecycle()
    val browseModeTipShown by viewModel.browseModeTipShown.collectAsStateWithLifecycle()
    var showFilterTip by remember { mutableStateOf(false) }
    LaunchedEffect(comickFilterTipShown, browseModeTipShown) {
        if (!comickFilterTipShown && browseModeTipShown) showFilterTip = true
    }
    if (showFilterTip && !showPreferences) {
        FeatureTipSheet(
            title = stringResource(R.string.tip_comick_title),
            body = stringResource(R.string.tip_comick_body),
            icon = TablerIcons.Settings,
            onDismiss = {
                showFilterTip = false
                viewModel.setComickFilterTipShown()
            },
        )
    }

    if (showPreferences) {
        val updatesCountries by viewModel.updatesCountries.collectAsStateWithLifecycle()
        val updatesDemographics by viewModel.updatesDemographics.collectAsStateWithLifecycle()
        val updatesMatureFlags by viewModel.updatesMatureFlags.collectAsStateWithLifecycle()
        val showAdultContent by viewModel.showAdultContent.collectAsStateWithLifecycle()
        ComicKUpdatesPreferencesSheet(
            initialCountries = updatesCountries,
            initialDemographics = updatesDemographics,
            initialMatureFlags = updatesMatureFlags,
            showAdultContent = showAdultContent,
            onDismiss = { showPreferences = false },
            onApply = { countries, demographics, matureFlags ->
                viewModel.setUpdatesPreferences(countries, demographics, matureFlags)
                showPreferences = false
            },
        )
    }
}

@Composable
private fun ComicKHomeHeader(
    searchActive: Boolean,
    searchQuery: String,
    searchFocusRequester: FocusRequester,
    onBackFromSearch: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSearchSubmit: () -> Unit,
    onClearQuery: () -> Unit,
    onSearchIconClick: () -> Unit,
    onTitleLongPress: () -> Unit,
    onOpenBrowse: () -> Unit,
) {
    Column(modifier = Modifier.statusBarsPadding()) {
        if (searchActive) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBackFromSearch) {
                    Icon(TablerIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back), tint = TextPrimary)
                }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .clip(RoundedCornerShape(50.dp))
                        .background(Color.White.copy(alpha = 0.06f))
                        .border(1.dp, if (searchQuery.isNotEmpty()) Violet.copy(alpha = 0.5f) else Color.White.copy(alpha = 0.08f), RoundedCornerShape(50.dp))
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(TablerIcons.Search, contentDescription = null, tint = TextSecondary.copy(alpha = 0.6f), modifier = Modifier.size(16.dp))
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary, fontSize = 14.sp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { onSearchSubmit() }),
                        decorationBox = { inner ->
                            Box(modifier = Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                if (searchQuery.isEmpty()) {
                                    Text(stringResource(R.string.comick_browse_search_placeholder), color = TextSecondary.copy(alpha = 0.5f), fontSize = 14.sp)
                                }
                                inner()
                            }
                        },
                        modifier = Modifier.weight(1f).focusRequester(searchFocusRequester),
                    )
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = onClearQuery) {
                            Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_clear), tint = TextSecondary, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "ComicK",
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp,
                    modifier = Modifier
                        .weight(1f)
                        .pointerInput(Unit) { detectTapGestures(onLongPress = { onTitleLongPress() }) },
                )
                IconButton(onClick = onSearchIconClick) {
                    Icon(TablerIcons.Search, contentDescription = stringResource(R.string.common_search), tint = TextSecondary)
                }
            }
            // Jednotne kompaktni segmenty v obou stylech (drive classic fallback byla
            // velka Material Buttons - 33%+ vyssi nez referencni prepinac).
            GlassSegments(
                stringResource(R.string.comick_home_tab_home), stringResource(R.string.main_screen_tab_browse),
                false, { if (it) onOpenBrowse() }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
    }
}

/** Nadpis sekce ve stylu ComicK webu - gradient text + ikonka ve startovni
 * barve gradientu (sdilena paleta z ui/theme/SectionHeading.kt). */
@Composable
private fun SectionHeader(title: String, style: SectionTitleStyle, onViewAll: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (style.icon != null) {
            Icon(style.icon, contentDescription = null, tint = style.iconTint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            title,
            style = sectionTitleTextStyle(style.brush),
            modifier = Modifier.weight(1f),
        )
        Text(
            stringResource(R.string.comick_home_view_all),
            color = Violet,
            fontSize = 12.sp,
            modifier = Modifier.plainClickable { onViewAll() },
        )
    }
}

@Composable
private fun ToggleSection(
    leftLabel: String,
    rightLabel: String,
    rightSelected: Boolean,
    onToggle: (Boolean) -> Unit,
    comics: List<SManga>,
    onOpenManga: (SManga) -> Unit,
    onViewAll: () -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (useGlassStyle) GlassSegments(
                leftLabel, rightLabel, rightSelected, onToggle, Modifier.weight(1f).padding(end = 8.dp),
            ) else Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                // Web-styl: "Nove pridane" zelene (Clock), "Dokoncene" modre
                // (CircleCheck) - aktivni strana nese gradient, neaktivni ztlumi.
                Icon(
                    TablerIcons.Clock, contentDescription = null,
                    tint = if (!rightSelected) LatestTitleStyle.iconTint else TextSecondary.copy(alpha = 0.4f),
                    modifier = Modifier.size(16.dp),
                )
                if (!rightSelected) {
                    Text(
                        leftLabel,
                        style = sectionTitleTextStyle(LatestTitleStyle.brush),
                        modifier = Modifier.plainClickable { onToggle(false) },
                    )
                } else {
                    Text(
                        leftLabel, color = TextSecondary.copy(alpha = 0.5f),
                        fontWeight = FontWeight.Bold, fontSize = 16.sp,
                        modifier = Modifier.plainClickable { onToggle(false) },
                    )
                }
                Text("/", color = TextSecondary, fontSize = 16.sp)
                if (rightSelected) {
                    Text(
                        rightLabel,
                        style = sectionTitleTextStyle(CompletedTitleStyle.brush),
                        modifier = Modifier.plainClickable { onToggle(true) },
                    )
                } else {
                    Text(
                        rightLabel, color = TextSecondary.copy(alpha = 0.5f),
                        fontWeight = FontWeight.Bold, fontSize = 16.sp,
                        modifier = Modifier.plainClickable { onToggle(true) },
                    )
                }
                Icon(
                    TablerIcons.CircleCheck, contentDescription = null,
                    tint = if (rightSelected) CompletedTitleStyle.iconTint else TextSecondary.copy(alpha = 0.4f),
                    modifier = Modifier.size(15.dp),
                )
            }
            Text(
                stringResource(R.string.comick_home_view_all), color = Violet, fontSize = 12.sp,
                modifier = Modifier.plainClickable { onViewAll() },
            )
        }
        MangaRow(comics, onOpenManga)
    }
}

@Composable
private fun WindowSection(
    title: String,
    titleStyle: SectionTitleStyle,
    window: String,
    onWindowChange: (String) -> Unit,
    comics: List<SManga>,
    onOpenManga: (SManga) -> Unit,
    onViewAll: () -> Unit,
) {
    Column {
        SectionHeader(title, titleStyle, onViewAll)
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf("7" to R.string.comick_home_window_7d, "30" to R.string.comick_home_window_30d, "90" to R.string.comick_home_window_90d).forEach { (value, labelRes) ->
                val selected = window == value
                Text(
                    stringResource(labelRes),
                    color = if (selected) Violet else TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (selected) Violet.copy(alpha = 0.15f) else Color.Transparent)
                        .plainClickable { onWindowChange(value) }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
        MangaRow(comics, onOpenManga)
    }
}

@Composable
private fun MangaRow(comics: List<SManga>, onOpenManga: (SManga) -> Unit) {
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(comics, key = { it.sourceId + it.url }) { manga ->
            ComicKMangaCard(manga = manga, onClick = { onOpenManga(manga) })
        }
    }
}

@Composable
private fun ReviewSection(reviews: List<ReviewItem>, onOpenManga: (SManga) -> Unit, onViewAll: () -> Unit) {
    Column {
        SectionHeader(stringResource(R.string.comick_home_recent_reviews), ReviewsTitleStyle, onViewAll)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(reviews, key = { it.comic.sourceId + it.comic.url + it.content.hashCode() }) { review ->
                ReviewCard(review = review, onClick = { onOpenManga(review.comic) })
            }
        }
    }
}

/**
 * Nadpis + Hot/New přepínač pro Aktualizace přímo na Domů. Feed pod ním se
 * teď načítá celý (nekonečné scrollování ve stejném LazyColumn jako zbytek
 * Domů, viz [ComicKHomeScreen]) - uživatelský požadavek, žádné "Zobrazit vše"
 * omezení, protože už nic dalšího není kam zobrazit.
 */
@Composable
private fun UpdatesFeedHeader(order: String, onOrderChange: (String) -> Unit, onOpenPreferences: () -> Unit) {
    Column {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(TablerIcons.Bolt, contentDescription = null, tint = UpdatesTitleStyle.iconTint, modifier = Modifier.size(16.dp))
            Text(
                stringResource(R.string.comick_home_tab_updates),
                style = sectionTitleTextStyle(UpdatesTitleStyle.brush),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (useGlassStyle) CatalogSegments(
                order == "new", { onOrderChange(if (it) "new" else "hot") }, Modifier.weight(1f),
            ) else UpdatesOrderChip(
                label = stringResource(R.string.source_browse_popular),
                icon = TablerIcons.Flame,
                selectedColor = Color(0xFFF97316),
                selected = order == "hot",
                onClick = { onOrderChange("hot") },
            )
            if (!useGlassStyle) UpdatesOrderChip(
                label = stringResource(R.string.source_browse_latest),
                icon = TablerIcons.Sun,
                selectedColor = Violet,
                selected = order == "new",
                onClick = { onOrderChange("new") },
            )
            if (!useGlassStyle) Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = onOpenPreferences) {
                Icon(TablerIcons.Settings, contentDescription = stringResource(R.string.comick_prefs_button), tint = TextSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun UpdatesOrderChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selectedColor: Color,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(50.dp))
            .background(if (selected) selectedColor.copy(alpha = 0.18f) else Color.Transparent)
            .border(1.dp, if (selected) selectedColor.copy(alpha = 0.5f) else TextSecondary.copy(alpha = 0.15f), RoundedCornerShape(50.dp))
            .plainClickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) selectedColor else TextSecondary, modifier = Modifier.size(14.dp))
        Text(
            label,
            color = if (selected) selectedColor else TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
        )
    }
}

@Composable
internal fun ReviewCard(review: ReviewItem, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .width(220.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, GlowCyan.copy(alpha = 0.2f), RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.4f))
            .plainClickable { onClick() }
            .padding(12.dp),
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF0D1526)),
                ) {
                    if (!review.comic.coverUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = review.comic.coverUrl,
                            contentDescription = review.comic.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Text(
                    review.comic.title, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            if (review.title != null) {
                Text(review.title, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
            }
            Text(review.content, color = TextSecondary, fontSize = 11.sp, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            if (review.authorName != null) {
                Text(stringResource(R.string.comick_home_review_by, review.authorName), color = TextSecondary.copy(alpha = 0.6f), fontSize = 10.sp, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}

/** Stejný vizuální střih jako `GroupScreen.GroupTitleCard`/`SourceBrowseScreen.BrowseMangaCard`, jen fixní šířka pro LazyRow místo mřížky (karty se v kódu nesdílí mezi soubory, zavedená konvence). */
@Composable
internal fun ComicKMangaCard(manga: SManga, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessHigh),
        label = "comick_manga_card_scale",
    )

    var coverFailed by remember(manga.coverUrl) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .width(110.dp)
            .aspectRatio(0.74f)
            .scale(scale)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0D1526))
            .border(1.dp, GlowCyan.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .plainCombinedClickable(interaction) { onClick() },
    ) {
        if (manga.coverUrl.isNullOrBlank() || coverFailed) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(TablerIcons.Book, contentDescription = null, tint = TextSecondary.copy(alpha = 0.3f), modifier = Modifier.size(32.dp))
            }
        } else {
            AsyncImage(
                model = manga.coverUrl,
                contentDescription = manga.title,
                contentScale = ContentScale.Crop,
                onError = { coverFailed = true },
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier.fillMaxWidth().height(56.dp).align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(colors = listOf(Color.Transparent, Color(0xEA070B14)))),
        )
        Text(
            text = manga.title, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 12.sp,
            modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 6.dp, vertical = 5.dp),
        )
    }
}


/** "318.0" -> "318", "318.5" -> "318.5" - stejny vzor jako na detailu titulu. */
private fun chapterNumLabel(n: Float): String =
    if (n == n.toInt().toFloat()) n.toInt().toString() else n.toString()

/**
 * Aktualizace jako mřížka obálek (ComicK styl - uživatelský požadavek "abych
 * viděl lépe ty covery"), místo dřívějších úzkých textových řádků.
 */
@Composable
private fun UpdateGridCard(update: ChapterUpdate, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .plainClickable { onClick() },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.74f)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0D1526)),
        ) {
            if (!update.comic.coverUrl.isNullOrBlank()) {
                AsyncImage(
                    model = update.comic.coverUrl,
                    contentDescription = update.comic.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Ch.${chapterNumLabel(update.chapter.chapterNumber)}",
                color = Violet, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (update.upCount > 0) Text("${update.upCount}▲", color = TextSecondary.copy(alpha = 0.6f), fontSize = 10.sp)
                if (update.commentCount > 0) Text("${update.commentCount}💬", color = TextSecondary.copy(alpha = 0.6f), fontSize = 10.sp)
            }
        }
        Text(relativeTimeLabel(update.chapter.dateUpload), color = TextSecondary.copy(alpha = 0.6f), fontSize = 10.sp, modifier = Modifier.padding(top = 2.dp))
        val groupName = update.chapter.scanlationGroup
        if (!groupName.isNullOrBlank()) {
            Text(groupName, color = TextSecondary.copy(alpha = 0.6f), fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(
            update.comic.title, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 14.sp,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}
