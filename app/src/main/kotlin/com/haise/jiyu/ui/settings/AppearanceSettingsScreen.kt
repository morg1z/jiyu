package com.haise.jiyu.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.haise.jiyu.R
import com.haise.jiyu.settings.LibraryLayoutMode
import com.haise.jiyu.settings.ThemeOption
import com.haise.jiyu.ui.theme.ACCENT_HUE_PREFIX
import com.haise.jiyu.ui.theme.ACCENT_OPTIONS
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.GlassHeading
import com.haise.jiyu.ui.theme.GlassSegments
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.themedSurface
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.ui.theme.TextMuted
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.accentSpecFor
import com.haise.jiyu.ui.theme.screenCanvas
import kotlin.math.roundToInt
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.ui.text.font.FontWeight
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.UiFont
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.fontFamilyFor
import com.haise.jiyu.ui.theme.fontFamilyForKey

@Composable
fun AppearanceSettingsScreen(
    onBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val theme             by viewModel.theme.collectAsStateWithLifecycle()
    val themeAccent       by viewModel.themeAccent.collectAsStateWithLifecycle()
    val uiFont            by viewModel.uiFont.collectAsStateWithLifecycle()
    val uiFontScale       by viewModel.uiFontScale.collectAsStateWithLifecycle()
    val novelFont         by viewModel.novelFont.collectAsStateWithLifecycle()
    val headingFont       by viewModel.headingFont.collectAsStateWithLifecycle()
    val importedFonts     by viewModel.importedFonts.collectAsStateWithLifecycle()
    val fontImportResult  by viewModel.fontImportResult.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current

    // JIYU-122: SAF import vlastniho fontu - OpenDocument se systemovym pickerem,
    // validace magic bytes+struktury v ImportedFontStore, chyby hlasi snackbar.
    val fontImportLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) viewModel.importFont(uri)
    }
    val fontImportSnack = androidx.compose.runtime.remember { androidx.compose.material3.SnackbarHostState() }
    androidx.compose.runtime.LaunchedEffect(fontImportResult) {
        val result = fontImportResult ?: return@LaunchedEffect
        val message = when {
            result.startsWith("OK:") -> result.removePrefix("OK:").let { name ->
                resources.getString(com.haise.jiyu.R.string.settings_font_import_success, name)
            }
            else -> resources.getString(com.haise.jiyu.R.string.settings_font_import_error, result.removePrefix("ERR:"))
        }
        fontImportSnack.showSnackbar(message)
        viewModel.consumeFontImportResult()
    }
    val libraryLayoutMode  by viewModel.libraryLayoutMode.collectAsStateWithLifecycle()
    val libraryGridColumns by viewModel.libraryGridColumns.collectAsStateWithLifecycle()
    val defaultCategoryId  by viewModel.defaultCategoryId.collectAsStateWithLifecycle()
    val allCategories      by viewModel.categories.collectAsStateWithLifecycle()

    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0), snackbarHost = { androidx.compose.material3.SnackbarHost(fontImportSnack, Modifier.padding(bottom = dockContentBottomPadding(8.dp))) }) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenCanvas()
                .padding(innerPadding),
        ) {
            SettingsSubScreenHeader(title = stringResource(com.haise.jiyu.R.string.settings_main_appearance_title), onBack = onBack)

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
            ) {
                GlassHeading(stringResource(R.string.app_style_title), Modifier.padding(bottom = 8.dp))
                GlassSegments(
                    stringResource(R.string.app_style_original), stringResource(R.string.app_style_glass),
                    useGlassStyle, viewModel::setGlassStyle,
                    // testTag: per-page stylove radky nize pouzivaji stejne stringy
                    // (Puvodni/Skleneny), takze instrumented testy musi cilit na
                    // globalni prepinac pres tag, ne pres text. compact/stretchCompact
                    // parametry ve unified komponente zanikly.
                    Modifier.fillMaxWidth().testTag("global_style_picker"),
                )
                Text(
                    stringResource(R.string.app_style_per_page_hint),
                    color = TextSecondary, fontSize = 11.5.sp, lineHeight = 15.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(16.dp))

                // ── Styl jednotlivých stránek (per-page přepisy) ────────────────
                // Prominentni varianta tuzky v hlavicce - kazda stranka zvlast
                // Auto (dedi globalni) / Původní / Skleněný. Zapisuje do stejnych
                // klicu jako tuzka, takze se obe UI vzajemne doplnuji.
                val pageOverrides by viewModel.glassPageOverrides.collectAsStateWithLifecycle()
                val glassGlobal by viewModel.glassStyleGlobal.collectAsStateWithLifecycle()
                GlassHeading(stringResource(R.string.app_style_pages_title), Modifier.padding(bottom = 8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        com.haise.jiyu.settings.StylePages.LIBRARY to R.string.app_style_page_library,
                        com.haise.jiyu.settings.StylePages.MY_LIST to R.string.app_style_page_mylist,
                        com.haise.jiyu.settings.StylePages.UPDATES to R.string.app_style_page_updates,
                        com.haise.jiyu.settings.StylePages.BROWSE to R.string.app_style_page_browse,
                        com.haise.jiyu.settings.StylePages.CATALOG to R.string.app_style_page_catalog,
                    ).forEach { (page, labelRes) ->
                        PageStyleRow(
                            label = stringResource(labelRes),
                            styleOverride = pageOverrides[page],
                            globalGlass = glassGlobal,
                            onSelect = { glass -> viewModel.setGlassPageOverride(page, glass) },
                            onAuto = { viewModel.clearGlassPageOverride(page) },
                        )
                    }
                }
                Text(
                    stringResource(R.string.app_style_pages_hint),
                    color = TextSecondary, fontSize = 11.5.sp, lineHeight = 15.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(16.dp))

                // ── Styl spodniho docku (auto/classic/pill, nezavisle na stylu aplikace) ──
                val dockStyle by viewModel.dockStyle.collectAsStateWithLifecycle()
                GlassHeading(stringResource(R.string.dock_style_title), Modifier.padding(bottom = 8.dp))
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    listOf(
                        com.haise.jiyu.settings.DockStyle.AUTO to R.string.dock_style_auto,
                        com.haise.jiyu.settings.DockStyle.CLASSIC to R.string.dock_style_classic,
                        com.haise.jiyu.settings.DockStyle.PILL to R.string.dock_style_pill,
                    ).forEach { (mode, labelRes) ->
                        val selected = dockStyle == mode
                        val shape = RoundedCornerShape(12.dp)
                        val selectedBorder = if (useGlassStyle) LibraryGlass.tint else Violet
                        Box(
                            Modifier.weight(1f).fillMaxHeight().themedSurface(shape)
                                .then(if (selected) Modifier.border(1.5.dp, selectedBorder, shape) else Modifier)
                                .selectable(selected, role = Role.RadioButton, onClick = { viewModel.setDockStyle(mode) })
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                stringResource(labelRes), color = TextPrimary,
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        }
                    }
                }
                Text(
                    stringResource(R.string.dock_style_hint),
                    color = TextSecondary, fontSize = 11.5.sp, lineHeight = 15.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(16.dp))

                // ── Rozložení zdrojů v Procházet (list/mřížka nezávisle na stylu) ──
                val browseSourcesLayout by viewModel.browseSourcesLayout.collectAsStateWithLifecycle()
                GlassHeading(stringResource(R.string.browse_layout_title), Modifier.padding(bottom = 8.dp))
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    listOf(
                        com.haise.jiyu.settings.BrowseSourcesLayout.AUTO to R.string.browse_layout_auto,
                        com.haise.jiyu.settings.BrowseSourcesLayout.LIST to R.string.browse_layout_list,
                        com.haise.jiyu.settings.BrowseSourcesLayout.GRID to R.string.browse_layout_grid,
                    ).forEach { (mode, labelRes) ->
                        val selected = browseSourcesLayout == mode
                        val shape = RoundedCornerShape(12.dp)
                        val selectedBorder = if (useGlassStyle) LibraryGlass.tint else Violet
                        Box(
                            Modifier.weight(1f).fillMaxHeight().themedSurface(shape)
                                .then(if (selected) Modifier.border(1.5.dp, selectedBorder, shape) else Modifier)
                                .selectable(selected, role = Role.RadioButton, onClick = { viewModel.setBrowseSourcesLayout(mode) })
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                stringResource(labelRes),
                                color = TextPrimary,
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                        }
                    }
                }
                Text(
                    stringResource(R.string.browse_layout_hint),
                    color = TextSecondary, fontSize = 11.5.sp, lineHeight = 15.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                Spacer(Modifier.height(16.dp))

                SettingsSection(title = stringResource(com.haise.jiyu.R.string.settings_language)) {
                    val appLanguages = listOf(
                        "cs" to "🇨🇿  Čeština",
                        "en" to "🇬🇧  English",
                        "fr" to "🇫🇷  Français",
                        "es" to "🇪🇸  Español",
                    )
                    appLanguages.forEach { (tag, label) ->
                        val currentTag = androidx.appcompat.app.AppCompatDelegate
                            .getApplicationLocales().toLanguageTags()
                            .split(",").firstOrNull()?.take(2) ?: "cs"
                        GlassRadioRow(
                            label = label,
                            selected = currentTag == tag,
                            onClick = { viewModel.setLanguage(tag) },
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                SettingsSection(title = stringResource(com.haise.jiyu.R.string.settings_appearance_theme_title)) {
                    listOf(
                        ThemeOption.SYSTEM to stringResource(com.haise.jiyu.R.string.settings_appearance_theme_system),
                        ThemeOption.LIGHT to stringResource(com.haise.jiyu.R.string.settings_appearance_theme_light),
                        ThemeOption.DARK to stringResource(com.haise.jiyu.R.string.settings_appearance_theme_dark),
                        ThemeOption.TRUE_BLACK to stringResource(com.haise.jiyu.R.string.settings_appearance_theme_true_black),
                    ).forEach { (value, label) ->
                        GlassRadioRow(label = label, selected = theme == value, onClick = { viewModel.setTheme(value) })
                    }
                }

                Spacer(Modifier.height(12.dp))

                SettingsSection(title = stringResource(com.haise.jiyu.R.string.settings_appearance_font_title)) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(
                            text = stringResource(com.haise.jiyu.R.string.settings_appearance_font_desc),
                            color = TextMuted,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(6.dp))
                        // JIYU-119/120: ziva ukazka primo v radku - kazdy radek renderuje
                        // svuj nazev i cesky pangram vlastnim fontem; zmena se aplikuje
                        // okamzite na cele UI skrze flow v MainActivity (bez restartu).
                        UiFont.entries.forEach { font ->
                            FontPickerRow(
                                font = font,
                                selected = uiFont == font.key,
                                onClick = { viewModel.setUiFont(font.key) },
                            )
                        }
                        // JIYU-122: importovane fonty jako plnopravne radky pickeru + import tlacitko.
                        importedFonts.forEach { meta ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = uiFont == meta.key,
                                        onClick = { viewModel.setUiFont(meta.key) },
                                        role = Role.RadioButton,
                                    )
                                    .padding(vertical = 6.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            ) {
                                androidx.compose.material3.RadioButton(selected = uiFont == meta.key, onClick = null)
                                Spacer(Modifier.size(8.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = meta.displayName,
                                        color = TextPrimary,
                                        fontFamily = fontFamilyForKey(context, meta.key),
                                    )
                                    Text(
                                        text = "Příliš žluťoučký kůň 0123",
                                        color = TextSecondary,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = fontFamilyForKey(context, meta.key),
                                    )
                                }
                                // smazat import - long-press alternative by objevovalo malo uzivatelu
                                androidx.compose.material3.TextButton(onClick = { viewModel.deleteImportedFont(meta.id) }) {
                                    Text(
                                        text = stringResource(com.haise.jiyu.R.string.settings_font_import_delete),
                                        color = TextMuted,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                        androidx.compose.material3.TextButton(
                            onClick = { fontImportLauncher.launch(arrayOf("*/*")) },
                        ) {
                            Text(
                                text = stringResource(com.haise.jiyu.R.string.settings_font_import_button),
                                color = Violet,
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        // JIYU-121: pristupnostni presety velikosti - nasobi systemovy
                        // fontScale, hit targets v dp zustavaji. Vyber "Vychozi" je
                        // zaroven reset. Kompaktini chips radek s nazevnou ukazkou.
                        Text(
                            text = stringResource(com.haise.jiyu.R.string.settings_appearance_font_scale_title),
                            color = TextMuted,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                0.85f to stringResource(com.haise.jiyu.R.string.settings_appearance_font_scale_small),
                                1.0f to stringResource(com.haise.jiyu.R.string.settings_appearance_font_scale_default),
                                1.15f to stringResource(com.haise.jiyu.R.string.settings_appearance_font_scale_large),
                                1.3f to stringResource(com.haise.jiyu.R.string.settings_appearance_font_scale_xl),
                            ).forEach { (value, label) ->
                                val selected = kotlin.math.abs(uiFontScale - value) < 0.01f
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) Violet.copy(alpha = 0.25f) else Color.Transparent)
                                        .border(1.dp, if (selected) Violet else CardBorder, RoundedCornerShape(10.dp))
                                        .selectable(selected = selected, onClick = { viewModel.setUiFontScale(value) }, role = Role.RadioButton)
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        text = label,
                                        color = if (selected) TextPrimary else TextSecondary,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                // JIYU-123: nezavisle pismo noveloveho cteni - kompaktni radek + dialog
                // (druhych 14 radku pickeru by sekci zdvojilo); zmena UI pisma ho nikdy
                // neprepisuje, klice jsou oddelene v DataStore.
                var showNovelFontDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                SettingsSection(title = stringResource(com.haise.jiyu.R.string.settings_novel_font_title)) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(
                            text = stringResource(com.haise.jiyu.R.string.settings_novel_font_desc),
                            color = TextMuted,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(6.dp))
                        val novelFontObj = UiFont.fromKey(novelFont)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(selected = false, onClick = { showNovelFontDialog = true }, role = Role.Button)
                                .padding(vertical = 8.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            val currentLabel = if (novelFontObj == UiFont.SYSTEM) {
                                stringResource(com.haise.jiyu.R.string.settings_novel_font_inherit)
                            } else novelFontObj.displayName
                            Text(
                                text = currentLabel,
                                color = TextPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = fontFamilyFor(novelFontObj),
                            )
                        }
                    }
                }
                if (showNovelFontDialog) {
                    FontPickerDialog(
                        titleRes = com.haise.jiyu.R.string.settings_novel_font_title,
                        systemLabelRes = com.haise.jiyu.R.string.settings_novel_font_inherit,
                        currentKey = novelFont,
                        importedFonts = importedFonts,
                        onSelect = { viewModel.setNovelFont(it); showNovelFontDialog = false },
                        onDismiss = { showNovelFontDialog = false },
                    )
                }
                // JIYU-123: nezavisly font nadpisu - display font (Doto) pro titulky,
                // citelny font pro telo. Stejny kompaktni radek + dialog jako novel font.
                var showHeadingFontDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                SettingsSection(title = stringResource(com.haise.jiyu.R.string.settings_heading_font_title)) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(
                            text = stringResource(com.haise.jiyu.R.string.settings_heading_font_desc),
                            color = TextMuted,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(6.dp))
                        val headingFontObj = UiFont.fromKey(headingFont)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .selectable(selected = false, onClick = { showHeadingFontDialog = true }, role = Role.Button)
                                .padding(vertical = 8.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        ) {
                            val currentLabel = if (headingFontObj == UiFont.SYSTEM) {
                                stringResource(com.haise.jiyu.R.string.settings_heading_font_shared)
                            } else headingFontObj.displayName
                            Text(
                                text = currentLabel,
                                color = TextPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = fontFamilyFor(headingFontObj),
                            )
                        }
                    }
                }
                if (showHeadingFontDialog) {
                    FontPickerDialog(
                        titleRes = com.haise.jiyu.R.string.settings_heading_font_title,
                        systemLabelRes = com.haise.jiyu.R.string.settings_heading_font_shared,
                        currentKey = headingFont,
                        importedFonts = importedFonts,
                        onSelect = { viewModel.setHeadingFont(it); showHeadingFontDialog = false },
                        onDismiss = { showHeadingFontDialog = false },
                    )
                }
                Spacer(Modifier.height(12.dp))
                SettingsSection(title = stringResource(com.haise.jiyu.R.string.settings_appearance_accent_title)) {
                    // SettingsSection nemá vnitřní padding - obsah by přesahoval na hranu karty.
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                        AccentHuePicker(
                            themeAccent = themeAccent,
                            onSelect = { viewModel.setThemeAccent(it) },
                            onPreview = { viewModel.previewThemeAccent(it) },
                        )
                        Spacer(Modifier.height(12.dp))
                        // Rychlé presety - tečka se zvýrazní jen pro pojmenovaný klíč
                        // (u vlastního odstínu ze slideru žádná nesvítí, slider drží polohu sám).
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            ACCENT_OPTIONS.forEach { spec ->
                                val selected = themeAccent == spec.key
                                val label = stringResource(spec.labelRes)
                                Box(
                                    modifier = Modifier
                                        .size(24.dp)
                                        .semantics { contentDescription = label }
                                        .selectable(
                                            selected = selected,
                                            onClick = { viewModel.setThemeAccent(spec.key) },
                                            role = Role.RadioButton,
                                        )
                                        .clip(CircleShape)
                                        .background(spec.dark.accent)
                                        .border(
                                            width = if (selected) 2.dp else 1.dp,
                                            color = if (selected) TextPrimary else CardBorder,
                                            shape = CircleShape,
                                        ),
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                SettingsSection(title = stringResource(com.haise.jiyu.R.string.settings_appearance_library_title)) {
                    // Rezim knihovny (rozlozeni obsahu) - presunut z pozice hned pod stylem
                    // aplikace: je to pokrocila volba rozlozeni, ne vizualni styl, a v obou
                    // stylech funguje stejne (zamenovano za duplicitu nahlasenou uzivatelem).
                    androidx.compose.material3.Text(
                        text = stringResource(com.haise.jiyu.R.string.settings_appearance_library_mode_title),
                        color = com.haise.jiyu.ui.theme.TextSecondary,
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp),
                    )
                    Row(
                        Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        listOf(
                            LibraryLayoutMode.MODERN to R.string.settings_appearance_library_mode_modern,
                            LibraryLayoutMode.CLASSIC to R.string.settings_appearance_library_mode_classic,
                        ).forEach { (mode, label) ->
                            val selected = libraryLayoutMode == mode
                            val shape = RoundedCornerShape(14.dp)
                            val selectedBorder = if (useGlassStyle) LibraryGlass.tint else Violet
                            Column(
                                Modifier.weight(1f).themedSurface(shape)
                                    .then(if (selected) Modifier.border(1.5.dp, selectedBorder, shape) else Modifier)
                                    .selectable(selected, role = Role.RadioButton, onClick = { viewModel.setLibraryLayoutMode(mode) })
                                    .padding(8.dp),
                            ) {
                                LayoutPreview(modern = mode == LibraryLayoutMode.MODERN)
                                Text(stringResource(label), color = TextPrimary, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Text(
                        stringResource(R.string.settings_appearance_library_mode_advanced),
                        color = TextSecondary, fontSize = 11.5.sp, lineHeight = 15.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    androidx.compose.material3.Text(
                        text = stringResource(com.haise.jiyu.R.string.settings_appearance_grid_columns_title),
                        color = com.haise.jiyu.ui.theme.TextSecondary,
                        style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp),
                    )
                    listOf(
                        2 to stringResource(com.haise.jiyu.R.string.settings_appearance_columns_2),
                        3 to stringResource(com.haise.jiyu.R.string.settings_appearance_columns_3_default),
                        4 to stringResource(com.haise.jiyu.R.string.settings_appearance_columns_4),
                    ).forEach { (n, label) ->
                        GlassRadioRow(
                            label = label,
                            selected = libraryGridColumns == n,
                            onClick = { viewModel.setLibraryGridColumns(n) },
                        )
                    }

                    if (allCategories.isNotEmpty()) {
                        androidx.compose.material3.Text(
                            text = stringResource(com.haise.jiyu.R.string.settings_appearance_default_category_title),
                            color = com.haise.jiyu.ui.theme.TextSecondary,
                            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 2.dp),
                        )
                        GlassRadioRow(
                            label = stringResource(com.haise.jiyu.R.string.settings_appearance_default_category_none),
                            selected = defaultCategoryId == null,
                            onClick = { viewModel.setDefaultCategoryId(null) },
                        )
                        allCategories.forEach { cat ->
                            GlassRadioRow(
                                label = cat.name,
                                selected = defaultCategoryId == cat.id,
                                onClick = { viewModel.setDefaultCategoryId(cat.id) },
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }

                val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                Spacer(Modifier.height(dockContentBottomPadding()))
            }
        }
    }
}

/** Gradient spektra pro [AccentHuePicker] - 13 zastávek po 30° kryje celý hue okruh. */
private val HUE_STOPS = List(13) { i -> Color.hsl(i * 30f, 0.82f, 0.60f) }

/**
 * Spektrální výběr akcentové barvy: duhová lišta přes celý hue okruh (0-359°) s jezdeckem
 * vybarveným aktuálním odstínem. Během tahu se [onPreview] živě přebarvuje celá appka
 * (in-memory preview kanál, viz SettingsRepository.effectiveThemeAccent), do nastavení se
 * hodnota "h:<hue>" zapíše až při puštění prstu (a na tap) - DataStore tak nedostává
 * zápis za každý pixel pohybu.
 */
@Composable
private fun AccentHuePicker(
    themeAccent: String,
    onSelect: (String) -> Unit,
    onPreview: (String?) -> Unit,
) {
    var dragHue by remember { mutableStateOf<Float?>(null) }
    // Puštění tahu čeká, až DataStore promítne novou hodnotu - jezdec i náhled mezitím drží
    // pozici z prstu, jinak by na jeden frame skočily na starou barvu.
    LaunchedEffect(themeAccent) {
        dragHue = null
        onPreview(null)
    }
    // Pojistka: odchod z obrazovky uprostřed tahu nesmí nechat náhled viset.
    DisposableEffect(Unit) { onDispose { onPreview(null) } }
    val hue = dragHue ?: accentSpecFor(themeAccent).hue

    val trackShape = RoundedCornerShape(12.dp)
    val thumbSize = 22.dp
    val thumbSizePx = with(LocalDensity.current) { thumbSize.toPx() }
    val thumbColor = Color.hsl(hue, 0.82f, 0.62f)
    fun accentKey(h: Float) = "$ACCENT_HUE_PREFIX${h.roundToInt()}"
    fun commit(h: Float) = onSelect(accentKey(h))

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val h = (offset.x / size.width * 360f).coerceIn(0f, 359.9f)
                    dragHue = h
                    commit(h)
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = { dragHue?.let(::commit) },
                    onHorizontalDrag = { change, _ ->
                        val h = (change.position.x / size.width * 360f).coerceIn(0f, 359.9f)
                        dragHue = h
                        onPreview(accentKey(h))
                    },
                )
            },
    ) {
        val widthPx = constraints.maxWidth.toFloat()
        Box(
            Modifier
                .fillMaxSize()
                .clip(trackShape)
                .background(Brush.horizontalGradient(HUE_STOPS))
                .border(1.dp, CardBorder, trackShape),
        )
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .offset {
                    val x = (hue / 360f * widthPx - thumbSizePx / 2)
                        .coerceIn(0f, widthPx - thumbSizePx)
                    IntOffset(x.roundToInt(), 0)
                }
                .size(thumbSize)
                .shadow(4.dp, CircleShape)
                .clip(CircleShape)
                .background(thumbColor)
                .border(2.dp, Color.White, CircleShape),
        )
    }
}

@Composable
private fun LayoutPreview(modern: Boolean) {
    val accent = LibraryGlass.highlight
    val ink = LibraryGlass.secondary
    Canvas(Modifier.fillMaxWidth().height(52.dp).padding(bottom = 6.dp)) {
        val gap = 5.dp.toPx()
        val w = (size.width - 3 * gap) / 4
        val h = (size.height - gap) / 2
        val radius = CornerRadius(4.dp.toPx())
        repeat(2) { row ->
            val y = row * (h + gap)
            repeat(if (modern && row == 0) 1 else 4) { col ->
                drawRoundRect(accent.copy(alpha = 0.85f - 0.15f * col), Offset(col * (w + gap), y), Size(w, h), radius)
            }
        }
        if (modern) {
            val x = w + gap
            drawRoundRect(ink, Offset(x, h * .1f), Size(w * 2.6f, h * .13f), radius)
            drawRoundRect(ink.copy(alpha = .5f), Offset(x, h * .36f), Size(w * 1.8f, h * .1f), radius)
            drawRoundRect(accent, Offset(x, h * .65f), Size(w * 2.4f, h * .35f), radius)
        }
    }
}

/**
 * Radio radek s nazvem fontu renderovanym v tom fontu + ukazkove vety s ceskou
 * diakritikou a cisly (JIYU-120). SYSTEM nema vlastni family - renderuje se vychozi.
 */
@Composable
private fun FontPickerRow(font: UiFont, selected: Boolean, onClick: () -> Unit) {
    val family = fontFamilyFor(font)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(selectedColor = Violet, unselectedColor = TextSecondary),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = font.displayName,
                color = if (selected) TextPrimary else TextSecondary,
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                fontFamily = family,
            )
            Text(
                text = font.sampleText,
                color = TextMuted,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = family,
            )
        }
    }
}

/**
 * Sdilený picker dialog pro fontové oblasti (JIYU-123) - katalog + importované fonty
 * (JIYU-122). [systemLabelRes] popisuje význam SYSTEM volby, která se pro každou
 * oblast chová jinak (novela dědí theme, nadpisy sdílí UI font).
 */
@androidx.compose.runtime.Composable
private fun FontPickerDialog(
    titleRes: Int,
    systemLabelRes: Int,
    currentKey: String,
    importedFonts: List<com.haise.jiyu.ui.theme.ImportedFontMeta>,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {},
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(stringResource(com.haise.jiyu.R.string.common_close))
            }
        },
        title = { Text(stringResource(titleRes)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                UiFont.entries.forEach { font ->
                    val label = if (font == UiFont.SYSTEM) {
                        stringResource(systemLabelRes)
                    } else font.displayName
                    FontDialogRow(
                        label = label,
                        sampleText = font.sampleText,
                        fontFamily = fontFamilyFor(font),
                        selected = currentKey == font.key,
                        onClick = { onSelect(font.key) },
                    )
                }
                // JIYU-122: importovane fonty jsou plnopravne volby i pro novelu/nadpisy
                importedFonts.forEach { meta ->
                    FontDialogRow(
                        label = meta.displayName,
                        sampleText = "Příliš žluťoučký kůň 0123",
                        fontFamily = fontFamilyForKey(context, meta.key),
                        selected = currentKey == meta.key,
                        onClick = { onSelect(meta.key) },
                    )
                }
            }
        },
    )
}


