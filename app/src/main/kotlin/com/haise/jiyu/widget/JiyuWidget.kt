package com.haise.jiyu.widget

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionStartActivity as actionStartActivityIntent
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.haise.jiyu.MainActivity
import com.haise.jiyu.R
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

/** Malý náhled obálky pro řádky seznamu - všechny bitmapy se přenášejí v jedné
 * RemoteViews transakci, takže rozměr držíme nízko (4 x ~120 px je bezpečné). */
private const val ROW_COVER_PX = 120
private const val MAX_ROWS = 4

private data class ReadingRow(
    val mangaId: String,
    val chapterId: String?,
    val title: String,
    val chapterLabel: String?,
    val coverBitmap: Bitmap?,
)

/**
 * Widget "Pokračovat ve čtení" - top rozečtené tituly s obálkou, kapitolou a stránkovým
 * progressem; každý řádek vede rovnou do čtečky (nebo na detail, když progress neexistuje).
 *
 * Redesign 2026-07: původně textový seznam titulů řazených podle `lastUpdated` - pole se
 * bumpe u každého metadata refreshe, takže seznam nesouvisel s tím, co uživatel čte,
 * řádky nebyly samostatně klepatelné a bez obrázků widget působil jako chyba vykreslení.
 */
class JiyuWidget : GlanceAppWidget() {

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        var loadFailed = false
        val rows = withContext(Dispatchers.IO) {
            try {
                val db = EntryPointAccessors
                    .fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
                    .appDatabase()
                val items = db.mangaDao().getContinueReadingSnapshot(MAX_ROWS)
                coroutineScope {
                    items.map { item ->
                        async {
                            val chapterLabel = item.lastChapterNumber?.let { num ->
                                val pageInfo = item.lastPageRead?.takeIf { it > 0 }?.let { page ->
                                    val total = item.lastPageCount?.takeIf { it > 0 }
                                    if (total != null) " · ${page + 1}/$total" else ""
                                } ?: ""
                                context.getString(R.string.widget_chapter_progress, formatWidgetChapterNumber(num), pageInfo)
                            }
                            ReadingRow(
                                mangaId = item.manga.id,
                                chapterId = item.manga.lastReadChapterId,
                                title = item.manga.title,
                                chapterLabel = chapterLabel,
                                coverBitmap = loadCoverBitmap(context, item.manga.coverUrl, ROW_COVER_PX),
                            )
                        }
                    }.awaitAll()
                }
            } catch (_: Exception) {
                loadFailed = true
                emptyList()
            }
        }

        val emptyReadingLabel = context.getString(R.string.widget_no_reading_yet)
        val errorLabel = context.getString(R.string.widget_load_error)
        val headerLabel = context.getString(R.string.widget_continue_reading)

        provideContent {
            ContinueReadingContent(
                rows = rows,
                loadFailed = loadFailed,
                headerLabel = headerLabel,
                emptyLabel = if (loadFailed) errorLabel else emptyReadingLabel,
            )
        }
    }
}

@androidx.compose.runtime.Composable
private fun ContinueReadingContent(
    rows: List<ReadingRow>,
    loadFailed: Boolean,
    headerLabel: String,
    emptyLabel: String,
) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(WidgetColors.background)
            .cornerRadius(20.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        // Hlavička - klepnutí otevře appku (řádky vedou do čtečky detailně)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = GlanceModifier.fillMaxWidth().clickable(actionStartActivity<MainActivity>()),
        ) {
            Text(
                text = "JIYU",
                style = TextStyle(color = WidgetColors.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold),
            )
            Spacer(GlanceModifier.width(6.dp))
            Text(
                text = headerLabel,
                style = TextStyle(color = WidgetColors.textSecondary, fontSize = 11.sp),
                maxLines = 1,
            )
        }
        Spacer(GlanceModifier.height(6.dp))

        if (rows.isEmpty()) {
            Box(
                modifier = GlanceModifier.fillMaxSize()
                    .clickable(actionStartActivity<MainActivity>()),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = emptyLabel,
                    style = TextStyle(color = WidgetColors.textSecondary, fontSize = 12.sp),
                    maxLines = 2,
                )
            }
        } else {
            rows.forEach { row ->
                ReadingRowContent(row)
                Spacer(GlanceModifier.height(4.dp))
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun ReadingRowContent(row: ReadingRow) {
    val context = androidx.glance.LocalContext.current
    val intent = if (row.chapterId != null) readerDeepLinkIntent(context, row.chapterId)
        else mangaDeepLinkIntent(context, row.mangaId)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = GlanceModifier
            .fillMaxWidth()
            .height(52.dp)
            .background(WidgetColors.surface)
            .cornerRadius(12.dp)
            .clickable(actionStartActivityIntent(intent))
            .padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        // Obálka nebo placeholder s iniciálou - nikdy neviditelný prázdný box
        Box(
            modifier = GlanceModifier
                .width(32.dp)
                .height(44.dp)
                .cornerRadius(6.dp)
                .background(WidgetColors.coverPlaceholder),
            contentAlignment = Alignment.Center,
        ) {
            if (row.coverBitmap != null) {
                Image(
                    provider = ImageProvider(row.coverBitmap),
                    contentDescription = row.title,
                    contentScale = ContentScale.Crop,
                    modifier = GlanceModifier.width(32.dp).height(44.dp).cornerRadius(6.dp),
                )
            } else {
                Text(
                    text = row.title.firstOrNull()?.uppercase() ?: "?",
                    style = TextStyle(color = WidgetColors.accent, fontSize = 16.sp, fontWeight = FontWeight.Bold),
                )
            }
        }
        Spacer(GlanceModifier.width(8.dp))
        Column(modifier = GlanceModifier.defaultWeight()) {
            Text(
                text = row.title,
                style = TextStyle(color = WidgetColors.text, fontSize = 12.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
            )
            if (row.chapterLabel != null) {
                Text(
                    text = row.chapterLabel,
                    style = TextStyle(color = WidgetColors.textSecondary, fontSize = 10.sp),
                    maxLines = 1,
                )
            }
        }
    }
}

/** "318.0" -> "318", "318.5" -> "318.5". */
private fun formatWidgetChapterNumber(number: Float): String =
    if (number % 1f == 0f) number.toInt().toString() else number.toString()

class JiyuWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = JiyuWidget()
}
