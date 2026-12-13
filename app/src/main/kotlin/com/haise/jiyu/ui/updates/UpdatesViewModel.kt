package com.haise.jiyu.ui.updates

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.UpdateItem
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import javax.inject.Inject

@HiltViewModel
class UpdatesViewModel @Inject constructor(
    private val repository: MangaRepository,
    private val settings: SettingsRepository,
    @param:ApplicationContext private val appContext: Context,
) : ViewModel() {

    init {
        viewModelScope.launch { settings.clearNewChapters() }
    }

    // JIYU-105: nullable loading pattern jako u knihovny (JIYU-101) - null znamena
    // "Room jeste neemitoval", ne "zadne novinky". Bez toho uzivatel s novinkami vidi
    // po startu kratce falesny prazdny stav, dokud DB nedodá prvni snapshot.
    val updates: StateFlow<List<UpdateItem>?> = repository.observeUpdates()
        .map { it as List<UpdateItem>? }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _refreshError = MutableStateFlow<String?>(null)
    val refreshError: StateFlow<String?> = _refreshError.asStateFlow()

    fun clearRefreshError() { _refreshError.value = null }

    fun refresh() {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            _refreshError.value = null
            // Az 5 soubezne (stejny vzor jako ChapterUpdateWorker, ktery na pozadi dela to
            // samy) - drivejsi sekvencni forEach cekalo na kazdou mangu/zdroj ZVLAST (jeden
            // pomaly/Cloudflare-chraneny zdroj tak zdrzel VSECHNY ostatni po nem), uzivatel
            // hlasil "aktualizace se stahuji nejak pomalu".
            val semaphore = Semaphore(5)
            val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
            try {
                coroutineScope {
                    // Stejný predikát jako ChapterUpdateWorker - titul vyřazený z aktualizací se ručně
                    // neobnovuje taky.
                    repository.getAllLibraryManga().filter { !it.excludeFromUpdates }.map { manga ->
                        async {
                            semaphore.withPermit {
                                try {
                                    val sManga = SManga(manga.sourceId, manga.url, manga.title, manga.coverUrl, manga.description, manga.status, contentType = manga.contentType)
                                    repository.refreshChapters(manga.id, sManga)
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    errors += manga.title
                                }
                            }
                        }
                    }.awaitAll()
                }
                if (errors.isNotEmpty()) {
                    val suffix = if (errors.size > 3) appContext.getString(R.string.library_refresh_error_and_more) else ""
                    _refreshError.value = appContext.getString(R.string.updates_refresh_error, errors.take(3).joinToString(), suffix)
                }
            } finally {
                // finally: výjimka mimo per-manga catch (např. DB při getAllLibraryManga) jinak nechala
                // indikátor točit navždy a další refresh se odmítl (guard nahoře).
                _isRefreshing.value = false
            }
        }
    }

    fun markAllRead() {
        viewModelScope.launch { repository.markEverythingRead() }
    }
}
