package com.haise.jiyu.ui.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.comick.ComicKSearchFilters
import com.haise.jiyu.ui.theme.CardBorder
import com.haise.jiyu.ui.theme.Cyan
import com.haise.jiyu.ui.theme.GlowViolet
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import com.haise.jiyu.ui.theme.choiceShape
import compose.icons.TablerIcons
import compose.icons.tablericons.Bookmark
import compose.icons.tablericons.Plus
import compose.icons.tablericons.X
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject

internal const val MAX_SAVED_FILTER_PRESETS = 50
internal const val MAX_SAVED_FILTER_NAME_LENGTH = 48

data class SavedFilterPreset(
    val id: String,
    val scopeKey: String,
    val name: String,
    val filterJson: String,
    val createdAt: Long,
)

fun encodeSavedFilterPresets(presets: List<SavedFilterPreset>): String {
    val arr = JSONArray()
    presets.take(MAX_SAVED_FILTER_PRESETS).forEach { p ->
        arr.put(
            JSONObject()
                .put("id", p.id)
                .put("scopeKey", p.scopeKey)
                .put("name", p.name.take(MAX_SAVED_FILTER_NAME_LENGTH))
                .put("filterJson", p.filterJson)
                .put("createdAt", p.createdAt)
        )
    }
    return arr.toString()
}

fun decodeSavedFilterPresets(raw: String): List<SavedFilterPreset> {
    if (raw.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val scopeKey = obj.optString("scopeKey").takeIf { it.isNotBlank() } ?: continue
                val name = obj.optString("name").trim().take(MAX_SAVED_FILTER_NAME_LENGTH).takeIf { it.isNotBlank() } ?: continue
                val filterJson = obj.optString("filterJson").takeIf { it.isNotBlank() } ?: continue
                val createdAt = obj.optLong("createdAt", 0L)
                add(SavedFilterPreset(id = id, scopeKey = scopeKey, name = name, filterJson = filterJson, createdAt = createdAt))
            }
        }.take(MAX_SAVED_FILTER_PRESETS)
    }.getOrDefault(emptyList())
}

private fun JSONArray.toStringList(): List<String> = buildList {
    for (i in 0 until length()) {
        val s = optString(i)
        if (s.isNotBlank()) add(s)
    }
}

private fun JSONArray.toIntList(): List<Int> = buildList {
    for (i in 0 until length()) {
        add(optInt(i))
    }
}

fun encodeMangaFilter(filter: MangaFilter): String = JSONObject()
    .put("status", filter.status ?: JSONObject.NULL)
    .put("year", filter.year ?: JSONObject.NULL)
    .put("sortBy", filter.sortBy)
    .put("sortAscending", filter.sortAscending)
    .put("genres", JSONArray(filter.genres))
    .put("excludeGenres", JSONArray(filter.excludeGenres))
    .put("tags", JSONArray(filter.tags))
    .put("excludeTags", JSONArray(filter.excludeTags))
    .put("demographic", JSONArray(filter.demographic))
    .put("comicTypes", JSONArray(filter.comicTypes))
    .put("minChapters", filter.minChapters ?: JSONObject.NULL)
    .put("createdRangeDays", filter.createdRangeDays ?: JSONObject.NULL)
    .toString()

fun decodeMangaFilter(json: String): MangaFilter? = runCatching {
    val obj = JSONObject(json)
    MangaFilter(
        status = obj.optString("status").takeIf { !obj.isNull("status") && it.isNotBlank() },
        year = if (obj.isNull("year")) null else obj.optInt("year"),
        sortBy = obj.optString("sortBy", "popular").ifBlank { "popular" },
        sortAscending = obj.optBoolean("sortAscending", false),
        genres = obj.optJSONArray("genres")?.toStringList().orEmpty(),
        excludeGenres = obj.optJSONArray("excludeGenres")?.toStringList().orEmpty(),
        tags = obj.optJSONArray("tags")?.toStringList().orEmpty(),
        excludeTags = obj.optJSONArray("excludeTags")?.toStringList().orEmpty(),
        demographic = obj.optJSONArray("demographic")?.toStringList().orEmpty(),
        comicTypes = obj.optJSONArray("comicTypes")?.toStringList().orEmpty(),
        minChapters = if (obj.isNull("minChapters")) null else obj.optInt("minChapters"),
        createdRangeDays = if (obj.isNull("createdRangeDays")) null else obj.optInt("createdRangeDays"),
    )
}.getOrNull()

fun encodeComicKFilters(filters: ComicKSearchFilters): String = JSONObject()
    .put("genres", JSONArray(filters.genres))
    .put("excludeGenres", JSONArray(filters.excludeGenres))
    .put("tags", JSONArray(filters.tags))
    .put("excludeTags", JSONArray(filters.excludeTags))
    .put("demographics", JSONArray(filters.demographics))
    .put("countries", JSONArray(filters.countries))
    .put("status", filters.status ?: JSONObject.NULL)
    .put("contentRating", filters.contentRating ?: JSONObject.NULL)
    .put("minChapters", filters.minChapters ?: JSONObject.NULL)
    .put("yearFrom", filters.yearFrom ?: JSONObject.NULL)
    .put("yearTo", filters.yearTo ?: JSONObject.NULL)
    .put("sortBy", filters.sortBy)
    .toString()

