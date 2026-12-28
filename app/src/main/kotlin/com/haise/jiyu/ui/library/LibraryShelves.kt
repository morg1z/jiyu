package com.haise.jiyu.ui.library

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.ui.theme.Accent
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.JiyuMotion
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.choiceShape
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.pressFeedback
import com.haise.jiyu.ui.theme.themedSurface
import com.haise.jiyu.ui.theme.useGlassStyle
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.FileText
import compose.icons.tablericons.LayoutGrid
import compose.icons.tablericons.News
import compose.icons.tablericons.Notebook
import compose.icons.tablericons.PlayerPlay
import compose.icons.tablericons.Stack
import kotlinx.coroutines.launch

private data class ShelfFilter(val type: String, val icon: ImageVector, val label: Int)

private val filters = listOf(
    ShelfFilter("ALL", TablerIcons.LayoutGrid, R.string.common_all),
    ShelfFilter("MANGA", TablerIcons.Book, R.string.browse_filter_manga),
    ShelfFilter("MANHWA", TablerIcons.Stack, R.string.mylist_content_manhwa),
    ShelfFilter("MANHUA", TablerIcons.Notebook, R.string.mylist_content_manhua),
    ShelfFilter("NOVEL", TablerIcons.FileText, R.string.mylist_content_novel),
    ShelfFilter("COMIC", TablerIcons.News, R.string.mylist_content_comic),
)

@Composable
internal fun contentTypeLabel(type: String): String =
    stringResource(filters.firstOrNull { it.type == type }?.label ?: R.string.browse_filter_manga)

@Composable
internal fun LibraryFilters(selected: String, onSelect: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 13.dp)) {
        // Four primary shortcuts fit the phone. Novels and comics are a swipe
        // away; long translations or larger fonts scroll rather than truncate.
        val visible = if (maxWidth >= 540.dp) filters.size else 4
        val slot = (maxWidth - 8.dp * (visible - 1)) / visible
        Row(
            Modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            filters.forEach { filter ->
                val width = when (filter.type) {
                    "ALL" -> slot - 10.dp
                    "MANHWA", "MANHUA" -> slot + 5.dp
                    else -> slot
                }
                val requester = remember { BringIntoViewRequester() }
                val source = remember { MutableInteractionSource() }
                val active = selected == filter.type
                val fill = animateFloatAsState(if (active) 1f else 0f, JiyuMotion.feedback, label = "shelf filter")
                val activeOverlay = if (useGlassStyle) {
                    Modifier.glassPanel(choiceShape, LibraryGlass.accentFill(0.9f), LibraryGlass.accentRim)
                } else {
                    Modifier.clip(choiceShape).background(GlowViolet)
                }
                Box(
                    Modifier.bringIntoViewRequester(requester).pressFeedback(source)
                        .selectable(
                            selected = active, role = Role.RadioButton, interactionSource = source, indication = null,
                            onClick = {
                                onSelect(filter.type)
                                scope.launch { requester.bringIntoView() }
                            },
                        )
                        .padding(vertical = 9.dp).themedSurface(choiceShape),
                ) {
                    Box(Modifier.matchParentSize().graphicsLayer { alpha = fill.value }.then(activeOverlay))
                    val baseInk = if (useGlassStyle) LibraryGlass.ink else TextPrimary
                    val color = if (LibraryGlass.light || !useGlassStyle) lerp(baseInk, Color.White, fill.value) else baseInk
                    Row(
                        Modifier.widthIn(min = width).heightIn(min = 30.dp).padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(filter.icon, null, Modifier.size(17.dp), color)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(filter.label), fontSize = 10.5.sp, lineHeight = 14.sp, letterSpacing = 0.sp,
                            fontWeight = FontWeight.Medium, color = color)
                    }
                }
            }
        }
    }
}

