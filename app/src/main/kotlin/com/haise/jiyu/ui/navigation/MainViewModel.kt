package com.haise.jiyu.ui.navigation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.data.repository.debounceAfterFirst
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    private val settings: SettingsRepository,
    chapterDao: com.haise.jiyu.data.db.ChapterDao,
) : ViewModel() {

    // JIYU-114: badge se odvozuje z per-chapter stavu seenAt (pravda v DB),
    // ne z pocitadla v DataStore - pocitadlo driftovalo pri padu workera
    // a neodpovidalo skutecnemu obsahu feedu.
    val newChaptersCount: StateFlow<Int> = chapterDao.observeUnseenUpdatesCount()
        .debounceAfterFirst(300L)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val appMode: StateFlow<String> = settings.appMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppMode.SOURCES)

    /** Styl spodniho docku (auto/classic/pill) - nezavisly na vizualnim stylu stranek. */
    val dockStyle: StateFlow<String> = settings.dockStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.haise.jiyu.settings.DockStyle.AUTO)

    /** Globalni vizualni styl - dock ho sleduje v rezimu auto (ne per-page prepisy,
     * dock je sdileny chrome a nema se pri prepinani zalozek morfovat). */
    val glassStyleGlobal: StateFlow<Boolean> = settings.glassStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    /** Povolene agregovane rezimy - 18+ rezim se v sheetu ukazuje jen po explicitnim povoleni. */
    val aggregatedModes: StateFlow<Set<String>> = settings.aggregatedModes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val isAdult: StateFlow<Boolean> = settings.isAdult
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Prepina agregovane rezimy z long-press sheetu na zalozce Prochazet. */
    fun setAppMode(mode: String) = viewModelScope.launch { settings.setAppMode(mode) }

    // Tip "dlouhy stisk na Prochazet = prepinani rezimu" - nezavisly flag na
    // onboardingu, ukaze se i lidem, kteri onboarding uz davno prosli.
    val browseModeTipShown: StateFlow<Boolean> = settings.browseModeTipShown
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    fun setBrowseModeTipShown() = viewModelScope.launch { settings.setBrowseModeTipShown() }
}
