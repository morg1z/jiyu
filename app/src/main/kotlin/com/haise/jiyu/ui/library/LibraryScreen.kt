package com.haise.jiyu.ui.library

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.MangaChapterCount
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.settings.LibraryLayoutMode
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.theme.DeepSpace
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.screenCanvas
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.Search

/** Dashboard knihovny (nový / klasický dle nastavení vzhledu). Kategorizace, řazení a hromadné akce zůstávají v [MyListScreen]. */
@Composable
fun LibraryScreen(
    onOpenManga: (String) -> Unit,
    onOpenBrowse: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenChapter: (String) -> Unit = {},
    onOpenStats: () -> Unit = {},
    onOpenSection: (LibrarySection, String) -> Unit = { _, _ -> },
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val layoutMode by viewModel.libraryLayoutMode.collectAsStateWithLifecycle()
    val chapterCounts by viewModel.chapterCounts.collectAsStateWithLifecycle()
    val query by viewModel.searchQuery.collectAsStateWithLifecycle()
    // JIYU-52: potvrzení odebrání z knihovny přežije rotaci i process death.
    var pendingRemovalId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingRemovalTitle by rememberSaveable { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    BackHandler(enabled = query.isNotEmpty()) {
        focus.clearFocus()
        viewModel.setSearchQuery("")
    }

    val onResume: (MangaEntity) -> Unit = { manga ->
        manga.lastReadChapterId?.let(onOpenChapter) ?: onOpenManga(manga.id)
    }
    val onFavorite: (MangaEntity) -> Unit = { viewModel.toggleFavorite(it.id, it.isFavorite) }
    val onRemove: (MangaEntity) -> Unit = { manga ->
        pendingRemovalId = manga.id
        pendingRemovalTitle = manga.title
    }

    when (layoutMode) {
        null -> LibraryLoading(Modifier.fillMaxSize())
        LibraryLayoutMode.CLASSIC -> {
            val continueReading by viewModel.continueReading.collectAsStateWithLifecycle()
            val recentlyAdded by viewModel.recentlyAdded.collectAsStateWithLifecycle()
            val completed by viewModel.completed.collectAsStateWithLifecycle()
            val libraryCount by viewModel.libraryCount.collectAsStateWithLifecycle()
            val favoriteCount by viewModel.favoriteCount.collectAsStateWithLifecycle()
            val todayReadingMinutes by viewModel.todayReadingMinutes.collectAsStateWithLifecycle()
            val classicResults = if (query.isNotEmpty()) {
                viewModel.classicSearchResults.collectAsStateWithLifecycle(initialValue = null).value
            } else null

            LibraryClassicContent(
                continueReading = continueReading,
                recentlyAdded = recentlyAdded,
                completed = completed,
                chapterCounts = chapterCounts,
                libraryCount = libraryCount,
                favoriteCount = favoriteCount,
                todayReadingMinutes = todayReadingMinutes,
                searchQuery = query,
                searchResults = classicResults,
                onSearchQuery = viewModel::setSearchQuery,
                onOpenManga = onOpenManga,
                onResume = onResume,
                onOpenBrowse = onOpenBrowse,
                onOpenSettings = onOpenSettings,
                onOpenStats = onOpenStats,
                onOpenSection = { section -> onOpenSection(section, "ALL") },
                onFavorite = onFavorite,
                onRemove = onRemove,
            )
        }
        else -> {
            val dashboard by viewModel.dashboard.collectAsStateWithLifecycle()
            val type by viewModel.contentTypeFilter.collectAsStateWithLifecycle()
            // No need to fetch and sort every book just to display the shelves.
            val results = if (query.isNotEmpty()) {
                viewModel.libraryResults.collectAsStateWithLifecycle(initialValue = null).value
            } else null

            LibraryContent(
                dashboard = dashboard,
                chapterCounts = chapterCounts,
                query = query,
                results = results,
                type = type,
                onQuery = viewModel::setSearchQuery,
                onType = viewModel::setContentTypeFilter,
                onOpenManga = onOpenManga,
                onResume = onResume,
                onOpenBrowse = onOpenBrowse,
                onOpenSettings = onOpenSettings,
                onOpenStats = onOpenStats,
                onOpenSection = onOpenSection,
                onFavorite = onFavorite,
                onRemove = onRemove,
            )
        }
    }

    val removalId = pendingRemovalId
    val removalTitle = pendingRemovalTitle
    if (removalId != null && removalTitle != null) {
        RemoveFromLibraryDialog(
            mangaTitle = removalTitle,
            onConfirm = { viewModel.removeFromLibrary(removalId) },
            onDismiss = {
                pendingRemovalId = null
                pendingRemovalTitle = null
            },
        )
    }
}

@Composable
internal fun LibraryContent(
    dashboard: LibraryDashboard?,
    chapterCounts: Map<String, MangaChapterCount>?,
    query: String,
    results: List<MangaEntity>?,
    type: String,
    onQuery: (String) -> Unit,
    onType: (String) -> Unit,
    onOpenManga: (String) -> Unit,
    onResume: (MangaEntity) -> Unit,
    onOpenBrowse: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStats: () -> Unit,
    onOpenSection: (LibrarySection, String) -> Unit,
    onFavorite: (MangaEntity) -> Unit,
    onRemove: (MangaEntity) -> Unit,
) {
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // Jedine centralni platno pro celou appku (screenCanvas) - drivejsi vlastni gradient
    // knihovny (LibraryGlass.canvas + edge lerp) se tonalne rozchazel se zbytkem tabu,
    // takze pri prepinani obrazovek "blikal" jas pozadi, hlavne v zone statusove listy.
    Box(
        Modifier.fillMaxSize().screenCanvas()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .statusBarsPadding().imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        BoxWithConstraints(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
            val columns = (maxWidth / 120.dp).toInt().coerceAtLeast(3)
            val bookWidth = (maxWidth - 32.dp - 10.dp * (columns - 1)) / columns
            val emptyHeight = (maxHeight - 160.dp).coerceAtLeast(180.dp)

            // Keep the same scrollable text field and IME across the first
            // keystroke, zero matches and clearing the query.
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                contentPadding = PaddingValues(bottom = dockContentBottomPadding()),
                modifier = Modifier.fillMaxSize(),
            ) {
                fullRow("header") { LibraryHeader(query, onQuery) }
                if (query.isNotEmpty()) {
                    fullRow("filters") { LibraryFilters(type, onType) }
                    when {
                        results == null -> fullRow("loading") { LibraryLoading(Modifier.height(emptyHeight)) }
                        results.isEmpty() -> fullRow("no-results") {
                            LibraryMessage(
                                title = stringResource(R.string.library_nothing_found),
                                subtitle = stringResource(R.string.library_try_different_term),
                                modifier = Modifier.heightIn(min = emptyHeight),
                            )
                        }
                        else -> {
                            val rows = results.chunked(columns)
                            items(rows, span = { GridItemSpan(maxLineSpan) }, key = { "row_${it.first().id}" }) { rowItems ->
                                Row(
                                    modifier = Modifier
                                        .animateItem()
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 5.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    rowItems.forEach { manga ->
                                        ShelfBook(
                                            manga = manga,
                                            modifier = Modifier.weight(1f),
                                            onOpen = { onOpenManga(manga.id) },
                                            onRemove = { onRemove(manga) },
                                        )
                                    }
                                    repeat(columns - rowItems.size) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                    return@LazyVerticalGrid
                }
                if (dashboard == null) {
                    fullRow("loading") { LibraryLoading(Modifier.height(emptyHeight)) }
                    return@LazyVerticalGrid
                }
                if (dashboard.libraryCount == 0) {
                    fullRow("empty") {
                        LibraryMessage(
                            title = stringResource(R.string.library_empty_title),
                            subtitle = stringResource(R.string.library_empty_subtitle),
                            onBrowse = onOpenBrowse,
                            modifier = Modifier.heightIn(min = emptyHeight),
                        )
                    }
                    return@LazyVerticalGrid
                }
                dashboard.current?.let { current ->
                    fullRow("continue") {
                        Column(Modifier.padding(top = 10.dp)) {
                            LibraryHeading(
                                title = stringResource(R.string.library_continue_reading),
                                onClick = { onOpenSection(LibrarySection.CONTINUE_READING, "ALL") },
                                showAll = false,
                            )
                            HeroContinueReadingCard(
                                item = current,
                                progressPercent = progressPercentFor(current, chapterCounts),
                                onFavoriteToggle = { onFavorite(current.manga) },
                                onOpenDetail = { onOpenManga(current.manga.id) },
                                onContinue = { onResume(current.manga) },
                            )
                        }
                    }
                }
                fullRow("stats") {
                    Column(Modifier.padding(top = 17.dp, bottom = 12.dp)) {
                        LibraryStatsRow(dashboard.libraryCount, dashboard.favoriteCount, dashboard.minutes, onOpenStats)
                    }
                }
                fullRow("filters") { LibraryFilters(type, onType) }
                val shelves = dashboard.shelves
                if (shelves.recent.isNotEmpty()) {
                    fullRow("recent:${shelves.type}") {
                        LibraryCarousel(
                            section = LibrarySection.CONTINUE_READING,
                            onShowAll = { onOpenSection(LibrarySection.CONTINUE_READING, shelves.type) },
                        ) {
                            items(shelves.recent, key = { it.manga.id }) { item ->
                                ShelfBook(
                                    manga = item.manga,
                                    reading = item,
                                    progress = progressPercentFor(item, chapterCounts),
                                    modifier = Modifier.width(bookWidth),
                                    onOpen = { onOpenManga(item.manga.id) },
                                    onResume = { onResume(item.manga) },
                                    onRemove = { onRemove(item.manga) },
                                )
                            }
                        }
                    }
                }
                fun books(section: LibrarySection, titles: List<MangaEntity>) {
                    if (titles.isEmpty()) return
                    fullRow("${section.name}:${shelves.type}") {
                        LibraryCarousel(section, onShowAll = { onOpenSection(section, shelves.type) }) {
                            items(titles, key = { it.id }) { manga ->
                                ShelfBook(
                                    manga = manga,
                                    modifier = Modifier.width(bookWidth),
                                    onOpen = { onOpenManga(manga.id) },
                                    onRemove = { onRemove(manga) },
                                )
                            }
                        }
                    }
                }
                books(LibrarySection.RECENTLY_ADDED, shelves.added)
                books(LibrarySection.COMPLETED, shelves.completed)
                if (shelves.added.isEmpty() && shelves.recent.isEmpty() && shelves.completed.isEmpty()) {
                    fullRow("type-empty") {
                        LibraryMessage(stringResource(R.string.library_type_empty), Modifier.heightIn(min = 150.dp))
                    }
                }
            }
            // Soften the viewport edge above the dock. At rest the last row
            // can scroll entirely above this fade, including its touch targets.
            Spacer(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(20.dp)
                    .background(Brush.verticalGradient(0f to DeepSpace.copy(alpha = 0f), 0.75f to DeepSpace, 1f to DeepSpace)),
            )
        }
    }
}

private fun LazyGridScope.fullRow(key: String, content: @Composable () -> Unit) {
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }
}

@Composable
private fun LibraryLoading(modifier: Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        JiyuLoadingIndicator(Modifier.progressSemantics())
    }
}

@Composable
private fun LibraryMessage(title: String, modifier: Modifier, subtitle: String? = null, onBrowse: (() -> Unit)? = null) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(if (onBrowse != null) TablerIcons.Book else TablerIcons.Search, null, Modifier.size(36.dp), LibraryGlass.tint)
        Spacer(Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = LibraryGlass.ink, textAlign = TextAlign.Center)
        if (subtitle != null) {
            Spacer(Modifier.height(5.dp))
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = LibraryGlass.muted, textAlign = TextAlign.Center)
        }
        if (onBrowse != null) {
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.library_browse_manga_button),
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color.White,
                modifier = Modifier.glassPanel(RoundedCornerShape(14.dp), LibraryGlass.accentFill(1f), LibraryGlass.accentRim)
                    .clickable(role = Role.Button, onClick = onBrowse)
                    .padding(horizontal = 24.dp, vertical = 12.dp),
            )
        }
    }
}

