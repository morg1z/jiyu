package com.haise.jiyu.ui.adulthome

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.haise.jiyu.R
import com.haise.jiyu.source.SManga
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.components.buildHighlightedTitle
import com.haise.jiyu.ui.components.plainClickable
import com.haise.jiyu.ui.components.plainCombinedClickable
import com.haise.jiyu.ui.theme.CatalogSegments
import com.haise.jiyu.ui.theme.GlassSegments
import com.haise.jiyu.ui.theme.GlowCyan
import com.haise.jiyu.ui.theme.LatestTitleStyle
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.PopularTitleStyle
import com.haise.jiyu.ui.theme.SectionTitleStyle
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.UpdatesTitleStyle
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.aggregateSectionTitleStyle
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.sectionTitleTextStyle
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.ui.theme.violetGlow
import com.haise.jiyu.util.AggregateSection
import com.haise.jiyu.util.deriveAggregateSections
import com.haise.jiyu.util.isCompletedStatus
import com.haise.jiyu.util.prioritizePrefixMatches
import com.haise.jiyu.util.relativeTimeLabel
import com.haise.jiyu.util.searchPrefixRank
import compose.icons.TablerIcons
import compose.icons.tablericons.ArrowLeft
import compose.icons.tablericons.Bolt
import compose.icons.tablericons.Book
import compose.icons.tablericons.Clock
import compose.icons.tablericons.Flame
import compose.icons.tablericons.Refresh
import compose.icons.tablericons.Search
import compose.icons.tablericons.X

/**
 * 18+ Domů - stejný layout jako ComicKHomeScreen / NovelHomeScreen / ComicHomeScreen:
 * hlavička s lupou (inline hledání), pilly Domů/Katalog, na Domů horizontální sekce
 * Populární/Nejnovější, odvozené sekce a feed Aktualizace (nejnovější kapitoly/galerie
 * ve 2sl. mřížce obálek). Katalog je sjednocená mřížka výhradně napříč 18+ zdroji.
 */
