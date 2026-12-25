package com.haise.jiyu.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.MangaChapterCount
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.DeepSpace
import com.haise.jiyu.ui.theme.GlowCyan
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.Pink
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.StyleTogglePencil
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.Warning
import com.haise.jiyu.ui.theme.glassBorder
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.screenTitleStyle
import com.haise.jiyu.ui.theme.violetGlow
import com.haise.jiyu.settings.StylePages
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.Bookmark
import compose.icons.tablericons.ChevronRight
import compose.icons.tablericons.Clock
import compose.icons.tablericons.Flame
import compose.icons.tablericons.Heart
import compose.icons.tablericons.PlayerPlay
import compose.icons.tablericons.Search
import compose.icons.tablericons.X

/**
 * Klasický (pre-redesign, stav před commitem 11de4b3c) dashboard Knihovny portovaný na
 * aktuální datovou vrstvu:
 * - krmí se ze stejných kanonických toků v [LibraryViewModel] (JIYU-35),
 * - rozlišuje načítání od prázdného stavu přes nullable toky (JIYU-101/JIYU-105),
 * - drží jedinou instanci [LazyVerticalGrid] napříč hledáním i karusely, takže vyhledávací
 *   pole při psaní prvního znaku ani při 0 výsledcích neztrácí fokus/IME a scroll přežije
 *   obnovu po process death (JIYU-52),
 * - neobsahuje typové filtry ani vlastní spodní dok (dok je globální v `MainScreen`).
 */
