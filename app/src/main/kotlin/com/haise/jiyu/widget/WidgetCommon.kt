package com.haise.jiyu.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.graphics.Color
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.unit.ColorProvider
import com.haise.jiyu.data.db.AppDatabase
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch
import com.haise.jiyu.ui.theme.Accent

/**
 * Sdílená infrastruktura home-screen widgetů Jiyu.
 *
 * Pozadí redesignu (2026-07): widgety hláseny jako "nic nejde vidět, nefungují, ošklivé":
 *  - implicitní `ACTION_VIEW` intent bez package na vlastní deep linky - launcher ho mohl
 *    rozlišit mimo appku nebo vůbec (widget "nešel použít"),
 *  - žádné event-driven refreshe - po dočtení kapitoly widget ukazoval až 30+ minut starý
 *    progress (`updatePeriodMillis` je jen minimální hint a OEM optimalizace ho zdaleka
 *    nedodržují), teď se refreshuje při zápisu progressu/dokončení refresh davky,
 *  - tiché `catch` prázdnými stavy maskovalo chyby za "prázdnou knihovnu".
 */

/** Explicitní intent na vlastní deep link - bez něj launcher mohl `jiyu://` rozlišit
 * mimo appku (chooser / nic / browser) a klepnutí na widget nedělalo nic. */
fun jiyuDeepLinkIntent(context: Context, deepLink: String): Intent =
    Intent(Intent.ACTION_VIEW, Uri.parse(deepLink)).apply {
        setPackage(context.packageName)
    }

fun readerDeepLinkIntent(context: Context, chapterId: String): Intent =
    jiyuDeepLinkIntent(context, "jiyu://reader?chapterId=${Uri.encode(chapterId)}")

fun mangaDeepLinkIntent(context: Context, mangaId: String): Intent =
    jiyuDeepLinkIntent(context, "jiyu://manga?mangaId=${Uri.encode(mangaId)}")


/** Hilt vstup pro widgety - bezi mimo DI graf komponent, DB se tahne pres EntryPointAccessors. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun appDatabase(): AppDatabase
}

/** Paleta widgetů - temná identita appky (night blue), konzistentní napříč všemi třemi
 * typy. Dynamické barvy z tapestrie záměrně ne: polovina plochy widgetu jsou obálky
 * s vlastními barvami a text nad nimi musí mít garantovaný kontrast. */
object WidgetColors {
    val background = ColorProvider(Color(0xFF0D0D1A))
    val surface = ColorProvider(Color(0xFF151B30))
    val surfaceVariant = ColorProvider(Color(0xFF1C2440))
    val text = ColorProvider(Color(0xFFE2E8F0))
    val textSecondary = ColorProvider(Color(0xFF94A3B8))
    val accent = ColorProvider(Accent)
    val scrim = ColorProvider(Color(0x99000000))
    val coverPlaceholder = ColorProvider(Color(0xFF232B4A))
    val progressTrack = ColorProvider(Color(0xFF2A3355))
}

/** Spustí rekomposici všech instancí všech tří typů widgetů. Voláno z event-driven
 * triggerů (zápis progressu čtečky, dokončení refresh dávky) - systémový periodický
 * update sám o sobě je na OEM optimalizacích nespolehlivý. Každý update je nezávisle
 * chráněn - jeden rozbitý widget nesmí zablokovat ostatní. */
suspend fun refreshAllWidgets(context: Context) {
    val manager = GlanceAppWidgetManager(context)
    suspend fun <T : androidx.glance.appwidget.GlanceAppWidget> updateAll(widget: T) {
        runCatching {
            manager.getGlanceIds(widget.javaClass).forEach { id: GlanceId ->
                runCatching { widget.update(context, id) }
            }
        }
    }
    updateAll(JiyuWidget())
    updateAll(ShelfWidget())
    updateAll(CoverWidget())
}

/** Fire-and-forget varianta pro suspend-okané triggery: volající předává vlastní scope
 * (viewModelScope/appScope) - GlobalScope záměrně nepoužíváme, widget refresh má zemřít
 * s hostitelským scopem a neviset po process death. */
fun refreshWidgetsAsync(context: Context, scope: kotlinx.coroutines.CoroutineScope) {
    val appContext = context.applicationContext
    scope.launch(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { refreshAllWidgets(appContext) }
    }
}