@Composable
fun AdultHomeScreen(
    onOpenEntry: (manga: SManga) -> Unit,
    viewModel: AdultHomeViewModel = hiltViewModel(),
) {
    val items by viewModel.items.collectAsStateWithLifecycle()
    val latestItems by viewModel.latestItems.collectAsStateWithLifecycle()
    val updates by viewModel.updates.collectAsStateWithLifecycle()
    val updatesLoading by viewModel.updatesLoading.collectAsStateWithLifecycle()
    val latestLoading by viewModel.latestLoading.collectAsStateWithLifecycle()
    val showLatest by viewModel.showLatest.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val searching by viewModel.searching.collectAsStateWithLifecycle()
    val activeQuery by viewModel.query.collectAsStateWithLifecycle()
    val failedSources by viewModel.failedSources.collectAsStateWithLifecycle()

    var searchActive by rememberSaveable { mutableStateOf(false) }
    var catalogMode by rememberSaveable { mutableStateOf(false) }
    var searchText by remember { mutableStateOf("") }
    var catalogFilter by remember { mutableStateOf<AdultCatalogFilter?>(null) }
    val searchFocusRequester = remember { FocusRequester() }

    val catalogSnapshot = remember(searchActive) {
        if (searchActive) (items + latestItems).distinctBy { it.key } else emptyList()
    }

    LaunchedEffect(searchActive) {
        if (searchActive) searchFocusRequester.requestFocus()
    }

    LaunchedEffect(searchActive, searchText) {
        if (!searchActive) return@LaunchedEffect
        val trimmed = searchText.trim()
        if (trimmed.isEmpty()) {
            if (activeQuery.isNotEmpty()) viewModel.clearSearch()
        } else if (trimmed.length >= 2 && !trimmed.equals(activeQuery, ignoreCase = true)) {
            kotlinx.coroutines.delay(300)
            viewModel.search(trimmed)
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .screenCanvas()
                .padding(innerPadding),
        ) {
            if (searchActive) {
                LazyColumn(
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        bottom = dockContentBottomPadding(16.dp),
                    ),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item {
                        AdultSearchHeader(
                            query = searchText,
                            focusRequester = searchFocusRequester,
                            onBack = {
                                searchActive = false
                                searchText = ""
                                viewModel.clearSearch()
                            },
                            onQueryChange = { searchText = it },
                            onSubmit = { viewModel.search(searchText) },
                            onClear = {
                                searchText = ""
                                viewModel.clearSearch()
                            },
                        )
                    }
                    val trimmedSearch = searchText.trim()
                    val queryMatchesActive = trimmedSearch.isNotEmpty() && activeQuery.equals(trimmedSearch, ignoreCase = true)
                    val localSuggestions = remember(trimmedSearch, catalogSnapshot) {
                        if (trimmedSearch.isEmpty()) emptyList()
                        else prioritizePrefixMatches(
                            catalogSnapshot.filter { searchPrefixRank(it.representative.title, trimmedSearch) <= 2 },
                            trimmedSearch,
                        ) { it.representative.title }.take(12)
                    }
                    val showingLocalPreview = trimmedSearch.isNotEmpty() &&
                        (!queryMatchesActive || (searching && items.isEmpty())) &&
                        localSuggestions.isNotEmpty()
                    when {
                        trimmedSearch.isEmpty() -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.adult_home_search_hint), color = TextSecondary, fontSize = 14.sp)
                            }
                        }
                        showingLocalPreview -> {
                            if (searching) {
                                item {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                        color = GlowCyan,
                                        trackColor = NightBlue,
                                    )
                                }
                            }
                            items(localSuggestions, key = { "local_" + it.key }) { entry ->
                                AdultSearchResultRow(
                                    entry = entry,
                                    highlightQuery = searchText,
                                    onClick = { onOpenEntry(entry.representative) },
                                )
                            }
                        }
                        (searching && items.isEmpty()) || (trimmedSearch.length >= 2 && !queryMatchesActive) -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                JiyuLoadingIndicator()
                            }
                        }
                        !queryMatchesActive -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.adult_home_search_hint), color = TextSecondary, fontSize = 14.sp)
                            }
                        }
                        items.isEmpty() -> item {
                            Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
                                Text(stringResource(R.string.adult_home_empty), color = TextSecondary, fontSize = 14.sp)
                            }
                        }
                        else -> {
                            if (searching) {
                                item {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                                        color = GlowCyan,
                                        trackColor = NightBlue,
                                    )
                                }
                            }
                            items(items, key = { it.key }) { entry ->
                                AdultSearchResultRow(
                                    entry = entry,
                                    highlightQuery = searchText,
                                    onClick = { onOpenEntry(entry.representative) },
                                )
                            }
                        }
                    }
                }
            } else {
                val headerContent: @Composable () -> Unit = {
                    AdultHomeHeader(
                        catalogMode = catalogMode,
                        onModeChange = { catalogMode = it },
                        onRefresh = { viewModel.loadFeed(force = true) },
                        onSearchClick = { searchActive = true },
                    )
                }
                if (catalogMode) {
                    AdultCatalog(
                        headerContent = headerContent,
                        items = if (showLatest) latestItems else items,
                        showLatest = showLatest,
                        onShowLatest = { viewModel.setShowLatest(it) },
                        loading = loading || latestLoading,
                        failedSources = failedSources,
                        filter = catalogFilter,
                        onClearFilter = { catalogFilter = null },
                        onOpenEntry = onOpenEntry,
                        onRetry = { viewModel.loadFeed(force = true) },
                    )
                } else {
                    AdultHomeFeed(
                        headerContent = headerContent,
                        popular = items,
                        latest = latestItems,
                        showLatest = showLatest,
                        onShowLatest = { viewModel.setShowLatest(it) },
                        popularLoading = loading,
                        latestLoading = latestLoading,
                        updates = updates,
                        updatesLoading = updatesLoading,
                        onOpenEntry = onOpenEntry,
                        onShowAll = { section ->
                            catalogFilter = when (section.kind) {
                                AggregateSection.Kind.COMPLETED -> AdultCatalogFilter.Completed
                                AggregateSection.Kind.GENRE -> section.genre?.let { AdultCatalogFilter.Genre(it.lowercase(), it) }
                                AggregateSection.Kind.LONGEST -> null
                            }
                            catalogMode = true
                        },
                    )
                }
            }
        }
    }
}