/**
 * Jeden radek per-page prepisu stylu: nazev stranky + tri kompaktni volby
 * Auto (dedi globalni) / Původní / Skleněný. Auto je vybrane, kdyz stranka
 * nema prepis; Původní/Skleněný zapisuji override do stejnych klicu jako
 * tuzka v hlavicce stranky.
 */
@Composable
private fun PageStyleRow(
    label: String,
    styleOverride: Boolean?,
    globalGlass: Boolean,
    onSelect: (Boolean) -> Unit,
    onAuto: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = TextPrimary,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // selection: 0 = auto (null override), 1 = původní, 2 = skleněný
            val selectedIndex = when (styleOverride) {
                null -> 0
                false -> 1
                true -> 2
            }
            val autoLabel = stringResource(
                R.string.app_style_page_auto_inherit,
                stringResource(if (globalGlass) R.string.app_style_glass else R.string.app_style_original),
            )
            listOf(
                autoLabel to 0,
                stringResource(R.string.app_style_original) to 1,
                stringResource(R.string.app_style_glass) to 2,
            ).forEach { (chipLabel, index) ->
                val selected = selectedIndex == index
                val shape = RoundedCornerShape(8.dp)
                val selectedBorder = if (useGlassStyle) LibraryGlass.tint else Violet
                Box(
                    modifier = Modifier
                        .themedSurface(shape)
                        .then(if (selected) Modifier.border(1.5.dp, selectedBorder, shape) else Modifier)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = {
                                when (index) {
                                    0 -> onAuto()
                                    1 -> onSelect(false)
                                    else -> onSelect(true)
                                }
                            },
                        )
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = chipLabel,
                        color = if (selected) TextPrimary else TextSecondary,
                        fontSize = 11.sp,
                    )
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun FontDialogRow(
    label: String,
    sampleText: String,
    fontFamily: androidx.compose.ui.text.font.FontFamily?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 10.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.size(8.dp))
        Column {
            Text(text = label, fontFamily = fontFamily, color = TextPrimary)
            Text(
                text = sampleText,
                fontFamily = fontFamily,
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
