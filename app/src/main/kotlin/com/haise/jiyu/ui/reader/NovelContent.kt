package com.haise.jiyu.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.source.LanguageMap
import com.haise.jiyu.ui.components.JiyuLoadingIndicator
import com.haise.jiyu.ui.components.localizedLanguageName
import compose.icons.TablerIcons
import compose.icons.tablericons.Language
import compose.icons.tablericons.Sun
import com.haise.jiyu.settings.NovelAppearance
import com.haise.jiyu.ui.theme.Accent

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NovelContent(
    text: String,
    chapterTitle: String,
    hasPrev: Boolean,
    hasNext: Boolean,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    appearance: NovelAppearance = NovelAppearance(),
    onAppearanceChange: (NovelAppearance) -> Unit = {},
    translateMode: Boolean = false,
    translatedText: String? = null,
    translating: Boolean = false,
    onToggleTranslate: () -> Unit = {},
    onRetranslate: () -> Unit = {},
    onSignInForTranslation: (() -> Unit)? = null,
    onEditParagraph: (paragraphIndex: Int, newText: String) -> Unit = { _, _ -> },
    sourceLanguage: String = "Auto",
    targetLanguage: String = "Czech",
    onSourceLanguageChange: (String) -> Unit = {},
    onTargetLanguageChange: (String) -> Unit = {},
    glossary: List<GlossaryEntity> = emptyList(),
    onAddGlossaryEntry: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onRemoveGlossaryEntry: (GlossaryEntity) -> Unit = {},
    onToggleGlossaryProtectExact: (GlossaryEntity) -> Unit = {},
    glossarySuggestions: List<com.haise.jiyu.data.db.entity.GlossarySuggestionEntity> = emptyList(),
    onDismissGlossarySuggestion: (com.haise.jiyu.data.db.entity.GlossarySuggestionEntity) -> Unit = {},
    pageCurlEnabled: Boolean = false,
    curlStyle: String = com.haise.jiyu.settings.CurlStyleSetting.CLASSIC,
    autoNextChapter: Boolean = false,
    /** JIYU-123: nezavisly font noveloveho cteni - null = dedicnost theme.
     *  Aplikuje se jen na telo textu (odstavce), chrome zustava v UI fontu. */
    fontFamily: androidx.compose.ui.text.font.FontFamily? = null,
    // Audit RD-6: pozice v novele = (index odstavce, pixel offset v nem) - obnovi se
    // z chapter.lastPageRead/lastScrollOffset a hlasi se zpet do VM
    // (onNovelProgressChanged), jinak novela nikdy nezapisuje postup/historii.
    initialIndex: Int = 0,
    initialScrollOffset: Int = 0,
    onProgressChanged: (index: Int, offsetPx: Int, totalItems: Int) -> Unit = { _, _, _ -> },
) {
    // Místní kopie, ať se posuvník hýbe plynule; ukládá se až výsledná hodnota.
    var fontSize by remember(appearance) { mutableStateOf(appearance.fontSize) }
    var lineSpacing by remember(appearance) { mutableStateOf(appearance.lineSpacing) }
    var bgColorIndex by remember(appearance) { mutableStateOf(appearance.background) }
    fun saveAppearance() = onAppearanceChange(NovelAppearance(fontSize, lineSpacing, bgColorIndex))
    var showSettings by remember { mutableStateOf(false) }
    var showLangSettings by remember { mutableStateOf(false) }
    var showGlossarySheet by remember { mutableStateOf(false) }
    // Index odstavce, ktery se prave rucne opravuje (viz onEditParagraph) - null = zavreno.
    // Dlouhy stisk na prelozeny odstavec, stejny vzor jako manga bubliny (viz TranslationLayer).
    var editingParagraphIndex by remember { mutableStateOf<Int?>(null) }

    val bgOptions = listOf(
        Color(0xFF0A0A14) to Color(0xFFE8E8E8),
        Color(0xFF1A110A) to Color(0xFFE8D8C0),
        Color(0xFFF5F0E8) to Color(0xFF1A1A1A),
        Color.White to Color.Black,
    )
    val (bgColor, textColor) = bgOptions[bgColorIndex.coerceIn(0, bgOptions.lastIndex)]
    val displayText = if (translateMode && translatedText != null) translatedText else text
    val paragraphs = remember(displayText) { displayText.split("\n").filter { it.isNotBlank() } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor),
    ) {
        TopAppBar(
            title = { Text(chapterTitle, color = Color(0xFFE8E8E8), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 16.sp) },
            actions = {
                IconButton(onClick = { showLangSettings = !showLangSettings }) {
                    if (translating) {
                        JiyuLoadingIndicator(size = 20.dp, strokeWidth = 2.dp)
                    } else {
                        Icon(
                            TablerIcons.Language,
                            stringResource(R.string.reader_translate_chapter_desc),
                            tint = if (translateMode) Accent else Color(0xFFB0BEC5),
                        )
                    }
                }
                IconButton(onClick = { showSettings = !showSettings }) {
                    Icon(TablerIcons.Sun, stringResource(R.string.settings_title), tint = Color(0xFFB0BEC5))
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0D0D1A)),
        )

        AnimatedVisibility(visible = showLangSettings, enter = slideInVertically(), exit = slideOutVertically()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1B35)),
                shape = RoundedCornerShape(0.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        var showSourceMenu by remember { mutableStateOf(false) }
                        var showTargetMenu by remember { mutableStateOf(false) }
                        Box {
                            Text(
                                localizedLanguageName(sourceLanguage),
                                color = Color(0xFF4FC3F7),
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.White.copy(alpha = 0.1f))
                                    .clickable { showSourceMenu = true }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                            DropdownMenu(expanded = showSourceMenu, onDismissRequest = { showSourceMenu = false }, modifier = Modifier.background(Color(0xFF1A2340))) {
                                LanguageMap.displayNames.forEach { lang ->
                                    DropdownMenuItem(text = { Text(localizedLanguageName(lang), color = Color.White, fontSize = 13.sp) }, onClick = { onSourceLanguageChange(lang); showSourceMenu = false })
                                }
                            }
                        }
                        Text(" → ", color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp)
                        Box {
                            Text(
                                localizedLanguageName(targetLanguage),
                                color = Accent,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.White.copy(alpha = 0.1f))
                                    .clickable { showTargetMenu = true }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                            DropdownMenu(expanded = showTargetMenu, onDismissRequest = { showTargetMenu = false }, modifier = Modifier.background(Color(0xFF1A2340))) {
                                LanguageMap.displayNames.filter { it != "Auto" }.forEach { lang ->
                                    DropdownMenuItem(text = { Text(localizedLanguageName(lang), color = Color.White, fontSize = 13.sp) }, onClick = { onTargetLanguageChange(lang); showTargetMenu = false })
                                }
                            }
                        }
                        TextButton(onClick = { showGlossarySheet = true }) {
                            Text(stringResource(R.string.reader_glossary_button), color = Accent)
                        }
                        TextButton(onClick = { onToggleTranslate(); showLangSettings = false }) {
                            Text(stringResource(if (translateMode) R.string.reader_original_toggle else R.string.reader_translate_toggle), color = Color(0xFF34D1BF))
                        }
                        // Jen kdyz uz je kapitola prelozena/se preklada - "preloz znovu" na
                        // neprelozenem textu nedava smysl (viz onToggleTranslate vys).
                        if (translateMode) {
                            TextButton(onClick = { onRetranslate(); showLangSettings = false }) {
                                Text(stringResource(R.string.reader_retranslate_novel_chapter), color = Color(0xFF34D1BF))
                            }
                        }
                    }
                    onSignInForTranslation?.let { BasicTranslationNotice(onSignIn = it) }
                }
            }
        }

        editingParagraphIndex?.let { index ->
            var draft by remember(index) { mutableStateOf(paragraphs.getOrNull(index) ?: "") }
            AlertDialog(
                onDismissRequest = { editingParagraphIndex = null },
                title = { Text(stringResource(R.string.reader_edit_bubble_title)) },
                text = {
                    Column {
                        OutlinedTextField(value = draft, onValueChange = { draft = it }, minLines = 3, maxLines = 8)
                        Text(stringResource(R.string.reader_edit_bubble_hint), fontSize = 12.sp, color = Color(0xFFB0BEC5))
                    }
                },
                confirmButton = {
                    TextButton(onClick = { onEditParagraph(index, draft); editingParagraphIndex = null }) {
                        Text(stringResource(R.string.common_save))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { editingParagraphIndex = null }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                },
            )
        }

        if (showGlossarySheet) {
            GlossaryBottomSheet(
                glossary = glossary,
                targetLanguage = targetLanguage,
                onAdd = onAddGlossaryEntry,
                onRemove = onRemoveGlossaryEntry,
                onToggleProtectExact = onToggleGlossaryProtectExact,
                suggestions = glossarySuggestions,
                onDismissSuggestion = onDismissGlossarySuggestion,
                onDismiss = { showGlossarySheet = false },
            )
        }

        AnimatedVisibility(visible = showSettings, enter = slideInVertically(), exit = slideOutVertically()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1B35)),
                shape = RoundedCornerShape(0.dp),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                        Text(stringResource(R.string.reader_font_size_label, fontSize.toInt()), color = Color(0xFFB0BEC5), fontSize = 13.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            IconButton(onClick = { if (fontSize > 10f) { fontSize -= 1f; saveAppearance() } }) {
                                Text(stringResource(R.string.reader_font_decrease), color = Color(0xFFE8E8E8), fontSize = 13.sp)
                            }
                            IconButton(onClick = { if (fontSize < 30f) { fontSize += 1f; saveAppearance() } }) {
                                Text(stringResource(R.string.reader_font_increase), color = Color(0xFFE8E8E8), fontSize = 17.sp)
                            }
                        }
                    }
                    Text(stringResource(R.string.reader_line_spacing_label, String.format("%.1f", lineSpacing)), color = Color(0xFFB0BEC5), fontSize = 13.sp)
                    Slider(
                        value = lineSpacing, onValueChange = { lineSpacing = it },
                        onValueChangeFinished = { saveAppearance() },
                        valueRange = 1.0f..2.5f,
                        colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            stringResource(R.string.reader_theme_dark),
                            stringResource(R.string.reader_theme_sepia),
                            stringResource(R.string.reader_theme_paper),
                            stringResource(R.string.reader_theme_white),
                        ).forEachIndexed { i, label ->
                            TextButton(
                                onClick = { bgColorIndex = i; saveAppearance() },
                                colors = ButtonDefaults.textButtonColors(
                                    contentColor = if (bgColorIndex == i) Accent else Color(0xFFB0BEC5),
                                ),
                            ) { Text(label, fontSize = 11.sp) }
                        }
                    }
                }
            }
        }

        if (pageCurlEnabled) {
            PageCurlNovelReader(
                text = displayText,
                fontSize = fontSize,
                lineSpacing = lineSpacing,
                textColor = textColor,
                bgColor = bgColor,
                onChapterBoundary = { direction ->
                    // Auto-next vypnuty = obrat za okraj kapitoly se jen vrati,
                    // preklepnuty fling nesmi hodit na jinou kapitolu ani dozadu.
                    if (autoNextChapter) {
                        if (direction == TurnDirection.NEXT) onNext() else onPrev()
                    }
                },
                curlStyle = curlStyle,
                fontFamily = fontFamily,
                initialParagraph = initialIndex,
                onProgressChanged = { idx, total -> onProgressChanged(idx, 0, total) },
            )
        } else {
            // rememberLazyListState s ulozenou pozici - bez nej se novela vzdy
            // otevre odshora a ulozeny postup se hned prepise nulou (RD-6).
            val listState = rememberLazyListState(
                initialFirstVisibleItemIndex = initialIndex.coerceAtLeast(0),
                initialFirstVisibleItemScrollOffset = initialScrollOffset.coerceAtLeast(0),
            )
            // Report jen pri zmene indexu odstavce - pixelove offsety resi debounce
            // v ReaderViewModel.saveWebtoonScrollOffset; celkove pocet = odstavce +
            // koncovy nav radka (item v items() pod tim) neni odstavec - hlasi se
            // jen odstavcova cast: index posledniho odstavce = paragraphs.lastIndex,
            // a reachedEnd v VM spusti read=true az na poslednim odstavci.
            LaunchedEffect(listState, paragraphs.size) {
                snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
                    .distinctUntilChanged()
                    .collect { (idx, off) -> onProgressChanged(idx, off, paragraphs.size) }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                itemsIndexed(paragraphs) { index, paragraph: String ->
                    Text(
                        text = paragraph,
                        color = textColor,
                        fontFamily = fontFamily,
                        fontSize = fontSize.sp,
                        lineHeight = (fontSize * lineSpacing).sp,
                        modifier = Modifier
                            .padding(bottom = (fontSize * 0.75f).dp)
                            // Rucni oprava jen na PRELOZENY text - opravovat original nedava smysl.
                            .let { m ->
                                if (translateMode) {
                                    m.pointerInput(index) {
                                        detectTapGestures(onLongPress = { editingParagraphIndex = index })
                                    }
                                } else {
                                    m
                                }
                            },
                    )
                }
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        Arrangement.SpaceBetween,
                    ) {
                        if (hasPrev) {
                            TextButton(onClick = onPrev) { Text(stringResource(R.string.reader_prev_novel), color = Color(0xFF34D1BF)) }
                        } else { Spacer(Modifier) }
                        if (hasNext) {
                            TextButton(onClick = onNext) { Text(stringResource(R.string.reader_next_novel), color = Color(0xFF34D1BF)) }
                        }
                    }
                }
            }
        }
    }
}
