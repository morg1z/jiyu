package com.haise.jiyu.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.GlassHeading
import com.haise.jiyu.ui.theme.ScreenTitleRow
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.screenCanvas
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.ChevronRight
import compose.icons.tablericons.Search
import compose.icons.tablericons.X
import compose.icons.tablericons.Copy
import compose.icons.tablericons.Database
import compose.icons.tablericons.Download
import compose.icons.tablericons.History
import compose.icons.tablericons.InfoCircle
import compose.icons.tablericons.Palette
import compose.icons.tablericons.Puzzle
import compose.icons.tablericons.Refresh
import compose.icons.tablericons.Stack
import compose.icons.tablericons.User

private data class SettingsCategory(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
)

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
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
    onOpenAbout: () -> Unit,
) {
    val categories = listOf(
        // Ucet je zamerne UPLNE PRVNI - drive slo jen sahnout skrz "Sluzby" (mysleno
        // jako trackery MAL/Kitsu/MangaUpdates), takze prihlaseni/cloud sync bylo
        // schovane dve urovne hluboko pod nazvem, ktery s uctem vubec neevokoval
        // souvislost (uzivatelsky pozadavek "aby se tam slo vyznat").
        SettingsCategory(stringResource(R.string.settings_main_account_title), stringResource(R.string.settings_main_account_subtitle), TablerIcons.User, onOpenAccount),
        SettingsCategory(stringResource(R.string.settings_main_appearance_title), stringResource(R.string.settings_main_appearance_subtitle), TablerIcons.Palette, onOpenAppearance),
        SettingsCategory(stringResource(R.string.settings_main_sources_title), stringResource(R.string.settings_main_sources_subtitle), TablerIcons.Stack, onOpenSources),
        SettingsCategory(stringResource(R.string.settings_main_reader_title), stringResource(R.string.settings_main_reader_subtitle), TablerIcons.Book, onOpenReaderSettings),
        SettingsCategory(stringResource(R.string.settings_main_storage_title), stringResource(R.string.settings_main_storage_subtitle), TablerIcons.Database, onOpenStorage),
        SettingsCategory(stringResource(R.string.settings_main_downloads_title), stringResource(R.string.settings_main_downloads_subtitle), TablerIcons.Download, onOpenDownloadsSettings),
        SettingsCategory(stringResource(R.string.settings_main_update_check_title), stringResource(R.string.settings_main_update_check_subtitle), TablerIcons.Refresh, onOpenUpdateCheck),
        SettingsCategory(stringResource(R.string.settings_main_services_title), stringResource(R.string.settings_main_services_subtitle), TablerIcons.Puzzle, onOpenServices),
        SettingsCategory(stringResource(R.string.settings_main_backup_title), stringResource(R.string.settings_main_backup_subtitle), TablerIcons.History, onOpenBackup),
        SettingsCategory(stringResource(R.string.settings_main_duplicates_title), stringResource(R.string.settings_main_duplicates_subtitle), TablerIcons.Copy, onOpenDuplicates),
        SettingsCategory(stringResource(R.string.settings_main_about_title), stringResource(R.string.settings_main_about_subtitle), TablerIcons.InfoCircle, onOpenAbout),
    )

    Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0, 0, 0, 0)) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .screenCanvas()
                .padding(innerPadding)
                // Hlavicka je uvnitr scrollu, takze odsazeni stavove listy musi drzet obal -
                // jinak s ni odscroluje pryc a obsah vjede pod listu.
                .statusBarsPadding(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("settings_scroll")
                    .verticalScroll(rememberScrollState()),
            ) {
                // Hlavička je UVNITŘ scrollu, takže odjede s obsahem místo aby zůstala viset
                // nahoře. Odsazení stavové lišty si SettingsSubScreenHeader řeší sám a je ve
                // scrollu první, takže se chová stejně jako dřív - jen se dá odscrolovat.
                if (useGlassStyle) {
                    GlassSettings(categories)
                } else {
                    SettingsSubScreenHeader(title = stringResource(R.string.settings_title), onBack = onBack, applyStatusBarPadding = false)

                    categories.forEach { category ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = category.onClick)
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                category.icon,
                                contentDescription = null,
                                tint = GlowViolet,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(modifier = Modifier.weight(1f).padding(start = 16.dp)) {
                                Text(category.title, color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    category.subtitle,
                                    color = TextSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }
                    }
                }

                // Spodni clearance plati pro OBĚ varianty (Glass i Classic) a oba docky
                // (plovouci pilulka i klasicka lista) - "O aplikaci" musi vzdy vyjet cele nad dock.
                Spacer(modifier = Modifier.height(dockContentBottomPadding(16.dp)))
            }
        }
    }
}