@Composable
internal fun LibraryClassicContent(
    continueReading: List<ContinueReadingItem>?,
    recentlyAdded: List<MangaEntity>?,
    completed: List<MangaEntity>?,
    chapterCounts: Map<String, MangaChapterCount>?,
    libraryCount: Int?,
    favoriteCount: Int?,
    todayReadingMinutes: Int,
    searchQuery: String,
    searchResults: List<MangaEntity>?,
    onSearchQuery: (String) -> Unit,
    onOpenManga: (String) -> Unit,
    onResume: (MangaEntity) -> Unit,
    onOpenBrowse: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenStats: () -> Unit,
    onOpenSection: (LibrarySection) -> Unit,
    onFavorite: (MangaEntity) -> Unit,
    onRemove: (MangaEntity) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .screenCanvas()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
            .statusBarsPadding()
            .imePadding(),
    ) {
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        val emptyMinHeight = (maxHeight - 160.dp).coerceAtLeast(180.dp)

        // Společný scrollovaný kontejner drží hlavičku i při přechodu mezi dashboardem,
        // prázdným hledáním a výsledky — BasicTextField se nerozpojí a nezavře klávesnici.
        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            contentPadding = PaddingValues(bottom = dockContentBottomPadding()),
            modifier = Modifier.fillMaxSize(),
        ) {
            classicFullRow("classic_header") {
                ClassicLibraryHeader(
                    searchQuery = searchQuery,
                    onSearchQuery = onSearchQuery,
                    onOpenSettings = onOpenSettings,
                )
            }

            if (searchQuery.isNotEmpty()) {
                // ── Výsledky hledání (plochý 3sloupcový grid) ─────────────────
                when {
                    searchResults == null -> {
                        // JIYU-105: dokud Room/ViewModel nevrátí první výsledek hledání,
                        // zobraz spinner místo falešného "Nic nenalezeno".
                        classicFullRow("classic_search_loading") {
                            ClassicLoadingBox(Modifier.height(emptyMinHeight))
                        }
                    }
                    searchResults.isEmpty() -> {
                        classicFullRow("classic_search_empty") {
                            ClassicDashboardEmptyState(
                                text = stringResource(R.string.library_nothing_found),
                                subtitle = stringResource(R.string.library_try_different_term),
                                modifier = Modifier.heightIn(min = emptyMinHeight),
                            )
                        }
                    }
                    else -> {
                        val uniqueResults = searchResults.distinctBy { it.id }
                        itemsIndexed(uniqueResults, key = { _, manga -> "classic_search:${manga.id}" }) { index, manga ->
                            // 3 stejně široké karty s 12dp vnějšími okraji a 10dp mezerou mezi sloupci
                            // (součet horizontálních odsazení je pro každý sloupec shodných 14.67dp).
                            val (startPad, endPad) = when (index % 3) {
                                0    -> 12.dp to 2.67.dp
                                1    -> 7.33.dp to 7.33.dp
                                else -> 2.67.dp to 12.dp
                            }
                            val topPad = if (index < 3) 8.dp else 5.dp
                            ClassicSearchResultCard(
                                manga = manga,
                                onClick = { onOpenManga(manga.id) },
                                onLongPress = { onRemove(manga) },
                                modifier = Modifier.padding(start = startPad, end = endPad, top = topPad, bottom = 5.dp),
                            )
                        }
                    }
                }
                return@LazyVerticalGrid
            }

            if (continueReading == null || recentlyAdded == null || completed == null || libraryCount == null) {
                // ── Načítání (JIYU-101/JIYU-105) ─────────────────────────────
                // Room ještě neemitoval — bez této větve by se i uživateli s plnou
                // knihovnou krátce vykreslil falešný prázdný stav "Tvá knihovna čeká".
                classicFullRow("classic_loading") {
                    ClassicLoadingBox(Modifier.height(emptyMinHeight))
                }
                return@LazyVerticalGrid
            }

            if (libraryCount == 0) {
                // ── Prázdný stav — až po potvrzení, že knihovna je opravdu prázdná ──
                classicFullRow("classic_empty") {
                    ClassicEmptyLibraryState(
                        onOpenBrowse = onOpenBrowse,
                        modifier = Modifier.heightIn(min = emptyMinHeight),
                    )
                }
                return@LazyVerticalGrid
            }

            // ── Klasický dashboard: hero karta, statistiky, 3 karusely ───────
            val continueReadingItems = continueReading.distinctBy { it.manga.id }
            val recentlyAddedItems = recentlyAdded.distinctBy { it.id }
            val completedItems = completed.distinctBy { it.id }

            val heroItem = continueReadingItems.firstOrNull()
            if (heroItem != null) {
                classicFullRow("classic_hero") {
                    ClassicHeroContinueReadingCard(
                        item = heroItem,
                        progressPercent = progressPercentFor(heroItem, chapterCounts),
                        onFavoriteToggle = { onFavorite(heroItem.manga) },
                        onOpenDetail = { onOpenManga(heroItem.manga.id) },
                        onContinue = { onResume(heroItem.manga) },
                    )
                }
            }

            classicFullRow("classic_stats") {
                ClassicLibraryStatsRow(
                    libraryCount = libraryCount,
                    favoriteCount = favoriteCount,
                    todayReadingMinutes = todayReadingMinutes,
                    onClick = onOpenStats,
                    modifier = Modifier.padding(top = 14.dp),
                )
            }

            if (continueReadingItems.isNotEmpty()) {
                classicFullRow("classic_carousel_continue") {
                    ClassicCarouselSection(
                        title = stringResource(R.string.library_continue_reading).uppercase(),
                        onShowAll = { onOpenSection(LibrarySection.CONTINUE_READING) },
                    ) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(continueReadingItems, key = { it.manga.id }) { item ->
                                ClassicContinueReadingCard(
                                    item = item,
                                    progressPercent = progressPercentFor(item, chapterCounts),
                                    onOpenDetail = { onOpenManga(item.manga.id) },
                                    onContinue = { onResume(item.manga) },
                                    onLongPress = { onRemove(item.manga) },
                                )
                            }
                        }
                    }
                }
            }

            if (recentlyAddedItems.isNotEmpty()) {
                classicFullRow("classic_carousel_added") {
                    ClassicCarouselSection(
                        title = stringResource(R.string.library_recently_added).uppercase(),
                        onShowAll = { onOpenSection(LibrarySection.RECENTLY_ADDED) },
                    ) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(recentlyAddedItems, key = { it.id }) { manga ->
                                ClassicSimpleMangaCard(
                                    manga = manga,
                                    onClick = { onOpenManga(manga.id) },
                                    onLongPress = { onRemove(manga) },
                                )
                            }
                        }
                    }
                }
            }

            if (completedItems.isNotEmpty()) {
                classicFullRow("classic_carousel_completed") {
                    ClassicCarouselSection(
                        title = stringResource(R.string.library_completed).uppercase(),
                        onShowAll = { onOpenSection(LibrarySection.COMPLETED) },
                    ) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(completedItems, key = { it.id }) { manga ->
                                ClassicSimpleMangaCard(
                                    manga = manga,
                                    onClick = { onOpenManga(manga.id) },
                                    onLongPress = { onRemove(manga) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun LazyGridScope.classicFullRow(key: String, content: @Composable () -> Unit) {
    item(key = key, span = { GridItemSpan(maxLineSpan) }) { content() }
}

@Composable
private fun ClassicLibraryHeader(
    searchQuery: String,
    onSearchQuery: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val active = focused || searchQuery.isNotEmpty()
    val placeholder = stringResource(R.string.library_search_placeholder)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            // Horni padding zde zamerne NENI - nese ho titulkovy radek (12.dp pod
            // stavovou listou, jednotna reference Aktivita).
            .padding(bottom = 8.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // Jednotna metrika titulku jako vsude jinde (24sp/2sp, zacatek na 16.dp) -
            // drive 28sp/6sp + start 8, takze brand skakal pri prepinani tabu.
            Text(
                text = "JIYU",
                style = screenTitleStyle(fontSize = 24.sp, letterSpacing = 2.sp),
                maxLines = 1,
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 12.dp)
                    .semantics { heading() },
            )
            StyleTogglePencil(StylePages.LIBRARY, tint = TextSecondary)
        }

        // Klasické vyhledávací pole (zaoblený obdélník 14 dp, NightBlue, jemný okraj).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(NightBlue.copy(alpha = 0.7f))
                    .then(
                        if (active) Modifier.border(1.dp, GlowViolet.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                        else Modifier.glassBorder(14.dp),
                    )
                    .padding(start = 16.dp, end = if (searchQuery.isEmpty()) 16.dp else 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    TablerIcons.Search,
                    contentDescription = null,
                    tint = if (active) GlowViolet else TextSecondary,
                    modifier = Modifier.size(18.dp),
                )
                BasicTextField(
                    value = searchQuery,
                    onValueChange = onSearchQuery,
                    singleLine = true,
                    interactionSource = interaction,
                    // Odvozeno z MaterialTheme.typography, aby hledání respektovalo zvolený UI font (JIYU-119).
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary, fontSize = 15.sp),
                    cursorBrush = SolidColor(GlowViolet),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    decorationBox = { inner ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 10.dp, vertical = 12.dp),
                        ) {
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = placeholder,
                                    color = TextSecondary,
                                    fontSize = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            inner()
                        }
                    },
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = placeholder },
                )
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQuery("") }) {
                        Icon(
                            TablerIcons.X,
                            contentDescription = stringResource(R.string.common_clear),
                            tint = TextSecondary,
                            modifier = Modifier.size(15.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ClassicLoadingBox(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        JiyuLoadingIndicator(Modifier.progressSemantics())
    }
}

@Composable
private fun ClassicEmptyLibraryState(
    onOpenBrowse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 40.dp, vertical = 16.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(96.dp)
                    .background(NightBlue, CircleShape)
                    .border(1.dp, CardBorder, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TablerIcons.Book,
                    contentDescription = null,
                    tint = TextSecondary,
                    modifier = Modifier.size(44.dp),
                )
            }
            Spacer(Modifier.height(24.dp))
            Text(
                text = stringResource(R.string.library_empty_title),
                style = MaterialTheme.typography.titleLarge,
                color = TextPrimary,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(R.string.library_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 8.dp, bottom = 28.dp),
            )
            Box(
                modifier = Modifier
                    .violetGlow()
                    .background(
                        Brush.linearGradient(listOf(GlowViolet, GlowCyan.copy(alpha = 0.8f))),
                        RoundedCornerShape(14.dp),
                    )
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(role = Role.Button, onClick = onOpenBrowse)
                    .padding(horizontal = 28.dp, vertical = 14.dp),
            ) {
                Text(
                    text = stringResource(R.string.library_browse_manga_button),
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                )
            }
        }
    }
}

