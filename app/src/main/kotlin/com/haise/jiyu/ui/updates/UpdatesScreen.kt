package com.haise.jiyu.ui.updates

import compose.icons.TablerIcons
import compose.icons.tablericons.*


import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.UpdateItem
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.GlassHeading
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.glassCard
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.titleGradient
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.haise.jiyu.ui.theme.screenTitleStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdatesScreen(
    onOpenChapter: (chapterId: String) -> Unit,
    onOpenManga: (mangaId: String) -> Unit,
    viewModel: UpdatesViewModel = hiltViewModel(),
    // embedded = true: vykresluje se uvnitr UpdatesHistoryScreen, ktery uz sam poskytuje
    // statusBarsPadding a pozadi - bez flagu by se oboje zdvojilo.
    embedded: Boolean = false,
) {
    val updates      by viewModel.updates.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val refreshError by viewModel.refreshError.collectAsStateWithLifecycle()
    var showOnlyUnread by rememberSaveable { mutableStateOf(false) }
    val loadedUpdates = updates ?: emptyList()
    val displayedUpdates = if (showOnlyUnread) loadedUpdates.filter { !it.read } else loadedUpdates

    val pullState      = rememberPullToRefreshState()
    val snackbarState  = remember { SnackbarHostState() }
    val scope          = rememberCoroutineScope()

    LaunchedEffect(refreshError) {
        val msg = refreshError ?: return@LaunchedEffect
        scope.launch { snackbarState.showSnackbar(msg) }
        viewModel.clearRefreshError()
    }

    // PullToRefreshBox si sám drží nested scroll i indikátor. Dřív to byl ruční Box +
    // PullToRefreshContainer a dvě LaunchedEffect, které si posílaly stav tam a zpět
    // (`pullState.isRefreshing` -> refresh(), a zpátky `endRefresh()`); od Material3 1.3
    // se stav předává rovnou z ViewModelu a ta smyčka odpadá.
    PullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = { viewModel.refresh() },
        modifier = Modifier.fillMaxSize(),
        state = pullState,
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = isRefreshing,
                modifier = Modifier.align(Alignment.TopCenter).then(if (embedded) Modifier else Modifier.statusBarsPadding()),
                containerColor = NightBlue,
                color = Violet,
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(if (embedded) Modifier else Modifier.screenCanvas().statusBarsPadding()),
        ) {
            // Hlavicka je lambda, protoze se vklada DOVNITR scrollovaneho obsahu - jinak
            // zustava viset nahore a obsah jezdi pod ni. statusBarsPadding je proto na obalu
            // vys: na hlavicce by odscrolovalo pryc s ni a obsah by vjel pod stavovou listu.
            val header: @Composable () -> Unit = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = 16.dp,
                        // Embedded rezim zije pod segmenty Aktivity - velky padding i typografie
                        // cele obrazovky by zde zdvojovaly vizualni hierarchii (audit item 8).
                        vertical = if (embedded) 8.dp else if (useGlassStyle) 4.dp else 16.dp,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!useGlassStyle || !embedded) {
                    if (embedded) {
                        // Zmenseny titulek v embedded rezimu (audit item 8): segmenty nad nim
                        // uz rikaji, kde uzivatel je - velky 24sp titulek obrazovky byl zdvojeny
                        // a rozhasoval zarovnani cele radky. Ne-embedded standalone varianta si
                        // plny titulkovy styl nechava.
                        Text(
                            text = stringResource(R.string.updates_title),
                            color = TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    } else Text(
                        text = stringResource(R.string.updates_title),
                        style = screenTitleStyle(fontSize = 24.sp, letterSpacing = 2.sp),
                    )
                }
                val unreadCount = loadedUpdates.count { !it.read }
                if (unreadCount > 0) {
                    // Badge konzistentne 8dp za titulkem v obou stylech - drive classic mel
                    // 12dp a glass zadny explicitni gap (audit: positioning of the badge).
                    val titleVisible = !useGlassStyle || !embedded
                    if (titleVisible) Spacer(Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .background(Violet.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 10.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = pluralStringResource(R.plurals.updates_new_count, unreadCount, unreadCount),
                            color = if (useGlassStyle) LibraryGlass.tint else Violet,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                // Jeden filter control v obou stylech - glass drive ukazoval textovy prepinac
                // A ikonu vedle sebe (stejna akce dvakrat = vizualni neporadek z auditu).
                // Stav filtru nese tint ikony: fialova = aktivni filtr neprectenych.
                IconButton(onClick = { showOnlyUnread = !showOnlyUnread }) {
                    Icon(
                        TablerIcons.Filter,
                        contentDescription = if (showOnlyUnread) stringResource(R.string.updates_show_all) else stringResource(R.string.updates_unread_only),
                        tint = if (showOnlyUnread) Violet else TextSecondary,
                    )
                }
                if (unreadCount > 0) {
                    IconButton(onClick = { viewModel.markAllRead() }) {
                        Icon(
                            TablerIcons.Checks,
                            contentDescription = stringResource(R.string.updates_mark_all_read),
                            tint = Violet,
                        )
                    }
                }
            }

            }

            if (updates == null) {
                // JIYU-105: Room jeste neemitoval - zobrazit loading, ne falesne prazdne
                // "zadne novinky" (stejny nullable pattern jako JIYU-101 v knihovne).
                header()
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Violet)
                }
            } else if (displayedUpdates.isEmpty()) {
                header()
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (showOnlyUnread) stringResource(R.string.updates_empty_unread) else stringResource(R.string.updates_empty),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                    )
                }
                return@Column
            }

            // JIYU-107: grupy se radi chronologicky podle dateUpload (vstup je
            // discoveredAt-ordered, coz s publikacnim dnem nesouvisi) - viz helper.
            val noDateLabel = stringResource(R.string.updates_no_date)
            val dateFormat = remember { SimpleDateFormat("d. M. yyyy", Locale.getDefault()) }
            val grouped = remember(displayedUpdates, noDateLabel) {
                groupUpdatesByDate(displayedUpdates, noDateLabel) { ts -> dateFormat.format(Date(ts)) }
            }

            LazyColumn(modifier = Modifier.fillMaxSize()) {
                item { header() }
                grouped.forEach { (date, items) ->
                    item(key = "header_$date") {
                        if (useGlassStyle) GlassHeading(
                            date, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        ) else Text(
                            text = date,
                            color = Violet,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        )
                    }
                    items(items, key = { it.chapterId }) { item ->
                        UpdateRow(
                            item = item,
                            sourceName = if (useGlassStyle) viewModel.sourceName(item.sourceId) else "",
                            onDownload = { viewModel.download(item) },
                            onOpenChapter = { onOpenChapter(item.chapterId) },
                            onOpenManga = { onOpenManga(item.mangaId) },
                        )
                    }
                }
                item { Spacer(Modifier.height(dockContentBottomPadding())) }
            }
        }

        SnackbarHost(
            hostState = snackbarState,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = dockContentBottomPadding(8.dp)),
        )
    }
}

