package com.haise.jiyu.ui.duplicates

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.util.ChapterStorage
import dagger.hilt.android.qualifiers.ApplicationContext
import com.haise.jiyu.data.repository.CanonicalDetection
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.util.normalizeMangaTitle
import com.haise.jiyu.util.report
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Kandidátská grupa z [CanonicalDetection] obohacená o priznak uz-sgrupovano
 * (zdrojove zaznamy uz sdili canonicalId - nabidne ungroup misto group).
 */
data class DuplicateGroup(
    val normalizedTitle: String,
    val items: List<MangaEntity>,
    val confidence: CanonicalDetection.Confidence = CanonicalDetection.Confidence.LIKELY,
    val evidence: List<String> = emptyList(),
    val alreadyGrouped: Boolean = false,
)

@HiltViewModel
class DuplicateDetectorViewModel @Inject constructor(
    private val repository: MangaRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    private val _groups = MutableStateFlow<List<DuplicateGroup>>(emptyList())
    val groups: StateFlow<List<DuplicateGroup>> = _groups.asStateFlow()

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    init { scan() }

    fun scan() {
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val library = repository.getAllLibraryManga()
                // JIYU-33: vice-signaly detekce (hard ID linky, alt-titly, autor/rok guardy)
                val candidates = CanonicalDetection.detectGroups(library)
                _groups.value = candidates.map { c ->
                    val sharedCanonical = c.members.map { it.canonicalId }.distinct().size == 1
                    DuplicateGroup(
                        normalizedTitle = normalizeMangaTitle(c.members.first().title),
                        items = c.members,
                        confidence = c.confidence,
                        evidence = c.evidence,
                        alreadyGrouped = sharedCanonical,
                    )
                }
            } catch (e: Exception) {
                // Bez catch by chyba z getAllLibraryManga() (napr. poskozeny radek v DB) byla
                // nezachycena vyjimka ve viewModelScope (SupervisorJob nema vlastni handler) -
                // ta appku spadne, ne jen necha obrazovku vecne tocit se.
                e.report("duplicates:scan")
            } finally {
                _isLoading.value = false
            }
        }
    }

    /**
     * JIYU-34: grupovani jen po explicitnim potvrzeni uzivatele (dry-run dialog v
     * UI ukaze evidenci predtim). Nedestruktivni, plne vratne pres ungroup.
     */
    fun groupItems(mangaIds: List<String>, displayTitle: String) {
        viewModelScope.launch {
            runCatching { repository.groupIntoCanonical(mangaIds, displayTitle) }
                .onFailure { it.report("duplicates:group") }
            scan()
        }
    }

    fun ungroupItem(mangaId: String) {
        viewModelScope.launch {
            runCatching { repository.ungroupFromCanonical(mangaId) }
                .onFailure { it.report("duplicates:ungroup") }
            scan()
        }
    }

    fun removeFromLibrary(mangaId: String) {
        viewModelScope.launch {
            repository.removeFromLibrary(mangaId)
            scan()
        }
    }
}
