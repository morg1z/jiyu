package com.haise.jiyu.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.GlassHeading
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.JiyuMotion
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.ScreenTitleRow
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.screenCanvas
import com.haise.jiyu.ui.theme.themedAccentSurface
import com.haise.jiyu.ui.theme.themedSurface
import com.haise.jiyu.ui.theme.useGlassStyle
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.ChevronRight
import compose.icons.tablericons.Copy
import compose.icons.tablericons.Database
import compose.icons.tablericons.Download
import compose.icons.tablericons.History
import compose.icons.tablericons.InfoCircle
import compose.icons.tablericons.Palette
import compose.icons.tablericons.Puzzle
import compose.icons.tablericons.Refresh
import compose.icons.tablericons.Search
import compose.icons.tablericons.ShieldLock
import compose.icons.tablericons.Stack
import compose.icons.tablericons.User
import compose.icons.tablericons.X

private data class SettingsCategory(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
)

@Composable
fun SettingsScreen(
    @Suppress("UNUSED_PARAMETER") onBack: () -> Unit,
    onOpenAccount: () -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenReaderSettings: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenDownloadsSettings: () -> Unit,
    onOpenUpdateCheck: () -> Unit,
    onOpenServices: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenDuplicates: () -> Unit,
    onOpenPrivacy: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenTapZones: () -> Unit = {},
    onOpenSourceCatalog: () -> Unit = {},
    onOpenCustomCss: () -> Unit = {},
    onOpenDownloadManager: () -> Unit = {},
) {
    val useTwoPane = com.haise.jiyu.ui.theme.LocalAdaptiveLayout.current.useTwoPane
    var selectedPaneName by rememberSaveable { mutableStateOf(SettingsDestination.APPEARANCE.name) }
    val selectedPane = runCatching { SettingsDestination.valueOf(selectedPaneName) }
        .getOrDefault(SettingsDestination.APPEARANCE)

    fun selectOrNavigate(dest: SettingsDestination, fallback: () -> Unit) {
        if (useTwoPane && dest != SettingsDestination.ACCOUNT && dest != SettingsDestination.DUPLICATES && dest != SettingsDestination.TAP_ZONES) {
            selectedPaneName = dest.name
        } else {
            fallback()
        }
    }

    val categories = listOf(
        SettingsCategory(stringResource(R.string.settings_main_account_title), stringResource(R.string.settings_main_account_subtitle), TablerIcons.User, onOpenAccount),
        SettingsCategory(stringResource(R.string.settings_main_appearance_title), stringResource(R.string.settings_main_appearance_subtitle), TablerIcons.Palette) { selectOrNavigate(SettingsDestination.APPEARANCE, onOpenAppearance) },
        SettingsCategory(stringResource(R.string.settings_main_sources_title), stringResource(R.string.settings_main_sources_subtitle), TablerIcons.Stack) { selectOrNavigate(SettingsDestination.SOURCES, onOpenSources) },
        SettingsCategory(stringResource(R.string.settings_main_reader_title), stringResource(R.string.settings_main_reader_subtitle), TablerIcons.Book) { selectOrNavigate(SettingsDestination.READER, onOpenReaderSettings) },
        SettingsCategory(stringResource(R.string.settings_main_storage_title), stringResource(R.string.settings_main_storage_subtitle), TablerIcons.Database) { selectOrNavigate(SettingsDestination.STORAGE, onOpenStorage) },
        SettingsCategory(stringResource(R.string.settings_main_downloads_title), stringResource(R.string.settings_main_downloads_subtitle), TablerIcons.Download) { selectOrNavigate(SettingsDestination.DOWNLOADS, onOpenDownloadsSettings) },
        SettingsCategory(stringResource(R.string.settings_main_update_check_title), stringResource(R.string.settings_main_update_check_subtitle), TablerIcons.Refresh) { selectOrNavigate(SettingsDestination.UPDATE_CHECK, onOpenUpdateCheck) },
        SettingsCategory(stringResource(R.string.settings_main_services_title), stringResource(R.string.settings_main_services_subtitle), TablerIcons.Puzzle) { selectOrNavigate(SettingsDestination.SERVICES, onOpenServices) },
        SettingsCategory(stringResource(R.string.settings_main_backup_title), stringResource(R.string.settings_main_backup_subtitle), TablerIcons.History) { selectOrNavigate(SettingsDestination.BACKUP, onOpenBackup) },
        SettingsCategory(stringResource(R.string.settings_main_duplicates_title), stringResource(R.string.settings_main_duplicates_subtitle), TablerIcons.Copy, onOpenDuplicates),
        SettingsCategory(stringResource(R.string.settings_main_privacy_title), stringResource(R.string.settings_main_privacy_subtitle), TablerIcons.ShieldLock) { selectOrNavigate(SettingsDestination.PRIVACY, onOpenPrivacy) },
        SettingsCategory(stringResource(R.string.settings_main_about_title), stringResource(R.string.settings_main_about_subtitle), TablerIcons.InfoCircle) { selectOrNavigate(SettingsDestination.ABOUT, onOpenAbout) },
    )

    val destinationActions: Map<SettingsDestination, () -> Unit> = mapOf(
        SettingsDestination.ACCOUNT to onOpenAccount,
        SettingsDestination.APPEARANCE to { selectOrNavigate(SettingsDestination.APPEARANCE, onOpenAppearance) },
        SettingsDestination.SOURCES to { selectOrNavigate(SettingsDestination.SOURCES, onOpenSources) },
        SettingsDestination.READER to { selectOrNavigate(SettingsDestination.READER, onOpenReaderSettings) },
        SettingsDestination.TAP_ZONES to onOpenTapZones,
        SettingsDestination.STORAGE to { selectOrNavigate(SettingsDestination.STORAGE, onOpenStorage) },
        SettingsDestination.DOWNLOADS to { selectOrNavigate(SettingsDestination.DOWNLOADS, onOpenDownloadsSettings) },
        SettingsDestination.UPDATE_CHECK to { selectOrNavigate(SettingsDestination.UPDATE_CHECK, onOpenUpdateCheck) },
        SettingsDestination.SERVICES to { selectOrNavigate(SettingsDestination.SERVICES, onOpenServices) },
        SettingsDestination.BACKUP to { selectOrNavigate(SettingsDestination.BACKUP, onOpenBackup) },
        SettingsDestination.DUPLICATES to onOpenDuplicates,
        SettingsDestination.PRIVACY to { selectOrNavigate(SettingsDestination.PRIVACY, onOpenPrivacy) },
        SettingsDestination.ABOUT to { selectOrNavigate(SettingsDestination.ABOUT, onOpenAbout) },
    )
    val searchItems = ALL_SETTINGS_SEARCH_SPECS.map { spec ->
        ResolvedSettingsSearchItem(
            title = stringResource(spec.titleRes),
            subtitle = spec.subtitleRes?.let { stringResource(it) }.orEmpty(),
            categoryTitle = stringResource(spec.categoryTitleRes),
            keywords = spec.keywords,
            destination = spec.destination,
        )
    }

    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { innerPadding ->
        if (useTwoPane) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .screenCanvas()
                    .padding(innerPadding),
            ) {
                Column(
                    modifier = Modifier
                        .width(340.dp)
                        .fillMaxHeight()
                        .statusBarsPadding()
                        .testTag("settings_scroll")
                        .verticalScroll(rememberScrollState()),
                ) {
                    UnifiedSettings(
                        categories = categories,
                        searchItems = searchItems,
                        destinationActions = destinationActions,
                    )
                    Spacer(modifier = Modifier.height(24.dp))
                }
                VerticalDivider(color = CardBorder.copy(alpha = 0.55f))
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    CompositionLocalProvider(LocalSettingsEmbeddedPane provides true) {
                        when (selectedPane) {
                            SettingsDestination.APPEARANCE -> AppearanceSettingsScreen(onBack = {})
                            SettingsDestination.SOURCES -> SourcesSettingsScreen(
                                onBack = {},
                                onOpenSourceCatalog = onOpenSourceCatalog,
                                onOpenCustomCss = onOpenCustomCss,
                            )
                            SettingsDestination.READER -> ReaderSettingsScreen(
                                onBack = {},
                                onOpenTapZones = onOpenTapZones,
                            )
                            SettingsDestination.STORAGE -> StorageSettingsScreen(onBack = {})
                            SettingsDestination.DOWNLOADS -> DownloadsSettingsScreen(
                                onBack = {},
                                onOpenDownloadManager = onOpenDownloadManager,
                            )
                            SettingsDestination.UPDATE_CHECK -> UpdateCheckSettingsScreen(onBack = {})
                            SettingsDestination.SERVICES -> ServicesSettingsScreen(onBack = {})
                            SettingsDestination.BACKUP -> BackupSettingsScreen(onBack = {})
                            SettingsDestination.PRIVACY -> PrivacySettingsScreen(onBack = {})
                            SettingsDestination.ABOUT -> AboutSettingsScreen(onBack = {})
                            else -> AppearanceSettingsScreen(onBack = {})
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .screenCanvas()
                    .padding(innerPadding)
                    .statusBarsPadding(),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("settings_scroll")
                        .verticalScroll(rememberScrollState()),
                ) {
                    // Identické rozložení Nastavení pro Glass i Classic styl - liší se pouze
                    // vizuální chrome (skleněné panely vs klasické karty a barvy).
                    UnifiedSettings(
                        categories = categories,
                        searchItems = searchItems,
                        destinationActions = destinationActions,
                    )

                    // Spodní clearance platí pro oba styly i oba docky - "O aplikaci" musí
                    // vždy vyjet celé nad dock.
                    Spacer(modifier = Modifier.height(dockContentBottomPadding(16.dp)))
                }
            }
        }
    }
}

