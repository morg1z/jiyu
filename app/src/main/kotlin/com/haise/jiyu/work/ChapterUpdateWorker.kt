package com.haise.jiyu.work

import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.haise.jiyu.MainActivity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import com.haise.jiyu.util.report

const val CHANNEL_ID = "chapter_updates"

/** Minimalni interval mezi refreshi kapitol Comick katalogovych titulu (24h) - viz runUpdate. */
private const val COMICK_REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000L
/** Okno recovery sweepu pro ztracene notifikace (JIYU-114) - 48h kryje bezny
 * periodicky cyklus i retry; starsi novinky zustanou dostupne ve feedu. */
private const val NOTIFICATION_RECOVERY_WINDOW_MS = 48 * 60 * 60 * 1000L

/** Sdílené per-title zámky proti souběhu hlavního a priority workera nad stejným titulem (viz doWork). */

@HiltWorker
class ChapterUpdateWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val repository: MangaRepository,
    private val settings: SettingsRepository,
    private val refresher: com.haise.jiyu.data.repository.LibraryRefresher,
    private val chapterDao: com.haise.jiyu.data.db.ChapterDao,
) : CoroutineWorker(context, params) {

    /** `latestChapterId` - nejnovejsi z nove objevenych kapitol, aby notifikace mohla vest
     * primo do ctecky misto jen na detail mangy (viz [notify]). */
    private data class UpdatedMangaInfo(val title: String, val mangaId: String, val count: Int, val latestChapterId: String?)

    // Na pozadí se nikdy neukazuje interaktivní výzva Cloudflare (viz InteractiveChallengePolicy).
    override suspend fun doWork(): Result = InteractiveChallengePolicy.suppressed { runUpdate() }

    private suspend fun runUpdate(): Result {
        return try {
            val library = repository.getAllLibraryManga().filter { !it.excludeFromUpdates }
            // Zakladni interval z nastaveni - adaptivni politika ho zkrati aktivnim titulum
            // (viz UpdatePriorityPolicy), zdrojove podlahy ho naopak nikdy nepodejdou.
            val baseIntervalMs = settings.updateIntervalHours.first() * 60 * 60 * 1000
            val updatedManga = java.util.Collections.synchronizedList(mutableListOf<UpdatedMangaInfo>())
            val now = System.currentTimeMillis()
            // Sdilena pipeline (JIYU-113): per-title zamky/dedup/auto-download jsou v
            // LibraryRefresher - stejne jako u rucniho refresh, takze soubezeny rucni
            // sweep titul nestahne dvakrat a auto-download se spusti z obou cest.
            // Worker-specific zustavaji: freshness politika (adaptivni+zdrojove podlahy)
            // a notifikacni post-processing.
            val dueManga = library.filter { manga ->
                // JIYU-108: adaptivni interval podle aktivity titulu - aktivne
                // ctene (do 3 dnu) kontroluje casty priority worker s 30min
                // freshness floorem, ostatni uzivatelskym zakladem. Bez podlahy
                // se kazdy beh prohanel cela knihovna bez ohledu na cerstvost.
                // ComicK podlaha (24h) zustava rate-limit ochranou zdroje:
                // kazdy refresh je 1+ strankovanych callu na api.comick.dev
                // (~60 cteni/min) - u ~1100 importovanych titulu by casty cyklus
                // znamenal tisice requestu. Metadatove kapitoly nepotrebuji
                // takovou cerstvost; pull sync stavu bezi pri startu a detail
                // dotahne kapitoly lazy.
                val sourceFloor = if (manga.sourceId == "comick") COMICK_REFRESH_INTERVAL_MS else 0L
                com.haise.jiyu.work.UpdatePriorityPolicy.isDue(
                    lastReadAt = manga.lastReadAt,
                    lastChapterRefreshAt = manga.lastChapterRefreshAt,
                    now = now,
                    baseIntervalMs = baseIntervalMs,
                    sourceFloorMs = sourceFloor,
                )
            }
            val results = refresher.refreshBatch(dueManga)

            // JIYU-114: idempotentni evidence notifikaci. Kandidati nejsou jen "co se
            // prave vlozilo", ale i nedavno objevene kapitoly bez evidence doruceni -
            // pad workera mezi insertem a notifikaci se tak dozene v pristim behu
            // (okno 48h kryje bezny periodicky cyklus; starsi zustanou jen ve feedu).
            // Evidence se zapisuje az pri zpracovani davky, takze opakovany beh
            // zadnou novinku neohlasi dvakrat - ani reupload, ani paralelni varianta.
            val recoveryRows = chapterDao.getRecentlyDiscoveredChapters(now - NOTIFICATION_RECOVERY_WINDOW_MS)
            val candidateMangaIds = buildSet {
                results.forEach { if (it.uniqueNewChapters.isNotEmpty()) add(it.manga.id) }
                recoveryRows.forEach { add(it.mangaId) }
            }
            val deliveredEvents = if (candidateMangaIds.isEmpty()) emptyList()
                else chapterDao.getNotificationEvents(candidateMangaIds.toList())

            // Per titul: kandidati = nove z behu ∪ recovery, minus jiz dorucene,
            // dedup per cislo (cislovane) resp. per id (bezciselne - groupBy cisto
            // per cislo by je sloucilo do jedne a ztratilo specialy).
            val candidatesByManga = HashMap<String, MutableList<com.haise.jiyu.data.db.entity.ChapterEntity>>()
            results.forEach { result ->
                if (result.uniqueNewChapters.isNotEmpty()) {
                    candidatesByManga.getOrPut(result.manga.id) { mutableListOf() }.addAll(result.uniqueNewChapters)
                }
            }
            recoveryRows.forEach { row ->
                candidatesByManga.getOrPut(row.mangaId) { mutableListOf() }.add(row)
            }
            val mangaById = library.associateBy { it.id }
            val deliveredChapters = mutableListOf<com.haise.jiyu.data.db.entity.ChapterEntity>()
            for ((mangaId, rows) in candidatesByManga) {
                val manga = mangaById[mangaId] ?: continue
                val plan = com.haise.jiyu.data.repository.NotificationEvidence.planDelivery(rows, deliveredEvents)
                if (plan.uniqueForNotify.isEmpty()) continue
                val latest = plan.uniqueForNotify.maxByOrNull { it.chapterNumber }
                updatedManga.add(UpdatedMangaInfo(manga.title, manga.id, plan.uniqueForNotify.size, latest?.id))
                deliveredChapters.addAll(plan.allForEvidence)
            }
            if (updatedManga.isNotEmpty()) {
                if (settings.notifyNewChapters.first()) notify(updatedManga)
                chapterDao.insertNotificationEvents(
                    deliveredChapters.map { com.haise.jiyu.data.repository.NotificationEvidence.toEvent(it, now) }
                )
                // Nove kapitoly meni obsah widgetu (pokracovani ve cteni / police) -
                // systemovy periodicky update je na OEM optimalizacich nespolehlivy.
                runCatching { com.haise.jiyu.widget.refreshAllWidgets(applicationContext) }
            }
            Result.success()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Strop pokusů jako u SyncWorker/AutoBackupWorker - trvalá chyba (rozbitá DB
            // dotaz, chybějící oprávnění) by se jinak opakovala navždy při každém
            // periodickém běhu.
            e.report("work:chapterUpdate")
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    /** Primo do ctecky, kdyz zname konkretni novou kapitolu, jinak fallback na detail mangy
     * (nahlaseno v auditu - notifikace dosud vedly vzdy jen na detail). */
    private fun deepLinkFor(info: UpdatedMangaInfo): Uri =
        if (info.latestChapterId != null) {
            Uri.parse("jiyu://reader?chapterId=${Uri.encode(info.latestChapterId)}")
        } else {
            Uri.parse("jiyu://manga?mangaId=${Uri.encode(info.mangaId)}")
        }

    private fun notify(updated: List<UpdatedMangaInfo>) {
        // runCatching kolem CELEHO bloku: zamitnute POST_NOTIFICATIONS (Android 13+) vyhodi
        // SecurityException z nm.notify - bez tohohle by propadla do catch runUpdate() a
        // spustila Result.retry() cele knihovny (vsechny HTTP dotazy zdroju znovu) jen kvuli
        // notifikaci, a po 3. pokusu cela aktualizace "selhala" i kdyz data jsou v poradku.
        runCatching {
            notifyUnsafe(updated)
        }.onFailure { it.report("update:notify") }
    }

    private fun notifyUnsafe(updated: List<UpdatedMangaInfo>) {
        val nm = context.getSystemService(NotificationManager::class.java)
        val totalNew = updated.sumOf { it.count }

        if (updated.size == 1) {
            val info = updated.first()
            val intent = Intent(Intent.ACTION_VIEW, deepLinkFor(info)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                setClass(context, MainActivity::class.java)
            }
            val pi = PendingIntent.getActivity(context, info.mangaId.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

            nm.notify(info.mangaId.hashCode(), NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(if (info.count == 1) "1 nová kapitola" else "${info.count} nových kapitol")
                .setContentText(info.title)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build())
        } else {
            val bigText = updated.joinToString("\n") { "• ${it.title} (+${it.count})" }
            val summaryIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            val summaryPi = PendingIntent.getActivity(context, 0, summaryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

            updated.forEach { info ->
                val intent = Intent(Intent.ACTION_VIEW, deepLinkFor(info)).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                    setClass(context, MainActivity::class.java)
                }
                val pi = PendingIntent.getActivity(context, info.mangaId.hashCode(), intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

                nm.notify(info.mangaId.hashCode(), NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(if (info.count == 1) "1 nová kapitola" else "${info.count} nových kapitol")
                    .setContentText(info.title)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .setGroup("jiyu_updates")
                    .build())
            }

            nm.notify(0, NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("$totalNew nových kapitol")
                .setContentText("${updated.size} mang aktualizováno")
                .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
                .setContentIntent(summaryPi)
                .setAutoCancel(true)
                .setGroup("jiyu_updates")
                .setGroupSummary(true)
                .build())
        }
    }
}
