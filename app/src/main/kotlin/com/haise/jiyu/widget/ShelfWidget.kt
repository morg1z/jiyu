package com.haise.jiyu.widget

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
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
import androidx.glance.appwidget.lazy.GridCells
import androidx.glance.appwidget.lazy.LazyVerticalGrid
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.haise.jiyu.R
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Kolik titulů se maximálně vejde do widgetu - RemoteViews (na rozdíl od běžné appky) má
 * tvrdý limit na velikost přenášených dat (TransactionTooLargeException), a každá obálka
 * je tu předem dekódovaná bitmapa, ne líně natahovaný obrázek. */
private const val MAX_SHELF_ITEMS = 12

/** Dost pro 110dp dlaždici i na hustších displejích - viz [loadCoverBitmap]. */
private const val SHELF_COVER_PX = 300

private data class ShelfItem(val id: String, val title: String, val coverBitmap: Bitmap?)

/**
 * Widget s celou knihovnou nebo jednou kategorií jako mřížkou obálek (na rozdíl od
 * [CoverWidget] - jeden titul - a [JiyuWidget] - textový seznam bez obrázků). Kategorie se
 * vybírá při přidání widgetu na plochu - viz [ShelfWidgetConfigActivity]. `null`/prázdný
 * řetězec v [categoryIdKey] znamená "celá knihovna", ne "žádná kategorie nenalezena".
 */
class ShelfWidget : GlanceAppWidget() {

    override val stateDefinition = PreferencesGlanceStateDefinition

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val prefs = getAppWidgetState(context, PreferencesGlanceStateDefinition, id)
        val configured = prefs[configuredKey] ?: false
        val categoryId = prefs[categoryIdKey]

        val items: List<ShelfItem> = if (!configured) emptyList() else withContext(Dispatchers.IO) {
            try {
                val db = EntryPointAccessors
                    .fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
                    .appDatabase()
                val mangaList = (if (categoryId.isNullOrBlank()) {
                    db.mangaDao().getAllLibrary()
                } else {
                    db.categoryDao().observeMangaInCategory(categoryId).first()
                }).sortedWith(
                    // DB poradi je nedefinovane - bez razeni widget ukazoval nahodnych 12
                    // titulu. Relevantni polozka: co ctu, pak co jsem nedavno pridal.
                    compareByDescending<com.haise.jiyu.data.db.entity.MangaEntity> { it.lastReadAt }
                        .thenByDescending { it.addedAt },
                )
                // Paralelne + zmensene - sekvencni .map() v plnem rozliseni riskoval
                // TransactionTooLargeException na 12 obalkach naraz (nahlaseno v auditu).
                coroutineScope {
                    mangaList.take(MAX_SHELF_ITEMS).map { manga ->
                        async { ShelfItem(manga.id, manga.title, loadCoverBitmap(context, manga.coverUrl, SHELF_COVER_PX)) }
                    }.awaitAll()
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        val configureLabel = context.getString(R.string.widget_shelf_unconfigured)
        val emptyLabel = context.getString(R.string.widget_shelf_config_empty)

        provideContent {
            ShelfWidgetContent(configured = configured, items = items, configureLabel = configureLabel, emptyLabel = emptyLabel)
        }
    }

    companion object {
        val categoryIdKey = stringPreferencesKey("shelf_category_id")
        val configuredKey = booleanPreferencesKey("shelf_configured")
    }
}

@androidx.compose.runtime.Composable
private fun ShelfWidgetContent(
    configured: Boolean,
    items: List<ShelfItem>,
    configureLabel: String,
    emptyLabel: String,
) {
    val bgColor = WidgetColors.background
    val secondaryColor = WidgetColors.textSecondary

    Box(modifier = GlanceModifier.fillMaxSize().background(bgColor).cornerRadius(20.dp)) {
        when {
            !configured -> CenteredMessage(configureLabel, secondaryColor)
            items.isEmpty() -> CenteredMessage(emptyLabel, secondaryColor)
            else -> LazyVerticalGrid(
                gridCells = GridCells.Fixed(3),
                modifier = GlanceModifier.fillMaxSize().padding(8.dp),
            ) {
                items(items, itemId = { it.id.hashCode().toLong() }) { item ->
                    ShelfCoverItem(item)
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun CenteredMessage(text: String, color: ColorProvider) {
    Column(
        modifier = GlanceModifier.fillMaxSize().padding(12.dp)
            .clickable(actionStartActivity<com.haise.jiyu.MainActivity>()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = text, style = TextStyle(color = color, fontSize = 12.sp))
    }
}

@androidx.compose.runtime.Composable
private fun ShelfCoverItem(item: ShelfItem) {
    val context = androidx.glance.LocalContext.current
    val openIntent = mangaDeepLinkIntent(context, item.id)
    Box(
        contentAlignment = Alignment.BottomStart,
        modifier = GlanceModifier
            .fillMaxWidth()
            .height(110.dp)
            .padding(4.dp)
            .cornerRadius(8.dp)
            .background(WidgetColors.coverPlaceholder)
            .clickable(actionStartActivityIntent(openIntent)),
    ) {
        if (item.coverBitmap != null) {
            Image(
                provider = ImageProvider(item.coverBitmap),
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = GlanceModifier.fillMaxWidth().height(110.dp).cornerRadius(8.dp),
            )
        }
        // Nazev vzdy - bud jako fallback misto obalky (drive neviditelny prazdny box),
        // nebo jako scrim titulk pres obalku, aby polozka sla cist i s nactenou bitmapou.
        val hasCover = item.coverBitmap != null
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = GlanceModifier
                .fillMaxWidth()
                .then(if (hasCover) GlanceModifier.background(WidgetColors.scrim) else GlanceModifier)
                .padding(horizontal = 6.dp, vertical = 3.dp),
        ) {
            Text(
                text = item.title,
                style = TextStyle(
                    color = WidgetColors.text,
                    fontSize = if (hasCover) 9.sp else 11.sp,
                    fontWeight = if (hasCover) FontWeight.Normal else FontWeight.Medium,
                ),
                maxLines = 2,
            )
        }
    }
}

class ShelfWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ShelfWidget()
}
