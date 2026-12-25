package com.haise.jiyu.ui.downloads

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.ChapterDownloadWorker
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.util.ChapterStorage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class DownloadGroup(val manga: MangaEntity, val chapters: List<ChapterEntity>)

@HiltViewModel
class DownloadManagerViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: MangaRepository,
    private val downloadQueue: DownloadQueue,
    private val settings: SettingsRepository,
) : ViewModel() {

    /** chapterId → progress 0..1 for currently running downloads */
    val downloadProgress: StateFlow<Map<String, Float>> =
        WorkManager.getInstance(context)
            .getWorkInfosByTagFlow("jiyu_download")
            .map { infos ->
                infos.filter { it.state == WorkInfo.State.RUNNING }
                    .associate { info ->
                        val chapterId = info.progress.getString(ChapterDownloadWorker.KEY_CHAPTER_ENTITY_ID) ?: ""
                        val progress  = info.progress.getFloat(ChapterDownloadWorker.KEY_PROGRESS, 0f)
                        chapterId to progress
                    }
                    .filterKeys { it.isNotEmpty() }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val downloadGroups: StateFlow<List<DownloadGroup>> = combine(
        repository.observeNonEmptyDownloads(),
        repository.observeLibrary(),
    ) { chapters, allManga ->
        val libraryById = allManga.associateBy { it.id }
        chapters.groupBy { it.mangaId }
            .mapNotNull { (mangaId, chs) ->
                // Stažené kapitoly titulu, který už není v knihovně, se dřív z přehledu ztratily
                // (a zabíraly místo bez možnosti smazání) - dohledá se řádek mimo knihovnu.
                val manga = libraryById[mangaId] ?: repository.getManga(mangaId) ?: return@mapNotNull null
                DownloadGroup(manga, chs.sortedByDescending { it.chapterNumber })
            }
            .sortedBy { it.manga.title }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Přepsatelné v unit testech pro deterministickou simulaci selhání mazání souborů (DATA-19). */
    internal var deleteFiles: (Context, String) -> Boolean = ChapterStorage::deleteRecursively

    /**
     * Žurnálované mazání stažených kapitol (audit DATA-19): nejprve zapíše cesty do úklidového
     * žurnálu, smaže soubory na IO a z DB resetuje jen kapitoly, jejichž soubory se skutečně
     * smazaly. Při selhání (např. odebrané SAF oprávnění) zůstane `localPath` i položka žurnálu
     * zachovaná, aby šlo mazání opakovat.
     */
    private suspend fun resetAndDeleteFiles(chapters: List<ChapterEntity>) {
        val deletable = chapters.filter {
            !ChapterStorage.isProtectedLocalImport(context, it.sourceId, it.localPath)
        }
        if (deletable.isEmpty()) return
        val pathById = deletable.mapNotNull { ch ->
            ch.localPath?.takeIf { it.isNotBlank() }?.let { ch.id to it }
        }.toMap()
        if (pathById.isNotEmpty()) settings.addPendingDownloadCleanups(pathById)
        val deletedIds = mutableListOf<String>()
        for (chapter in deletable) {
            val path = pathById[chapter.id]
            val ok = if (path == null) true
            else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { deleteFiles(context, path) }
            if (ok) {
                repository.resetDownloadForChapter(chapter.id)
                deletedIds += chapter.id
            }
        }
        if (deletedIds.isNotEmpty()) settings.removePendingDownloadCleanups(deletedIds)
    }

    fun deleteChapter(chapter: ChapterEntity) {
        viewModelScope.launch { resetAndDeleteFiles(listOf(chapter)) }
    }

    fun deleteManga(chapters: List<ChapterEntity>) {
        viewModelScope.launch { resetAndDeleteFiles(chapters) }
    }

    fun cancelChapter(chapter: ChapterEntity) = cancelDownloads(listOf(chapter))

    /** Zruší jen stahování tohohle titulu - ostatní ve frontě běží dál a stažené kapitoly zůstávají. */
    fun cancelManga(chapters: List<ChapterEntity>) = cancelDownloads(chapters)

    private fun cancelDownloads(chapters: List<ChapterEntity>) {
        viewModelScope.launch {
            val ids = chapters.filter { it.downloadStatus != DownloadStatus.DOWNLOADED }.map { it.id }
            // cancelAndAwait pocka na skutecne zastaveni workeru - bez tohohle mohl worker
            // dokoncit stazeni PO resetu a svym markDownloaded() ho prepsat zpatky (nahlaseny
            // "cancel-vs-success race").
            downloadQueue.cancelAndAwait(ids)
            // Stav se cte znovu z DB: kapitola, ktera se mezitim stihla dostahnout, ma soubory na disku a
            // reset by na ne zapomnel (audit DATA-18).
            ids.filter { repository.getChapter(it)?.downloadStatus != DownloadStatus.DOWNLOADED }
                .forEach { repository.resetDownloadForChapter(it) }
            // Zrušením poslední čekající kapitoly není co pozastavovat.
            if (!repository.hasActiveDownloads()) downloadQueue.clearPaused()
        }
    }

    /** Uložené v nastavení, ne jen tady: pauza musí přežít odchod z obrazovky i restart appky. */
    val isPaused: StateFlow<Boolean> = settings.downloadsPaused
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun pauseAll() {
        val running = downloadGroups.value.flatMap { it.chapters }
            .filter { it.downloadStatus == DownloadStatus.DOWNLOADING }.map { it.id }
        viewModelScope.launch {
            downloadQueue.pauseAll()
            // Zrušený worker stav nepřepisuje - bez tohohle by se rozdělaná kapitola tvářila, že pořád běží.
            downloadQueue.cancelAndAwait(running)
            running.filter { repository.getChapter(it)?.downloadStatus == DownloadStatus.DOWNLOADING }
                .forEach { repository.setDownloadStatus(it, DownloadStatus.QUEUED) }
        }
    }

    fun resumeAll() {
        val groups = downloadGroups.value
        viewModelScope.launch {
            downloadQueue.clearPaused()
            groups.forEach { group ->
                group.chapters
                    .filter {
                        it.downloadStatus == DownloadStatus.NOT_DOWNLOADED ||
                        it.downloadStatus == DownloadStatus.ERROR ||
                        it.downloadStatus == DownloadStatus.QUEUED ||
                        it.downloadStatus == DownloadStatus.DOWNLOADING
                    }
                    .forEach { chapter ->
                        repository.setDownloadStatus(chapter.id, DownloadStatus.QUEUED)
                        downloadQueue.enqueue(chapter, group.manga.url)
                    }
            }
        }
    }

    val totalStorageBytes: StateFlow<Long> = downloadGroups.map { groups ->
        groups.sumOf { group ->
            group.chapters.sumOf { chapter ->
                chapter.localPath?.let { path -> ChapterStorage.sizeBytes(context, path) } ?: 0L
            }
        }
    }.flowOn(kotlinx.coroutines.Dispatchers.IO) // rekurzivni pruchod adresari (u SAF IPC) nesmi bezet na Main - audit nalez JIYU-UI-1
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    fun deleteReadChapters() {
        viewModelScope.launch {
            val allChapters = downloadGroups.value.flatMap { it.chapters }
            resetAndDeleteFiles(
                allChapters.filter {
                    it.read && it.downloadStatus == DownloadStatus.DOWNLOADED &&
                        !ChapterStorage.isProtectedLocalImport(context, it.sourceId, it.localPath)
                }
            )
        }
    }
}
