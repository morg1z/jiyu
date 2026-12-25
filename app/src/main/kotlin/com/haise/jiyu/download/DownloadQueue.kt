package com.haise.jiyu.download

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DownloadQueue @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
) {
    suspend fun enqueueManual(repository: MangaRepository, chapter: ChapterEntity, mangaUrl: String) {
        if (chapter.sourceId == "comick") return
        if (chapter.downloadStatus != DownloadStatus.NOT_DOWNLOADED && chapter.downloadStatus != DownloadStatus.ERROR) return
        currentCoroutineContext().ensureActive()
        // Finish only this chapter's handoff if navigation cancels the requesting screen.
        withContext(NonCancellable) {
            repository.setDownloadStatus(chapter.id, DownloadStatus.QUEUED)
            try {
                enqueue(chapter, mangaUrl)
            } catch (e: Exception) {
                repository.setDownloadStatus(chapter.id, chapter.downloadStatus)
                throw e
            }
        }
    }

    suspend fun enqueue(chapter: ChapterEntity, mangaUrl: String) {
        val wifiOnly = settings.downloadOnlyWifi.first()
        val networkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED

        val data = Data.Builder()
            .putString(ChapterDownloadWorker.KEY_CHAPTER_ENTITY_ID, chapter.id)
            .putString(ChapterDownloadWorker.KEY_SOURCE_ID, chapter.sourceId)
            .putString(ChapterDownloadWorker.KEY_CHAPTER_URL, chapter.url)
            .putString(ChapterDownloadWorker.KEY_MANGA_URL, mangaUrl)
            .build()

        val request = OneTimeWorkRequestBuilder<ChapterDownloadWorker>()
            .setInputData(data)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .build()
            )
            // Explicitni misto spolehnuti na WorkManager default - stejna hodnota jako
            // scheduleChapterUpdates() v JiyuApp.kt, konzistentni napric appkou.
            // 30 s (ne 30 min jako u periodických aktualizací): stahování kapitoly je akce, na kterou
            // uživatel čeká, a přechodný výpadek sítě se do minuty obvykle spraví.
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag("download_${chapter.id}")
            .addTag("jiyu_download")
            .build()

        // enqueueUniqueWork + KEEP: bez tohohle by dvojtap na "Stáhnout", souběžný
        // auto-download z ChapterUpdateWorker a ruční stažení ze stejné kapitoly, nebo
        // opětovné zavolání enqueue() po restartu workeru mohly spustit DVA
        // ChapterDownloadWorker souběžně nad stejnou kapitolou - oba by zapisovaly do
        // stejných souborů stránek najednou. KEEP nechá už běžící/frontou čekající
        // stažení v klidu doběhnout a novou práci nezaloží; jakmile skončí (úspěchem i
        // chybou), další enqueue už projde normálně (typicky ruční retry).
        WorkManager.getInstance(context).enqueueUniqueWork(
            "download_${chapter.id}",
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    /** Id kapitol, jejichž stahování WorkManager pořád drží (čeká, běží, nebo se zopakuje) - přežívá i restart procesu. */
    suspend fun liveChapterIds(): Set<String> =
        WorkManager.getInstance(context).getWorkInfosByTagFlow("jiyu_download").first()
            .filterNot { it.state.isFinished }
            .flatMap { it.tags }
            .filter { it.startsWith(CHAPTER_TAG_PREFIX) }
            .mapTo(HashSet()) { it.removePrefix(CHAPTER_TAG_PREFIX) }

    fun cancel(chapterId: String) {
        WorkManager.getInstance(context).cancelAllWorkByTag("download_$chapterId")
    }

    fun cancelAll() {
        WorkManager.getInstance(context).cancelAllWorkByTag("jiyu_download")
    }

    /**
     * WorkManager pozastavení neumí, takže se práce zruší a kapitoly zůstanou v DB ve frontě. Příznak je
     * trvalý a zapisuje se první: bez něj by po restartu appky [MangaRepository.resetOrphanedDownloads]
     * frontu bez práce za ní zahodil (audit DATA-15).
     */
    suspend fun pauseAll() {
        settings.setDownloadsPaused(true)
        cancelAll()
    }

    suspend fun isPaused(): Boolean = settings.downloadsPaused.first()

    suspend fun clearPaused() {
        settings.setDownloadsPaused(false)
    }

    /**
     * `cancel()`/`cancelAll()` jen ODESLOU zruseni - WorkManager ho zpracuje asynchronne,
     * nikoliv okamzite. Kdyz volajici hned po nem prepise DB stav (napr. na NOT_DOWNLOADED),
     * muze prave bezici worker mezitim doskocit do uspesneho konce a svym markDownloaded()
     * ten reset prepsat zpatky (nahlaseny "cancel-vs-success race"). Tahle varianta pocka,
     * az WorkInfo pro dany tag skutecne prejde do finalniho stavu, nez volajici zapise DB -
     * bez potreby DB migrace/generation counteru. Bounded timeout jako zachranna sit, kdyby
     * WorkManager stav z nejakeho duvodu nikdy nedorazil (UI akce nesmi viset navzdy).
     */
    suspend fun cancelAndAwait(chapterIds: Collection<String>, timeoutMs: Long = 5000) {
        if (chapterIds.isEmpty()) return
        val wm = WorkManager.getInstance(context)
        val tags = chapterIds.mapTo(HashSet()) { "download_$it" }
        tags.forEach { wm.cancelAllWorkByTag(it) }
        withTimeoutOrNull(timeoutMs) {
            wm.getWorkInfosByTagFlow("jiyu_download").first { infos ->
                infos.none { info -> !info.state.isFinished && info.tags.any { it in tags } }
            }
        }
    }

    private companion object {
        const val CHAPTER_TAG_PREFIX = "download_"
    }
}