@Composable
internal fun UpdateRow(
    item: UpdateItem,
    sourceName: String,
    onDownload: () -> Unit,
    onOpenChapter: () -> Unit,
    onOpenManga: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .glassCard()
            .clickable(onClick = onOpenChapter)
            .padding(horizontal = if (useGlassStyle) 12.dp else 16.dp, vertical = if (useGlassStyle) 10.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = item.coverUrl,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(48.dp, if (useGlassStyle) 66.dp else 48.dp)
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onOpenManga),
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.mangaTitle,
                color = if (item.read) TextSecondary else TextPrimary,
                fontSize = 14.sp,
                fontWeight = if (item.read) FontWeight.Normal else FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = item.chapterName,
                color = if (useGlassStyle && !item.read) LibraryGlass.tint else TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (useGlassStyle) Text(sourceName, color = TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!item.read) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(GlowViolet, RoundedCornerShape(4.dp)),
            )
        }
        if (item.sourceId != "comick") {
            val downloadedTint = if (useGlassStyle) LibraryGlass.tint else Violet
            when (item.downloadStatus) {
                DownloadStatus.DOWNLOADED -> Icon(
                    TablerIcons.CircleCheck, stringResource(R.string.detail_chapter_downloaded),
                    Modifier.padding(12.dp), tint = downloadedTint,
                )
                DownloadStatus.QUEUED, DownloadStatus.DOWNLOADING -> Icon(
                    TablerIcons.Clock, stringResource(if (item.downloadStatus == DownloadStatus.QUEUED) R.string.downloads_manager_queued_status else R.string.downloads_manager_downloading_status),
                    Modifier.padding(12.dp), tint = TextSecondary,
                )
                else -> IconButton(onClick = onDownload) {
                    val retry = item.downloadStatus == DownloadStatus.ERROR
                    Icon(
                        if (retry) TablerIcons.Refresh else TablerIcons.Download,
                        stringResource(if (retry) R.string.common_retry else R.string.common_download),
                        tint = TextSecondary,
                    )
                }
            }
        }
    }
}
