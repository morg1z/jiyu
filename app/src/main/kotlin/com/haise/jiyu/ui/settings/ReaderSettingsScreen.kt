package com.haise.jiyu.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.haise.jiyu.R
import com.haise.jiyu.settings.CurlStyleSetting
import com.haise.jiyu.settings.ReadingDirection
import com.haise.jiyu.settings.ReadingMode
import com.haise.jiyu.translate.ArtTextTranslationMode
import com.haise.jiyu.translate.SfxTranslationMode
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.screenCanvas

private val TRANSLATE_LANGUAGES = listOf(
    "Czech"   to "Čeština",
    "Slovak"  to "Slovenčina",
    "English" to "English",
    "Polish"  to "Polski",
    "German"  to "Deutsch",
    "Spanish" to "Español",
    "French"  to "Français",
)

@Composable
fun ReaderSettingsScreen(
    onBack: () -> Unit,
    onOpenTapZones: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val language           by viewModel.targetLanguage.collectAsStateWithLifecycle()
    val sfxMode            by viewModel.sfxTranslationMode.collectAsStateWithLifecycle()
    val artTextMode        by viewModel.artTextTranslationMode.collectAsStateWithLifecycle()
    val direction          by viewModel.readingDirection.collectAsStateWithLifecycle()
    val readingMode        by viewModel.readingMode.collectAsStateWithLifecycle()
    val tapZonesEnabled    by viewModel.tapZonesEnabled.collectAsStateWithLifecycle()
    val tapZoneGrid        by viewModel.tapZoneGrid.collectAsStateWithLifecycle()
    val webtoonScrollSpeed by viewModel.webtoonScrollSpeed.collectAsStateWithLifecycle()
    val readerTextScale    by viewModel.readerTextScale.collectAsStateWithLifecycle()
    val doublePageSpread   by viewModel.doublePageSpread.collectAsStateWithLifecycle()
    val fullscreenEnabled  by viewModel.fullscreenEnabled.collectAsStateWithLifecycle()
    val readerTheme        by viewModel.readerTheme.collectAsStateWithLifecycle()
    val oledMode           by viewModel.oledMode.collectAsStateWithLifecycle()
    val autoNextChapter    by viewModel.autoNextChapter.collectAsStateWithLifecycle()
    val infiniteScrollEnabled by viewModel.infiniteScrollEnabled.collectAsStateWithLifecycle()
    val pageCurlEnabled    by viewModel.pageCurlEnabled.collectAsStateWithLifecycle()
    val curlStyle          by viewModel.curlStyle.collectAsStateWithLifecycle()
    val preloadNextNovelChapter by viewModel.preloadNextNovelChapter.collectAsStateWithLifecycle()
    val preloadNextChapterManga by viewModel.preloadNextChapterManga.collectAsStateWithLifecycle()
    val preloadNextChapterWifiOnly by viewModel.preloadNextChapterWifiOnly.collectAsStateWithLifecycle()
    val prefetchPagesWifiOnly by viewModel.prefetchPagesWifiOnly.collectAsStateWithLifecycle()
    val cropBorders        by viewModel.cropBorders.collectAsStateWithLifecycle()
    val pageScale          by viewModel.pageScale.collectAsStateWithLifecycle()
    val keepScreenOn       by viewModel.keepScreenOn.collectAsStateWithLifecycle()
    val volumeKeysNav      by viewModel.volumeKeysNav.collectAsStateWithLifecycle()
    val skipReadChapters   by viewModel.skipReadChapters.collectAsStateWithLifecycle()
    val customFontUrl      by viewModel.customFontUrl.collectAsStateWithLifecycle()
    val customFontStatus   by viewModel.customFontStatus.collectAsStateWithLifecycle()
    var customFontDraft by androidx.compose.runtime.saveable.rememberSaveable(customFontUrl) { androidx.compose.runtime.mutableStateOf(customFontUrl) }
    val byokEnabled        by viewModel.byokEnabled.collectAsStateWithLifecycle()
    val byokBaseUrl        by viewModel.byokBaseUrl.collectAsStateWithLifecycle()
    val byokModel          by viewModel.byokModel.collectAsStateWithLifecycle()
    val byokHasApiKey      by viewModel.byokHasApiKey.collectAsStateWithLifecycle()
    var byokBaseUrlDraft by androidx.compose.runtime.saveable.rememberSaveable(byokBaseUrl) { androidx.compose.runtime.mutableStateOf(byokBaseUrl) }
    var byokModelDraft by androidx.compose.runtime.saveable.rememberSaveable(byokModel) { androidx.compose.runtime.mutableStateOf(byokModel) }
    var byokApiKeyDraft by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf("") }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showPageScaleDialog by remember { mutableStateOf(false) }
    var showSfxModeDialog by remember { mutableStateOf(false) }
    var showArtTextModeDialog by remember { mutableStateOf(false) }

    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenCanvas()
                .padding(innerPadding),
        ) {
            SettingsSubScreenHeader(title = stringResource(R.string.settings_main_reader_title), onBack = onBack)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            ) {
                SettingsSection(title = stringResource(R.string.settings_reader_direction_title)) {
                    listOf(
                        ReadingDirection.LTR to stringResource(R.string.settings_reader_direction_ltr),
                        ReadingDirection.RTL to stringResource(R.string.settings_reader_direction_rtl),
                    ).forEach { (value, label) ->
                        GlassRadioRow(label = label, selected = direction == value, onClick = { viewModel.setReadingDirection(value) })
                    }
                }

                Spacer(Modifier.height(12.dp))

                SettingsSection(title = stringResource(R.string.settings_reader_mode_title)) {
                    listOf(
                        ReadingMode.MANGA   to stringResource(R.string.settings_reader_mode_manga),
                        ReadingMode.WEBTOON to stringResource(R.string.settings_reader_mode_webtoon),
                        ReadingMode.AUTO    to stringResource(R.string.settings_reader_mode_auto),
                    ).forEach { (value, label) ->
                        GlassRadioRow(label = label, selected = readingMode == value, onClick = { viewModel.setReadingMode(value) })
                    }
                }

                Spacer(Modifier.height(12.dp))

                // ── Zobrazení stránky ───────────────────────────────────────
                SettingsSection(title = stringResource(R.string.settings_reader_page_display_section_title)) {
                    val pageScaleOptions = listOf(
                        "fit_width"  to stringResource(R.string.settings_reader_page_scale_fit_width),
                        "fit_height" to stringResource(R.string.settings_reader_page_scale_fit_height),
                        "fit_screen" to stringResource(R.string.settings_reader_page_scale_fit_screen),
                        "stretch"    to stringResource(R.string.settings_reader_page_scale_stretch),
                    )
                    SettingsValueRow(
                        title = stringResource(R.string.settings_reader_page_scale_title),
                        value = pageScaleOptions.firstOrNull { it.first == pageScale }?.second ?: pageScaleOptions.first().second,
                        onClick = { showPageScaleDialog = true },
                    )
                    if (showPageScaleDialog) {
                        SettingsRadioDialog(
                            title = stringResource(R.string.settings_reader_page_scale_title),
                            options = pageScaleOptions,
                            selectedValue = pageScale,
                            onSelect = { viewModel.setPageScale(it) },
                            onDismiss = { showPageScaleDialog = false },
                        )
                    }

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_double_page_title),
                        description = stringResource(R.string.settings_reader_double_page_desc),
                        checked = doublePageSpread,
                        onCheckedChange = { viewModel.setDoublePageSpread(it) },
                    )

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_crop_borders_title),
                        description = stringResource(R.string.settings_reader_crop_borders_desc),
                        checked = cropBorders,
                        onCheckedChange = { viewModel.setCropBorders(it) },
                    )

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_fullscreen_title),
                        description = stringResource(R.string.settings_reader_fullscreen_desc),
                        checked = fullscreenEnabled,
                        onCheckedChange = { viewModel.setFullscreenEnabled(it) },
                    )

                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        val scrollSpeedDesc = stringResource(R.string.settings_reader_scroll_speed_desc)
                        // SET-3: draft behem tahu, do DataStore se zapise az pri pusteni
                        // (stejny vzor jako AccentHuePicker) - jinak kazdy frame tahu znamena
                        // zapis do preferenci a rekomposici cele obrazovky.
                        var speedDraft by remember { mutableStateOf<Float?>(null) }
                        // DataStore promitl novou hodnotu - draft se shodi.
                        LaunchedEffect(webtoonScrollSpeed) { speedDraft = null }
                        val shownSpeed = speedDraft ?: webtoonScrollSpeed
                        Text(stringResource(R.string.settings_reader_scroll_speed, String.format("%.1f", shownSpeed)), color = TextPrimary, fontSize = 14.sp)
                        Slider(
                            value = shownSpeed,
                            onValueChange = { speedDraft = it },
                            onValueChangeFinished = { speedDraft?.let(viewModel::setWebtoonScrollSpeed) },
                            valueRange = 0.5f..3.0f,
                            modifier = Modifier.semantics { contentDescription = scrollSpeedDesc },
                            colors = SliderDefaults.colors(thumbColor = GlowViolet, activeTrackColor = GlowViolet, inactiveTrackColor = GlowViolet.copy(alpha = 0.2f)),
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // ── Navigace a chování ──────────────────────────────────────
                SettingsSection(title = stringResource(R.string.settings_reader_navigation_section_title)) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_tap_zones_title),
                        description = stringResource(R.string.settings_reader_tap_zones_desc),
                        checked = tapZonesEnabled,
                        onCheckedChange = { viewModel.setTapZonesEnabled(it) },
                    )

                    if (tapZonesEnabled) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onOpenTapZones() }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.settings_reader_tap_zones_config), color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    stringResource(
                                        if (tapZoneGrid.grid == com.haise.jiyu.ui.reader.TapZoneGrid.DEFAULT_GRID) R.string.settings_tapzone_summary_default
                                        else R.string.settings_tapzone_summary_custom,
                                    ),
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                )
                            }
                            Text("›", color = TextSecondary, fontSize = 20.sp, modifier = Modifier.padding(start = 8.dp))
                        }
                    }

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_volume_keys_title),
                        description = stringResource(R.string.settings_reader_volume_keys_desc),
                        checked = volumeKeysNav,
                        onCheckedChange = { viewModel.setVolumeKeysNav(it) },
                    )

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_keep_screen_on_title),
                        description = stringResource(R.string.settings_reader_keep_screen_on_desc),
                        checked = keepScreenOn,
                        onCheckedChange = { viewModel.setKeepScreenOn(it) },
                    )

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_skip_read_title),
                        description = stringResource(R.string.settings_reader_skip_read_desc),
                        checked = skipReadChapters,
                        onCheckedChange = { viewModel.setSkipReadChapters(it) },
                    )

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_auto_next_title),
                        description = stringResource(R.string.settings_reader_auto_next_desc),
                        checked = autoNextChapter,
                        onCheckedChange = { viewModel.setAutoNextChapter(it) },
                    )

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_infinite_scroll_title),
                        description = stringResource(R.string.settings_reader_infinite_scroll_desc),
                        checked = infiniteScrollEnabled,
                        onCheckedChange = { viewModel.setInfiniteScrollEnabled(it) },
                    )
                }

                Spacer(Modifier.height(12.dp))

                // ── Otáčení stránek (novel + manga/manhwa) ────────────────
                SettingsSection(title = stringResource(R.string.settings_reader_page_curl_section_title)) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_page_curl_title),
                        description = stringResource(R.string.settings_reader_page_curl_desc),
                        checked = pageCurlEnabled,
                        onCheckedChange = { viewModel.setPageCurlEnabled(it) },
                    )
                    if (pageCurlEnabled) {
                        listOf(
                            CurlStyleSetting.CLASSIC to stringResource(R.string.settings_reader_curl_style_classic),
                            CurlStyleSetting.ROLL to stringResource(R.string.settings_reader_curl_style_roll),
                        ).forEach { (value, label) ->
                            GlassRadioRow(label = label, selected = curlStyle == value, onClick = { viewModel.setCurlStyle(value) })
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                // ── Přednačítání překladu ───────────────────────────────────
                SettingsSection(title = stringResource(R.string.settings_reader_preload_section_title)) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_preload_novel_title),
                        description = stringResource(R.string.settings_reader_preload_novel_desc),
                        checked = preloadNextNovelChapter,
                        onCheckedChange = { viewModel.setPreloadNextNovelChapter(it) },
                    )

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_preload_manga_title),
                        description = stringResource(R.string.settings_reader_preload_manga_desc),
                        checked = preloadNextChapterManga,
                        onCheckedChange = { viewModel.setPreloadNextChapterManga(it) },
                    )

                    if (preloadNextChapterManga) {
                        SettingsToggleRow(
                            title = stringResource(R.string.settings_reader_preload_manga_wifi_title),
                            description = stringResource(R.string.settings_reader_preload_manga_wifi_desc),
                            checked = preloadNextChapterWifiOnly,
                            onCheckedChange = { viewModel.setPreloadNextChapterWifiOnly(it) },
                        )
                    }

                    SettingsToggleRow(
                        title = stringResource(R.string.settings_reader_prefetch_pages_wifi_title),
                        description = stringResource(R.string.settings_reader_prefetch_pages_wifi_desc),
                        checked = prefetchPagesWifiOnly,
                        onCheckedChange = { viewModel.setPrefetchPagesWifiOnly(it) },
                    )
                }

                Spacer(Modifier.height(12.dp))

                SettingsSection(title = stringResource(R.string.settings_reader_theme_title)) {
                    val selectedTheme = if (oledMode) "true_black" else readerTheme
                    listOf(
                        "dark"       to stringResource(R.string.settings_reader_theme_dark_default),
                        "sepia"      to stringResource(R.string.settings_reader_theme_sepia),
                        "paper"      to stringResource(R.string.settings_reader_theme_paper),
                        "true_black" to stringResource(R.string.settings_reader_theme_true_black),
                    ).forEach { (value, label) ->
                        GlassRadioRow(
                            label = label,
                            selected = selectedTheme == value,
                            onClick = {
                                if (value == "true_black") viewModel.setReaderThemeWithOled("dark", true)
                                else viewModel.setReaderThemeWithOled(value, false)
                            },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                SettingsSection(title = stringResource(R.string.settings_reader_translate_section_title)) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        val textScaleDesc = stringResource(R.string.settings_reader_text_scale_desc)
                        // SET-3: draft behem tahu, persist az pri pusteni - viz scroll speed nahore.
                        var scaleDraft by remember { mutableStateOf<Float?>(null) }
                        LaunchedEffect(readerTextScale) { scaleDraft = null }
                        val shownScale = scaleDraft ?: readerTextScale
                        Text(stringResource(R.string.settings_reader_text_scale, String.format("%.1f", shownScale)), color = TextPrimary, fontSize = 14.sp)
                        Slider(
                            value = shownScale,
                            onValueChange = { scaleDraft = it },
                            onValueChangeFinished = { scaleDraft?.let(viewModel::setReaderTextScale) },
                            valueRange = 0.7f..1.6f,
                            modifier = Modifier.semantics { contentDescription = textScaleDesc },
                            colors = SliderDefaults.colors(thumbColor = GlowViolet, activeTrackColor = GlowViolet, inactiveTrackColor = GlowViolet.copy(alpha = 0.2f)),
                        )
                    }
                    val languageOptions = TRANSLATE_LANGUAGES
                    SettingsValueRow(
                        title = stringResource(R.string.settings_reader_target_language_title),
                        value = languageOptions.firstOrNull { it.first == language }?.second ?: languageOptions.first().second,
                        onClick = { showLanguageDialog = true },
                    )
                    if (showLanguageDialog) {
                        SettingsRadioDialog(
                            title = stringResource(R.string.settings_reader_target_language_title),
                            options = languageOptions,
                            selectedValue = language,
                            onSelect = { viewModel.setTargetLanguage(it) },
                            onDismiss = { showLanguageDialog = false },
                        )
                    }

                    // JIYU-94: samostatné uživatelské volby pro SFX a text přímo v kresbě/nápisy.
                    val sfxOptions = listOf(
                        SfxTranslationMode.KEEP_ORIGINAL to stringResource(R.string.settings_reader_sfx_mode_keep),
                        SfxTranslationMode.ANNOTATE      to stringResource(R.string.settings_reader_sfx_mode_annotate),
                        SfxTranslationMode.TRANSLATE     to stringResource(R.string.settings_reader_sfx_mode_translate),
                    )
                    SettingsValueRow(
                        title = stringResource(R.string.settings_reader_sfx_mode_title),
                        description = stringResource(R.string.settings_reader_sfx_mode_desc),
                        value = sfxOptions.firstOrNull { it.first == sfxMode }?.second ?: sfxOptions.first().second,
                        onClick = { showSfxModeDialog = true },
                    )
                    if (showSfxModeDialog) {
                        SettingsRadioDialog(
                            title = stringResource(R.string.settings_reader_sfx_mode_title),
                            options = sfxOptions,
                            selectedValue = sfxMode,
                            onSelect = { viewModel.setSfxTranslationMode(it) },
                            onDismiss = { showSfxModeDialog = false },
                        )
                    }

                    val artTextOptions = listOf(
                        ArtTextTranslationMode.KEEP_ORIGINAL to stringResource(R.string.settings_reader_art_text_mode_keep),
                        ArtTextTranslationMode.ANNOTATE      to stringResource(R.string.settings_reader_art_text_mode_annotate),
                        ArtTextTranslationMode.TRANSLATE     to stringResource(R.string.settings_reader_art_text_mode_translate),
                    )
                    SettingsValueRow(
                        title = stringResource(R.string.settings_reader_art_text_mode_title),
                        description = stringResource(R.string.settings_reader_art_text_mode_desc),
                        value = artTextOptions.firstOrNull { it.first == artTextMode }?.second ?: artTextOptions.first().second,
                        onClick = { showArtTextModeDialog = true },
                    )
                    if (showArtTextModeDialog) {
                        SettingsRadioDialog(
                            title = stringResource(R.string.settings_reader_art_text_mode_title),
                            options = artTextOptions,
                            selectedValue = artTextMode,
                            onSelect = { viewModel.setArtTextTranslationMode(it) },
                            onDismiss = { showArtTextModeDialog = false },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                ExpandableSettingsCard(
                    title = stringResource(R.string.settings_reader_advanced_title),
                    description = stringResource(R.string.settings_reader_advanced_desc),
                    initiallyExpanded = customFontUrl.isNotBlank() || byokEnabled || byokHasApiKey,
                ) {
                    Text(
                        stringResource(R.string.settings_reader_custom_font_title),
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(stringResource(R.string.settings_reader_custom_font_desc), color = TextSecondary, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        androidx.compose.material3.OutlinedTextField(
                            value = customFontDraft,
                            onValueChange = { customFontDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            placeholder = { Text(stringResource(R.string.settings_reader_custom_font_placeholder), color = TextSecondary.copy(alpha = 0.5f)) },
                            enabled = customFontStatus != com.haise.jiyu.ui.settings.CustomFontStatus.Loading,
                        )
                        Spacer(Modifier.height(8.dp))
                        Row {
                            androidx.compose.material3.Button(
                                onClick = { viewModel.applyCustomFont(customFontDraft) },
                                enabled = customFontDraft.isNotBlank() && customFontStatus != com.haise.jiyu.ui.settings.CustomFontStatus.Loading,
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(R.string.settings_reader_custom_font_apply)) }
                            Spacer(Modifier.width(8.dp))
                            androidx.compose.material3.OutlinedButton(
                                onClick = { customFontDraft = ""; viewModel.clearCustomFont() },
                                enabled = customFontUrl.isNotBlank() && customFontStatus != com.haise.jiyu.ui.settings.CustomFontStatus.Loading,
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(R.string.settings_reader_custom_font_clear)) }
                        }
                        Spacer(Modifier.height(6.dp))
                        when (val status = customFontStatus) {
                            com.haise.jiyu.ui.settings.CustomFontStatus.Loading -> Text(stringResource(R.string.settings_reader_custom_font_loading), color = TextSecondary, fontSize = 12.sp)
                            com.haise.jiyu.ui.settings.CustomFontStatus.Success -> Text(stringResource(R.string.settings_reader_custom_font_success), color = GlowViolet, fontSize = 12.sp)
                            is com.haise.jiyu.ui.settings.CustomFontStatus.Error -> Text(stringResource(R.string.settings_reader_custom_font_error, status.message), color = Color(0xFFEF5350), fontSize = 12.sp)
                            com.haise.jiyu.ui.settings.CustomFontStatus.Idle -> if (customFontUrl.isNotBlank()) {
                                Text(stringResource(R.string.settings_reader_custom_font_active, customFontUrl), color = TextSecondary, fontSize = 12.sp, maxLines = 1)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.settings_reader_byok_title),
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Text(stringResource(R.string.settings_reader_byok_desc), color = TextSecondary, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { viewModel.setByokEnabled(!byokEnabled) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(R.string.settings_reader_byok_enable), color = TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            androidx.compose.material3.Switch(checked = byokEnabled, onCheckedChange = { viewModel.setByokEnabled(it) })
                        }
                        if (byokEnabled) {
                            Spacer(Modifier.height(8.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = byokBaseUrlDraft,
                                onValueChange = { byokBaseUrlDraft = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(stringResource(R.string.settings_reader_byok_base_url_label)) },
                                placeholder = { Text(stringResource(R.string.settings_reader_byok_base_url_placeholder), color = TextSecondary.copy(alpha = 0.5f)) },
                            )
                            Spacer(Modifier.height(8.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = byokModelDraft,
                                onValueChange = { byokModelDraft = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(stringResource(R.string.settings_reader_byok_model_label)) },
                                placeholder = { Text(stringResource(R.string.settings_reader_byok_model_placeholder), color = TextSecondary.copy(alpha = 0.5f)) },
                            )
                            Spacer(Modifier.height(8.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = byokApiKeyDraft,
                                onValueChange = { byokApiKeyDraft = it },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text(stringResource(R.string.settings_reader_byok_api_key_label)) },
                                placeholder = {
                                    Text(
                                        stringResource(if (byokHasApiKey) R.string.settings_reader_byok_api_key_saved_placeholder else R.string.settings_reader_byok_api_key_placeholder),
                                        color = TextSecondary.copy(alpha = 0.5f),
                                    )
                                },
                                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            )
                            Spacer(Modifier.height(8.dp))
                            Row {
                                androidx.compose.material3.Button(
                                    onClick = {
                                        viewModel.saveByokConfig(byokBaseUrlDraft, byokModelDraft, byokApiKeyDraft)
                                        byokApiKeyDraft = ""
                                    },
                                    modifier = Modifier.weight(1f),
                                ) { Text(stringResource(R.string.common_save)) }
                                Spacer(Modifier.width(8.dp))
                                androidx.compose.material3.OutlinedButton(
                                    onClick = { viewModel.clearByokApiKey() },
                                    enabled = byokHasApiKey,
                                    modifier = Modifier.weight(1f),
                                ) { Text(stringResource(R.string.settings_reader_byok_clear_key)) }
                            }
                        }
                    }
                }

                val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                Spacer(Modifier.height(dockContentBottomPadding()))
            }
        }
    }
}