private data class SettingsPartition(
    val account: SettingsCategory?,
    val groups: List<Pair<Int, List<SettingsCategory>>>,
)

private fun partitionSettingsCategories(
    categories: List<SettingsCategory>,
    visible: List<SettingsCategory>,
): SettingsPartition {
    val account = categories.firstOrNull()?.takeIf { it in visible }
    val groupSpecs = listOf(
        R.string.settings_environment to setOf(TablerIcons.Palette, TablerIcons.Book, TablerIcons.Stack),
        R.string.settings_library_data to setOf(TablerIcons.Download, TablerIcons.Refresh, TablerIcons.Database, TablerIcons.History, TablerIcons.Copy),
    )
    val remaining = visible.filterNot { it == account }.toMutableList()
    val groups = buildList {
        groupSpecs.forEach { (heading, icons) ->
            val rows = remaining.filter { it.icon in icons }
            if (rows.isNotEmpty()) {
                add(heading to rows)
                remaining.removeAll(rows)
            }
        }
        if (remaining.isNotEmpty()) add(R.string.settings_more_group to remaining.toList())
    }
    return SettingsPartition(account = account, groups = groups)
}

@Composable
private fun UnifiedSettings(
    categories: List<SettingsCategory>,
    searchItems: List<ResolvedSettingsSearchItem>,
    destinationActions: Map<SettingsDestination, () -> Unit>,
) {
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val term = query.orEmpty().trim()
    val normTerm = normalizeSearchText(term)
    val visible = if (normTerm.isEmpty()) categories else categories.filter {
        normalizeSearchText(it.title).contains(normTerm) || normalizeSearchText(it.subtitle).contains(normTerm)
    }
    val subResults = if (normTerm.isEmpty()) emptyList() else searchSettingsIndex(term, searchItems)
    val partition = partitionSettingsCategories(categories, visible)
    val iconTint = if (useGlassStyle) LibraryGlass.ink else TextSecondary

    Column(Modifier.padding(horizontal = 16.dp).animateContentSize(animationSpec = JiyuMotion.sizeSpec())) {
        ScreenTitleRow(stringResource(R.string.settings_title)) {
            IconButton(onClick = { query = if (query == null) "" else null }) {
                if (query == null) Icon(TablerIcons.Search, stringResource(R.string.common_search), tint = iconTint)
                else Icon(TablerIcons.X, stringResource(R.string.common_clear), tint = iconTint)
            }
        }
        AnimatedVisibility(
            visible = query != null,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(JiyuMotion.screenEnterFloat),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(JiyuMotion.screenExitFloat),
        ) {
            OutlinedTextField(
                value = query.orEmpty(),
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.settings_search_placeholder)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
            )
        }
        if (visible.isEmpty() && subResults.isEmpty()) {
            Text(stringResource(R.string.library_nothing_found), color = TextSecondary, modifier = Modifier.padding(16.dp))
        }
        if (normTerm.isNotEmpty() && subResults.isNotEmpty()) {
            GlassHeading(stringResource(R.string.settings_search_options_heading), Modifier.padding(top = 16.dp, bottom = 10.dp))
            Column(Modifier.themedSurface(RoundedCornerShape(16.dp))) {
                subResults.forEachIndexed { index, item ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = CardBorder)
                    val action = destinationActions[item.destination]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { action?.invoke() }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = com.haise.jiyu.ui.components.buildHighlightedTitle(item.title, term),
                                color = TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (item.subtitle.isNotBlank()) {
                                Text(
                                    text = com.haise.jiyu.ui.components.buildHighlightedTitle(item.subtitle, term),
                                    color = TextSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = item.categoryTitle,
                                color = GlowViolet,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        Icon(TablerIcons.ChevronRight, null, Modifier.size(16.dp), TextSecondary)
                    }
                }
            }
        }
        partition.account?.let { account ->
            Column(Modifier.padding(top = 12.dp).themedAccentSurface(RoundedCornerShape(16.dp), intensity = .48f)) {
                SettingsEntry(account, highlighted = true)
            }
        }
        partition.groups.forEach { (heading, rows) ->
            SettingsGroup(heading, rows)
        }
    }
}

