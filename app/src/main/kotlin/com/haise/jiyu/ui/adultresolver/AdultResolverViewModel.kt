package com.haise.jiyu.ui.adultresolver

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.adult.AdultResolver
import com.haise.jiyu.source.comick.ResolvedCandidate
import com.haise.jiyu.util.report
import com.haise.jiyu.util.toFriendlyMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Řazení 18+ kandidátů:
 *  1. oblíbený zdroj s alespoň jednou kapitolou
 *  2. anglický zdroj s kapitolami
 *  3. nejvíc kapitol (nejúplnější seriálová kopie)
 *  4. původní zdroj z kliknuté karty (tie-breaker pro 1kapitolové doujinshi)
 */
internal fun rankAdultCandidates(
    candidates: List<ResolvedCandidate>,
    originSourceId: String? = null,
): List<ResolvedCandidate> =
    candidates.sortedWith(
        compareByDescending<ResolvedCandidate> { it.isFavorite && it.matchedChapterCount > 0 }
            .thenByDescending { it.source.language.startsWith("en", ignoreCase = true) && it.matchedChapterCount > 0 }
            .thenByDescending { it.matchedChapterCount }
            .thenByDescending { originSourceId != null && it.source.id == originSourceId }
    )

@HiltViewModel
class AdultResolverViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val resolver: AdultResolver,
    private val repository: MangaRepository,
) : ViewModel() {

    val title: String = checkNotNull(savedStateHandle["title"])
    private val originSourceId: String? = savedStateHandle.get<String>("sourceId")?.takeIf { it.isNotBlank() }
    private val originUrl: String? = savedStateHandle.get<String>("url")?.takeIf { it.isNotBlank() }
    private val originCoverUrl: String? = savedStateHandle.get<String>("coverUrl")?.takeIf { it.isNotBlank() }

    private var searchJob: Job? = null
    private var hasAutoResolved = false

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _candidates = MutableStateFlow<List<ResolvedCandidate>>(emptyList())
    val candidates: StateFlow<List<ResolvedCandidate>> = _candidates.asStateFlow()

    private val _searchingMore = MutableStateFlow(false)
    val searchingMore: StateFlow<Boolean> = _searchingMore.asStateFlow()

    private val _resolving = MutableStateFlow(false)
    val resolving: StateFlow<Boolean> = _resolving.asStateFlow()

    private val _openedMangaId = MutableStateFlow<String?>(null)
    val openedMangaId: StateFlow<String?> = _openedMangaId.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun clearError() { _error.value = null }

    init {
        searchJob = viewModelScope.launch {
            try {
                _searchingMore.value = true
                resolver.findCandidatesFlow(
                    adultTitle = title,
                    originSourceId = originSourceId,
                    originUrl = originUrl,
                    originCoverUrl = originCoverUrl,
                )
                    .onCompletion {
                        _searchingMore.value = false
                        if (hasAutoResolved) return@onCompletion
                        val sorted = rankAdultCandidates(_candidates.value, originSourceId)
                        _candidates.value = sorted
                        sorted.firstOrNull()?.let { selectCandidate(it) }
                    }
                    .collect { candidate ->
                        _candidates.value = _candidates.value + candidate
                        _loading.value = false
                        if (!hasAutoResolved && candidate.isFavorite && candidate.matchedChapterCount > 0) {
                            hasAutoResolved = true
                            selectCandidate(candidate)
                            coroutineContext.job.cancel()
                            ensureActive()
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("adultresolver:findCandidates")
            } finally {
                _loading.value = false
                _searchingMore.value = false
            }
        }
    }

    fun selectCandidate(candidate: ResolvedCandidate) {
        if (_resolving.value) return
        _resolving.value = true
        viewModelScope.launch {
            try {
                val prefetched = candidate.prefetchedChapters
                _openedMangaId.value = if (!prefetched.isNullOrEmpty()) {
                    repository.seedPreview(candidate.manga, prefetched)
                } else {
                    repository.registerPreview(candidate.manga)
                }
            } catch (e: Exception) {
                e.report("adultresolver:selectCandidate")
                _error.value = e.toFriendlyMessage()
            } finally {
                _resolving.value = false
            }
        }
    }
}
