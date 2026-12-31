package com.haise.jiyu.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.haise.jiyu.R
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.components.localizedLanguageName
import com.haise.jiyu.ui.theme.Cyan
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.screenCanvas
import compose.icons.TablerIcons
import compose.icons.tablericons.Plus
import compose.icons.tablericons.Trash

@Composable
fun SourcesSettingsScreen(
    onBack: () -> Unit,
    onOpenSourceCatalog: () -> Unit,
    onOpenCustomCss: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val customSources by viewModel.customSources.collectAsStateWithLifecycle()
    val showAdultSources by viewModel.showAdultSources.collectAsStateWithLifecycle()
    val adultSourceMode by viewModel.adultSourceMode.collectAsStateWithLifecycle()
    val aggregatedModes by viewModel.aggregatedModes.collectAsStateWithLifecycle()
    val hiddenSourceIds by viewModel.hiddenSourceIds.collectAsStateWithLifecycle()
    val manageableSources by viewModel.allManageableSources.collectAsStateWithLifecycle()
    val mangadexChapterLanguage by viewModel.mangadexChapterLanguage.collectAsStateWithLifecycle()
    var showMangadexLangDialog by remember { mutableStateOf(false) }

    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenCanvas()
                .padding(innerPadding),
        ) {
            SettingsSubScreenHeader(title = stringResource(R.string.settings_main_sources_title), onBack = onBack)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            ) {
                SettingsSection(title = stringResource(R.string.settings_sources_section_title)) {
                    OutlinedButton(
                        onClick = onOpenSourceCatalog,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                    ) {
                        Text(stringResource(R.string.settings_sources_catalog_button, viewModel.getCatalog().size))
                    }
                    Text(
                        text = stringResource(R.string.settings_sources_catalog_explanation),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 4.dp),
                    )
                    OutlinedButton(
                        onClick = onOpenCustomCss,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                    ) {
                        Text(stringResource(R.string.settings_sources_custom_css_button))
                    }
                    // SET-5: katalogový jazyk MangaDexu je zvláštní nastavení - nesouvisí
                    // s OCR zdrojovým jazykem z čtečky.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showMangadexLangDialog = true }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .padding(bottom = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.settings_sources_mangadex_lang_title), color = TextPrimary, fontSize = 14.sp)
                            Text(stringResource(R.string.settings_sources_mangadex_lang_desc), color = TextSecondary, fontSize = 11.sp)
                        }
                        Text(localizedLanguageName(mangadexChapterLanguage), color = Cyan, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                }

                Spacer(Modifier.height(12.dp))

                // ── Režim appky (ComicK / Novela / Komiks agregované režimy) ──
                // Toggly se UZ vzajemne nevylucuji - povolit jde vsechny tri
                // najednou; mezi povolenymi se pak prepina dlouhym stiskem na
                // zalozce Prochazet. Vsechny vypnute = klasicke zdroje
                // (AppMode.SOURCES). Zapnuti režimu ho rovnou aktivuje.
                SettingsSection(title = stringResource(R.string.settings_sources_mode_section_title)) {
                    AggregatedModeToggle(
                        title = stringResource(R.string.settings_sources_mode_comick_title),
                        description = stringResource(R.string.settings_sources_mode_comick_desc),
                        checked = AppMode.COMICK in aggregatedModes,
                        onCheckedChange = { viewModel.setAggregatedModeEnabled(AppMode.COMICK, it) },
                    )
                    AggregatedModeToggle(
                        title = stringResource(R.string.settings_sources_mode_novel_title),
                        description = stringResource(R.string.settings_sources_mode_novel_desc),
                        checked = AppMode.NOVEL in aggregatedModes,
                        onCheckedChange = { viewModel.setAggregatedModeEnabled(AppMode.NOVEL, it) },
                    )
                    AggregatedModeToggle(
                        title = stringResource(R.string.settings_sources_mode_comic_title),
                        description = stringResource(R.string.settings_sources_mode_comic_desc),
                        checked = AppMode.COMIC in aggregatedModes,
                        onCheckedChange = { viewModel.setAggregatedModeEnabled(AppMode.COMIC, it) },
                    )
                    AggregatedModeToggle(
                        title = stringResource(R.string.settings_sources_mode_adult_title),
                        description = stringResource(R.string.settings_sources_mode_adult_desc),
                        checked = AppMode.ADULT in aggregatedModes,
                        onCheckedChange = { viewModel.setAggregatedModeEnabled(AppMode.ADULT, it) },
                    )
                }

                Spacer(Modifier.height(12.dp))

                // ── Adult zdroje (Hitomi.La, nhentai, Hentai20.io, Manga18fx, Novelhall) ──
                // Tri-state rezim: skryt / zamichany mezi ostatni / POUZE adult - puvodni
                // binarni prepinac rozsireny na vyslovne prani uzivatele o rezim "jen 18+".
                SettingsSection(title = stringResource(R.string.settings_sources_adult_section_title)) {
                    listOf(
                        com.haise.jiyu.settings.AdultSourceMode.HIDE to R.string.settings_sources_adult_mode_hide,
                        com.haise.jiyu.settings.AdultSourceMode.MIX to R.string.settings_sources_adult_mode_mix,
                        com.haise.jiyu.settings.AdultSourceMode.ONLY to R.string.settings_sources_adult_mode_only,
                    ).forEach { (mode, labelRes) ->
                        val selected = adultSourceMode == mode
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(selected = selected, role = Role.RadioButton, onClick = { viewModel.setAdultSourceMode(mode) })
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.RadioButton(
                                selected = selected,
                                onClick = null,
                                colors = androidx.compose.material3.RadioButtonDefaults.colors(selectedColor = GlowViolet),
                            )
                            Column(modifier = Modifier.padding(start = 12.dp)) {
                                Text(stringResource(labelRes), color = TextPrimary, fontSize = 14.sp)
                                val descRes = when (mode) {
                                    com.haise.jiyu.settings.AdultSourceMode.HIDE -> R.string.settings_sources_adult_mode_hide_desc
                                    com.haise.jiyu.settings.AdultSourceMode.MIX -> R.string.settings_sources_adult_mode_mix_desc
                                    else -> R.string.settings_sources_adult_mode_only_desc
                                }
                                Text(stringResource(descRes), color = TextSecondary, fontSize = 11.sp)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                // ── Vlastní zdroje (Madara) ───────────────────────────────────
                ExpandableSettingsCard(
                    title = stringResource(R.string.settings_sources_advanced_card_title),
                    description = stringResource(R.string.settings_sources_advanced_card_desc),
                ) {
                    var showAddDialog by remember { mutableStateOf(false) }

                    Text(
                        text = stringResource(R.string.settings_sources_madara_section_title),
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(top = 2.dp),
                    )
                    Text(
                        text = stringResource(R.string.settings_sources_madara_description),
                        color = TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )

                    customSources.forEach { source ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(source.name, color = TextPrimary, fontWeight = FontWeight.Medium)
                                Text(source.baseUrl, color = TextSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                            }
                            IconButton(onClick = { viewModel.deleteCustomSource(source) }) {
                                Icon(TablerIcons.Trash, contentDescription = stringResource(R.string.common_delete), tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = { showAddDialog = true },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = GlowViolet),
                    ) {
                        Icon(TablerIcons.Plus, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                        Text(stringResource(R.string.settings_sources_add_button))
                    }

                    if (showAddDialog) {
                        var name by remember { mutableStateOf("") }
                        var url by remember { mutableStateOf("") }
                        var selectedContentType by remember { mutableStateOf("MANGA") }
                        var showAdvanced by remember { mutableStateOf(false) }
                        var listItemSel by remember { mutableStateOf("") }
                        var titleLinkSel by remember { mutableStateOf("") }
                        var descriptionSel by remember { mutableStateOf("") }
                        var statusSel by remember { mutableStateOf("") }
                        var chapterListSel by remember { mutableStateOf("") }
                        var pageImageSel by remember { mutableStateOf("") }
                        val testState by viewModel.sourceTestState.collectAsStateWithLifecycle()

                        DisposableEffect(Unit) { onDispose { viewModel.clearSourceTestState() } }

                        androidx.compose.material3.AlertDialog(
                            onDismissRequest = { showAddDialog = false },
                            containerColor = NightBlue,
                            title = { Text(stringResource(R.string.settings_sources_add_dialog_title), color = TextPrimary, fontWeight = FontWeight.Bold) },
                            text = {
                                val dialogFieldColors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = Violet,
                                    unfocusedBorderColor = GlowViolet.copy(alpha = 0.3f),
                                    focusedLabelColor = Violet,
                                    unfocusedLabelColor = TextSecondary,
                                    focusedTextColor = TextPrimary,
                                    unfocusedTextColor = TextPrimary,
                                    cursorColor = Violet,
                                )
                                Column(
                                    modifier = Modifier
                                        .heightIn(max = 420.dp)
                                        .verticalScroll(rememberScrollState()),
                                ) {
                                    OutlinedTextField(
                                        value = name,
                                        onValueChange = { name = it },
                                        label = { Text(stringResource(R.string.settings_sources_field_name)) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = dialogFieldColors,
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = url,
                                        onValueChange = { url = it },
                                        label = { Text(stringResource(R.string.settings_sources_field_url)) },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = dialogFieldColors,
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(stringResource(R.string.settings_sources_content_type_label), color = Color(0xFFB0BEC5), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 4.dp))
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf(
                                            "MANGA" to stringResource(R.string.settings_sources_type_manga),
                                            "MANHWA" to stringResource(R.string.settings_sources_type_manhwa),
                                            "MANHUA" to stringResource(R.string.settings_sources_type_manhua),
                                            "NOVEL" to stringResource(R.string.settings_sources_type_novel),
                                            "COMIC" to stringResource(R.string.settings_sources_type_comic),
                                        ).forEach { (type, label) ->
                                            val sel = selectedContentType == type
                                            Box(
                                                modifier = Modifier
                                                    .border(1.dp, if (sel) GlowViolet else Color(0xFFB0BEC5).copy(alpha = 0.3f), RoundedCornerShape(6.dp))
                                                    .background(if (sel) Violet.copy(alpha = 0.18f) else Color.Transparent, RoundedCornerShape(6.dp))
                                                    .clickable { selectedContentType = type }
                                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                            ) {
                                                Text(label, color = if (sel) Color.White else TextSecondary, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    TextButton(onClick = { showAdvanced = !showAdvanced }) {
                                        Text(
                                            if (showAdvanced) stringResource(R.string.settings_sources_advanced_hide) else stringResource(R.string.settings_sources_advanced_show),
                                            color = Cyan,
                                        )
                                    }
                                    if (showAdvanced) {
                                        Text(
                                            text = stringResource(R.string.settings_sources_advanced_description),
                                            color = TextSecondary,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(bottom = 8.dp),
                                        )
                                        SelectorField(stringResource(R.string.settings_sources_selector_list), listItemSel) { listItemSel = it }
                                        SelectorField(stringResource(R.string.settings_sources_selector_title_link), titleLinkSel) { titleLinkSel = it }
                                        SelectorField(stringResource(R.string.settings_sources_selector_description), descriptionSel) { descriptionSel = it }
                                        SelectorField(stringResource(R.string.settings_sources_selector_status), statusSel) { statusSel = it }
                                        SelectorField(stringResource(R.string.settings_sources_selector_chapter_list), chapterListSel) { chapterListSel = it }
                                        SelectorField(stringResource(R.string.settings_sources_selector_page_image), pageImageSel) { pageImageSel = it }
                                    }

                                    Spacer(Modifier.height(8.dp))
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.testCustomSource(
                                                baseUrl = url.trim(),
                                                listItemSelector = listItemSel.trim().ifBlank { null },
                                                titleLinkSelector = titleLinkSel.trim().ifBlank { null },
                                                descriptionSelector = descriptionSel.trim().ifBlank { null },
                                                statusSelector = statusSel.trim().ifBlank { null },
                                                chapterListSelector = chapterListSel.trim().ifBlank { null },
                                                pageImageSelector = pageImageSel.trim().ifBlank { null },
                                            )
                                        },
                                        enabled = url.isNotBlank() && testState != SourceTestState.Testing,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Cyan),
                                    ) {
                                        if (testState == SourceTestState.Testing) {
                                            JiyuLoadingIndicator(modifier = Modifier.padding(end = 8.dp), size = 16.dp, strokeWidth = 2.dp)
                                        }
                                        Text(stringResource(R.string.settings_sources_test_connection))
                                    }
                                    when (val s = testState) {
                                        is SourceTestState.Success -> Text(
                                            pluralStringResource(R.plurals.settings_sources_test_success, s.count, s.count),
                                            color = Color(0xFF81C784),
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(top = 6.dp),
                                        )
                                        is SourceTestState.Failure -> Text(
                                            stringResource(R.string.settings_sources_test_failure, s.message),
                                            color = MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(top = 6.dp),
                                        )
                                        else -> Unit
                                    }
                                }
                            },
                            confirmButton = {
                                TextButton(
                                    onClick = {
                                        if (name.isNotBlank() && url.isNotBlank()) {
                                            viewModel.addCustomSource(
                                                name = name.trim(),
                                                baseUrl = url.trim(),
                                                listItemSelector = listItemSel.trim().ifBlank { null },
                                                titleLinkSelector = titleLinkSel.trim().ifBlank { null },
                                                descriptionSelector = descriptionSel.trim().ifBlank { null },
                                                statusSelector = statusSel.trim().ifBlank { null },
                                                chapterListSelector = chapterListSel.trim().ifBlank { null },
                                                pageImageSelector = pageImageSel.trim().ifBlank { null },
                                                contentType = selectedContentType,
                                            )
                                            showAddDialog = false
                                        }
                                    },
                                ) { Text(stringResource(R.string.common_add), color = GlowViolet) }
                            },
                            dismissButton = { TextButton(onClick = { showAddDialog = false }) { Text(stringResource(R.string.common_cancel), color = TextSecondary) } },
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.settings_sources_mirror_section_title),
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 16.dp).padding(top = 4.dp),
                    )
                    SourceMirrorSection(viewModel, embedded = true)
                }

                Spacer(Modifier.height(12.dp))
                BuiltinSourcesSection(
                    sources = manageableSources,
                    hiddenSourceIds = hiddenSourceIds,
                    onToggleSourceHidden = { id, hidden -> viewModel.setSourceHidden(id, hidden) },
                    onShowAll = { viewModel.clearHiddenSources() },
                )

                val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                Spacer(Modifier.height(dockContentBottomPadding()))
            }
        }
    }

    if (showMangadexLangDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showMangadexLangDialog = false },
            containerColor = NightBlue,
            title = { Text(stringResource(R.string.settings_sources_mangadex_lang_title), color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    // "Auto" tu nedává smysl - jde o jazyk katalogu, ne OCR detekce.
                    com.haise.jiyu.source.LanguageMap.displayNames.filter { it != "Auto" }.forEach { lang ->
                        GlassRadioRow(
                            label = localizedLanguageName(lang),
                            selected = mangadexChapterLanguage == lang,
                            onClick = {
                                viewModel.setMangadexChapterLanguage(lang)
                                showMangadexLangDialog = false
                            },
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showMangadexLangDialog = false }) { Text(stringResource(R.string.common_cancel), color = TextSecondary) } },
        )
    }
}

