package com.haise.jiyu.ui.duplicates

import com.haise.jiyu.ui.components.JiyuLoadingIndicator


import compose.icons.TablerIcons
import compose.icons.tablericons.*


import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.haise.jiyu.R
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.ui.theme.GlowCyan
import com.haise.jiyu.ui.theme.dockContentBottomPadding
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.glassGradient
import com.haise.jiyu.ui.theme.screenGradient
import com.haise.jiyu.ui.theme.titleGradient
import com.haise.jiyu.ui.theme.screenTitleStyle

@Composable
fun DuplicateDetectorScreen(
    onBack: () -> Unit,
    onOpenManga: (String) -> Unit = {},
    viewModel: DuplicateDetectorViewModel = hiltViewModel(),
) {
    val groups   by viewModel.groups.collectAsStateWithLifecycle()
    val isLoading by viewModel.isLoading.collectAsStateWithLifecycle()
    var pendingRemovalId by remember { mutableStateOf<String?>(null) }
    var pendingGroup by remember { mutableStateOf<DuplicateGroup?>(null) }

    // JIYU-34: dry-run potvrzovaci dialog - evidencni vyhled pred nevratnejsi akci.
    // Grupovani samotne je vratne (ungroup), ale je to zmena semanticke identity,
    // takze potvrzeni s prehledem dukazu.
    pendingGroup?.let { group ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingGroup = null },
            title = { Text(stringResource(R.string.duplicates_confirm_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.duplicates_confirm_body), fontSize = 13.sp)
                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(R.string.duplicates_evidence_label), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    group.evidence.forEach { ev ->
                        Text("• $ev", fontSize = 12.sp, color = TextSecondary, modifier = Modifier.padding(top = 2.dp))
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    viewModel.groupItems(group.items.map { it.id }, group.items.first().title)
                    pendingGroup = null
                }) { Text(stringResource(R.string.duplicates_group_action)) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingGroup = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    pendingRemovalId?.let { id ->
        com.haise.jiyu.ui.library.RemoveFromLibraryDialog(
            mangaTitle = groups.flatMap { it.items }.firstOrNull { it.id == id }?.title.orEmpty(),
            onConfirm = { viewModel.removeFromLibrary(id) },
            onDismiss = { pendingRemovalId = null },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(screenGradient)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(NightBlue, NightBlue.copy(alpha = 0f))))
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(TablerIcons.ArrowBack, contentDescription = stringResource(R.string.common_back), tint = TextSecondary)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.duplicates_title),
                    style = screenTitleStyle(fontSize = 22.sp, letterSpacing = 1.sp),
                )
                Text(
                    text = pluralStringResource(R.plurals.duplicates_groups_found, groups.size, groups.size),
                    color = TextSecondary,
                    fontSize = 12.sp,
                )
            }
            IconButton(onClick = { viewModel.scan() }) {
                Icon(TablerIcons.Refresh, contentDescription = stringResource(R.string.duplicates_rescan), tint = TextSecondary)
            }
        }

        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                JiyuLoadingIndicator()
            }
        } else if (groups.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.duplicates_empty_title), color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.duplicates_empty_subtitle), color = TextSecondary, fontSize = 13.sp)
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp, end = 16.dp, top = 16.dp,
                    bottom = dockContentBottomPadding(),
                ),
            ) {
                items(groups, key = { it.normalizedTitle }) { group ->
                    DuplicateGroupCard(
                        group = group,
                        onOpen = { onOpenManga(it) },
                        onRemove = { pendingRemovalId = it },
                        onGroup = { pendingGroup = group },
                        onUngroup = { viewModel.ungroupItem(it) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DuplicateGroupCard(
    group: DuplicateGroup,
    onOpen: (String) -> Unit,
    onRemove: (String) -> Unit,
    onGroup: () -> Unit,
    onUngroup: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(glassGradient)
            .border(1.dp, GlowViolet.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = group.normalizedTitle.replaceFirstChar { it.uppercase() },
                style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                color = Violet,
                modifier = Modifier.weight(1f),
            )
            val (confLabel, confColor) = when (group.confidence) {
                com.haise.jiyu.data.repository.CanonicalDetection.Confidence.CERTAIN ->
                    stringResource(R.string.duplicates_confidence_certain) to GlowCyan
                com.haise.jiyu.data.repository.CanonicalDetection.Confidence.LIKELY ->
                    stringResource(R.string.duplicates_confidence_likely) to Violet
                com.haise.jiyu.data.repository.CanonicalDetection.Confidence.UNCERTAIN ->
                    stringResource(R.string.duplicates_confidence_uncertain) to com.haise.jiyu.ui.theme.Warning
            }
            Text(
                text = confLabel,
                fontSize = 10.sp,
                color = confColor,
                modifier = Modifier
                    .border(1.dp, confColor.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            )
            if (group.alreadyGrouped) {
                Text(
                    text = stringResource(R.string.duplicates_grouped_badge),
                    fontSize = 10.sp,
                    color = TextSecondary,
                    modifier = Modifier
                        .border(1.dp, TextSecondary.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        // evidence shody - transparentni dry-run vyhled (JIYU-34)
        if (group.evidence.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                group.evidence.take(4).forEach { ev ->
                    Text("• $ev", fontSize = 11.sp, color = TextSecondary)
                }
            }
        }
        // grupovaci akce: nesgrupovane nabidnou group, sgrupovane ungroup per-radek
        if (!group.alreadyGrouped) {
            androidx.compose.material3.TextButton(
                onClick = onGroup,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(stringResource(R.string.duplicates_group_action), color = GlowCyan, fontSize = 12.sp)
            }
        }
        HorizontalDivider(color = GlowViolet.copy(alpha = 0.15f))
        group.items.forEachIndexed { idx, manga ->
            DuplicateMangaRow(
                manga = manga,
                onOpen = { onOpen(manga.id) },
                onRemove = { onRemove(manga.id) },
                onUngroup = if (group.alreadyGrouped) ({ onUngroup(manga.id) }) else null,
            )
            if (idx < group.items.lastIndex) {
                HorizontalDivider(color = GlowViolet.copy(alpha = 0.08f))
            }
        }
    }
}

@Composable
private fun DuplicateMangaRow(
    manga: MangaEntity,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
    onUngroup: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen() }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(40.dp, 56.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(GlowViolet.copy(alpha = 0.1f))
        ) {
            AsyncImage(
                model = manga.coverUrl,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = manga.title,
                color = TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
            )
            Text(
                text = manga.sourceId,
                color = TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        if (onUngroup != null) {
            IconButton(onClick = onUngroup) {
                Icon(
                    TablerIcons.Unlink,
                    contentDescription = stringResource(R.string.duplicates_ungroup_action),
                    tint = Violet.copy(alpha = 0.8f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        IconButton(onClick = onRemove) {
            Icon(
                TablerIcons.X,
                contentDescription = stringResource(R.string.duplicates_remove_from_library),
                tint = GlowCyan.copy(alpha = 0.7f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
