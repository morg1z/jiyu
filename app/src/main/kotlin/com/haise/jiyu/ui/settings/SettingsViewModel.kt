package com.haise.jiyu.ui.settings

import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.source.madara.CustomSourceTester
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import com.haise.jiyu.R
import com.haise.jiyu.data.backup.TachiyomiBackupImporter
import com.haise.jiyu.data.backup.TachiyomiImportResult
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.data.tracking.KitsuAuthManager
import com.haise.jiyu.data.tracking.KitsuRepository
import com.haise.jiyu.data.tracking.MalAuthManager
import com.haise.jiyu.data.tracking.MalRepository
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.haise.jiyu.backup.BackupManager
import com.haise.jiyu.backup.SettingsBackupManager
import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.update.ApkUpdateInstaller
import com.haise.jiyu.update.UpdateChecker
import com.haise.jiyu.update.UpdateDownloadState
import com.haise.jiyu.update.UpdateInfo
import com.haise.jiyu.source.madara.MadaraSelectors
import com.haise.jiyu.source.catalog.CatalogSource
import com.haise.jiyu.source.catalog.SourceCatalogManager
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.util.report
import com.haise.jiyu.util.toFriendlyMessage
import com.haise.jiyu.work.ChapterUpdateScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject

sealed interface SourceTestState {
    data object Idle    : SourceTestState
    data object Testing : SourceTestState
    data class  Success(val count: Int) : SourceTestState
    data class  Failure(val message: String) : SourceTestState
}

data class ReadingStats(
    val chaptersRead: Int  = 0,
    val readingTimeMs: Long = 0L,
)

