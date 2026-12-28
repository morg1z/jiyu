package com.haise.jiyu.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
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
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.ui.theme.Accent
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.pressFeedback
import com.haise.jiyu.ui.theme.themedSurface
import com.haise.jiyu.ui.theme.StyleTogglePencil
import com.haise.jiyu.settings.StylePages
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.Bookmark
import compose.icons.tablericons.ChevronRight
import compose.icons.tablericons.Clock
import compose.icons.tablericons.Heart
import compose.icons.tablericons.PlayerPlay
import compose.icons.tablericons.Search
import compose.icons.tablericons.Stack
import compose.icons.tablericons.X

@Composable
internal fun LibraryHeader(query: String, onQuery: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val active = focused || query.isNotEmpty()
    // Jednotna vyska titulku napric appkou (reference Aktivita = 12.dp pod stavovou
    // listou) - drive 22.dp, takze brand radek sedel viditelne niz nez titulky ostatnich tabu.
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // Brand titulek ve STEJNE metrice jako vsechny ostatni taby (24sp ExtraBold,
            // 12.dp pod stavovou listou) - pozadavek uzivatele 2026-12-25: titulky jsou
            // style-invariantni, zadny skew/letterspacing/velikost navic. Identitu nese
            // samotny text JIYU, ne odchylka geometrie.
            Text(
                "JIYU",
                style = MaterialTheme.typography.headlineMedium,
                color = LibraryGlass.ink,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 24.sp,
                letterSpacing = 2.sp,
                maxLines = 1,
                modifier = Modifier.weight(1f).padding(vertical = 12.dp).semantics { heading() },
            )
            StyleTogglePencil(StylePages.LIBRARY)
        }
        val hint = stringResource(R.string.library_search_placeholder)
        val textStyle = MaterialTheme.typography.bodyMedium.copy(
            color = LibraryGlass.ink, fontSize = 14.sp, lineHeight = 19.sp, letterSpacing = 0.35.sp,
        )
        BasicTextField(
            value = query,
            onValueChange = onQuery,
            singleLine = true,
            interactionSource = interaction,
            textStyle = textStyle,
            cursorBrush = SolidColor(LibraryGlass.tint),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            modifier = Modifier.fillMaxWidth().padding(top = 1.dp).semantics { contentDescription = hint },
            decorationBox = { inner ->
                Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    val searchShape = RoundedCornerShape(16.dp)
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
                            .then(
                                if (useGlassStyle) Modifier.glassPanel(
                                    shape = searchShape,
                                    rim = if (active) LibraryGlass.accentRim else SolidColor(LibraryGlass.muted.copy(alpha = 0.43f)),
                                ) else Modifier.clip(searchShape)
                                    .background(NightBlue)
                                    .border(1.dp, if (active) Violet else CardBorder, searchShape)
                            )
                            .padding(start = 16.dp, end = if (query.isEmpty()) 4.dp else 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(TablerIcons.Search, null, Modifier.size(21.dp), if (active) LibraryGlass.tint else LibraryGlass.secondary)
                        Box(Modifier.weight(1f).padding(horizontal = 11.dp, vertical = 6.dp)) {
                            if (query.isEmpty()) Text(hint, style = textStyle, color = LibraryGlass.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            inner()
                        }
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { onQuery("") }, modifier = Modifier.align(Alignment.CenterEnd)) {
                            Icon(TablerIcons.X, stringResource(R.string.common_clear), Modifier.size(17.dp), LibraryGlass.secondary)
                        }
                    }
                }
            },
        )
    }
}

@Composable
internal fun LibraryHeading(title: String, onClick: () -> Unit, showAll: Boolean = true) {
    val barColor = if (useGlassStyle) LibraryGlass.highlight else GlowViolet
    val titleColor = if (useGlassStyle) LibraryGlass.ink else TextPrimary
    val secondaryColor = if (useGlassStyle) LibraryGlass.secondary else TextSecondary
    Row(
        Modifier.fillMaxWidth().heightIn(min = if (showAll) 48.dp else 52.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 18.dp, end = 14.dp, top = 4.dp, bottom = if (showAll) 10.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.size(4.dp, 18.dp).background(barColor, CircleShape))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            fontSize = 17.sp,
            lineHeight = 20.sp,
            letterSpacing = 0.2.sp,
            color = titleColor,
            modifier = Modifier.weight(1f).padding(start = 10.dp, end = 6.dp).semantics { heading() },
        )
        if (showAll) {
            Text(stringResource(R.string.library_show_all), color = secondaryColor, fontSize = 12.sp, letterSpacing = 0.sp)
        }
        Icon(TablerIcons.ChevronRight, null, Modifier.size(19.dp), secondaryColor)
    }
}

