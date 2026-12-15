package com.haise.jiyu.ui.updates

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.UpdateItem
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.source.SourceManager
import kotlinx.coroutines.CancellationException
import com.haise.jiyu.source.SManga
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class UpdatesViewModel @Inject constructor(
    private val repository: MangaRepository,
    private val refresher: com.haise.jiyu.data.repository.LibraryRefresher,
    private val chapterDao: ChapterDao,
    private val downloadQueue: DownloadQueue,
    private val sources: SourceManager,
    @param:ApplicationContext private val appContext: Context,
) : ViewModel() {

    init {
        // JIYU-114: otevreni feedu = novinky zaregistrovane. Badge se odvozuje
        // z seenAt, takze tahle jedina operace je konzistentni "seen" semantika -
        // read (obsah cteny v ctece) zustava netknute.
        viewModelScope.launch { chapterDao.markAllUpdatesSeen() }
    }

    // JIYU-105: nullable loading pattern jako u knihovny (JIYU-101) - null znamena
    // "Room jeste neemitoval", ne "zadne novinky". Bez toho uzivatel s novinkami vidi
    // po startu kratce falesny prazdny stav, dokud DB nedodá prvni snapshot.
    val updates: StateFlow<List<UpdateItem>?> = repository.observeUpdates()
        // JIYU-35: dedup logicke kapitoly napric edicemi kanonicke grupy (jedna
        // novinka = jeden radek i kdyz vyjde ve dvou edicich); viz dedupeCanonicalUpdates.
        .map { dedupeCanonicalUpdates(it) as List<UpdateItem>? }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _refreshError = MutableStateFlow<String?>(null)
    val refreshError: StateFlow<String?> = _refreshError.asStateFlow()

    fun clearRefreshError() { _refreshError.value = null }

    fun sourceName(id: String) = sources.getByIdSync(id)?.name ?: id

    fun download(item: UpdateItem) {
        viewModelScope.launch {
            try {
                val chapter = repository.getChapter(item.chapterId) ?: return@launch
                val manga = repository.getManga(chapter.mangaId) ?: return@launch
                downloadQueue.enqueueManual(repository, chapter, manga.url)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _refreshError.value = appContext.getString(R.string.download_notification_failed_title)
            }
        }
    }

    fun refresh() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            _refreshError.value = null
            try {
                // Sdilena pipeline (JIYU-113): titul prave refreshovany workerem se
                // preskoci (Room flow vysledek doruci reaktivne), auto-download novinek
                // se spusti i z teto cesty. Rucni refresh nema freshness floor -
                // uzivatel si ho explicitni zadal. Notifikace/badge zustavaji workeru
                // (tady je uzivatel pritomen u obrazovky).
                val candidates = repository.getAllLibraryManga().filter { !it.excludeFromUpdates }
                val results = refresher.refreshBatch(candidates)
                val errors = results.filter { it.failed }.map { it.manga.title }
                if (errors.isNotEmpty()) {
                    val suffix = if (errors.size > 3) appContext.getString(R.string.library_refresh_error_and_more) else ""
                    _refreshError.value = appContext.getString(R.string.updates_refresh_error, errors.take(3).joinToString(), suffix)
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun markAllRead() {
        viewModelScope.launch { repository.markEverythingRead() }
    }
}
