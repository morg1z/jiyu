package com.haise.jiyu.ui.history

import com.haise.jiyu.data.repository.HistoryRepository
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.data.db.ReadHistoryDao
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import javax.inject.Inject

data class HistoryGroup(
    val label: String,
    val items: List<ReadHistoryEntity>,
)

@HiltViewModel
class HistoryViewModel @Inject constructor(
    private val historyRepository: HistoryRepository,
    @param:ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()
    fun setSearchQuery(query: String) { _searchQuery.value = query }

    val groups: StateFlow<List<HistoryGroup>?> = combine(
        historyRepository.observeRecent(),
        _searchQuery,
    ) { entries, query ->
        val filtered = if (query.isBlank()) entries
        else entries.filter {
            it.mangaTitle.contains(query, ignoreCase = true) ||
            it.chapterName.contains(query, ignoreCase = true)
        }
        groupByDate(filtered)
        // JIYU-105: nullable loading pattern - kombinace s _searchQuery (vzdy non-null)
        // by emitovala prazdny seznam uz pri prazdne DB emisi; nullable zajisti, ze
        // prvni hodnota je az realny snapshot z Room. null = nacita se.
    }.map { it as List<HistoryGroup>? }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    fun deleteEntry(entry: ReadHistoryEntity) {
        viewModelScope.launch { historyRepository.delete(entry.chapterId) }
    }

    fun clearAll() {
        viewModelScope.launch { historyRepository.deleteAll() }
    }

    private fun groupByDate(entries: List<ReadHistoryEntity>): List<HistoryGroup> {
        val today    = startOfDay(0)
        val yesterday = startOfDay(-1)
        val thisWeek = startOfDay(-6)

        val locale = appContext.resources.configuration.locales[0]
        val fmt = SimpleDateFormat("d. MMMM", locale)
        val todayLabel = appContext.getString(R.string.history_group_today)
        val yesterdayLabel = appContext.getString(R.string.history_group_yesterday)
        val thisWeekLabel = appContext.getString(R.string.history_group_this_week)

        return entries
            .groupBy { entry ->
                val t = entry.readAt
                when {
                    t >= today     -> todayLabel
                    t >= yesterday -> yesterdayLabel
                    t >= thisWeek  -> thisWeekLabel
                    else           -> fmt.format(Date(t))
                }
            }
            .map { (label, items) -> HistoryGroup(label, items) }
    }

    private fun startOfDay(offsetDays: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        cal.add(Calendar.DAY_OF_YEAR, offsetDays)
        return cal.timeInMillis
    }
}