@Composable
private fun GlassSettings(categories: List<SettingsCategory>) {
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val term = query.orEmpty().trim()
    val visible = categories.filter { it.title.contains(term, true) || it.subtitle.contains(term, true) }
    // Titulek pres sdilenou ScreenTitleRow - jednotna vyska 12.dp pod stavovou listou
    // (reference Aktivita); spodni clearance resi rodicovsky scroll pomoci dockContentBottomPadding.
    Column(Modifier.padding(horizontal = 16.dp)) {
        ScreenTitleRow(stringResource(R.string.settings_title)) {
            IconButton(onClick = { query = if (query == null) "" else null }) {
                if (query == null) Icon(TablerIcons.Search, stringResource(R.string.common_search))
                else Icon(TablerIcons.X, stringResource(R.string.common_clear))
            }
        }
        if (query != null) {
            OutlinedTextField(
                value = query.orEmpty(), onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.common_search)) }, singleLine = true,
                shape = RoundedCornerShape(14.dp),
            )
        }
        if (visible.isEmpty()) Text(stringResource(R.string.library_nothing_found), Modifier.padding(16.dp))
        val account = categories.first()
        if (account in visible) {
            Column(Modifier.padding(top = 12.dp).glassPanel(RoundedCornerShape(16.dp), LibraryGlass.accentFill(.48f))) {
                SettingsEntry(account, highlighted = true)
            }
        }
        val groups = listOf(
            R.string.settings_environment to setOf(TablerIcons.Palette, TablerIcons.Book, TablerIcons.Stack),
            R.string.settings_library_data to setOf(TablerIcons.Download, TablerIcons.Refresh, TablerIcons.Database, TablerIcons.History, TablerIcons.Copy),
        )
        val remaining = visible.filterNot { it == account }.toMutableList()
        groups.forEach { (heading, icons) ->
            val rows = remaining.filter { it.icon in icons }
            SettingsGroup(heading, rows)
            remaining.removeAll(rows)
        }
        SettingsGroup(R.string.settings_more_group, remaining)
    }
}

@Composable
private fun SettingsGroup(heading: Int, rows: List<SettingsCategory>) {
    if (rows.isEmpty()) return
    GlassHeading(stringResource(heading), Modifier.padding(top = 20.dp, bottom = 10.dp))
    Column(Modifier.glassPanel(RoundedCornerShape(16.dp))) {
        rows.forEachIndexed { index, row ->
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = CardBorder)
            SettingsEntry(row)
        }
    }
}

@Composable
private fun SettingsEntry(row: SettingsCategory, highlighted: Boolean = false) {
    val ink = if (highlighted) Color.White else LibraryGlass.ink
    val secondary = if (highlighted) Color.White.copy(alpha = .85f) else TextSecondary
    Row(
        Modifier.fillMaxWidth().clickable(onClick = row.onClick).padding(13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(if (highlighted) 52.dp else 38.dp)
                .background(ink.copy(alpha = .08f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(row.icon, null, tint = if (highlighted) ink else LibraryGlass.tint)
        }
        Column(Modifier.padding(horizontal = 12.dp).weight(1f)) {
            Text(row.title, color = ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(row.subtitle, color = secondary, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(TablerIcons.ChevronRight, null, Modifier.size(18.dp), secondary)
    }
}
