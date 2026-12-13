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
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.SManga
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.haise.jiyu.util.report

const val CHANNEL_ID = "chapter_updates"

/** Minimalni interval mezi refreshi kapitol Comick katalogovych titulu (24h) - viz runUpdate. */
private const val COMICK_REFRESH_INTERVAL_MS = 24 * 60 * 60 * 1000L

/** Sdílené per-title zámky proti souběhu hlavního a priority workera nad stejným titulem (viz doWork). */
private val refreshLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

@HiltWorker
class ChapterUpdateWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val repository: MangaRepository,
    private val downloadQueue: DownloadQueue,
    private val settings: SettingsRepository,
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
            val semaphore = Semaphore(5)
            val updatedManga = java.util.Collections.synchronizedList(mutableListOf<UpdatedMangaInfo>())
            val now = System.currentTimeMillis()

            coroutineScope {
                library.map { manga ->
                    async {
                        semaphore.withPermit {
                            // Dva unikátní work requesty (hlavní intervalový + častý priority,
                            // viz ChapterUpdateScheduler.schedulePriority) MOHOU běžet souběžně -
                            // bez zámku by titul na řadě v obou dostal dvojí refresh i dvojí
                            // notifikaci/auto-download enqueue. tryLock + skip (ne čekání):
                            // práci udělá ten první, druhý běh nemá smysl zdržovat.
                            val mangaLock = refreshLocks.getOrPut(manga.id) { Mutex() }
                            if (!mangaLock.tryLock()) return@withPermit
                            try {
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
                                if (!com.haise.jiyu.work.UpdatePriorityPolicy.isDue(
                                        lastReadAt = manga.lastReadAt,
                                        lastChapterRefreshAt = manga.lastChapterRefreshAt,
                                        now = now,
                                        baseIntervalMs = baseIntervalMs,
                                        sourceFloorMs = sourceFloor,
                                    )
                                ) return@withPermit
                                val sManga = SManga(manga.sourceId, manga.url, manga.title, manga.coverUrl, contentType = manga.contentType)
                                val newChapters = repository.refreshChapters(manga.id, sManga)
                                // Agregovane zdroje (ComicK) umi vydat stejne cislo kapitoly vic
                                // prekladatelskymi skupinami zaraz - kazda je samostatny radek,
                                // bez dedup by tak jedna nova kapitola znamenala 2-3 upozorneni
                                // (nahlaseno uzivatelem).
                                // Per-cislo preferujeme EN/otevritelnou variantu podle
                                // languageOpenRank: comick.art (agregator, multijazycny) muze
                                // vydat ne-EN variantu driv v poradi a auto-download by ji stahl
                                // misto anglicke (audit #15).
                                val uniqueNewChapters = newChapters
                                    .groupBy { it.chapterNumber }
                                    // JIYU-111: sdileny rank s feedem (languageOpenRank) - drive
                                    // firstOrNull{isEnglish} bral null jako EN, takze u skupiny
                                    // [null-lang, explicitni-en] zalezalo na nahodnem poradi radku
                                    // a notifikace/auto-download mohly cilit jinou variantu nez feed.
                                    .map { (_, rows) -> rows.minWithOrNull(com.haise.jiyu.data.repository.compareChapterVariants())!! }
                                if (uniqueNewChapters.isNotEmpty()) {
                                    val latest = uniqueNewChapters.maxByOrNull { it.chapterNumber }
                                    updatedManga.add(UpdatedMangaInfo(manga.title, manga.id, uniqueNewChapters.size, latest?.id))
                                }
                                if (manga.autoDownload && uniqueNewChapters.isNotEmpty() && manga.sourceId != "comick") {
                                    uniqueNewChapters.forEach { ch ->
                                        repository.setDownloadStatus(ch.id, DownloadStatus.QUEUED)
                                        downloadQueue.enqueue(ch, manga.url)
                                    }
                                }
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                e.report("work:chapterUpdate:manga")
                            } finally {
                                mangaLock.unlock()
                            }
                        }
                    }
                }.awaitAll()
            }

            if (updatedManga.isNotEmpty()) {
                if (settings.notifyNewChapters.first()) notify(updatedManga)
                settings.addNewChapters(updatedManga.sumOf { it.count })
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
