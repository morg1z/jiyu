package com.haise.jiyu.ui.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import com.haise.jiyu.ui.theme.JiyuMotion
import androidx.compose.foundation.border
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
import androidx.compose.ui.draw.clip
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
import compose.icons.tablericons.ArrowBack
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
                // nahoře. Odsazení stavové lišty drží vnější obal.
                if (useGlassStyle) {
                    GlassSettings(categories)
                } else {
                    ClassicSettings(categories, onBack = onBack)
                }

                // Spodni clearance plati pro OBĚ varianty (Glass i Classic) a oba docky
                // (plovouci pilulka i klasicka lista) - "O aplikaci" musi vzdy vyjet cele nad dock.
                Spacer(modifier = Modifier.height(dockContentBottomPadding(16.dp)))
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
private fun ClassicSettings(categories: List<SettingsCategory>, onBack: () -> Unit) {
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val term = query.orEmpty().trim()
    val visible = categories.filter { it.title.contains(term, true) || it.subtitle.contains(term, true) }
    val partition = partitionSettingsCategories(categories, visible)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
    ) {
        IconButton(onClick = onBack) {
            Icon(TablerIcons.ArrowBack, contentDescription = stringResource(R.string.common_back), tint = TextSecondary)
        }
        Text(
            text = stringResource(R.string.settings_title),
            style = com.haise.jiyu.ui.theme.screenTitleStyle(fontSize = 22.sp, letterSpacing = 1.sp),
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        IconButton(onClick = { query = if (query == null) "" else null }) {
            if (query == null) Icon(TablerIcons.Search, stringResource(R.string.common_search), tint = TextSecondary)
            else Icon(TablerIcons.X, stringResource(R.string.common_clear), tint = TextSecondary)
        }
    }

    Column(Modifier.padding(horizontal = 16.dp).animateContentSize(animationSpec = JiyuMotion.sizeSpec())) {
        AnimatedVisibility(
            visible = query != null,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(JiyuMotion.screenEnterFloat),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(JiyuMotion.screenExitFloat),
        ) {
            OutlinedTextField(
                value = query.orEmpty(),
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                placeholder = { Text(stringResource(R.string.common_search)) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
            )
        }
        if (visible.isEmpty()) {
            Text(stringResource(R.string.library_nothing_found), color = TextSecondary, modifier = Modifier.padding(16.dp))
        }
        partition.account?.let { account ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(GlowViolet.copy(alpha = 0.16f))
                    .border(1.dp, GlowViolet.copy(alpha = 0.35f), RoundedCornerShape(16.dp)),
            ) {
                ClassicSettingsEntry(account, highlighted = true)
            }
        }
        partition.groups.forEach { (heading, rows) ->
            Spacer(Modifier.height(18.dp))
            SettingsSection(title = stringResource(heading)) {
                rows.forEachIndexed { index, row ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = CardBorder)
                    ClassicSettingsEntry(row)
                }
            }
        }
    }
}

@Composable
private fun ClassicSettingsEntry(row: SettingsCategory, highlighted: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = row.onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(if (highlighted) 46.dp else 38.dp)
                .background(
                    if (highlighted) GlowViolet.copy(alpha = 0.24f) else GlowViolet.copy(alpha = 0.12f),
                    RoundedCornerShape(12.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(row.icon, contentDescription = null, tint = if (highlighted) Color.White else GlowViolet, modifier = Modifier.size(21.dp))
        }
        Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(row.title, color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                row.subtitle,
                color = TextSecondary,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Icon(TablerIcons.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp), tint = TextSecondary)
    }
}

@Composable
private fun GlassSettings(categories: List<SettingsCategory>) {
    var query by rememberSaveable { mutableStateOf<String?>(null) }
    val term = query.orEmpty().trim()
    val visible = categories.filter { it.title.contains(term, true) || it.subtitle.contains(term, true) }
    val partition = partitionSettingsCategories(categories, visible)
    // Titulek pres sdilenou ScreenTitleRow - jednotna vyska 12.dp pod stavovou listou
    // (reference Aktivita); spodni clearance resi rodicovsky scroll pomoci dockContentBottomPadding.
    Column(Modifier.padding(horizontal = 16.dp).animateContentSize(animationSpec = JiyuMotion.sizeSpec())) {
        ScreenTitleRow(stringResource(R.string.settings_title)) {
            IconButton(onClick = { query = if (query == null) "" else null }) {
                if (query == null) Icon(TablerIcons.Search, stringResource(R.string.common_search))
                else Icon(TablerIcons.X, stringResource(R.string.common_clear))
            }
        }
        AnimatedVisibility(
            visible = query != null,
            enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(JiyuMotion.screenEnterFloat),
            exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(JiyuMotion.screenExitFloat),
        ) {
            OutlinedTextField(
                value = query.orEmpty(), onValueChange = { query = it }, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.common_search)) }, singleLine = true,
                shape = RoundedCornerShape(14.dp),
            )
        }
        if (visible.isEmpty()) Text(stringResource(R.string.library_nothing_found), Modifier.padding(16.dp))
        partition.account?.let { account ->
            Column(Modifier.padding(top = 12.dp).glassPanel(RoundedCornerShape(16.dp), LibraryGlass.accentFill(.48f))) {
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