fun decodeComicKFilters(json: String): ComicKSearchFilters? = runCatching {
    val obj = JSONObject(json)
    ComicKSearchFilters(
        genres = obj.optJSONArray("genres")?.toStringList().orEmpty(),
        excludeGenres = obj.optJSONArray("excludeGenres")?.toStringList().orEmpty(),
        tags = obj.optJSONArray("tags")?.toStringList().orEmpty(),
        excludeTags = obj.optJSONArray("excludeTags")?.toStringList().orEmpty(),
        demographics = obj.optJSONArray("demographics")?.toIntList().orEmpty(),
        countries = obj.optJSONArray("countries")?.toStringList().orEmpty(),
        status = if (obj.isNull("status")) null else obj.optInt("status"),
        contentRating = obj.optString("contentRating").takeIf { !obj.isNull("contentRating") && it.isNotBlank() },
        minChapters = if (obj.isNull("minChapters")) null else obj.optInt("minChapters"),
        yearFrom = if (obj.isNull("yearFrom")) null else obj.optInt("yearFrom"),
        yearTo = if (obj.isNull("yearTo")) null else obj.optInt("yearTo"),
        sortBy = obj.optString("sortBy", "follow").ifBlank { "follow" },
    )
}.getOrNull()

internal fun addOrReplacePreset(
    existing: List<SavedFilterPreset>,
    scopeKey: String,
    rawName: String,
    filterJson: String,
    nowMs: Long = System.currentTimeMillis(),
): List<SavedFilterPreset> {
    val cleanName = rawName.trim().take(MAX_SAVED_FILTER_NAME_LENGTH)
    if (cleanName.isBlank()) return existing
    val withoutSame = existing.filterNot { it.scopeKey == scopeKey && it.name.equals(cleanName, ignoreCase = true) }
    val created = SavedFilterPreset(
        id = UUID.randomUUID().toString(),
        scopeKey = scopeKey,
        name = cleanName,
        filterJson = filterJson,
        createdAt = nowMs,
    )
    return (listOf(created) + withoutSame).take(MAX_SAVED_FILTER_PRESETS)
}

@HiltViewModel
class SavedFilterPresetsViewModel @Inject constructor(
    private val settings: SettingsRepository,
) : ViewModel() {

    val allPresets: StateFlow<List<SavedFilterPreset>> = settings.savedFilterPresetsRaw
        .map { decodeSavedFilterPresets(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun savePreset(scopeKey: String, name: String, filterJson: String) {
        viewModelScope.launch {
            val updated = addOrReplacePreset(allPresets.value, scopeKey, name, filterJson)
            settings.setSavedFilterPresetsRaw(encodeSavedFilterPresets(updated))
        }
    }

    fun deletePreset(id: String) {
        viewModelScope.launch {
            val updated = allPresets.value.filterNot { it.id == id }
            settings.setSavedFilterPresetsRaw(encodeSavedFilterPresets(updated))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SavedFilterPresetsBar(
    scopeKey: String,
    canSaveCurrent: Boolean,
    onBuildFilterJson: () -> String,
    onApply: (SavedFilterPreset) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SavedFilterPresetsViewModel = hiltViewModel(),
) {
    val allPresets by viewModel.allPresets.collectAsStateWithLifecycle()
    val scoped = remember(allPresets, scopeKey) { allPresets.filter { it.scopeKey == scopeKey } }
    var showSaveDialog by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(TablerIcons.Bookmark, contentDescription = null, tint = GlowViolet, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.filter_presets_title),
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (canSaveCurrent) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showSaveDialog = true }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(TablerIcons.Plus, contentDescription = null, tint = Cyan, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.filter_presets_save),
                        color = Cyan,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        if (scoped.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                scoped.forEach { preset ->
                    Row(
                        modifier = Modifier
                            .clip(choiceShape)
                            .background(Color.White.copy(alpha = 0.06f))
                            .border(1.dp, CardBorder, choiceShape)
                            .clickable { onApply(preset) }
                            .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = preset.name,
                            color = TextPrimary,
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = TablerIcons.X,
                            contentDescription = stringResource(R.string.common_delete),
                            tint = TextSecondary,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { viewModel.deletePreset(preset.id) },
                        )
                    }
                }
            }
        }
    }

    if (showSaveDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            containerColor = NightBlue,
            title = { Text(stringResource(R.string.filter_presets_save_dialog_title), color = TextPrimary, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(MAX_SAVED_FILTER_NAME_LENGTH) },
                    label = { Text(stringResource(R.string.filter_presets_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = {
                        viewModel.savePreset(scopeKey, name, onBuildFilterJson())
                        showSaveDialog = false
                    },
                ) { Text(stringResource(R.string.common_save), color = Violet) }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) {
                    Text(stringResource(R.string.common_cancel), color = TextSecondary)
                }
            },
        )
    }
}