// ── Hlavička ────────────────────────────────────────────────────────────────

@Composable
private fun AdultHomeHeader(
    catalogMode: Boolean,
    onModeChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onSearchClick: () -> Unit,
) {
    Column(modifier = Modifier.statusBarsPadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.adult_home_title),
                color = TextPrimary,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onRefresh) {
                Icon(TablerIcons.Refresh, contentDescription = stringResource(R.string.novel_home_retry), tint = TextSecondary)
            }
            IconButton(onClick = onSearchClick) {
                Icon(TablerIcons.Search, contentDescription = stringResource(R.string.common_search), tint = TextSecondary)
            }
        }
        GlassSegments(
            stringResource(R.string.comick_home_tab_home), stringResource(R.string.adult_home_tab_catalog),
            catalogMode, onModeChange, Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun AdultSearchHeader(
    query: String,
    focusRequester: FocusRequester,
    onBack: () -> Unit,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onClear: () -> Unit,
) {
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
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary, fontSize = 14.sp),
                cursorBrush = SolidColor(Violet),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                decorationBox = { inner ->
                    Box(modifier = Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        if (query.isEmpty()) {
                            Text(stringResource(R.string.adult_home_search_hint), color = TextSecondary.copy(alpha = 0.5f), fontSize = 14.sp)
                        }
                        inner()
                    }
                },
                modifier = Modifier.weight(1f).focusRequester(focusRequester),
            )
            if (query.isNotEmpty()) {
                IconButton(onClick = onClear) {
                    Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_clear), tint = TextSecondary, modifier = Modifier.size(15.dp))
                }
            }
        }
    }
}

// ── Domů: sekce + Aktualizace ───────────────────────────────────────────────

private sealed interface AdultCatalogFilter {
    data class Genre(val key: String, val label: String) : AdultCatalogFilter
    object Completed : AdultCatalogFilter
}

private fun AdultCatalogEntry.matchesFilter(filter: AdultCatalogFilter): Boolean = when (filter) {
    is AdultCatalogFilter.Genre -> representative.genres.any { it.trim().lowercase() == filter.key }
    AdultCatalogFilter.Completed -> representative.status?.let { isCompletedStatus(it) } == true
}

