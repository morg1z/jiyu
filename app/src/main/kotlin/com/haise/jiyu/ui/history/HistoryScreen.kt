package com.haise.jiyu.ui.history

import compose.icons.TablerIcons
import compose.icons.tablericons.*


import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.foundation.clickable
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.GlassHeading
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.titleGradient
import androidx.compose.foundation.layout.navigationBarsPadding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.haise.jiyu.ui.theme.screenTitleStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    onResumeReading: (chapterId: String) -> Unit,
    onOpenManga: (mangaId: String) -> Unit = {},
    viewModel: HistoryViewModel = hiltViewModel(),
    // embedded = true: uvnitr UpdatesHistoryScreen - statusBarsPadding a pozadi uz drzi obal.
    embedded: Boolean = false,
) {
    val groupsNullable by viewModel.groups.collectAsStateWithLifecycle()
    val groups = groupsNullable ?: emptyList()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(if (embedded) Modifier else Modifier.screenCanvas().statusBarsPadding()),
    ) {
        // Hlavicka je lambda, protoze se vklada DOVNITR scrollovaneho obsahu - jinak zustava
        // viset nahore a obsah jezdi pod ni. statusBarsPadding je proto na obalu vys: na
        // hlavicce by odscrolovalo pryc s ni a obsah by vjel pod stavovou listu.
        val header: @Composable () -> Unit = {
        Column {
        if (!useGlassStyle || !embedded) Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = if (embedded) 8.dp else 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Zmenseny titulek v embedded rezimu - stejne jako Updates (audit item 8).
            if (embedded) Text(
                text = stringResource(R.string.history_title),
                color = TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            ) else Text(
                text = stringResource(R.string.history_title),
                style = screenTitleStyle(fontSize = 24.sp, letterSpacing = 2.sp),
                modifier = Modifier.weight(1f),
            )
            if (groups.isNotEmpty() || searchQuery.isNotBlank()) {
                IconButton(onClick = { viewModel.clearAll() }) {
                    Icon(TablerIcons.Trash, contentDescription = stringResource(R.string.history_clear_all), tint = TextSecondary)
                }
            }
        }

        // Search bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = if (useGlassStyle) 12.dp else 4.dp)
                .then(
                    if (useGlassStyle) Modifier.glassPanel(RoundedCornerShape(14.dp)).heightIn(min = 46.dp)
                    else Modifier.clip(RoundedCornerShape(12.dp)).background(NightBlue.copy(alpha = 0.6f))
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(TablerIcons.Search, contentDescription = null, tint = TextSecondary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            BasicTextField(
                value = searchQuery,
                onValueChange = { viewModel.setSearchQuery(it) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = TextPrimary, fontSize = 14.sp),
                cursorBrush = SolidColor(Violet),
                decorationBox = { inner ->
                    if (searchQuery.isEmpty()) Text(stringResource(R.string.history_search_placeholder), color = TextSecondary, fontSize = 14.sp)
                    inner()
                },
            )
            if (searchQuery.isNotEmpty()) {
                IconButton(onClick = { viewModel.setSearchQuery("") }) {
                    Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_clear), tint = TextSecondary, modifier = Modifier.size(16.dp))
                }
            }
            if (useGlassStyle && embedded && (groups.isNotEmpty() || searchQuery.isNotBlank())) {
                IconButton(onClick = { viewModel.clearAll() }) {
                    Icon(TablerIcons.Trash, stringResource(R.string.history_clear_all), tint = TextSecondary)
                }
            }
        }

        }
        }

        if (groupsNullable == null) {
            // JIYU-105: Room jeste neemitoval - loading misto falesne prazdne historie.
            header()
            Box(modifier = Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = GlowViolet)
            }
        } else if (groups.isEmpty()) {
            header()
            Box(modifier = Modifier.fillMaxSize().navigationBarsPadding(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 40.dp),
                ) {
                    Icon(
                        TablerIcons.Book,
                        contentDescription = null,
                        tint = GlowViolet.copy(alpha = 0.4f),
                        modifier = Modifier.size(64.dp),
                    )
                    Spacer(Modifier.height(20.dp))
                    Text(
                        if (searchQuery.isNotBlank()) stringResource(R.string.history_empty_search_title) else stringResource(R.string.history_empty_title),
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        if (searchQuery.isNotBlank()) stringResource(R.string.history_empty_search_subtitle) else stringResource(R.string.history_empty_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                item { header() }
                groups.forEach { group ->
                    item {
                        if (useGlassStyle) GlassHeading(
                            group.label, Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        ) else Text(
                            text = group.label,
                            color = TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.sp,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                        )
                    }
                    items(
                        items = group.items,
                        // KRITICKE: key musi byt autoincrement `id`, ne chapterId - historie je
                        // eventova (JIYU-22), takze opakovane precteni stejne kapitoly vytvori
                        // v seznamu dva radky se shodnym chapterId a LazyColumn padne na
                        // "Key was already used" (repro: precist si dvakrat totuz kapitolu).
                        key = { it.id },
                    ) { entry ->
                        val accent = LibraryGlass.highlight
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (useGlassStyle) {
                                Text(formatTime(entry.readAt), color = TextSecondary, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp))
                            }
                            HistoryEntryRow(
                                entry = entry,
                                modifier = if (!useGlassStyle) Modifier else Modifier.drawBehind {
                                    val point = Offset(0f, size.height / 2)
                                    drawLine(accent.copy(.32f), Offset.Zero, Offset(0f, size.height), 1.dp.toPx())
                                    drawCircle(accent, 3.5.dp.toPx(), point)
                                },
                                onResume = { onResumeReading(entry.chapterId) },
                                onOpenManga = { onOpenManga(entry.mangaId) },
                                onDelete = { viewModel.deleteEntry(entry) },
                            )
                        }
                    }
                }
                item { Spacer(Modifier.height(dockContentBottomPadding())) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryEntryRow(
    entry: ReadHistoryEntity,
    modifier: Modifier,
    onResume: () -> Unit,
    onOpenManga: () -> Unit = {},
    onDelete: () -> Unit,
) {
    // `confirmValueChange` se tu používalo jako UDÁLOST ("smaž a povol"), i když je to veto -
    // od Material3 1.4 je zastaralé právě proto, že se takhle zneužívalo. Mazání se teď váže
    // na dokončené gesto; `reset()` vrátí řádek zpátky, kdyby položka ze seznamu nezmizela
    // (jinak by po smazání zůstal viset prázdný odsunutý řádek).
    val dismissState = rememberSwipeToDismissBoxState()
    LaunchedEffect(dismissState.currentValue) {
        if (dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
            onDelete()
            dismissState.reset()
        }
    }

    SwipeToDismissBox(
        modifier = modifier,
        state = dismissState,
        enableDismissFromStartToEnd = false,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF8B0000).copy(alpha = 0.6f)),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    TablerIcons.Trash,
                    contentDescription = stringResource(R.string.common_delete),
                    tint = Color.White,
                    modifier = Modifier.padding(end = 20.dp),
                )
            }
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .then(
                    if (useGlassStyle) Modifier.glassPanel(RoundedCornerShape(14.dp))
                    else Modifier.clip(RoundedCornerShape(12.dp)).background(NightBlue.copy(alpha = 0.6f))
                )
                .clickable { onResume() }
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
                AsyncImage(
                    model = entry.coverUrl,
                    contentDescription = entry.mangaTitle,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(48.dp, 68.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenManga),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.mangaTitle,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = entry.chapterName,
                        color = TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    if (!useGlassStyle) Text(
                        text = formatTime(entry.readAt),
                        color = TextSecondary.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (useGlassStyle) Icon(TablerIcons.PlayerPlay, null, Modifier.size(19.dp), LibraryGlass.tint)
            }
    }
}

private fun formatTime(millis: Long): String {
    val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    return fmt.format(Date(millis))
}