@Composable
internal fun LibraryCarousel(
    section: LibrarySection,
    onShowAll: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    Column {
        LibraryHeading(stringResource(section.titleRes), onShowAll)
        LazyRow(
            modifier = Modifier.padding(horizontal = 14.dp),
            contentPadding = PaddingValues(bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
internal fun ShelfBook(
    manga: MangaEntity,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    reading: ContinueReadingItem? = null,
    progress: Int? = null,
    onResume: () -> Unit = onOpen,
) {
    val removal = stringResource(R.string.mylist_remove_from_library)
    val press = remember { MutableInteractionSource() }
    val shape = if (reading == null) RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp) else RoundedCornerShape(12.dp)
    Column(
        modifier.pressFeedback(press).clip(shape)
            .combinedClickable(
                interactionSource = press, indication = ripple(), role = Role.Button,
                onClick = onOpen, onLongClick = onRemove, onLongClickLabel = removal,
            ),
    ) {
        LibraryCover(
            manga,
            Modifier.fillMaxWidth().aspectRatio(if (reading == null) 0.74f else 0.8f)
                .semantics { if (reading != null) contentDescription = manga.title },
            titleOnMissingCover = reading != null,
        ) {
            if (reading != null) {
                // The chapter badge doubles as the quick-resume target. The
                // rest of the artwork still opens details, including offline.
                val resume = stringResource(R.string.action_continue_reading)
                Box(
                    Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .combinedClickable(
                            role = Role.Button, onClickLabel = resume, onClick = onResume,
                            onLongClickLabel = removal, onLongClick = onRemove,
                        ).padding(6.dp),
                ) {
                    val badge = Modifier.background(Color(0xE610111F), CircleShape)
                    if (reading.lastChapterNumber == null) {
                        Icon(TablerIcons.PlayerPlay, resume, badge.padding(4.dp).size(14.dp), Color.White)
                    } else {
                        Text(
                            formatChapterNumber(reading.lastChapterNumber), color = Color.White,
                            fontWeight = FontWeight.Bold, fontSize = 10.5.sp, lineHeight = 13.sp, letterSpacing = 0.sp,
                            modifier = badge.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                if (progress != null && progress > 0) {
                    Text(
                        "$progress %", color = Color.White, fontWeight = FontWeight.Bold,
                        fontSize = 10.sp, lineHeight = 13.sp, letterSpacing = 0.sp,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                            .background(lerp(Color(0xFF141326), Accent, 0.31f).copy(alpha = 0.94f), CircleShape)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
        if (reading == null) {
            Spacer(Modifier.height(6.dp))
            Text(manga.title, color = LibraryGlass.ink, fontSize = 12.sp, lineHeight = 15.sp, letterSpacing = 0.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun LibraryCover(
    manga: MangaEntity,
    modifier: Modifier,
    radius: Dp = 12.dp,
    titleOnMissingCover: Boolean = false,
    badges: @Composable BoxScope.() -> Unit = {},
) {
    val shape = RoundedCornerShape(radius)
    var missing by remember(manga.coverUrl) { mutableStateOf(manga.coverUrl.isNullOrBlank()) }
    Box(
        modifier.shadow(5.dp, shape).background(LibraryGlass.panel)
            .border(0.7.dp, LibraryGlass.accentRim, shape),
    ) {
        if (missing) {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.linearGradient(listOf(Accent.copy(0.26f), Color.Transparent, Accent.copy(0.09f))),
                ).padding(horizontal = 9.dp, vertical = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (titleOnMissingCover) {
                    Text(
                        manga.title, fontSize = 12.sp, lineHeight = 15.sp, fontWeight = FontWeight.Bold, color = LibraryGlass.ink,
                        textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Icon(TablerIcons.Book, null, Modifier.size(30.dp), LibraryGlass.tint)
                }
            }
        } else {
            AsyncImage(
                model = manga.coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onError = { missing = true },
            )
        }
        badges()
    }
}

internal fun formatChapterNumber(number: Float): String =
    if (number == number.toLong().toFloat()) number.toLong().toString() else number.toString()