@Composable
private fun AdultHomeFeed(
    headerContent: @Composable () -> Unit,
    popular: List<AdultCatalogEntry>,
    latest: List<AdultCatalogEntry>,
    showLatest: Boolean,
    onShowLatest: (Boolean) -> Unit,
    popularLoading: Boolean,
    latestLoading: Boolean,
    updates: List<AdultChapterUpdate>,
    updatesLoading: Boolean,
    onOpenEntry: (SManga) -> Unit,
    onShowAll: (AggregateSection<AdultCatalogEntry>) -> Unit,
) {
    val sections = remember(popular, latest, showLatest) {
        val union = (popular + latest).distinctBy { it.key }
        val heroKeys = (if (showLatest) latest else popular).take(15).map { it.key }.toSet()
        deriveAggregateSections(union, excludeKeys = heroKeys, key = { it.key }) { it.representative }
    }
    LazyColumn(contentPadding = PaddingValues(bottom = dockContentBottomPadding()), modifier = Modifier.fillMaxSize()) {
        item { headerContent() }
        item {
            AdultToggleSection(
                leftLabel = stringResource(R.string.source_browse_popular),
                rightLabel = stringResource(R.string.source_browse_latest),
                rightSelected = showLatest,
                onToggle = onShowLatest,
                entries = (if (showLatest) latest else popular).take(15),
                loading = if (showLatest) latestLoading else popularLoading,
                onOpenEntry = onOpenEntry,
            )
        }
        sections.forEach { section ->
            item(key = "section_${section.kind}_${section.genre}") {
                AdultDerivedSection(
                    title = when (section.kind) {
                        AggregateSection.Kind.COMPLETED -> stringResource(R.string.comick_home_completed)
                        AggregateSection.Kind.LONGEST -> stringResource(R.string.aggregate_section_longest)
                        AggregateSection.Kind.GENRE -> section.genre.orEmpty()
                    },
                    titleStyle = aggregateSectionTitleStyle(section),
                    entries = section.items,
                    onShowAll = if (section.kind == AggregateSection.Kind.LONGEST) null else ({ onShowAll(section) }),
                    onOpenEntry = onOpenEntry,
                )
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(TablerIcons.Bolt, contentDescription = null, tint = UpdatesTitleStyle.iconTint, modifier = Modifier.size(16.dp))
                Text(
                    stringResource(R.string.comick_home_tab_updates),
                    style = sectionTitleTextStyle(UpdatesTitleStyle.brush),
                )
            }
        }
        if (updates.isEmpty() && updatesLoading) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    JiyuLoadingIndicator(size = 20.dp, strokeWidth = 2.dp)
                    Text(
                        stringResource(R.string.adult_home_updates_loading),
                        color = TextSecondary, fontSize = 12.sp,
                        modifier = Modifier.padding(start = 10.dp),
                    )
                }
            }
        } else if (updates.isEmpty() && !latestLoading && !popularLoading) {
            item {
                Text(
                    stringResource(R.string.adult_home_empty),
                    color = TextSecondary, fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        } else {
            items(updates.chunked(2), key = { row -> row.joinToString("|") { it.key } }) { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowItems.forEach { update ->
                        AdultUpdateCard(update = update, onClick = { onOpenEntry(update.manga) }, modifier = Modifier.weight(1f))
                    }
                    if (rowItems.size == 1) Spacer(modifier = Modifier.weight(1f))
                }
            }
            if (updatesLoading) {
                item {
                    Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        JiyuLoadingIndicator(size = 24.dp, strokeWidth = 2.dp)
                    }
                }
            }
        }
    }
}

@Composable
private fun AdultToggleSection(
    leftLabel: String,
    rightLabel: String,
    rightSelected: Boolean,
    onToggle: (Boolean) -> Unit,
    entries: List<AdultCatalogEntry>,
    loading: Boolean,
    onOpenEntry: (SManga) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (useGlassStyle) CatalogSegments(rightSelected, onToggle) else Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    TablerIcons.Flame, contentDescription = null,
                    tint = if (!rightSelected) PopularTitleStyle.iconTint else TextSecondary.copy(alpha = 0.4f),
                    modifier = Modifier.size(16.dp),
                )
                if (!rightSelected) {
                    Text(
                        leftLabel,
                        style = sectionTitleTextStyle(PopularTitleStyle.brush),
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
                        style = sectionTitleTextStyle(LatestTitleStyle.brush),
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
                    TablerIcons.Clock, contentDescription = null,
                    tint = if (rightSelected) LatestTitleStyle.iconTint else TextSecondary.copy(alpha = 0.4f),
                    modifier = Modifier.size(15.dp),
                )
            }
        }
        if (entries.isEmpty() && loading) {
            Box(modifier = Modifier.fillMaxWidth().height(150.dp), contentAlignment = Alignment.Center) {
                JiyuLoadingIndicator(size = 24.dp, strokeWidth = 2.dp)
            }
        } else {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(entries, key = { it.key }) { entry ->
                    AdultSectionCard(entry = entry, onClick = { onOpenEntry(entry.representative) })
                }
            }
        }
    }
}