@Composable
internal fun HeroContinueReadingCard(
    item: ContinueReadingItem,
    progressPercent: Int?,
    onFavoriteToggle: () -> Unit,
    onOpenDetail: () -> Unit,
    onContinue: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val textScale = LocalDensity.current.fontScale
    val press = remember { MutableInteractionSource() }
    val heroChrome = if (useGlassStyle) {
        Modifier
            .shadow(10.dp, shape)
            .heroLighting()
            .border(0.9.dp, Brush.linearGradient(listOf(LibraryGlass.tint, LibraryGlass.muted.copy(0.24f), Accent.copy(0.1f))), shape)
    } else {
        Modifier
            .clip(shape)
            .background(NightBlue)
            .border(1.dp, GlowViolet.copy(alpha = 0.35f), shape)
    }
    BoxWithConstraints(
        modifier = Modifier.padding(horizontal = 10.dp).fillMaxWidth()
            .pressFeedback(press)
            .then(heroChrome)
            .clickable(interactionSource = press, indication = ripple(), role = Role.Button, onClick = onOpenDetail),
    ) {
        val coverWidth = (maxWidth * 0.33f).coerceAtMost(144.dp)
        val coverHeight = coverWidth / 0.75f
        val compact = maxWidth < 340.dp
        val inset = if (compact) 12.dp else 18.dp
        val gap = if (compact) 12.dp else 16.dp
        // Let the controls use a separate line rather than clipping a large-font CTA.
        val stacked = maxWidth - inset - coverWidth - gap - 12.dp < 164.dp * textScale
        Column(Modifier.padding(start = inset, end = 12.dp, top = 13.dp, bottom = 13.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LibraryCover(item.manga, Modifier.size(coverWidth, coverHeight), radius = 11.dp)
                Spacer(Modifier.width(gap))
                Column(
                    Modifier.weight(1f).heightIn(min = coverHeight + 6.dp).padding(top = 5.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        contentTypeLabel(item.manga.contentType),
                        fontSize = 11.5.sp, lineHeight = 15.sp, letterSpacing = 0.sp,
                        fontWeight = FontWeight.SemiBold, color = LibraryGlass.tint,
                        modifier = Modifier.glassPanel(
                            RoundedCornerShape(9.dp),
                            Brush.linearGradient(listOf(LibraryGlass.tint.copy(0.22f), Accent.copy(0.14f))),
                            Brush.linearGradient(listOf(Accent.copy(0.18f), LibraryGlass.tint.copy(0.52f), Accent.copy(0.18f))),
                        ).padding(horizontal = 9.dp, vertical = 4.dp),
                    )
                    Text(
                        item.manga.title,
                        style = if (useGlassStyle) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.titleMedium,
                        fontSize = 16.5.sp, lineHeight = 20.sp, letterSpacing = (-0.18).sp,
                        fontWeight = FontWeight.Bold, color = LibraryGlass.ink,
                        maxLines = if (stacked) 3 else 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                    val chapter = item.lastChapterNumber?.let {
                        stringResource(R.string.common_chapter_number, formatChapterNumber(it))
                    } ?: item.lastChapterName
                    if (!chapter.isNullOrBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(TablerIcons.Stack, null, Modifier.size(16.dp), LibraryGlass.secondary)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                chapter, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp,
                                color = LibraryGlass.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    ChapterProgress(progressPercent)
                    if (!stacked) ContinueActions(item.manga.isFavorite, onFavoriteToggle, onContinue)
                }
            }
            if (stacked) {
                Spacer(Modifier.height(8.dp))
                ContinueActions(item.manga.isFavorite, onFavoriteToggle, onContinue)
            }
        }
    }
}

/** The diagonal fold echoes the slash in the wordmark. */
private fun Modifier.heroLighting() = drawWithCache {
    val base = LibraryGlass.surface
    val accent = LibraryGlass.highlight
    val light = LibraryGlass.light
    val fill = Brush.linearGradient(listOf(lerp(base, accent, 0.16f), base, lerp(base, accent, 0.05f)))
    val bloom = Brush.radialGradient(
        colors = listOf(accent.copy(if (light) 0.36f else 0.68f), accent.copy(0f)),
        center = Offset.Zero, radius = size.height * 0.89f,
    )
    val fold = Path().apply {
        moveTo(size.width, size.height * 0.15f)
        lineTo(size.width, size.height * 0.26f)
        lineTo(size.width * 0.6f, size.height * 0.85f)
        close()
    }
    val sheen = Brush.linearGradient(
        listOf(accent.copy(0.25f), accent.copy(0f)),
        start = Offset(size.width, size.height * 0.15f),
        end = Offset(size.width * 0.7f, size.height * 0.7f),
    )
    onDrawBehind {
        drawRect(fill)
        drawRect(bloom)
        drawPath(fold, sheen)
    }
}

@Composable
private fun ChapterProgress(percent: Int?) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp, end = 2.dp)
            .semantics { if (percent != null) progressBarRangeInfo = ProgressBarRangeInfo(percent / 100f, 0f..1f) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).height(6.dp).clip(CircleShape).background(LibraryGlass.muted.copy(0.22f))) {
            if (percent != null) {
                Spacer(Modifier.fillMaxWidth(percent / 100f).fillMaxHeight().background(LibraryGlass.highlight, CircleShape))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            percent?.let { "$it %" } ?: "\u2013",
            color = LibraryGlass.secondary, fontSize = 10.5.sp, lineHeight = 14.sp, letterSpacing = 0.sp,
            textAlign = TextAlign.End, modifier = Modifier.widthIn(min = 31.dp * LocalDensity.current.fontScale),
        )
    }
}

