package com.haise.jiyu.ui.library

import com.haise.jiyu.ui.components.JiyuLoadingIndicator

import compose.icons.TablerIcons
import compose.icons.tablericons.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.DeepSpace
import com.haise.jiyu.ui.theme.GlowCyan
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.Pink
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.Warning
import com.haise.jiyu.ui.theme.glassBorder
import com.haise.jiyu.ui.theme.screenGradient
import com.haise.jiyu.ui.theme.titleGradient
import com.haise.jiyu.ui.theme.violetGlow

/** Dashboard "Knihovna" - karusely (Pokračovat/Nedávno přidané/Dokončené). Celá filtrovaná knihovna viz [MyListScreen]. */
@Composable
fun LibraryScreen(
    onOpenManga: (String) -> Unit,
    onOpenBrowse: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenChapter: (String) -> Unit = {},
    onOpenStats: () -> Unit = {},
    onOpenSection: (LibrarySection) -> Unit = {},
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val library         by viewModel.library.collectAsStateWithLifecycle()
    val searchQuery      by viewModel.searchQuery.collectAsStateWithLifecycle()
    val continueReading   by viewModel.continueReading.collectAsStateWithLifecycle()
    val recentlyAdded      by viewModel.recentlyAdded.collectAsStateWithLifecycle()
    val completed           by viewModel.completed.collectAsStateWithLifecycle()
    val chapterCounts         by viewModel.chapterCounts.collectAsStateWithLifecycle()
    val libraryCount            by viewModel.libraryCount.collectAsStateWithLifecycle()
    val favoriteCount             by viewModel.favoriteCount.collectAsStateWithLifecycle()
    val todayReadingMinutes        by viewModel.todayReadingMinutes.collectAsStateWithLifecycle()

    // Dlouhý stisk na kartu nabídne odebrání z knihovny - viz RemoveFromLibraryDialog níž.
    var pendingRemoval by remember { mutableStateOf<Pair<String, String>?>(null) }

    Column(modifier = Modifier.fillMaxSize().background(screenGradient).statusBarsPadding()) {
        // ── Header ───────────────────────────────────────────────────────────
        // Hlavička je lambda, protože se vkládá DOVNITŘ scrollovaného obsahu - v každé větvi
        // jiného typu kontejneru. Dřív stála mimo scroll a zůstávala viset nahoře; uživatel
        // si stěžoval, že s ním cestuje a zabírá místo.
        //
        // statusBarsPadding je proto na obalu výš, ne tady: na hlavičce by odscrolovalo pryč
        // s ní a obsah by vjel pod stavovou lištu.
        val header: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(NightBlue, DeepSpace.copy(alpha = 0f))))
                .padding(horizontal = 12.dp)
                .padding(top = 16.dp, bottom = 8.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "JIYU",
                    style = TextStyle(brush = titleGradient, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 6.sp),
                    maxLines = 1,
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                IconButton(onClick = onOpenSettings) {
                    Icon(TablerIcons.Settings, contentDescription = stringResource(R.string.settings_title), tint = TextSecondary)
                }
            }

            // Vyhledávací pole + filtr
            Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 4.dp)
                        // Stejný tvar a styl jako vyhledávací pole na Procházet (zaoblený obdélník 14 dp, NightBlue, jemný okraj).
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(NightBlue.copy(alpha = 0.7f))
                        .then(
                            if (searchQuery.isNotEmpty()) Modifier.border(1.dp, GlowViolet.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                            else Modifier.glassBorder(14.dp)
                        )
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(TablerIcons.Search, contentDescription = null, tint = if (searchQuery.isNotEmpty()) GlowViolet else TextSecondary, modifier = Modifier.size(18.dp))
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { viewModel.setSearchQuery(it) },
                        singleLine = true,
                        textStyle = TextStyle(color = TextPrimary, fontSize = 15.sp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = {}),
                        decorationBox = { inner ->
                            Box(modifier = Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                if (searchQuery.isEmpty()) Text(stringResource(R.string.library_search_placeholder), color = TextSecondary, fontSize = 15.sp)
                                inner()
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setSearchQuery("") }) {
                            Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_clear), tint = TextSecondary, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }
        }
        }

        if (searchQuery.isNotEmpty()) {
            // ── Výsledky hledání (plochý grid) ──────────────────────────────
            val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            if (library.isEmpty()) {
                header()
                DashboardEmptyState(text = stringResource(R.string.library_nothing_found), subtitle = stringResource(R.string.library_try_different_term))
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 16.dp + navBottom),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) { header() }
                    items(library, key = { it.id }) { manga ->
                        SearchResultCard(
                            manga = manga,
                            onClick = { onOpenManga(manga.id) },
                            onLongPress = { pendingRemoval = manga.id to manga.title },
                        )
                    }
                }
            }
        } else if (continueReading == null || recentlyAdded == null || completed == null || libraryCount == null) {
            // ── Nacitani (JIYU-101) ─────────────────────────────────────────
            // Room jeste neemitoval - bez teto vetve by se v tomto okne vykreslil
            // falesny prazdny stav "Tva knihovna ceka" i uzivateli s plnou knihovnou.
            header()
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = GlowViolet)
            }
        } else if (libraryCount == 0) {
            // ── Prázdný stav - az po potvrzeni, ze knihovna je opravdu prazdna ──
            header()
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 40.dp)) {
                    Box(
                        modifier = Modifier.size(96.dp).background(NightBlue, CircleShape).border(1.dp, CardBorder, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(TablerIcons.Book, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(44.dp))
                    }
                    Spacer(Modifier.height(24.dp))
                    Text(stringResource(R.string.library_empty_title), style = MaterialTheme.typography.titleLarge, color = TextPrimary, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    Text(
                        stringResource(R.string.library_empty_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 8.dp, bottom = 28.dp),
                    )
                    Box(
                        modifier = Modifier
                            .violetGlow()
                            .background(Brush.linearGradient(listOf(GlowViolet, GlowCyan.copy(alpha = 0.8f))), RoundedCornerShape(14.dp))
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(onClick = onOpenBrowse)
                            .padding(horizontal = 28.dp, vertical = 14.dp),
                    ) {
                        Text(stringResource(R.string.library_browse_manga_button), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    }
                }
            }
        } else {
            // ── Karusely ─────────────────────────────────────────────────────
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                header()
                val continueReadingItems = continueReading.orEmpty()
                val recentlyAddedItems = recentlyAdded.orEmpty()
                val completedItems = completed.orEmpty()
                val heroItem = continueReadingItems.firstOrNull()
                if (heroItem != null) {
                    HeroContinueReadingCard(
                        item = heroItem,
                        progressPercent = progressPercentFor(heroItem, chapterCounts),
                        onFavoriteToggle = { viewModel.toggleFavorite(heroItem.manga.id, heroItem.manga.isFavorite) },
                        onOpenDetail = { onOpenManga(heroItem.manga.id) },
                        onContinue = {
                            val chapterId = heroItem.manga.lastReadChapterId
                            if (chapterId != null) onOpenChapter(chapterId) else onOpenManga(heroItem.manga.id)
                        },
                    )
                }

                LibraryStatsRow(
                    libraryCount = libraryCount,
                    favoriteCount = favoriteCount,
                    todayReadingMinutes = todayReadingMinutes,
                    onClick = onOpenStats,
                    modifier = Modifier.padding(top = 14.dp),
                )

                if (continueReadingItems.isNotEmpty()) {
                    CarouselSection(
                        title = stringResource(R.string.library_continue_reading),
                        onShowAll = { onOpenSection(LibrarySection.CONTINUE_READING) },
                    ) {
                        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(continueReadingItems, key = { it.manga.id }) { item ->
                                ContinueReadingCard(
                                    item = item,
                                    progressPercent = progressPercentFor(item, chapterCounts),
                                    onOpenDetail = { onOpenManga(item.manga.id) },
                                    onContinue = {
                                        val chapterId = item.manga.lastReadChapterId
                                        if (chapterId != null) onOpenChapter(chapterId) else onOpenManga(item.manga.id)
                                    },
                                    onLongPress = { pendingRemoval = item.manga.id to item.manga.title },
                                )
                            }
                        }
                    }
                }
                if (recentlyAddedItems.isNotEmpty()) {
                    CarouselSection(
                        title = stringResource(R.string.library_recently_added),
                        onShowAll = { onOpenSection(LibrarySection.RECENTLY_ADDED) },
                    ) {
                        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(recentlyAddedItems, key = { it.id }) { manga ->
                                SimpleMangaCard(
                                    manga = manga,
                                    onClick = { onOpenManga(manga.id) },
                                    onLongPress = { pendingRemoval = manga.id to manga.title },
                                )
                            }
                        }
                    }
                }
                if (completedItems.isNotEmpty()) {
                    CarouselSection(
                        title = stringResource(R.string.library_completed),
                        onShowAll = { onOpenSection(LibrarySection.COMPLETED) },
                    ) {
                        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(completedItems, key = { it.id }) { manga ->
                                SimpleMangaCard(
                                    manga = manga,
                                    onClick = { onOpenManga(manga.id) },
                                    onLongPress = { pendingRemoval = manga.id to manga.title },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingRemoval?.let { (mangaId, mangaTitle) ->
        RemoveFromLibraryDialog(
            mangaTitle = mangaTitle,
            onConfirm = { viewModel.removeFromLibrary(mangaId) },
            onDismiss = { pendingRemoval = null },
        )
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
    chapterCounts: Map<String, com.haise.jiyu.data.db.MangaChapterCount>?,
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

@Composable
private fun contentTypeLabel(type: String): String = when (type) {
    "MANHWA" -> stringResource(R.string.mylist_content_manhwa)
    "MANHUA" -> stringResource(R.string.mylist_content_manhua)
    "NOVEL"  -> stringResource(R.string.mylist_content_novel)
    "COMIC"  -> stringResource(R.string.mylist_content_comic)
    else     -> stringResource(R.string.browse_filter_manga)
}

@Composable
private fun DashboardEmptyState(text: String, subtitle: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(TablerIcons.Search, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(text, style = MaterialTheme.typography.titleMedium, color = TextPrimary, fontWeight = FontWeight.Bold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = TextSecondary, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun HeroContinueReadingCard(
    item: ContinueReadingItem,
    progressPercent: Int?,
    onFavoriteToggle: () -> Unit,
    onOpenDetail: () -> Unit,
    onContinue: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 14.dp)) {
        Row(modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(TablerIcons.Flame, contentDescription = null, tint = Violet, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.library_continue_reading),
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                color = Violet,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onFavoriteToggle) {
                Icon(
                    imageVector = TablerIcons.Bookmark,
                    contentDescription = if (item.manga.isFavorite) stringResource(R.string.detail_remove_favorite) else stringResource(R.string.detail_add_favorite),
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
                .clickable(onClick = onOpenDetail)
                .padding(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .width(100.dp)
                    .height(140.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .border(1.dp, GlowViolet.copy(alpha = 0.3f), RoundedCornerShape(12.dp)),
            ) {
                AsyncImage(model = item.manga.coverUrl, contentDescription = item.manga.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Box(
                    modifier = Modifier
                        .background(GlowViolet.copy(alpha = 0.18f), RoundedCornerShape(50))
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                ) {
                    Text(contentTypeLabel(item.manga.contentType), color = GlowViolet, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(8.dp))
                Text(item.manga.title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.common_chapter_number, formatChapterNumber(item.lastChapterNumber)),
                    color = TextSecondary,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.weight(1f))
                if (progressPercent != null) {
                    Box(modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)).background(CardBorder)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progressPercent / 100f)
                                .fillMaxHeight()
                                .background(Brush.horizontalGradient(listOf(GlowViolet, GlowCyan)), RoundedCornerShape(50)),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.library_percent_read, progressPercent), color = TextSecondary, fontSize = 11.sp)
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(38.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Brush.horizontalGradient(listOf(GlowViolet, GlowCyan)))
                        .clickable(onClick = onContinue),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(TablerIcons.PlayerPlay, contentDescription = null, tint = Color.White, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.detail_continue_short), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

/**
 * Kliknutím se otevře [ExtendedStatsScreen]. Bez [onClick] byla ta obrazovka (575 řádků
 * i s vlastním ViewModelem) úplně NEDOSAŽITELNÁ - navigační trasa `Routes.STATS` i
 * callback `onOpenStats` existovaly a byly v NavGraphu správně propojené, jen je nikdo
 * nikdy nezavolal, takže se do statistik nedalo dostat odnikud.
 */
@Composable
private fun LibraryStatsRow(
    libraryCount: Int?,
    favoriteCount: Int?,
    todayReadingMinutes: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp).clickable(onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StatBox(
            icon = TablerIcons.Book,
            tint = Violet,
            value = libraryCount?.toString() ?: "–",
            label = stringResource(R.string.library_stats_books),
            modifier = Modifier.weight(1f),
        )
        StatBox(
            icon = TablerIcons.Heart,
            tint = Pink,
            value = favoriteCount?.toString() ?: "–",
            label = stringResource(R.string.library_stats_favorites),
            modifier = Modifier.weight(1f),
        )
        StatBox(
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
private fun StatBox(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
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
            Text(value, color = TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (unit != null) {
                Spacer(Modifier.width(3.dp))
                Text(unit, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 1.dp))
            }
        }
        Text(label, color = TextSecondary, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun CarouselSection(title: String, onShowAll: () -> Unit, content: @Composable () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 18.dp)) {
        Row(
            // Klepnutí bere celý řádek nadpisu, ne jen text "Zobrazit vše" - ten je malý
            // a šipka vedle něj ještě menší, takže by se do toho muselo trefovat.
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onShowAll)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                color = Violet,
            )
            Spacer(Modifier.weight(1f))
            Text(stringResource(R.string.library_show_all), color = TextSecondary, fontSize = 12.sp)
            Icon(TablerIcons.ChevronRight, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(16.dp))
        }
        content()
    }
}

@Composable
private fun ContinueReadingCard(item: ContinueReadingItem, progressPercent: Int?, onOpenDetail: () -> Unit, onContinue: () -> Unit, onLongPress: () -> Unit) {
    Column(
        modifier = Modifier
            .width(130.dp)
            .clip(RoundedCornerShape(12.dp))
            .pointerInput(Unit) { detectTapGestures(onTap = { onOpenDetail() }, onLongPress = { onLongPress() }) },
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
                contentDescription = item.manga.title,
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
            OutlinedText(
                text = formatChapterNumber(item.lastChapterNumber),
                color = GlowViolet,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopStart).padding(8.dp),
            )
            // Malé tlačítko navrch obálky - klepnutí na zbytek karty otevře detail (viz
            // onOpenDetail výš), tohle jde rovnou do poslední rozečtené kapitoly. Vnořený
            // clickable dostane klepnutí přednostně před rodičovským pointerInputem karty.
            // Dotyková plocha 48dp (a11y minimum) je větší než vizuální kruh (26dp) -
            // ten zůstává vycentrovaný uvnitř, aby se nezměnil vzhled karty.
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .size(48.dp)
                    .clickable(onClick = onContinue),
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
                        contentDescription = stringResource(R.string.action_continue_reading),
                        tint = Color.White,
                        modifier = Modifier.size(13.dp),
                    )
                }
            }
            if (progressPercent != null) {
                Text(
                    text = "$progressPercent %",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 7.dp, bottom = 11.dp),
                )
            }
            Box(modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(4.dp).background(Color.White.copy(alpha = 0.15f))) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth((progressPercent ?: 0) / 100f)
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
            text = "Kapitola ${formatChapterNumber(item.lastChapterNumber)}",
            color = TextSecondary,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Text s plným černým obrysem (8 podložených kopií posunutých o 1dp), ne jen měkký
 * blur stín - na světlé/pestré obálce byl fialový text s pouhým stínem málo čitelný,
 * uzivatelsky pozadavek. Obrys funguje spolehlivě na jakémkoli pozadí. */
@Composable
private fun OutlinedText(text: String, color: Color, fontSize: TextUnit, fontWeight: FontWeight, modifier: Modifier = Modifier) {
    Box(modifier = modifier) {
        listOf(-1 to -1, 0 to -1, 1 to -1, -1 to 0, 1 to 0, -1 to 1, 0 to 1, 1 to 1).forEach { (dx, dy) ->
            Text(text, color = Color.Black, fontSize = fontSize, fontWeight = fontWeight, modifier = Modifier.offset(dx.dp, dy.dp))
        }
        Text(text, color = color, fontSize = fontSize, fontWeight = fontWeight)
    }
}

private fun formatChapterNumber(number: Float?): String {
    if (number == null) return "?"
    return if (number == number.toLong().toFloat()) number.toLong().toString() else number.toString()
}

@Composable
private fun SimpleMangaCard(manga: MangaEntity, onClick: () -> Unit, onLongPress: () -> Unit) {
    Column(
        modifier = Modifier
            .width(96.dp)
            .pointerInput(Unit) { detectTapGestures(onTap = { onClick() }, onLongPress = { onLongPress() }) },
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
                contentDescription = manga.title,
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
internal fun SearchResultCard(manga: MangaEntity, onClick: () -> Unit, onLongPress: () -> Unit) {
    Box(
        modifier = Modifier
            .aspectRatio(0.74f)
            .violetGlow(radius = 12f, alpha = 0.12f)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, GlowViolet.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .pointerInput(Unit) { detectTapGestures(onTap = { onClick() }, onLongPress = { onLongPress() }) },
    ) {
        AsyncImage(model = manga.coverUrl, contentDescription = manga.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(
            modifier = Modifier.fillMaxWidth().height(60.dp).align(Alignment.BottomCenter)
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
            modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 7.dp, vertical = 6.dp),
        )
    }
}