/** Řádek se switchem pro agregovaný režim (ComicK / Novela) - stejný vzor jako
 * adult toggle níže v souboru. */
@Composable
private fun AggregatedModeToggle(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    SettingsToggleRow(
        title = title,
        description = description,
        checked = checked,
        onCheckedChange = onCheckedChange,
    )
}

@Composable
private fun BuiltinSourcesSection(
    sources: List<com.haise.jiyu.source.MangaSource>,
    hiddenSourceIds: Set<String>,
    onToggleSourceHidden: (String, Boolean) -> Unit,
    onShowAll: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val hiddenCount = remember(sources, hiddenSourceIds) {
        sources.count { it.id in hiddenSourceIds }
    }
    val activeCount = (sources.size - hiddenCount).coerceAtLeast(0)
    val filtered = remember(sources, search) {
        val q = search.trim()
        if (q.isEmpty()) sources
        else sources.filter { it.name.contains(q, ignoreCase = true) || it.id.contains(q, ignoreCase = true) || it.language.contains(q, ignoreCase = true) }
    }
    SettingsSection(title = stringResource(R.string.settings_sources_builtin_title)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.settings_sources_builtin_summary, activeCount, hiddenCount),
                    color = TextPrimary,
                    fontSize = 14.sp,
                )
                Text(
                    stringResource(R.string.settings_sources_builtin_desc),
                    color = TextSecondary,
                    fontSize = 11.sp,
                )
            }
            Text(
                stringResource(if (expanded) R.string.settings_sources_builtin_collapse else R.string.settings_sources_builtin_expand),
                color = Cyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
        }
        if (hiddenCount > 0) {
            TextButton(
                onClick = onShowAll,
                modifier = Modifier.padding(horizontal = 8.dp),
            ) {
                Text(stringResource(R.string.settings_sources_builtin_show_all), color = Cyan)
            }
        }
        if (expanded) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text(stringResource(R.string.settings_sources_builtin_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            )
            val shown = filtered.take(80)
            Column(modifier = Modifier.padding(bottom = 6.dp)) {
                shown.forEach { source ->
                    val enabled = source.id !in hiddenSourceIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = enabled,
                                role = Role.Switch,
                                onValueChange = { isEnabled -> onToggleSourceHidden(source.id, !isEnabled) },
                            )
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(source.name, color = if (enabled) TextPrimary else TextSecondary, fontSize = 13.sp)
                            Text("${source.language.uppercase()} · ${source.contentType}", color = TextSecondary, fontSize = 10.sp)
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = null,
                            colors = SwitchDefaults.colors(checkedThumbColor = GlowViolet, checkedTrackColor = GlowViolet.copy(alpha = 0.5f)),
                        )
                    }
                }
                if (filtered.size > shown.size) {
                    Text(
                        stringResource(R.string.settings_sources_builtin_more, filtered.size - shown.size),
                        color = TextSecondary,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}
