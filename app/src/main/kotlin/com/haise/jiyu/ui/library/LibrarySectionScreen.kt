package com.haise.jiyu.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ContinueReadingItem
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.screenGradient
import com.haise.jiyu.ui.theme.screenTitleStyle
import com.haise.jiyu.util.relativeTimeLabel
import compose.icons.TablerIcons
import compose.icons.tablericons.ArrowBack

/**
 * Sekce knihovny, kterou umí [LibrarySectionScreen] zobrazit celou. Název konstanty je i tím,
 * co se předává v navigační cestě, takže se nesmí přejmenovávat bez úpravy [Routes.librarySection].
 */
enum class LibrarySection(val titleRes: Int) {
    CONTINUE_READING(R.string.library_recently_read),
    RECENTLY_ADDED(R.string.library_recently_added),
    COMPLETED(R.string.library_completed),
}

internal data class LibrarySectionItem(val manga: MangaEntity, val reading: ContinueReadingItem? = null)

/**
 * Celá sekce knihovny jako seznam - to, co se otevře po klepnutí na "Zobrazit vše".
 *
 * Proč to vzniklo: "Zobrazit vše" na Knihovně byl obyčejný `Text` s šipkou BEZ jakéhokoli
 * `clickable`. Vypadalo to jako odkaz, chovalo se to jako výplň.
 *
 * Dřív mřížka po třech (jako zbytek Knihovny) - uživatelský požadavek: styl řádků jako má
 * ComicK na "Read History" (malá obálka vlevo, název, kapitola, relativní čas).
 */
@Composable
fun LibrarySectionScreen(
    section: LibrarySection,
    onBack: () -> Unit,
    onOpenManga: (String) -> Unit,
    onOpenChapter: (String) -> Unit,
    contentType: String = "ALL",
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val result by remember(viewModel, section, contentType) {
        viewModel.sectionItems(section, contentType)
    }.collectAsStateWithLifecycle(initialValue = null)
    val rows = result.orEmpty()

    // U rozečtených titulů vede klepnutí rovnou do poslední kapitoly, stejně jako v karuselu
    // na Knihovně - jinak by "pokračovat ve čtení" končilo na detailu a uživatel by musel
    // kapitolu hledat sám. Bez známé poslední kapitoly zbývá detail.
    val openItem: (MangaEntity) -> Unit = { manga ->
        val chapterId = manga.lastReadChapterId
        if (section == LibrarySection.CONTINUE_READING && chapterId != null) {
            onOpenChapter(chapterId)
        } else {
            onOpenManga(manga.id)
        }
    }

    Column(modifier = Modifier.fillMaxSize().background(screenGradient)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(NightBlue, NightBlue.copy(alpha = 0f))))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(TablerIcons.ArrowBack, contentDescription = stringResource(R.string.common_back), tint = TextSecondary)
            }
            Text(
                text = stringResource(section.titleRes) +
                    if (contentType == "ALL") "" else " \u00b7 ${contentTypeLabel(contentType)}",
                style = screenTitleStyle(fontSize = 22.sp, letterSpacing = 1.sp),
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
            Text(
                text = result?.size?.toString() ?: "\u2013",
                color = TextSecondary,
                fontSize = 14.sp,
                modifier = Modifier.padding(end = 12.dp),
            )
        }

        if (result == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { JiyuLoadingIndicator(Modifier.progressSemantics()) }
        } else if (rows.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(R.string.library_section_empty),
                    color = TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(rows, key = { it.manga.id }) { (manga, reading) ->
                    val subtitle = reading?.lastChapterName
                        ?: reading?.lastChapterNumber?.let { stringResource(R.string.library_section_chapter_number, formatChapterNumber(it)) }
                    val timeMs = if (section == LibrarySection.CONTINUE_READING) manga.lastReadAt else manga.addedAt
                    LibrarySectionRow(
                        manga = manga,
                        subtitle = subtitle,
                        timeLabel = timeMs.takeIf { it > 0 }?.let { relativeTimeLabel(it) },
                        onClick = { openItem(manga) },
                    )
                }
            }
        }
    }
}

/** ComicK styl řádku (Read History) - malá obálka, název, kapitola/čas. */
@Composable
private fun LibrarySectionRow(
    manga: MangaEntity,
    subtitle: String?,
    timeLabel: String?,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(NightBlue.copy(alpha = 0.4f))
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = manga.coverUrl,
            contentDescription = manga.title,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(52.dp, 74.dp).clip(RoundedCornerShape(8.dp)),
        )
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                text = manga.title,
                color = TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (!timeLabel.isNullOrBlank()) {
                Text(
                    text = timeLabel,
                    color = TextSecondary.copy(alpha = 0.6f),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}
