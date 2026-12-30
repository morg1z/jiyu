package com.haise.jiyu.ui.detail

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.data.repository.MangaMigrationResult
import com.haise.jiyu.source.RelinkCandidate
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.Cyan
import com.haise.jiyu.ui.theme.Danger
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import compose.icons.TablerIcons
import compose.icons.tablericons.Search
import compose.icons.tablericons.SwitchHorizontal

sealed interface MangaMigrationState {
    data object Idle : MangaMigrationState
    data object Searching : MangaMigrationState
    data class Results(val candidates: List<RelinkCandidate>) : MangaMigrationState
    data object Migrating : MangaMigrationState
    data class Done(val result: MangaMigrationResult) : MangaMigrationState
    data class Error(val message: String) : MangaMigrationState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MangaMigrationSheet(
    initialQuery: String,
    state: MangaMigrationState,
    onSearch: (String) -> Unit,
    onMigrate: (candidate: RelinkCandidate, markBelowMaxRead: Boolean, removeOldFromLibrary: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember(initialQuery) { mutableStateOf(initialQuery) }
    var selectedCandidate by remember { mutableStateOf<RelinkCandidate?>(null) }
    var markBelowMaxRead by remember { mutableStateOf(true) }
    var removeOldFromLibrary by remember { mutableStateOf(true) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = NightBlue,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(TablerIcons.SwitchHorizontal, contentDescription = null, tint = GlowViolet, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.detail_migrate_title),
                    color = TextPrimary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.detail_migrate_subtitle),
                color = TextSecondary,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.common_search)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onSearch(query) }),
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = { onSearch(query) },
                    enabled = query.isNotBlank() && state != MangaMigrationState.Searching && state != MangaMigrationState.Migrating,
                ) {
                    Icon(TablerIcons.Search, contentDescription = stringResource(R.string.common_search), tint = Cyan, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(12.dp))
            when (state) {
                MangaMigrationState.Idle -> {
                    Text(
                        text = stringResource(R.string.detail_migrate_hint),
                        color = TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
                MangaMigrationState.Searching, MangaMigrationState.Migrating -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        JiyuLoadingIndicator(size = 20.dp, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = stringResource(
                                if (state == MangaMigrationState.Migrating) R.string.detail_migrate_in_progress
                                else R.string.detail_migrate_searching
                            ),
                            color = TextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                }
                is MangaMigrationState.Error -> {
                    Text(state.message, color = Danger, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
                }
                is MangaMigrationState.Results -> {
                    if (state.candidates.isEmpty()) {
                        Text(
                            text = stringResource(R.string.detail_migrate_no_results),
                            color = TextSecondary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.candidates, key = { "${it.source.id}::${it.manga.url}" }) { candidate ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(NightBlue)
                                        .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                                        .clickable { selectedCandidate = candidate }
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = candidate.manga.title,
                                            color = TextPrimary,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "${candidate.source.name} (${candidate.source.language.uppercase()})",
                                            color = Cyan,
                                            fontSize = 12.sp,
                                        )
                                        Text(
                                            text = pluralStringResource(
                                                R.plurals.detail_migrate_chapters_count,
                                                candidate.chapters.size,
                                                candidate.chapters.size,
                                            ) + if (candidate.matchedChapterCount > 0) " · ${stringResource(R.string.detail_migrate_matched, candidate.matchedChapterCount)}" else "",
                                            color = TextSecondary,
                                            fontSize = 11.sp,
                                        )
                                    }
                                    Text(
                                        text = stringResource(R.string.detail_migrate_select),
                                        color = GlowViolet,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }
                is MangaMigrationState.Done -> Unit
            }
        }
    }

    selectedCandidate?.let { candidate ->
        AlertDialog(
            onDismissRequest = { selectedCandidate = null },
            containerColor = NightBlue,
            title = { Text(stringResource(R.string.detail_migrate_confirm_title, candidate.source.name), color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.detail_migrate_confirm_body, candidate.manga.title), color = TextSecondary, fontSize = 13.sp)
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { markBelowMaxRead = !markBelowMaxRead },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = markBelowMaxRead, onCheckedChange = { markBelowMaxRead = it })
                        Text(stringResource(R.string.detail_migrate_mark_below_read), color = TextPrimary, fontSize = 13.sp)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { removeOldFromLibrary = !removeOldFromLibrary },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = removeOldFromLibrary, onCheckedChange = { removeOldFromLibrary = it })
                        Text(stringResource(R.string.detail_migrate_remove_old), color = TextPrimary, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        selectedCandidate = null
                        onMigrate(candidate, markBelowMaxRead, removeOldFromLibrary)
                    },
                ) { Text(stringResource(R.string.detail_migrate_confirm_button), color = Violet) }
            },
            dismissButton = {
                TextButton(onClick = { selectedCandidate = null }) {
                    Text(stringResource(R.string.common_cancel), color = TextSecondary)
                }
            },
        )
    }
}