@Composable
private fun SettingsGroup(heading: Int, rows: List<SettingsCategory>) {
    if (rows.isEmpty()) return
    GlassHeading(stringResource(heading), Modifier.padding(top = 20.dp, bottom = 10.dp))
    Column(Modifier.themedSurface(RoundedCornerShape(16.dp))) {
        rows.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = CardBorder)
            SettingsEntry(row)
        }
    }
}

@Composable
private fun SettingsEntry(row: SettingsCategory, highlighted: Boolean = false) {
    val glass = useGlassStyle
    val ink = when {
        highlighted -> if (glass) Color.White else TextPrimary
        glass -> LibraryGlass.ink
        else -> TextPrimary
    }
    val secondary = if (highlighted && glass) Color.White.copy(alpha = .85f) else TextSecondary
    val badgeBg = when {
        glass -> ink.copy(alpha = .08f)
        highlighted -> GlowViolet.copy(alpha = 0.24f)
        else -> GlowViolet.copy(alpha = 0.12f)
    }
    val iconColor = when {
        highlighted -> if (glass) ink else Color.White
        glass -> LibraryGlass.tint
        else -> GlowViolet
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = row.onClick).padding(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(if (highlighted) 52.dp else 38.dp)
                .background(badgeBg, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(row.icon, null, tint = iconColor)
        }
        Column(Modifier.padding(horizontal = 12.dp).weight(1f)) {
            Text(row.title, color = ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(row.subtitle, color = secondary, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(TablerIcons.ChevronRight, null, Modifier.size(18.dp), secondary)
    }
}
