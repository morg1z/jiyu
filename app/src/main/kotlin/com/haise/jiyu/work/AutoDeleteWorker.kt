package com.haise.jiyu.work

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.util.ChapterStorage
import kotlinx.coroutines.flow.first
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

@HiltWorker
class AutoDeleteWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val repository: MangaRepository,
    private val settings: com.haise.jiyu.settings.SettingsRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val chapterId = inputData.getString(KEY_CHAPTER_ID) ?: return Result.failure()
        // Nastaveni se cte AZ pri behu, ne pri naplanovani - uloha se planuje s delay az
        // nekolik dni a uzivatel mezitim muze funkci vypnout; bez kontroly tady by naplanovana
        // prace smazala soubory i po vypnuti (audit - ztrata dat proti vuli uzivatele).
        if (!settings.autoDeleteRead.first()) return Result.success()
        val chapter = repository.getChapter(chapterId) ?: return Result.success()
        if (chapter.read && chapter.downloadStatus == DownloadStatus.DOWNLOADED &&
            !ChapterStorage.isProtectedLocalImport(context, chapter.sourceId, chapter.localPath)
        ) {
            if (!repository.deleteDownloadedChapters(listOf(chapter), automatic = true)) {
                return if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
            }
        }
        return Result.success()
    }

    companion object {
        const val KEY_CHAPTER_ID = "chapter_id"
        private const val MAX_RETRY_ATTEMPTS = 3

        fun schedule(context: Context, chapterId: String, delayDays: Long) {
            val data = Data.Builder().putString(KEY_CHAPTER_ID, chapterId).build()
            val request = OneTimeWorkRequestBuilder<AutoDeleteWorker>()
                .setInputData(data)
                .setInitialDelay(delayDays, TimeUnit.DAYS)
                .addTag("auto_delete")
                .build()
            // Unikatni prace na kapitolu - dřív každé přepnutí přečteno/nepřečteno (nebo opakovaná
            // návštěva poslední stránky) nechalo ve frontě další duplicitní úlohu.
            WorkManager.getInstance(context).enqueueUniqueWork("auto_delete_$chapterId", ExistingWorkPolicy.REPLACE, request)
        }
    }
}