/**
 * % na kartě "Pokračovat ve čtení" = průběh v POSLEDNÍ rozečtené kapitole (pod titulkem je
 * "Kapitola N", takže číslo musí vyjadřovat, jak daleko v té kapitole čtenář je - dřív tu byl
 * hrubý podíl přečtených kapitol celé série a po jedné přečtené stránce poslední kapitoly
 * ukazoval 100 %; nahlášený bug). `lastPageRead` je 0-based index -> +1 stránka.
 *
 * Bez známého počtu stranek (staré záznamy z dob, kdy se verifiedPageCount ještě neukládal)
 * se vrať na dřívější podíl přečtených kapitol - lepší odhad než 0 %.
 */
internal fun progressPercentFor(
    item: ContinueReadingItem,
    chapterCounts: Map<String, MangaChapterCount>?,
): Int? {
    if (item.lastChapterRead == true) return 100
    val pageCount = item.lastPageCount ?: 0
    if (pageCount > 0) {
        val lastPage = item.lastPageRead ?: 0
        // Rozctena kapitola nemuze ukazat 100 % - to patri jen read=true (viz vyse).
        return ((lastPage + 1).toFloat() / pageCount.toFloat() * 100f).toInt().coerceIn(0, 99)
    }
    // Fallback pres pomer prectenych kapitol potrebuje atomicky counts par. null mapa
    // = jeste nenacteno -> null procento (unknown), NE 0 - nula je platna hodnota
    // "nic precteno" a nesmi se vykreslit, dokud ji data nepotvrdi (JIYU-21).
    val counts = chapterCounts ?: return null
    val total = counts[item.manga.id]?.total ?: 0
    if (total <= 0) return 0
    val unread = counts[item.manga.id]?.unread ?: 0
    val read = (total - unread).coerceAtLeast(0)
    return ((read.toFloat() / total.toFloat()) * 100f).toInt().coerceIn(0, 100)
}