@Composable
private fun ContinueActions(favorite: Boolean, onFavoriteToggle: () -> Unit, onContinue: () -> Unit) {
    val play = remember { MutableInteractionSource() }
    val bookmark = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    val playChrome = if (useGlassStyle) {
        Modifier.glassPanel(shape, LibraryGlass.accentFill(1f), LibraryGlass.accentRim)
    } else {
        Modifier.clip(shape).background(GlowViolet)
    }
    val bookmarkChrome = if (useGlassStyle) {
        Modifier.glassPanel(
            shape,
            if (favorite) LibraryGlass.accentFill(0.94f) else LibraryGlass.panel,
            if (favorite) LibraryGlass.accentRim else SolidColor(LibraryGlass.tint.copy(alpha = 0.45f)),
        )
    } else {
        Modifier.clip(shape)
            .background(if (favorite) GlowViolet else NightBlue)
            .border(1.dp, if (favorite) GlowViolet else CardBorder, shape)
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.weight(1f).heightIn(min = 44.dp).pressFeedback(play)
                .clickable(interactionSource = play, indication = null, role = Role.Button, onClick = onContinue),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                Modifier.fillMaxWidth().then(playChrome)
                    .padding(horizontal = 6.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(TablerIcons.PlayerPlay, null, Modifier.size(17.dp), Color.White)
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(R.string.detail_continue_short),
                    color = Color.White, fontSize = 13.5.sp, lineHeight = 18.sp,
                    fontWeight = FontWeight.Bold, letterSpacing = 0.sp,
                )
            }
        }
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier.size(44.dp).pressFeedback(bookmark)
                .toggleable(favorite, bookmark, indication = null, role = Role.Checkbox, onValueChange = { onFavoriteToggle() }),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.size(34.dp, 32.dp).then(bookmarkChrome),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    TablerIcons.Bookmark,
                    stringResource(if (favorite) R.string.detail_remove_favorite else R.string.detail_add_favorite),
                    Modifier.size(18.dp),
                    if (favorite) Color.White else if (useGlassStyle) LibraryGlass.tint else GlowViolet,
                )
            }
        }
    }
}

@Composable
internal fun LibraryStatsRow(libraryCount: Int, favoriteCount: Int, minutes: Int, onClick: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 11.dp)) {
        val compact = maxWidth < 332.dp * LocalDensity.current.fontScale
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.stats_title), onClick = onClick),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val booksLabel = if (compact) R.string.library_stats_books_short else R.string.library_stats_books
            StatTile(Modifier.weight(1.16f), TablerIcons.Book, "$libraryCount", stringResource(booksLabel), compact)
            StatTile(Modifier.weight(1.04f), TablerIcons.Heart, "$favoriteCount", stringResource(R.string.library_stats_favorites), compact)
            StatTile(Modifier.weight(1f), TablerIcons.Clock, "$minutes", stringResource(R.string.library_stats_read_today), compact, stringResource(R.string.library_minutes_short))
        }
    }
}

private val StatValueSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 16.sp, stepSize = 0.5.sp)

@Composable
private fun StatTile(modifier: Modifier, icon: ImageVector, value: String, label: String, compact: Boolean, unit: String? = null) {
    Row(
        modifier.fillMaxHeight().heightIn(min = 58.dp).themedSurface(RoundedCornerShape(12.dp))
            .padding(horizontal = 6.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (unit == null) LibraryGlass.tint else lerp(LibraryGlass.tint, LibraryGlass.secondary, 0.65f)
        if (!compact) {
            Icon(icon, null, Modifier.size(23.dp), tint)
            Spacer(Modifier.width(7.dp))
        }
        Column(horizontalAlignment = if (compact) Alignment.CenterHorizontally else Alignment.Start) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (compact) {
                    Icon(icon, null, Modifier.size(16.dp), tint)
                    Spacer(Modifier.width(4.dp))
                }
                Text(
                    buildAnnotatedString {
                        append(value)
                        if (unit != null) withStyle(SpanStyle(fontSize = 0.75.em)) { append("\u00a0$unit") }
                    },
                    autoSize = StatValueSize, maxLines = 1, lineHeight = 20.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = 0.sp, color = LibraryGlass.ink,
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                label, fontSize = 9.5.sp, lineHeight = 12.sp, letterSpacing = 0.sp, color = LibraryGlass.secondary,
                textAlign = if (compact) TextAlign.Center else TextAlign.Start,
            )
        }
    }
}