@Composable
private fun AdultDerivedSection(
    title: String,
    entries: List<AdultCatalogEntry>,
    titleStyle: SectionTitleStyle,
    onShowAll: (() -> Unit)?,
    onOpenEntry: (SManga) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (titleStyle.icon != null) {
                Icon(
                    titleStyle.icon, contentDescription = null,
                    tint = titleStyle.iconTint, modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                title,
                style = sectionTitleTextStyle(titleStyle.brush),
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (onShowAll != null) {
                Text(
                    stringResource(R.string.comick_home_view_all),
                    color = Violet, fontSize = 12.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .plainClickable { onShowAll() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(entries, key = { "${title}_${it.key}" }) { entry ->
                AdultSectionCard(entry = entry, onClick = { onOpenEntry(entry.representative) })
            }
        }
    }
}

// ── Katalog (sjednocená mřížka) ──────────────────────────────────────────────

@Composable
private fun AdultCatalog(
    headerContent: @Composable () -> Unit,
    items: List<AdultCatalogEntry>,
    showLatest: Boolean,
    onShowLatest: (Boolean) -> Unit,
    loading: Boolean,
    failedSources: Int,
    filter: AdultCatalogFilter?,
    onClearFilter: () -> Unit,
    onOpenEntry: (SManga) -> Unit,
    onRetry: () -> Unit,
) {
    val visible = remember(items, filter) {
        if (filter == null) items else items.filter { it.matchesFilter(filter) }
    }
    when {
        visible.isEmpty() && loading -> Column(Modifier.fillMaxSize()) {
            headerContent()
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    JiyuLoadingIndicator()
                    Text(
                        stringResource(R.string.adult_home_loading),
                        color = TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        visible.isEmpty() -> Column(Modifier.fillMaxSize()) {
            headerContent()
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.adult_home_empty), color = TextSecondary, fontSize = 14.sp)
                    Button(onClick = onRetry, modifier = Modifier.padding(top = 16.dp)) {
                        Text(stringResource(R.string.novel_home_retry))
                    }
                }
            }
        }
        else -> LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 110.dp),
            contentPadding = PaddingValues(
                start = 12.dp,
                top = 4.dp,
                end = 12.dp,
                bottom = dockContentBottomPadding(),
            ),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                headerContent()
            }
            item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                if (useGlassStyle) CatalogSegments(showLatest, onShowLatest) else Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        stringResource(R.string.source_browse_popular),
                        color = if (!showLatest) Violet else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (!showLatest) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (!showLatest) Violet.copy(alpha = 0.15f) else Color.Transparent)
                            .plainClickable { onShowLatest(false) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                    Text(
                        stringResource(R.string.source_browse_latest),
                        color = if (showLatest) Violet else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = if (showLatest) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (showLatest) Violet.copy(alpha = 0.15f) else Color.Transparent)
                            .plainClickable { onShowLatest(true) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            if (filter != null) {
                item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Violet.copy(alpha = 0.12f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = when (filter) {
                                is AdultCatalogFilter.Genre -> filter.label
                                AdultCatalogFilter.Completed -> stringResource(R.string.comick_home_completed)
                            },
                            color = Violet, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Icon(
                            TablerIcons.X,
                            contentDescription = stringResource(R.string.common_clear),
                            tint = Violet,
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .plainClickable { onClearFilter() },
                        )
                    }
                }
            }
            if (loading) {
                item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        color = GlowCyan,
                        trackColor = NightBlue,
                    )
                }
            }
            if (failedSources > 0) {
                item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                    Text(
                        pluralStringResource(R.plurals.adult_failed_sources, failedSources, failedSources),
                        color = TextSecondary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(bottom = 6.dp),
                    )
                }
            }
            items(visible, key = { it.key }) { entry ->
                AdultCatalogCard(
                    entry = entry,
                    onClick = { onOpenEntry(entry.representative) },
                )
            }
        }
    }
}

// ── Karty ───────────────────────────────────────────────────────────────────

private fun adultCoverModel(context: android.content.Context, url: String?, referer: String?): ImageRequest =
    ImageRequest.Builder(context)
        .data(url)
        .apply { if (!referer.isNullOrBlank()) addHeader("Referer", referer) }
        .build()

private fun chapterNumLabel(n: Float): String =
    if (n == n.toInt().toFloat()) n.toInt().toString() else n.toString()

@Composable
private fun AdultSectionCard(entry: AdultCatalogEntry, onClick: () -> Unit) {
    Box(modifier = Modifier.width(110.dp)) {
        AdultCatalogCard(entry = entry, onClick = onClick)
    }
}