@Composable
private fun ClassicDashboardEmptyState(
    text: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 32.dp, vertical = 16.dp),
        ) {
            Icon(TablerIcons.Search, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

@Composable
private fun ClassicHeroContinueReadingCard(
    item: ContinueReadingItem,
    progressPercent: Int?,
    onFavoriteToggle: () -> Unit,
    onOpenDetail: () -> Unit,
    onContinue: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 14.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(TablerIcons.Flame, contentDescription = null, tint = Violet, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.library_continue_reading).uppercase(),
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                color = Violet,
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
            )
            IconButton(onClick = onFavoriteToggle) {
                Icon(
                    imageVector = TablerIcons.Bookmark,
                    contentDescription = if (item.manga.isFavorite) {
                        stringResource(R.string.detail_remove_favorite)
                    } else {
                        stringResource(R.string.detail_add_favorite)
                    },
                    tint = if (item.manga.isFavorite) Pink else TextSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(NightBlue)
                .border(1.dp, CardBorder, RoundedCornerShape(16.dp))
                .clickable(role = Role.Button, onClick = onOpenDetail)
                .padding(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(100.dp)
                    .height(140.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, GlowViolet.copy(alpha = 0.3f), RoundedCornerShape(12.dp)),
            ) {
                AsyncImage(
                    model = item.manga.coverUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Spacer(Modifier.width(14.dp))
            // heightIn(min = 140.dp) + SpaceBetween udrží spodní tlačítko zarovnané s obálkou
            // a při zvětšeném písmu (1.4x) se sloupec přirozeně roztáhne bez oříznutí CTA.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 140.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column {
                    Box(
                        modifier = Modifier
                            .background(GlowViolet.copy(alpha = 0.18f), RoundedCornerShape(50))
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = contentTypeLabel(item.manga.contentType),
                            color = GlowViolet,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = item.manga.title,
                        color = TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = classicChapterLabel(item),
                        color = TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Column(modifier = Modifier.padding(top = 8.dp)) {
                    if (progressPercent != null) {
                        val clamped = progressPercent.coerceIn(0, 100)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(50))
                                .background(CardBorder),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(clamped / 100f)
                                    .fillMaxHeight()
                                    .background(
                                        Brush.horizontalGradient(listOf(GlowViolet, GlowCyan)),
                                        RoundedCornerShape(50),
                                    ),
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.library_percent_read, clamped),
                            color = TextSecondary,
                            fontSize = 11.sp,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 38.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Brush.horizontalGradient(listOf(GlowViolet, GlowCyan)))
                            .clickable(role = Role.Button, onClick = onContinue)
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                TablerIcons.PlayerPlay,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.detail_continue_short),
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ClassicLibraryStatsRow(
    libraryCount: Int?,
    favoriteCount: Int?,
    todayReadingMinutes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(R.string.stats_title),
                onClick = onClick,
            ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ClassicStatBox(
            icon = TablerIcons.Book,
            tint = Violet,
            value = libraryCount?.toString() ?: "\u2013",
            label = stringResource(R.string.library_stats_books),
            modifier = Modifier.weight(1f),
        )
        ClassicStatBox(
            icon = TablerIcons.Heart,
            tint = Pink,
            value = favoriteCount?.toString() ?: "\u2013",
            label = stringResource(R.string.library_stats_favorites),
            modifier = Modifier.weight(1f),
        )
        ClassicStatBox(
            icon = TablerIcons.Clock,
            tint = Warning,
            value = "$todayReadingMinutes",
            unit = stringResource(R.string.library_minutes_short),
            label = stringResource(R.string.library_stats_read_today),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ClassicStatBox(
    icon: ImageVector,
    tint: Color,
    value: String,
    label: String,
    unit: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(NightBlue)
            .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(value, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            if (unit != null) {
                Spacer(Modifier.width(3.dp))
                Text(
                    text = unit,
                    color = TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }
        }
        Text(label, color = TextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ClassicCarouselSection(
    title: String,
    onShowAll: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 18.dp)) {
        Row(
            // Klepnutí bere celý řádek nadpisu, ne jen text "Zobrazit vše".
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(role = Role.Button, onClick = onShowAll)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                color = Violet,
                modifier = Modifier.semantics { heading() },
            )
            Spacer(Modifier.weight(1f))
            Text(stringResource(R.string.library_show_all), color = TextSecondary, fontSize = 12.sp)
            Icon(
                TablerIcons.ChevronRight,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(16.dp),
            )
        }
        content()
    }
}

@Composable
private fun ClassicContinueReadingCard(
    item: ContinueReadingItem,
    progressPercent: Int?,
    onOpenDetail: () -> Unit,
    onContinue: () -> Unit,
    onLongPress: () -> Unit,
) {
    val removeLabel = stringResource(R.string.mylist_remove_from_library)
    val resumeLabel = stringResource(R.string.action_continue_reading)
    Column(
        modifier = Modifier
            .width(130.dp)
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(),
                role = Role.Button,
                onClick = onOpenDetail,
                onLongClick = onLongPress,
                onLongClickLabel = removeLabel,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.74f)
                .violetGlow(radius = 12f, alpha = 0.12f)
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, GlowViolet.copy(alpha = 0.3f), RoundedCornerShape(12.dp)),
        ) {
            AsyncImage(
                model = item.manga.coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEA070B14)))),
            )
            ClassicOutlinedText(
                text = formatClassicChapterNumber(item.lastChapterNumber),
                color = GlowViolet,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp),
            )
            // Malé tlačítko navrch obálky: klepnutí jde rovnou do poslední rozečtené kapitoly,
            // dlouhý stisk i zde nabídne odebrání z knihovny bez navigace.
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(48.dp)
                    .combinedClickable(
                        role = Role.Button,
                        onClickLabel = resumeLabel,
                        onClick = onContinue,
                        onLongClickLabel = removeLabel,
                        onLongClick = onLongPress,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        TablerIcons.PlayerPlay,
                        contentDescription = resumeLabel,
                        tint = Color.White,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            if (progressPercent != null) {
                val clamped = progressPercent.coerceIn(0, 100)
                Text(
                    text = "$clamped %",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 7.dp, bottom = 11.dp),
                )
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(Color.White.copy(alpha = 0.15f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth((progressPercent ?: 0).coerceIn(0, 100) / 100f)
                        .fillMaxHeight()
                        .background(Brush.horizontalGradient(listOf(GlowViolet, GlowCyan))),
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = item.manga.title,
            color = TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = classicChapterLabel(item),
            color = TextSecondary,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Text s plným černým obrysem (8 podložených kopií posunutých o 1dp), aby zůstalo číslo
 * kapitoly čitelné na světlé i pestré obálce. */
@Composable
private fun ClassicOutlinedText(
    text: String,
    color: Color,
    fontSize: TextUnit,
    fontWeight: FontWeight,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        listOf(-1 to -1, 0 to -1, 1 to -1, -1 to 0, 1 to 0, -1 to 1, 0 to 1, 1 to 1).forEach { (dx, dy) ->
            Text(
                text = text,
                color = Color.Black,
                fontSize = fontSize,
                fontWeight = fontWeight,
                modifier = Modifier.offset(dx.dp, dy.dp),
            )
        }
        Text(text = text, color = color, fontSize = fontSize, fontWeight = fontWeight)
    }
}

private fun formatClassicChapterNumber(number: Float?): String =
    number?.let(::formatChapterNumber) ?: "?"

@Composable
private fun classicChapterLabel(item: ContinueReadingItem): String =
    item.lastChapterNumber?.let {
        stringResource(R.string.common_chapter_number, formatChapterNumber(it))
    } ?: item.lastChapterName?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.common_chapter_number, "?")

@Composable
private fun ClassicSimpleMangaCard(
    manga: MangaEntity,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
) {
    val removeLabel = stringResource(R.string.mylist_remove_from_library)
    Column(
        modifier = Modifier
            .width(96.dp)
            .clip(RoundedCornerShape(10.dp))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(),
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongPress,
                onLongClickLabel = removeLabel,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.74f)
                .violetGlow(radius = 10f, alpha = 0.1f)
                .clip(RoundedCornerShape(10.dp))
                .border(1.dp, GlowViolet.copy(alpha = 0.25f), RoundedCornerShape(10.dp)),
        ) {
            AsyncImage(
                model = manga.coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = manga.title,
            color = TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 13.sp,
        )
    }
}

@Composable
internal fun ClassicSearchResultCard(
    manga: MangaEntity,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val removeLabel = stringResource(R.string.mylist_remove_from_library)
    Box(
        modifier = modifier
            .aspectRatio(0.74f)
            .violetGlow(radius = 12f, alpha = 0.12f)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, GlowViolet.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(),
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongPress,
                onLongClickLabel = removeLabel,
            ),
    ) {
        AsyncImage(
            model = manga.coverUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE5070B14)))),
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
    }
}