sealed interface BackupUiState {
    data object Idle    : BackupUiState
    data object Working : BackupUiState
    data class  Success(val message: String) : BackupUiState
    data class  Error(val message: String)   : BackupUiState
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val translateRepository: com.haise.jiyu.translate.TranslateRepository,
    private val repository: MangaRepository,
    private val backupManager: BackupManager,
    private val settingsBackupManager: SettingsBackupManager,
    private val customSourceTester: CustomSourceTester,
    private val catalogManager: SourceCatalogManager,
    private val importedFontStore: com.haise.jiyu.ui.theme.ImportedFontStore,
    private val sourceManager: SourceManager,
    private val tachiyomiBackupImporter: TachiyomiBackupImporter,
    private val malAuthManager: MalAuthManager,
    private val malRepository: MalRepository,
    private val updateChecker: UpdateChecker,
    private val updateInstaller: ApkUpdateInstaller,
    private val kitsuAuthManager: KitsuAuthManager,
    private val kitsuRepository: KitsuRepository,
    private val muRepository: MangaUpdatesRepository,
    private val aniListRepository: AniListRepository,
    private val comickAuthManager: com.haise.jiyu.data.tracking.ComickAuthManager,
    private val comickRepository: com.haise.jiyu.data.tracking.ComickRepository,
    private val comickImportManager: com.haise.jiyu.data.tracking.ComickImportManager,
    private val customFontRepository: com.haise.jiyu.translate.CustomFontRepository,
    private val byokTranslateClient: com.haise.jiyu.translate.ByokTranslateClient,
    private val proxyRepository: com.haise.jiyu.source.interceptor.ProxyRepository,
    private val appLockManager: com.haise.jiyu.security.AppLockManager,
) : ViewModel() {

    val targetLanguage: StateFlow<String> = settings.targetLanguage
        .stateIn(viewModelScope, SharingStarted.Eagerly, "Czech")

    val onnxDownloadState: StateFlow<com.haise.jiyu.translate.OnnxDownloadState> =
        com.haise.jiyu.translate.OnnxModelManager.downloadState

    fun onnxReadyCount(): Int = com.haise.jiyu.translate.OnnxModelManager.readyCount(context)
    fun onnxTotalCount(): Int = com.haise.jiyu.translate.OnnxModelManager.ALL_SPECS.size
    fun onnxDownloadedBytes(): Long = com.haise.jiyu.translate.OnnxModelManager.downloadedBytes(context)

    fun downloadAllOnnxModels() {
        viewModelScope.launch { translateRepository.downloadAllOnnxModels() }
    }

    fun deleteAllOnnxModels() {
        translateRepository.deleteAllOnnxModels()
    }

    /** JIYU-94: nezávislá uživatelská volba chování SFX při AI překladu. */
    val sfxTranslationMode: StateFlow<com.haise.jiyu.translate.SfxTranslationMode> = settings.sfxTranslationMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.translate.SfxTranslationMode.DEFAULT)

    /** JIYU-94: nezávislá uživatelská volba chování textu přímo v kresbě / nápisů při AI překladu. */
    val artTextTranslationMode: StateFlow<com.haise.jiyu.translate.ArtTextTranslationMode> = settings.artTextTranslationMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.translate.ArtTextTranslationMode.DEFAULT)

    // ── Vlastní font pro bubliny v čtečce (viz CustomFontRepository, item 15) ──
    val customFontUrl: StateFlow<String> = settings.customFontUrl
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val _customFontStatus = MutableStateFlow<CustomFontStatus>(CustomFontStatus.Idle)
    val customFontStatus: StateFlow<CustomFontStatus> = _customFontStatus.asStateFlow()

    /** Stáhne a ověří font z [url] - URL se v nastavení uloží až po úspěchu, viz [CustomFontRepository.downloadAndApply]. */
    fun applyCustomFont(url: String) {
        if (url.isBlank()) return
        _customFontStatus.value = CustomFontStatus.Loading
        viewModelScope.launch {
            val result = customFontRepository.downloadAndApply(url.trim())
            _customFontStatus.value = result.fold(
                onSuccess = { CustomFontStatus.Success },
                onFailure = { CustomFontStatus.Error(it.message ?: "unknown error") },
            )
        }
    }

    fun clearCustomFont() {
        viewModelScope.launch {
            customFontRepository.clearCustomFont()
            _customFontStatus.value = CustomFontStatus.Idle
        }
    }

    // ── "Bring your own key" vlastní LLM endpoint (viz ByokTranslateClient, item 14) ──
    val byokEnabled: StateFlow<Boolean> = settings.byokEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val byokBaseUrl: StateFlow<String> = settings.byokBaseUrl
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")
    val byokModel: StateFlow<String> = settings.byokModel
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** true = appka má uložený API klíč (obsah samotný se čte jen při skutečném překladu, ne do UI). */
    private val _byokHasApiKey = MutableStateFlow(!byokTranslateClient.apiKey().isNullOrBlank())
    val byokHasApiKey: StateFlow<Boolean> = _byokHasApiKey.asStateFlow()

    fun setByokEnabled(enabled: Boolean) = viewModelScope.launch { settings.setByokEnabled(enabled) }

    /**
     * Uloží konfiguraci najednou (URL/model nešifrovaně do DataStore, klíč šifrovaně do
     * [com.haise.jiyu.security.SecureCredentialStore] - viz [ByokTranslateClient]). Prázdný
     * klíč = ponechat stávající pouze při zachování stejného serveru.
     */
    fun saveByokConfig(baseUrl: String, model: String, apiKey: String) {
        viewModelScope.launch {
            val newUrl = baseUrl.trim()
            val oldUrl = settings.byokBaseUrl.first().trim()
            val oldOrigin = byokOriginOf(oldUrl)
            val newOrigin = byokOriginOf(newUrl)
            // Invalidate before publishing a different endpoint to concurrent translations.
            if (oldUrl != newUrl && (oldOrigin == null || oldOrigin != newOrigin)) {
                byokTranslateClient.clearApiKey()
                _byokHasApiKey.value = false
            }
            settings.setByokBaseUrl(newUrl)
            settings.setByokModel(model.trim())
            if (apiKey.isNotBlank()) {
                byokTranslateClient.setApiKey(apiKey.trim())
                _byokHasApiKey.value = true
            }
        }
    }

    private fun byokOriginOf(rawUrl: String): String? = runCatching {
        val uri = java.net.URI(rawUrl)
        val scheme = uri.scheme?.lowercase() ?: return@runCatching null
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return@runCatching null
        val port = when {
            uri.port > 0 -> uri.port
            scheme == "https" -> 443
            scheme == "http" -> 80
            else -> -1
        }
        "$scheme://$host:$port"
    }.getOrNull()

    fun clearByokApiKey() {
        byokTranslateClient.clearApiKey()
        _byokHasApiKey.value = false
    }

    val theme: StateFlow<String> = settings.theme
        .stateIn(viewModelScope, SharingStarted.Eagerly, "system")

    val themeAccent: StateFlow<String> = settings.themeAccent
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.AccentOption.VIOLET)
    val uiFont: StateFlow<String> = settings.uiFont
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.ui.theme.UiFont.DEFAULT.key)

    /** JIYU-123: nezavisly font noveloveho cteni. */
    val novelFont: StateFlow<String> = settings.novelFont
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.ui.theme.UiFont.SYSTEM.key)

    /** JIYU-123: nezavisly font nadpisu. */
    val headingFont: StateFlow<String> = settings.headingFont
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.ui.theme.UiFont.SYSTEM.key)

    /** JIYU-122: importovane UI fonty - refreshovane rucne po importu/smazani. */
    private val _importedFonts = kotlinx.coroutines.flow.MutableStateFlow<List<com.haise.jiyu.ui.theme.ImportedFontMeta>>(emptyList())
    val importedFonts: StateFlow<List<com.haise.jiyu.ui.theme.ImportedFontMeta>> = _importedFonts

    /** One-shot udalost importu pro snackbar v UI (true = success). */
    private val _fontImportResult = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val fontImportResult: StateFlow<String?> = _fontImportResult
    val uiFontScale: StateFlow<Float> = settings.uiFontScale
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    val readingDirection: StateFlow<String> = settings.readingDirection
        .stateIn(viewModelScope, SharingStarted.Eagerly, "ltr")

    val readingMode: StateFlow<String> = settings.readingMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, "manga")

    val updateIntervalHours: StateFlow<Long> = settings.updateIntervalHours
        .stateIn(viewModelScope, SharingStarted.Eagerly, 12L)

    val tapZonesEnabled: StateFlow<Boolean> = settings.tapZonesEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val tapZoneGrid: StateFlow<com.haise.jiyu.ui.reader.TapZoneGrid> = settings.tapZoneGrid
        .map { com.haise.jiyu.ui.reader.TapZoneGrid.deserialize(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.ui.reader.TapZoneGrid())

    val longTapZoneGrid: StateFlow<com.haise.jiyu.ui.reader.TapZoneGrid> = settings.longTapZoneGrid
        .map { com.haise.jiyu.ui.reader.TapZoneGrid.deserialize(it, com.haise.jiyu.ui.reader.TapZoneGrid.DEFAULT_LONG_TAP_GRID) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.ui.reader.TapZoneGrid(com.haise.jiyu.ui.reader.TapZoneGrid.DEFAULT_LONG_TAP_GRID))

    fun setLongTapZoneGrid(grid: com.haise.jiyu.ui.reader.TapZoneGrid) =
        viewModelScope.launch { settings.setLongTapZoneGrid(grid.serialize()) }

    val readerColorFilter: StateFlow<com.haise.jiyu.ui.reader.ReaderColorFilterConfig> = settings.readerColorFilter
        .map { com.haise.jiyu.ui.reader.ReaderColorFilterConfig.deserialize(it) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.ui.reader.ReaderColorFilterConfig.DEFAULT)

    fun setReaderColorFilter(config: com.haise.jiyu.ui.reader.ReaderColorFilterConfig) =
        viewModelScope.launch { settings.setReaderColorFilter(config.serialize()) }

    val autoScrollSpeed: StateFlow<Float> = settings.autoScrollSpeed
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    fun setAutoScrollSpeed(speed: Float) =
        viewModelScope.launch { settings.setAutoScrollSpeed(speed) }

    val autoScrollPageIntervalSec: StateFlow<Int> = settings.autoScrollPageIntervalSec
        .stateIn(viewModelScope, SharingStarted.Eagerly, 6)

    fun setAutoScrollPageIntervalSec(seconds: Int) =
        viewModelScope.launch { settings.setAutoScrollPageIntervalSec(seconds) }

    /** Jazyk přeložených kapitol na MangaDexu - viz SettingsRepository.mangadexChapterLanguage. */
    val mangadexChapterLanguage: StateFlow<String> = settings.mangadexChapterLanguage
        .stateIn(viewModelScope, SharingStarted.Eagerly, "English")

    val webtoonScrollSpeed: StateFlow<Float> = settings.webtoonScrollSpeed
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    val readerTextScale: StateFlow<Float> = settings.readerTextScale
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1f)

    val doublePageSpread: StateFlow<Boolean> = settings.doublePageSpread
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val _cacheCount = MutableStateFlow(0)
    val cacheCount: StateFlow<Int> = _cacheCount.asStateFlow()

    // ── Stažené kapitoly ───��──────────────────────────────────────────────────
    val downloadedCount: StateFlow<Int> = repository.observeDownloadedCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    // ── Statistiky ────────────────────────────────────────────────────────────
    val readingStats: StateFlow<ReadingStats> = combine(
        settings.totalReadingTimeMs,
        repository.observeReadChaptersCount(),
    ) { timeMs, chaptersRead ->
        ReadingStats(chaptersRead, timeMs)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ReadingStats())

    // ── Záloha ────────────────────────────────────────────────────────────────
    private val _backupState = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
    val backupState: StateFlow<BackupUiState> = _backupState.asStateFlow()

    // ── Vlastní zdroje (Madara) ────────────────────────────────────────────────
    val customSources: StateFlow<List<CustomSourceEntity>> = repository.observeCustomSources()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _sourceTestState = MutableStateFlow<SourceTestState>(SourceTestState.Idle)
    val sourceTestState: StateFlow<SourceTestState> = _sourceTestState.asStateFlow()

    val isAniListAuthenticated: StateFlow<Boolean> = aniListRepository.isAuthenticated
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _aniListLoginError = MutableStateFlow<String?>(null)
    val aniListLoginError: StateFlow<String?> = _aniListLoginError.asStateFlow()

    val aniListHasClientId: Boolean get() = aniListRepository.hasClientId
    val aniListAuthUrl: String get() = aniListRepository.authUrl

    fun aniListSignOut() = viewModelScope.launch {
        try { aniListRepository.signOut() } catch (e: Exception) { e.report("settings:anilist:signOut") }
    }

    fun handleAniListCallback(token: String, state: String?) = viewModelScope.launch {
        _aniListLoginError.value = null
        try {
            val success = aniListRepository.handleCallback(token, state)
            if (!success) _aniListLoginError.value = context.getString(R.string.account_anilist_login_failed)
        } catch (e: Exception) {
            e.report("settings:anilist:handleCallback")
            _aniListLoginError.value = context.getString(R.string.account_anilist_login_failed)
        }
    }

    fun clearAniListLoginError() { _aniListLoginError.value = null }

    // ── MAL OAuth ────────────────────────────────────────────────────────────
    val malIsLoggedIn: StateFlow<Boolean> = malAuthManager.isLoggedIn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _malUsername = MutableStateFlow("")
    val malUsername: StateFlow<String> = _malUsername.asStateFlow()

    init {
        refreshImportedFonts()

        refreshCacheCount()
        viewModelScope.launch {
            malAuthManager.isLoggedIn.collect { loggedIn ->
                if (loggedIn) {
                    val profile = malRepository.getUserProfile()
                    _malUsername.value = profile?.optString("name") ?: ""
                } else {
                    _malUsername.value = ""
                }
            }
        }
    }

    fun setTargetLanguage(lang: String)  = viewModelScope.launch { settings.setTargetLanguage(lang) }
    fun setSfxTranslationMode(mode: com.haise.jiyu.translate.SfxTranslationMode) = viewModelScope.launch { settings.setSfxTranslationMode(mode) }
    fun setArtTextTranslationMode(mode: com.haise.jiyu.translate.ArtTextTranslationMode) = viewModelScope.launch { settings.setArtTextTranslationMode(mode) }
    fun setTheme(t: String)              = viewModelScope.launch { settings.setTheme(t) }
    fun setUiFont(key: String)           = viewModelScope.launch { settings.setUiFont(key) }
    fun setNovelFont(key: String)        = viewModelScope.launch { settings.setNovelFont(key) }
    fun setHeadingFont(key: String)      = viewModelScope.launch { settings.setHeadingFont(key) }

    fun refreshImportedFonts() = viewModelScope.launch {
        _importedFonts.value = importedFontStore.loadValid()
    }

    /** Import fontu z SAF uri - vysledek hlasi pres fontImportResult pro snackbar. */
    fun importFont(uri: Uri) = viewModelScope.launch {
        val result = importedFontStore.import(uri)
        refreshImportedFonts().join()
        _fontImportResult.value = result.fold(
            onSuccess = { "OK:${it.displayName}" },
            onFailure = { "ERR:${it.message ?: "import selhal"}" },
        )
    }

    fun deleteImportedFont(id: String) = viewModelScope.launch {
        importedFontStore.delete(id)
        // aktivni preference ukazujici na smazany font se resetuji na vychozi -
        // jinak by az do restartu resolution fallbackoval bez vedeni uzivatele
        val key = "imported:$id"
        if (settings.uiFont.first() == key) settings.setUiFont(com.haise.jiyu.ui.theme.UiFont.DEFAULT.key)
        if (settings.novelFont.first() == key) settings.setNovelFont(com.haise.jiyu.ui.theme.UiFont.SYSTEM.key)
        if (settings.headingFont.first() == key) settings.setHeadingFont(com.haise.jiyu.ui.theme.UiFont.SYSTEM.key)
        refreshImportedFonts()
    }

    fun consumeFontImportResult() { _fontImportResult.value = null }
    fun setUiFontScale(scale: Float)     = viewModelScope.launch { settings.setUiFontScale(scale) }
    fun setThemeAccent(a: String)        = viewModelScope.launch { settings.setThemeAccent(a) }
    /** Živý náhled akcentu během tahu hue sliderem (in-memory, bez DataStore zápisu). */
    fun previewThemeAccent(a: String?)   = settings.setThemeAccentPreview(a)
    fun setReadingDirection(dir: String) = viewModelScope.launch { settings.setReadingDirection(dir) }
    fun setReadingMode(mode: String)     = viewModelScope.launch { settings.setReadingMode(mode) }
    fun setTapZonesEnabled(enabled: Boolean)      = viewModelScope.launch { settings.setTapZonesEnabled(enabled) }
    fun setTapZoneGrid(grid: com.haise.jiyu.ui.reader.TapZoneGrid) = viewModelScope.launch { settings.setTapZoneGrid(grid.serialize()) }
    fun setMangadexChapterLanguage(lang: String)  = viewModelScope.launch { settings.setMangadexChapterLanguage(lang) }
    fun setWebtoonScrollSpeed(speed: Float)       = viewModelScope.launch { settings.setWebtoonScrollSpeed(speed) }
    fun setReaderTextScale(scale: Float)          = viewModelScope.launch { settings.setReaderTextScale(scale) }
    fun setDoublePageSpread(enabled: Boolean) = viewModelScope.launch { settings.setDoublePageSpread(enabled) }

    fun setUpdateInterval(hours: Long) = viewModelScope.launch {
        settings.setUpdateIntervalHours(hours)
        ChapterUpdateScheduler.schedule(context, hours, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE)
    }

    fun clearTranslationCache() = viewModelScope.launch {
        translateRepository.clearCache()
        _cacheCount.value = 0
    }

    fun exportBackup(uri: Uri) = viewModelScope.launch {
        _backupState.value = BackupUiState.Working
        backupManager.exportToUri(uri)
            .onSuccess { _backupState.value = BackupUiState.Success(context.getString(R.string.settings_backup_export_success)) }
            .onFailure { _backupState.value = BackupUiState.Error(it.message ?: context.getString(R.string.settings_backup_generic_export_error)) }
    }

    fun importBackup(uri: Uri) = viewModelScope.launch {
        _backupState.value = BackupUiState.Working
        backupManager.importFromUri(uri)
            .onSuccess { stats ->
                _backupState.value = BackupUiState.Success(
                    context.getString(
                        R.string.settings_backup_import_success,
                        context.resources.getQuantityString(R.plurals.backup_restored_manga, stats.mangaCount, stats.mangaCount),
                        context.resources.getQuantityString(R.plurals.backup_restored_chapters, stats.chapterCount, stats.chapterCount),
                    )
                )
            }
            .onFailure { _backupState.value = BackupUiState.Error(it.message ?: context.getString(R.string.settings_backup_generic_import_error)) }
    }

    fun clearBackupState() { _backupState.value = BackupUiState.Idle }

    // ── Záloha nastavení ──────────────────────────────────────────────────────
    private val _settingsBackupState = MutableStateFlow<BackupUiState>(BackupUiState.Idle)
    val settingsBackupState: StateFlow<BackupUiState> = _settingsBackupState.asStateFlow()

    fun exportSettings(uri: Uri) = viewModelScope.launch {
        _settingsBackupState.value = BackupUiState.Working
        settingsBackupManager.exportToUri(uri)
            .onSuccess { _settingsBackupState.value = BackupUiState.Success(context.getString(R.string.settings_backup_settings_export_success)) }
            .onFailure { _settingsBackupState.value = BackupUiState.Error(it.message ?: context.getString(R.string.settings_backup_generic_export_error)) }
    }

    fun importSettings(uri: Uri) = viewModelScope.launch {
        _settingsBackupState.value = BackupUiState.Working
        settingsBackupManager.importFromUri(uri)
            .onSuccess { count -> _settingsBackupState.value = BackupUiState.Success(context.resources.getQuantityString(R.plurals.settings_backup_settings_import_success, count, count)) }
            .onFailure { _settingsBackupState.value = BackupUiState.Error(it.message ?: context.getString(R.string.settings_backup_generic_import_error)) }
    }

    fun clearSettingsBackupState() { _settingsBackupState.value = BackupUiState.Idle }

    // ── Tachiyomi/Mihon import ────────────────────────────────────────────────
    private val _tachyImportResult = MutableStateFlow<TachiyomiImportResult?>(null)
    val tachyImportResult: StateFlow<TachiyomiImportResult?> = _tachyImportResult.asStateFlow()

    private val _tachyImportInProgress = MutableStateFlow(false)
    val tachyImportInProgress: StateFlow<Boolean> = _tachyImportInProgress.asStateFlow()

    fun importTachiyomiBackup(uri: Uri) {
        viewModelScope.launch {
            _tachyImportInProgress.value = true
            _tachyImportResult.value = tachiyomiBackupImporter.importFromUri(context, uri)
            _tachyImportInProgress.value = false
        }
    }

    fun clearTachyImportResult() { _tachyImportResult.value = null }

    fun deleteAllDownloads() = viewModelScope.launch {
        val chapters = repository.getAllLibraryChapters()
        val deletable = chapters.filter {
            it.downloadStatus == DownloadStatus.DOWNLOADED &&
                !com.haise.jiyu.util.ChapterStorage.isProtectedLocalImport(context, it.sourceId, it.localPath)
        }
        repository.deleteDownloadedChapters(deletable)
    }

    private fun refreshCacheCount() = viewModelScope.launch {
        // Novely se do cisla dlouho nepocitaly, takze "ulozene preklady" ukazovaly min,
        // nez kolik toho appka opravdu drzela. Proto uz popisek nemluvi o strankach.
        _cacheCount.value = translateRepository.cacheEntryCount()
    }

    fun addCustomSource(
        name: String,
        baseUrl: String,
        listItemSelector: String? = null,
        titleLinkSelector: String? = null,
        descriptionSelector: String? = null,
        statusSelector: String? = null,
        chapterListSelector: String? = null,
        pageImageSelector: String? = null,
        contentType: String = "MANGA",
        language: String = "en",
        nsfw: Boolean = false,
    ) = viewModelScope.launch {
        try {
            repository.addCustomSource(
                name = name,
                baseUrl = baseUrl,
                listItemSelector = listItemSelector,
                titleLinkSelector = titleLinkSelector,
                descriptionSelector = descriptionSelector,
                statusSelector = statusSelector,
                chapterListSelector = chapterListSelector,
                pageImageSelector = pageImageSelector,
                contentType = contentType,
                language = language,
                nsfw = nsfw,
            )
        } catch (e: IllegalArgumentException) {
            _sourceTestState.value = SourceTestState.Failure(e.message ?: e.toFriendlyMessage(context))
        }
    }

    fun deleteCustomSource(source: CustomSourceEntity) = viewModelScope.launch {
        repository.deleteCustomSource(source)
    }

    /** Zkusí načíst "populární" seznam ze zadané URL/selektorů bez uložení zdroje - ověří, že selektory na webu vůbec něco najdou. */
    fun testCustomSource(
        baseUrl: String,
        listItemSelector: String?,
        titleLinkSelector: String?,
        descriptionSelector: String?,
        statusSelector: String?,
        chapterListSelector: String?,
        pageImageSelector: String?,
    ) = viewModelScope.launch {
        _sourceTestState.value = SourceTestState.Testing
        try {
            val validUrl = com.haise.jiyu.util.CustomSourceUrlValidator.requireValid(baseUrl)
            val defaults = MadaraSelectors.DEFAULT
            val selectors = MadaraSelectors(
                listItem = listItemSelector?.ifBlank { null } ?: defaults.listItem,
                titleLink = titleLinkSelector?.ifBlank { null } ?: defaults.titleLink,
                description = descriptionSelector?.ifBlank { null } ?: defaults.description,
                status = statusSelector?.ifBlank { null } ?: defaults.status,
                chapterList = chapterListSelector?.ifBlank { null } ?: defaults.chapterList,
                pageImage = pageImageSelector?.ifBlank { null } ?: defaults.pageImage,
            )
            val count = customSourceTester.countPopular(validUrl, selectors)
            _sourceTestState.value = if (count > 0) {
                SourceTestState.Success(count)
            } else {
                SourceTestState.Failure(context.getString(R.string.settings_source_catalog_test_no_items))
            }
        } catch (e: Exception) {
            _sourceTestState.value = SourceTestState.Failure(e.toFriendlyMessage(context))
        }
    }

    fun clearSourceTestState() { _sourceTestState.value = SourceTestState.Idle }

    val malHasClientId: Boolean get() = BuildConfig.MAL_CLIENT_ID.isNotBlank()

    fun startMalOAuth(openBrowser: (Uri) -> Unit) = viewModelScope.launch {
        val clientId = BuildConfig.MAL_CLIENT_ID.takeIf { it.isNotBlank() } ?: return@launch
        val uri = malAuthManager.startOAuthFlow(clientId)
        openBrowser(uri)
    }

    fun malLogout() = viewModelScope.launch { malAuthManager.logout() }

    // ── Comick OAuth + knihovna ───────────────────────────────────────────────
    val comickIsConnected: StateFlow<Boolean> = comickAuthManager.isConnected
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val comickNeedsReconnect: StateFlow<Boolean> = comickAuthManager.needsReconnect
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    /** Scope skutecne udeleny na consent obrazovce - write funkce se gate'uji podle nej. */
    val comickHasWriteScope: StateFlow<Boolean> = comickAuthManager.hasWriteScope
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _comickUsername = MutableStateFlow("")
    val comickUsername: StateFlow<String> = _comickUsername.asStateFlow()

    private val _comickAvatarUrl = MutableStateFlow<String?>(null)
    val comickAvatarUrl: StateFlow<String?> = _comickAvatarUrl.asStateFlow()

    // Init AZ za deklaracemi _comickUsername/_comickAvatarUrl - viewModelScope bezi na
    // Main.immediate a isConnected emituje aktualni hodnotu synchronne pri collect,
    // takze blok deklarovany drive by se prisel na pole, ktera jeste nejsou
    // inicializovana (NPE pri konstrukci ViewModelu - realny pad zaznamenany na zarizeni).
    init {
        viewModelScope.launch {
            comickAuthManager.isConnected.collect { connected ->
                if (connected) {
                    val me = comickRepository.getMe()
                    _comickUsername.value = me?.username ?: ""
                    _comickAvatarUrl.value = me?.avatarUrl
                    settings.setComickUserName(me?.username)
                } else {
                    _comickUsername.value = ""
                    _comickAvatarUrl.value = null
                    settings.setComickUserName(null)
                }
            }
        }
    }

    val comickSyncMode: StateFlow<String> = settings.comickSyncMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.haise.jiyu.settings.ComickSyncMode.OFF)

    val comickLastSyncAt: StateFlow<Long> = settings.comickLastSyncAt
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val comickImportState: StateFlow<com.haise.jiyu.data.tracking.ComickImportState> = comickImportManager.state

    val comickHasClientId: Boolean get() = comickRepository.hasClientId

    /** [includeWrite] = re-auth se scope library:write (zapnuti obousmerne sync). */
    fun startComickOAuth(includeWrite: Boolean = false, openBrowser: (Uri) -> Unit) = viewModelScope.launch {
        val clientId = BuildConfig.COMICK_CLIENT_ID.takeIf { it.isNotBlank() } ?: return@launch
        val uri = comickAuthManager.startOAuthFlow(clientId, includeWrite = includeWrite)
        openBrowser(uri)
    }

    /** Odpojeni = revoke tokenu na Comicku + smazani lokalnich credentials. Lokalni knihovna zustava. */
    fun comickDisconnect() = viewModelScope.launch {
        val clientId = BuildConfig.COMICK_CLIENT_ID
        comickAuthManager.disconnect(clientId)
        settings.setComickSyncMode(com.haise.jiyu.settings.ComickSyncMode.OFF)
    }

    fun setComickSyncMode(mode: String) = viewModelScope.launch { settings.setComickSyncMode(mode) }

    fun startComickImport() = viewModelScope.launch { comickImportManager.fetchAndPreview() }

    fun confirmComickImport(preview: com.haise.jiyu.data.tracking.ComickImportPreview) =
        viewModelScope.launch {
            try {
                comickImportManager.applyPreview(preview)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Zavreni settings uprostred apply: aplikovane entry zustanou (idempotentni),
                // ale _state nesmi zustat viset v "Applying" - po znovuotevreni sheetu by se
                // ukazal mrtvy indikátor. Reset na Idle je bezpecny (state zije v singletonu).
                comickImportManager.reset()
                throw e
            }
        }

    fun resetComickImport() = comickImportManager.reset()

    // ── Kitsu OAuth ───────────────────────────────────────────────────────────
    val kitsuIsLoggedIn: StateFlow<Boolean> = kitsuAuthManager.isLoggedIn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val kitsuUsername: StateFlow<String> = kitsuAuthManager.username
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    private val _kitsuLoginLoading = MutableStateFlow(false)
    val kitsuLoginLoading: StateFlow<Boolean> = _kitsuLoginLoading.asStateFlow()

    private val _kitsuLoginError = MutableStateFlow<String?>(null)
    val kitsuLoginError: StateFlow<String?> = _kitsuLoginError.asStateFlow()

    fun kitsuLogin(email: String, password: String) = viewModelScope.launch {
        _kitsuLoginLoading.value = true
        _kitsuLoginError.value = null
        val ok = kitsuAuthManager.login(email, password)
        if (ok) {
            val userId = kitsuRepository.fetchUserId()
            if (userId != null) kitsuAuthManager.saveUserId(userId)
        } else {
            _kitsuLoginError.value = context.getString(R.string.settings_services_kitsu_login_failed)
        }
        _kitsuLoginLoading.value = false
    }

    fun kitsuLogout() = viewModelScope.launch { kitsuAuthManager.logout() }
    fun clearKitsuLoginError() { _kitsuLoginError.value = null }

    // ── MangaUpdates ──────────────────────────────────────────────────────────
    val muIsLoggedIn: StateFlow<Boolean> = muRepository.isLoggedIn
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val muUsername: StateFlow<String> = muRepository.username
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    private val _muLoginLoading = MutableStateFlow(false)
    val muLoginLoading: StateFlow<Boolean> = _muLoginLoading.asStateFlow()

    private val _muLoginError = MutableStateFlow<String?>(null)
    val muLoginError: StateFlow<String?> = _muLoginError.asStateFlow()

    fun muLogin(username: String, password: String) = viewModelScope.launch {
        _muLoginLoading.value = true
        _muLoginError.value = null
        val ok = muRepository.login(username, password)
        if (!ok) _muLoginError.value = context.getString(R.string.settings_services_mu_login_failed)
        _muLoginLoading.value = false
    }

    fun muLogout() = viewModelScope.launch { muRepository.logout() }
    fun clearMuLoginError() { _muLoginError.value = null }

    // ── Katalog zdrojů ───────────────────────────────────────────────────────
    fun getCatalog(): List<CatalogSource> = catalogManager.catalog

    // ── Skrytí / vypnutí vestavěných zdrojů (Settings > Zdroje) ──────────────
    val hiddenSourceIds: StateFlow<Set<String>> = settings.hiddenSourceIds
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val allManageableSources: StateFlow<List<com.haise.jiyu.source.MangaSource>> =
        sourceManager.observeAllRegistered()
            .map { all ->
                all.filterNot { it.isBroken || it.id == "comick" }
                    .sortedBy { it.name.lowercase() }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setSourceHidden(sourceId: String, hidden: Boolean) {
        viewModelScope.launch { settings.setSourceHidden(sourceId, hidden) }
    }

    fun clearHiddenSources() {
        viewModelScope.launch { settings.clearHiddenSources() }
    }

    // ── Adult zdroje (hromadný přepínač) ──────────────────────────────────────
    // Výchozí hodnota false, ne true - jinak by přepínač po startu na okamžik ukázal "zapnuto",
    // než dorazí skutečná hodnota z DataStore, a u zdrojů pro dospělé je to špatný směr chyby.
    /** Uložená proxy bez hesla, `null` = vypnuto - viz [com.haise.jiyu.ui.settings.NetworkProxySection]. */
    val proxy: StateFlow<com.haise.jiyu.settings.StoredProxy?> = proxyRepository.stored
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** `false` = neplatný vstup (adresa/port), nic se neuložilo. */
    suspend fun saveProxy(type: com.haise.jiyu.source.interceptor.ProxyType, host: String, port: String, user: String, password: String): Boolean =
        proxyRepository.save(type, host, port, user, password)

    fun clearProxy() = viewModelScope.launch { proxyRepository.clear() }

    /** Úsporný režim obrázků (proxy wsrv.nl), výchozí vypnuto - viz [com.haise.jiyu.ui.settings.ImageProxySection]. */
    val imageProxyEnabled: StateFlow<Boolean> = settings.imageProxyEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setImageProxyEnabled(enabled: Boolean) = viewModelScope.launch { settings.setImageProxyEnabled(enabled) }

    val showAdultSources: StateFlow<Boolean> = settings.showAdultSources
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setShowAdultSources(enabled: Boolean) = viewModelScope.launch { settings.setShowAdultSources(enabled) }

    /** Tri-state rezim adult zdroju (hide/mix/only) - viz AdultSourceMode. */
    val adultSourceMode: StateFlow<String> = settings.adultSourceMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.AdultSourceMode.HIDE)

    fun setAdultSourceMode(mode: String) = viewModelScope.launch { settings.setAdultSourceMode(mode) }

    // Výchozí "sources" (Klasický režim) - musí sedět s SettingsRepository.appMode, jinak by
    // přepínač po startu na okamžik ukázal špatný stav, než dorazí hodnota z DataStore.
    val appMode: StateFlow<String> = settings.appMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppMode.SOURCES)

    /** Povolené agregované režimy (toggly v Nastavení > Zdroje) - nezaměňovat s
     *  [appMode], což je právě aktivní režim. Toggly se vzájemně nevylučují. */
    val aggregatedModes: StateFlow<Set<String>> = settings.aggregatedModes
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun setAppMode(mode: String) = viewModelScope.launch { settings.setAppMode(mode) }

    fun setAggregatedModeEnabled(mode: String, enabled: Boolean) =
        viewModelScope.launch { settings.setAggregatedModeEnabled(mode, enabled) }

    // ── Soukromí ──────────────────────────────────────────────────────────────
    /** Potvrzená plnoletost z onboardingu - viz [SettingsKeys.IS_ADULT]. Odemyká přepínač výš. */
    val isAdult: StateFlow<Boolean> = settings.isAdult
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Obě strany přepínače řeší [SettingsRepository.setAdultConfirmed] - viz tam, proč.
    fun setIsAdult(adult: Boolean) = viewModelScope.launch { settings.setAdultConfirmed(adult) }

    val crashReporting: StateFlow<Boolean> = settings.crashReporting
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setCrashReporting(enabled: Boolean) = viewModelScope.launch { settings.setCrashReporting(enabled) }

    val appLockEnabled: StateFlow<Boolean> = settings.appLockEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val appLockBiometric: StateFlow<Boolean> = settings.appLockBiometric
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val appLockTimeoutSec: StateFlow<Int> = settings.appLockTimeoutSec
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    val screenshotPolicy: StateFlow<String> = settings.screenshotPolicy
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.ScreenshotPolicy.ALLOW)

    val globalIncognito: StateFlow<Boolean> = settings.globalIncognito
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val autoIncognitoNsfw: StateFlow<String> = settings.autoIncognitoNsfw
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.AutoIncognitoNsfw.OFF)

    fun setAppLockBiometric(enabled: Boolean) = viewModelScope.launch { settings.setAppLockBiometric(enabled) }
    fun setAppLockTimeoutSec(seconds: Int) = viewModelScope.launch { settings.setAppLockTimeoutSec(seconds) }
    fun setScreenshotPolicy(policy: String) = viewModelScope.launch { settings.setScreenshotPolicy(policy) }
    fun setGlobalIncognito(enabled: Boolean) = viewModelScope.launch { settings.setGlobalIncognito(enabled) }
    fun setAutoIncognitoNsfw(mode: String) = viewModelScope.launch { settings.setAutoIncognitoNsfw(mode) }

    suspend fun enableAppLock(pin: String): Boolean = appLockManager.enableWithPin(pin)
    suspend fun changeAppLockPin(currentPin: String, newPin: String): Boolean = appLockManager.changePin(currentPin, newPin)
    suspend fun disableAppLock(currentPin: String): Boolean = appLockManager.disableWithPin(currentPin)

    /** Řádek přehledu "zrcadel": zdroj, jeho původní host a případný uživatelem zadaný náhradní host. */
    data class SourceDomainRow(val id: String, val name: String, val originalHost: String?, val override: String?)

    /** Všechny zdroje (i skryté adult) s jejich doménou - pro nastavení náhradních domén. */
    val sourceDomainRows: StateFlow<List<SourceDomainRow>> =
        combine(sourceManager.observeAll(), settings.sourceDomainOverrides) { sources, overrides ->
            sources.map { s ->
                SourceDomainRow(
                    id = s.id,
                    name = s.name,
                    originalHost = s.homepageUrl?.let { runCatching { java.net.URI(it).host }.getOrNull() },
                    override = overrides[s.id],
                )
            }.sortedBy { it.name.lowercase() }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * Uloží náhradní doménu zdroje ([input] prázdný = zrušit). Vrací `false`, pokud vstup není platná doména -
     * volající pak ukáže chybu a nic se neuloží.
     */
    suspend fun setSourceDomain(sourceId: String, input: String): Boolean {
        if (input.isBlank()) { settings.setSourceDomainOverride(sourceId, null); return true }
        val host = com.haise.jiyu.source.interceptor.DomainOverrides.normalizeInput(input) ?: return false
        settings.setSourceDomainOverride(sourceId, host)
        return true
    }

    fun clearSourceDomain(sourceId: String) = viewModelScope.launch { settings.setSourceDomainOverride(sourceId, null) }

    /** Chyba načtení katalogu `source_catalog.json`, pokud selhalo (SRC-08). */
    val catalogLoadError: Throwable? get() = catalogManager.loadError

    /** Všechny registrované zdroje (vč. 18+/broken/ComicK) — jediný zdroj pravdy pro detekci duplicit v katalogu (SRC-08). */
    val allRegisteredSources: StateFlow<List<com.haise.jiyu.source.MangaSource>> =
        sourceManager.observeAllRegistered()

    /**
     * Zdroj z katalogu je "nainstalovaný" i pokud už existuje jako vestavěný (MangaDex, ComicK,
     * MANGA Plus, Dynasty, Manhwa68, ...) podle ID nebo kanonického hostu - jinak by šlo omylem
     * vytvořit druhý, rozbitý generický Madara záznam nad webem, co má vlastní dedikovaný parser.
     */
    fun isCatalogSourceInstalled(source: CatalogSource): Boolean =
        com.haise.jiyu.source.catalog.isCatalogEntryInstalled(
            entry = source,
            registeredSources = allRegisteredSources.value,
            customSources = customSources.value,
        )

    fun installCatalogSource(source: CatalogSource) = viewModelScope.launch {
        if (!isCatalogSourceInstalled(source)) {
            runCatching {
                repository.addCustomSource(
                    name = source.name,
                    baseUrl = source.baseUrl,
                    listItemSelector = null,
                    titleLinkSelector = null,
                    descriptionSelector = null,
                    statusSelector = null,
                    chapterListSelector = null,
                    pageImageSelector = null,
                    language = source.language,
                    nsfw = source.nsfw,
                )
            }
        }
    }

    // ── Auto-mazání stažených ─────────────────────────────────────────────────
    val autoDeleteRead: StateFlow<Boolean> = settings.autoDeleteRead
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val autoDeleteDelayDays: StateFlow<Int> = settings.autoDeleteDelayDays
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    fun setAutoDeleteRead(enabled: Boolean) = viewModelScope.launch { settings.setAutoDeleteRead(enabled) }
    fun setAutoDeleteDelayDays(days: Int)    = viewModelScope.launch { settings.setAutoDeleteDelayDays(days) }

    val downloadOnlyWifi: StateFlow<Boolean> = settings.downloadOnlyWifi
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setDownloadOnlyWifi(enabled: Boolean) = viewModelScope.launch { settings.setDownloadOnlyWifi(enabled) }

    // ── Předstahování stránek čtené kapitoly jen na WiFi ───────────────────────
    val prefetchPagesWifiOnly: StateFlow<Boolean> = settings.prefetchPagesWifiOnly
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setPrefetchPagesWifiOnly(enabled: Boolean) = viewModelScope.launch { settings.setPrefetchPagesWifiOnly(enabled) }

    // ── DNS-over-HTTPS (Cloudflare resolver vs. systémové DNS) ────────────────
    val dnsOverHttpsEnabled: StateFlow<Boolean> = settings.dnsOverHttpsEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setDnsOverHttpsEnabled(enabled: Boolean) = viewModelScope.launch { settings.setDnsOverHttpsEnabled(enabled) }

    // ── Automatický přechod na další kapitolu ─────────────────────────────────
    val autoNextChapter: StateFlow<Boolean> = settings.autoNextChapter
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setAutoNextChapter(enabled: Boolean) = viewModelScope.launch { settings.setAutoNextChapter(enabled) }

    // ── Nekonečné čtení (webtoon) ──────────────────────────────────────────────
    val infiniteScrollEnabled: StateFlow<Boolean> = settings.infiniteScrollEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setInfiniteScrollEnabled(enabled: Boolean) = viewModelScope.launch { settings.setInfiniteScrollEnabled(enabled) }

    // ── Přednačítání překladu další kapitoly light novel ─────────────────────
    val preloadNextNovelChapter: StateFlow<Boolean> = settings.preloadNextNovelChapter
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setPreloadNextNovelChapter(enabled: Boolean) = viewModelScope.launch { settings.setPreloadNextNovelChapter(enabled) }

    // ── 3D efekt otáčení stránek (novel i manga/manhwa reader) ────────────────
    val pageCurlEnabled: StateFlow<Boolean> = settings.pageCurlEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setPageCurlEnabled(enabled: Boolean) = viewModelScope.launch { settings.setPageCurlEnabled(enabled) }

    val curlStyle: StateFlow<String> = settings.curlStyle
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.CurlStyleSetting.CLASSIC)

    fun setCurlStyle(style: String) = viewModelScope.launch { settings.setCurlStyle(style) }

    // ── Přednačítání překladu další kapitoly manga/manhwa/manhua ─────────────
    val preloadNextChapterManga: StateFlow<Boolean> = settings.preloadNextChapterManga
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setPreloadNextChapterManga(enabled: Boolean) = viewModelScope.launch { settings.setPreloadNextChapterManga(enabled) }

    val preloadNextChapterWifiOnly: StateFlow<Boolean> = settings.preloadNextChapterWifiOnly
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setPreloadNextChapterWifiOnly(enabled: Boolean) = viewModelScope.launch { settings.setPreloadNextChapterWifiOnly(enabled) }

    // ── Složka stahování ─────────────────────────────────────────────────────
    val downloadFolderUri: StateFlow<String?> = settings.downloadFolderUri
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun setDownloadFolderUri(uri: String?) = viewModelScope.launch { settings.setDownloadFolderUri(uri) }

    // ── Jazyk aplikace ────────────────────────────────────────────────────────
    fun setLanguage(tag: String) {
        androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
            androidx.core.os.LocaleListCompat.forLanguageTags(tag)
        )
    }

    // ── Ořez okrajů stránek ───────────────────────────────────────────────────
    val cropBorders: StateFlow<Boolean> = settings.cropBorders
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setCropBorders(enabled: Boolean) = viewModelScope.launch { settings.setCropBorders(enabled) }

    // ── Nastavení čtečky ─────────────────────────────────────────────────────
    val keepScreenOn: StateFlow<Boolean> = settings.keepScreenOn
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val volumeKeysNav: StateFlow<Boolean> = settings.volumeKeysNav
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val skipReadChapters: StateFlow<Boolean> = settings.skipReadChapters
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setKeepScreenOn(enabled: Boolean)    = viewModelScope.launch { settings.setKeepScreenOn(enabled) }
    fun setVolumeKeysNav(enabled: Boolean)   = viewModelScope.launch { settings.setVolumeKeysNav(enabled) }
    fun setSkipReadChapters(enabled: Boolean) = viewModelScope.launch { settings.setSkipReadChapters(enabled) }

    // ── Čtečka — fullscreen & téma ────────────────────────────────────────────
    val fullscreenEnabled: StateFlow<Boolean> = settings.fullscreenEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val readerTheme: StateFlow<String> = settings.readerTheme
        .stateIn(viewModelScope, SharingStarted.Eagerly, "dark")

    val oledMode: StateFlow<Boolean> = settings.oledMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setFullscreenEnabled(enabled: Boolean) = viewModelScope.launch { settings.setFullscreenEnabled(enabled) }
    fun setReaderTheme(theme: String)           = viewModelScope.launch { settings.setReaderTheme(theme) }
    fun setReaderThemeWithOled(theme: String, oled: Boolean) = viewModelScope.launch { settings.setReaderThemeWithOled(theme, oled) }
    fun setOledMode(enabled: Boolean)           = viewModelScope.launch { settings.setOledMode(enabled) }

    // ── Přiblížení stránek ────────────────────────────────────────────────────
    val pageScale: StateFlow<String> = settings.pageScale
        .stateIn(viewModelScope, SharingStarted.Eagerly, "fit_width")

    fun setPageScale(scale: String) = viewModelScope.launch { settings.setPageScale(scale) }

    // ── Auto-záloha ───────────────────────────────────────────────────────────
    val autoBackupEnabled: StateFlow<Boolean> = settings.autoBackupEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setAutoBackupEnabled(enabled: Boolean) = viewModelScope.launch {
        settings.setAutoBackupEnabled(enabled)
        if (enabled) scheduleAutoBackup() else WorkManager.getInstance(context).cancelUniqueWork("auto_backup")
    }

    private fun scheduleAutoBackup() {
        val request = PeriodicWorkRequestBuilder<com.haise.jiyu.work.AutoBackupWorker>(1, TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "auto_backup",
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    // ── Uložená vyhledávání ───────────────────────────────────────────────────
    val savedSearches: StateFlow<List<String>> = settings.savedSearches
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun addSavedSearch(query: String) = viewModelScope.launch { settings.addSavedSearch(query) }
    fun removeSavedSearch(query: String) = viewModelScope.launch { settings.removeSavedSearch(query) }

    // ── Stahování — paralelní limit ───────────────────────────────────────────
    val parallelDownloads: StateFlow<Int> = settings.parallelDownloads
        .stateIn(viewModelScope, SharingStarted.Eagerly, 3)

    fun setParallelDownloads(n: Int) = viewModelScope.launch { settings.setParallelDownloads(n) }

    // ── CBZ export ────────────────────────────────────────────────────────────
    val saveAsCbz: StateFlow<Boolean> = settings.saveAsCbz
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    fun setSaveAsCbz(enabled: Boolean) = viewModelScope.launch { settings.setSaveAsCbz(enabled) }

    // ── Režim rozložení knihovny (nový vs. klasický) ─────────────────────────
    val libraryLayoutMode: StateFlow<String> = settings.libraryLayoutMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.LibraryLayoutMode.MODERN)

    fun setLibraryLayoutMode(mode: String) = viewModelScope.launch { settings.setLibraryLayoutMode(mode) }

    fun setGlassStyle(enabled: Boolean) = viewModelScope.launch { settings.setGlassStyle(enabled) }

    // ── Styl spodniho docku (auto/classic/pill) ──────────────────────────────
    val dockStyle: StateFlow<String> = settings.dockStyle
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.DockStyle.AUTO)

    fun setDockStyle(style: String) = viewModelScope.launch { settings.setDockStyle(style) }

    // ── Per-page přepisy vizuálního stylu (Styl stránek ve Vzhledu) ─────────
    val glassPageOverrides: StateFlow<Map<String, Boolean>> = settings.glassPageOverrides
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Globální výchozí styl - potřebný pro zobrazení efektivního stavu stránek bez přepisu. */
    val glassStyleGlobal: StateFlow<Boolean> = settings.glassStyle
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setGlassPageOverride(page: String, glass: Boolean) =
        viewModelScope.launch { settings.setGlassPageOverride(page, glass) }

    fun clearGlassPageOverride(page: String) =
        viewModelScope.launch { settings.clearGlassPageOverride(page) }

    // ── Rozložení zdrojů v Procházet (list/mřížka/auto) ─────────────────────
    val browseSourcesLayout: StateFlow<String> = settings.browseSourcesLayout
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.haise.jiyu.settings.BrowseSourcesLayout.AUTO)

    fun setBrowseSourcesLayout(mode: String) =
        viewModelScope.launch { settings.setBrowseSourcesLayout(mode) }

    // ── Mřížka knihovny — počet sloupců ──────────────────────────────────────
    val libraryGridColumns: StateFlow<Int> = settings.libraryGridColumns
        .stateIn(viewModelScope, SharingStarted.Eagerly, 3)

    fun setLibraryGridColumns(n: Int) = viewModelScope.launch { settings.setLibraryGridColumns(n) }

    // ── Výchozí kategorie pro nová manga ──────────────────────────────────────
    val defaultCategoryId: StateFlow<String?> = settings.defaultCategoryId
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun setDefaultCategoryId(id: String?) = viewModelScope.launch { settings.setDefaultCategoryId(id) }

    val categories: StateFlow<List<com.haise.jiyu.data.db.entity.CategoryEntity>> = repository.observeCategories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ── Notifikace — jednotlivé typy ─────────────────────────────────────────
    val notifyNewChapters: StateFlow<Boolean> = settings.notifyNewChapters
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setNotifyNewChapters(enabled: Boolean) = viewModelScope.launch { settings.setNotifyNewChapters(enabled) }

    val notifyDownloads: StateFlow<Boolean> = settings.notifyDownloads
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    fun setNotifyDownloads(enabled: Boolean) = viewModelScope.launch { settings.setNotifyDownloads(enabled) }

    // ── Cloudová záloha (SAF složka) ─────────────────────────────────────────
    val backupFolderUri: StateFlow<String?> = settings.backupFolderUri
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val autoBackupSafFallbackWarning: StateFlow<Boolean> = settings.autoBackupSafFallbackWarning
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    fun setBackupFolderUri(uri: String?) = viewModelScope.launch { settings.setBackupFolderUri(uri) }

    // ── Kontrola aktualizací (GitHub Releases) ───────────────────────────────
    val appVersion: String get() = BuildConfig.VERSION_NAME

    private val _updateCheckLoading = MutableStateFlow(false)
    val updateCheckLoading: StateFlow<Boolean> = _updateCheckLoading.asStateFlow()

    private val _updateInfo = MutableStateFlow<UpdateInfo?>(null)
    val updateInfo: StateFlow<UpdateInfo?> = _updateInfo.asStateFlow()

    private val _updateCheckedAndNoneFound = MutableStateFlow(false)
    val updateCheckedAndNoneFound: StateFlow<Boolean> = _updateCheckedAndNoneFound.asStateFlow()

    private val _updateCheckError = MutableStateFlow<String?>(null)
    val updateCheckError: StateFlow<String?> = _updateCheckError.asStateFlow()

    fun checkForUpdate() = viewModelScope.launch {
        _updateCheckLoading.value = true
        _updateCheckedAndNoneFound.value = false
        _updateCheckError.value = null
        when (val result = updateChecker.checkForUpdateResult(appVersion)) {
            is com.haise.jiyu.update.UpdateCheckResult.Available -> {
                _updateInfo.value = result.info
            }
            com.haise.jiyu.update.UpdateCheckResult.UpToDate -> {
                _updateInfo.value = null
                _updateCheckedAndNoneFound.value = true
            }
            is com.haise.jiyu.update.UpdateCheckResult.Error -> {
                _updateCheckError.value = result.cause.toFriendlyMessage(context)
            }
        }
        _updateCheckLoading.value = false
    }

    /** Skutečný stav teď žije v ApkUpdateInstaller (singleton), ne tady - viz jeho dokumentace proč. */
    val updateDownloadState: StateFlow<UpdateDownloadState> = updateInstaller.downloadState

    /**
     * Stáhne aktualizaci přes systémový DownloadManager - postup se hlásí do
     * [updateDownloadState] (a globálního overlaye, viz ApkUpdateInstaller.overlayVisible)
     * místo pouhého spoléhání na systémovou notifikaci. Po dokončení rovnou otevře
     * instalátor balíčků. Pokud appka ještě nemá povolení instalovat balíčky (Android 8+),
     * místo stažení otevře systémové nastavení, kde to uživatel povolí - musí to zkusit znovu poté.
     */
    fun downloadUpdate() {
        val apkUrl = _updateInfo.value?.apkUrl ?: return
        if (!updateInstaller.canInstallPackages(context)) {
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.settings_about_grant_install_permission),
                android.widget.Toast.LENGTH_LONG,
            ).show()
            updateInstaller.requestInstallPermission(context)
            return
        }
        updateInstaller.startDownload(context, apkUrl, _updateInfo.value?.version ?: appVersion, _updateInfo.value?.sha256)
    }
}

/** Stav stahování/ověřování vlastního fontu - viz [SettingsViewModel.applyCustomFont]. */
sealed interface CustomFontStatus {
    data object Idle : CustomFontStatus
    data object Loading : CustomFontStatus
    data object Success : CustomFontStatus
    data class Error(val message: String) : CustomFontStatus
}