@Composable
private fun AdultUpdateCard(update: AdultChapterUpdate, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var coverFailed by remember(update.manga.coverUrl) { mutableStateOf(false) }
    Column(
        modifier = modifier.plainClickable { onClick() },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.74f)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF0D1526))
                .border(1.dp, GlowCyan.copy(alpha = 0.2f), RoundedCornerShape(10.dp)),
        ) {
            if (update.manga.coverUrl.isNullOrBlank() || coverFailed) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(TablerIcons.Book, contentDescription = null, tint = TextSecondary.copy(alpha = 0.3f), modifier = Modifier.size(32.dp))
                }
            } else {
                AsyncImage(
                    model = remember(update.manga.coverUrl, update.coverReferer) {
                        adultCoverModel(context, update.manga.coverUrl, update.coverReferer)
                    },
                    contentDescription = update.manga.title,
                    contentScale = ContentScale.Crop,
                    onError = { coverFailed = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Text(
            text = if (update.chapterNumber > 0f) "Ch.${chapterNumLabel(update.chapterNumber)}" else update.chapterName,
            color = Violet, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (update.dateUpload > 0L) {
            Text(relativeTimeLabel(update.dateUpload), color = TextSecondary.copy(alpha = 0.6f), fontSize = 10.sp, modifier = Modifier.padding(top = 2.dp))
        }
        Text(
            update.sourceName, color = TextSecondary.copy(alpha = 0.6f), fontSize = 10.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            update.manga.title, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 14.sp,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun AdultSearchResultRow(entry: AdultCatalogEntry, highlightQuery: String = "", onClick: () -> Unit) {
    val context = LocalContext.current
    var coverFailed by remember(entry.representative.coverUrl) { mutableStateOf(false) }
    val highlightedTitle = remember(entry.representative.title, highlightQuery) {
        buildHighlightedTitle(entry.representative.title, highlightQuery)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .plainClickable { onClick() },
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .width(64.dp)
                .height(90.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF0D1526)),
        ) {
            if (entry.representative.coverUrl.isNullOrBlank() || coverFailed) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(TablerIcons.Book, contentDescription = null, tint = TextSecondary.copy(alpha = 0.3f), modifier = Modifier.size(20.dp))
                }
            } else {
                AsyncImage(
                    model = remember(entry.representative.coverUrl, entry.coverReferer) {
                        adultCoverModel(context, entry.representative.coverUrl, entry.coverReferer)
                    },
                    contentDescription = entry.representative.title,
                    contentScale = ContentScale.Crop,
                    onError = { coverFailed = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Column(modifier = Modifier.padding(start = 12.dp).weight(1f)) {
            Text(
                text = highlightedTitle,
                color = TextPrimary,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = pluralStringResource(R.plurals.adult_on_n_sources, entry.sourceCount, entry.sourceCount),
                color = GlowCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(top = 4.dp),
            )
            if (entry.sourceNames.isNotEmpty()) {
                Text(
                    text = entry.sourceNames.joinToString(" · "),
                    color = TextSecondary.copy(alpha = 0.6f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun AdultCatalogCard(entry: AdultCatalogEntry, onClick: () -> Unit) {
    val manga = entry.representative
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessHigh,
        ),
        label = "adult_card_scale",
    )

    var coverFailed by remember(manga.coverUrl) { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .aspectRatio(0.74f)
            .scale(scale)
            .violetGlow(radius = 14f, alpha = 0.12f)
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF0D1526))
            .border(1.dp, GlowCyan.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .plainCombinedClickable(interaction) { onClick() },
    ) {
        val coverContext = LocalContext.current
        if (manga.coverUrl.isNullOrBlank() || coverFailed) {
            Box(
                modifier = Modifier.fillMaxSize(),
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
            AsyncImage(
                model = remember(manga.coverUrl, entry.coverReferer) {
                    adultCoverModel(coverContext, manga.coverUrl, entry.coverReferer)
                },
                contentDescription = manga.title,
                contentScale = ContentScale.Crop,
                onError = { coverFailed = true },
                modifier = Modifier.fillMaxSize(),
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEA070B14)))),
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 7.dp, vertical = 6.dp),
        ) {
            Text(
                text = manga.title,
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 14.sp,
            )
            if (entry.sourceCount > 1) {
                Text(
                    text = pluralStringResource(R.plurals.adult_on_n_sources, entry.sourceCount, entry.sourceCount),
                    color = GlowCyan,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
