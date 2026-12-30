package com.haise.jiyu.ui.reader

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.haise.jiyu.R
import com.haise.jiyu.ui.theme.LibraryGlass
import com.haise.jiyu.ui.theme.glassPanel
import com.haise.jiyu.ui.theme.useGlassStyle
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.source.LanguageMap
import com.haise.jiyu.ui.components.localizedLanguageName
import compose.icons.TablerIcons
import compose.icons.tablericons.ArrowLeft
import compose.icons.tablericons.ArrowRight
import compose.icons.tablericons.Bookmark
import compose.icons.tablericons.ListCheck
import compose.icons.tablericons.PlayerPlay
import compose.icons.tablericons.Check
import compose.icons.tablericons.Eye
import compose.icons.tablericons.EyeOff
import compose.icons.tablericons.Home
import compose.icons.tablericons.Language
import compose.icons.tablericons.Menu2
import compose.icons.tablericons.Moon
import compose.icons.tablericons.Refresh
import compose.icons.tablericons.Settings
import compose.icons.tablericons.SwitchHorizontal
import compose.icons.tablericons.Sun
import compose.icons.tablericons.WifiOff
import compose.icons.tablericons.X
import com.haise.jiyu.ui.theme.Accent

// ── Horní lišta čtečky (kapitola, postup, akce) ──────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderTopBar(
    mangaTitle: String,
    chapterTitle: String,
    currentPage: Int,
    pageCount: Int,
    isOfflineChapter: Boolean,
    sessionElapsed: Long,
    chapterProgress: Float,
    allChapters: List<ChapterEntity>,
    currentChapterId: String? = null,
    onOpenManga: () -> Unit,
    onJumpToChapter: (String) -> Unit,
    onResetChapter: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    /** Přepínač zdrojů pro agregovaný ComicK titul - null = tlačítko se neukáže. */
    sourceSwitch: SourceSwitchState? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(if (useGlassStyle) Color(0xEE10131E) else Color.Black.copy(alpha = 0.6f))
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Nazev titulu + kapitola/stranka. Vse ostatni (predchozi/dalsi kapitola, rezim
            // panelu, casovac spanku, inkognito, preklad) se z horni listy odstranilo na
            // uzivatelsky pozadavek - zustava jen tohle a seznam kapitol napravo. Predchozi/
            // dalsi kapitola porad funguje pres gesto (swipe), jen bez tlacitka tady.
            Column(
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            ) {
                Text(
                    text = mangaTitle.ifBlank { chapterTitle },
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(
                        interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                        indication = null,
                        onClick = onOpenManga,
                    ),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = chapterTitle,
                        color = Color.White.copy(alpha = 0.75f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isOfflineChapter) {
                        Icon(
                            TablerIcons.WifiOff,
                            contentDescription = stringResource(R.string.reader_offline_desc),
                            tint = Color(0xFF4FC3F7),
                            modifier = Modifier.size(13.dp).padding(start = 4.dp),
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${currentPage + 1} / $pageCount",
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 11.sp,
                    )
                    val sessionMinutes = sessionElapsed / 60000
                    val sessionSeconds = (sessionElapsed % 60000) / 1000
                    if (sessionMinutes > 0) {
                        Text(
                            text = "· ${sessionMinutes}:${sessionSeconds.toString().padStart(2, '0')}",
                            color = Color.White.copy(alpha = 0.4f),
                            fontSize = 10.sp,
                        )
                    }
                }
            }

            // Restart kapitoly - pro pripad, ze se nenacte spravne (uzivatelsky pozadavek).
            // Znovu spusti nacitani UPLNE od zacatku (stejna cesta jako skok na jinou
            // kapitolu ze seznamu nize), takze i castecne/rozbite nactene stranky se zahodi
            // a stahnou znovu ze zdroje.
            IconButton(onClick = onResetChapter) {
                Icon(
                    TablerIcons.Refresh,
                    contentDescription = stringResource(R.string.reader_reset_chapter_desc),
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(19.dp),
                )
            }

            // Seznam kapitol - jediná ikona, co v horní liště zůstala (uživatelský požadavek).
            if (allChapters.isNotEmpty()) {
                var showChapterSheet by remember { mutableStateOf(false) }
                IconButton(onClick = { showChapterSheet = true }) {
                    Icon(
                        TablerIcons.Menu2,
                        contentDescription = stringResource(R.string.reader_pick_chapter_desc),
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(20.dp),
                    )
                }
                if (showChapterSheet) {
                    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                    val listState = rememberLazyListState()
                    val currentIndex = remember(allChapters, currentChapterId) {
                        allChapters.indexOfFirst { it.id == currentChapterId }
                    }
                    // Otevri seznam rovnou u aktualne cetene kapitoly (par radku nad ni,
                    // ne uplne nahore) - uzivatel na kapitole 200 z 322 se jinak musel
                    // sam proscrollovat, misto nahore videl vzdy nejnovejsi kapitolu.
                    LaunchedEffect(showChapterSheet) {
                        if (currentIndex >= 0) listState.scrollToItem((currentIndex - 4).coerceAtLeast(0))
                    }
                    ModalBottomSheet(
                        onDismissRequest = { showChapterSheet = false },
                        sheetState = sheetState,
                        containerColor = Color(0xFF111B35),
                    ) {
                        Text(
                            text = stringResource(R.string.reader_chapters_sheet_title, allChapters.size),
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                        )
                        LazyColumn(
                            state = listState,
                            // Ne pres celou obrazovku (uzivatelsky pozadavek) - max 70 % vysky.
                            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.7f),
                            contentPadding = PaddingValues(bottom = 32.dp),
                        ) {
                            items(allChapters, key = { it.id }) { chapter ->
                                val isCurrent = chapter.id == currentChapterId
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .then(if (isCurrent) Modifier.background(Accent.copy(alpha = 0.18f)) else Modifier)
                                        .clickable { onJumpToChapter(chapter.id); showChapterSheet = false }
                                        .padding(horizontal = 24.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = chapter.name,
                                            color = when {
                                                isCurrent    -> Color(0xFFB39DFF)
                                                chapter.read -> Color.White.copy(alpha = 0.45f)
                                                else         -> Color.White
                                            },
                                            fontSize = 14.sp,
                                            fontWeight = if (isCurrent || !chapter.read) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (chapter.read) {
                                        Icon(
                                            TablerIcons.Check,
                                            contentDescription = null,
                                            tint = Accent.copy(alpha = 0.6f),
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                                HorizontalDivider(color = Color.White.copy(alpha = 0.05f))
                            }
                        }
                    }
                }
            }

            // Prepínač zdroju pro agregovany ComicK titul - sheet se vsemi zdroji,
            // kde se kapitoly nasly (uzivatelsky pozadavek: rucni prepnuti na jiny
            // zdroj). Vedle nastaveni, jen kdyz kapitola ComicK rodice ma.
            if (sourceSwitch != null) {
                var showSourceSheet by remember { mutableStateOf(false) }
                // Sheet bez holdu na auto-hide by se po 5 s zavrel SPOLU s hornim/spodnim
                // panelem (nahlaseny bug) - hlastej viditelnost do VM jako advanced sheet.
                DisposableEffect(showSourceSheet) {
                    sourceSwitch.onSheetVisibilityChange(showSourceSheet)
                    onDispose { sourceSwitch.onSheetVisibilityChange(false) }
                }
                IconButton(onClick = { sourceSwitch.onOpen(); showSourceSheet = true }) {
                    Icon(
                        TablerIcons.SwitchHorizontal,
                        contentDescription = stringResource(R.string.reader_switch_source_desc),
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(20.dp),
                    )
                }
                if (showSourceSheet) {
                    SourceSwitchSheet(
                        state = sourceSwitch,
                        onDismiss = { showSourceSheet = false },
                    )
                }
            }

            // Nastavení čtečky - sheet s režimem čtení a vším kolem čtení
            // (uživatelský požadavek, poslední ikona v rohu napravo).
            IconButton(onClick = onOpenSettings) {
                Icon(
                    TablerIcons.Settings,
                    contentDescription = stringResource(R.string.reader_settings_desc),
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        // Postup v rámci manga (počet kapitol)
        if (chapterProgress > 0f) {
            LinearProgressIndicator(
                progress = { chapterProgress },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = Accent.copy(alpha = 0.6f),
                trackColor = Color.Transparent,
            )
        }
    }
}

// ── Spodní lišta ─────────────────────────────────────────────────────────────
//
// Redesign na uzivatelsky pozadavek: drivejsi verze mela VZDY viditelny tezky
// panel se vsim najednou (jazyky, posuvnik, jas, orientace, hromadny preklad).
// Ted je dole tenka lista jen s nejcasteji pouzivanymi akcemi (skok na prvni/
// posledni stranku, preklad, dalsi kapitola, jas) a vse pokrocile (jazyky,
// orientace, hromadny preklad, slovnik) se schova za "Dalsi moznosti" (⋯) do
// bottom sheetu - nic se nemaze, jen to neni porad na ocich.

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderBottomPanel(
    sourceLanguage: String,
    targetLanguage: String,
    onSourceLanguageChange: (String) -> Unit,
    onTargetLanguageChange: (String) -> Unit,
    onShowGlossary: () -> Unit,
    onShowComments: () -> Unit = {},
    commentsSupported: Boolean = false,
    onSignInForTranslation: (() -> Unit)? = null,
    pageCount: Int,
    currentPage: Int,
    onJumpToPage: (Int) -> Unit,
    brightness: Float,
    onBrightnessChange: (Float) -> Unit,
    readerOrientation: String,
    onSetReaderOrientation: (String) -> Unit,
    translateMode: Boolean,
    isTranslating: Boolean,
    onToggleTranslate: () -> Unit,
    batchTranslating: Boolean,
    batchProgress: TranslationProgress?,
    showOriginal: Boolean,
    onToggleShowOriginal: () -> Unit,
    onTranslateAll: () -> Unit,
    onCancelBatch: () -> Unit,
    translationProgress: TranslationProgress?,
    nextChapterPreloading: Boolean = false,
    hasPrevChapter: Boolean,
    onNavigatePrev: () -> Unit,
    hasNextChapter: Boolean,
    onNavigateNext: () -> Unit,
    onNavigateHome: () -> Unit = {},
    // Presunuto sem z horni listy (uzivatelsky pozadavek) - zit ted v sheetu za
    // prekladovou ikonou spolu se zbytkem pokrocilych nastaveni.
    onSleepTimerClick: () -> Unit,
    incognitoMode: Boolean,
    onToggleIncognito: () -> Unit,
    isPageBookmarked: Boolean = false,
    onToggleBookmark: () -> Unit = {},
    onOpenBookmarks: () -> Unit = {},
    autoScrollActive: Boolean = false,
    onToggleAutoScroll: () -> Unit = {},
    onAdvancedSheetVisibilityChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showBrightness by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    LaunchedEffect(showMore) { onAdvancedSheetVisibilityChanged(showMore) }
    val dimTint = Color.White.copy(alpha = 0.25f)
    val liveTint = Color.White.copy(alpha = 0.9f)
    // Tmava namornicka karta stejne barvy jako ostatni sheety v ctecce (Color(0xFF111B35)),
    // ale skoro nepruhledna - drivejsi verze mela jen tenky cerny povlak (alpha 0.75 na
    // cistem cernem), ktery na stranky pusobil jako slaby povlak, ne jako pevna karta.
    val cardColor = Color(0xFF111B35).copy(alpha = 0.94f)
    val cardShape = RoundedCornerShape(26.dp)
    // Reader controls always have white icons, independent of the app's light/dark mode.
    val panel = if (useGlassStyle) {
        Modifier.glassPanel(
            RoundedCornerShape(18.dp),
            Brush.linearGradient(listOf(Color(0xFA292C3E), Color(0xFA191C2B))),
        )
    } else Modifier.clip(cardShape).background(cardColor)

    // Zamerne BEZ pozadi na cele plose - lišta ma "plovat" nad strankou s mezerou od
    // okraju obrazovky (zaoblena karta), ne byt nalepena na spodni hranu na celou sirku.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        AnimatedVisibility(
            visible = showBrightness,
            enter = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(panel)
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(TablerIcons.Moon, contentDescription = null, tint = Color.White.copy(alpha = 0.5f), modifier = Modifier.size(16.dp))
                    Slider(
                        value = if (brightness < 0f) 0.5f else brightness,
                        onValueChange = onBrightnessChange,
                        valueRange = 0.05f..1f,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 8.dp)
                            .semantics { contentDescription = "Jas obrazovky" },
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = if (useGlassStyle) LibraryGlass.highlight else Color(0xFF4FC3F7),
                            inactiveTrackColor = Color.White.copy(alpha = 0.2f),
                        ),
                    )
                    Icon(TablerIcons.Sun, contentDescription = null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(panel)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Predchozi kapitola - stejny vizualni styl jako "dalsi kapitola" vpravo
            // (uzivatelsky pozadavek - drivejsi ikona skakala jen na prvni stranku).
            IconButton(onClick = onNavigatePrev, enabled = hasPrevChapter) {
                Icon(
                    TablerIcons.ArrowLeft,
                    contentDescription = stringResource(R.string.reader_prev_chapter_desc),
                    tint = if (hasPrevChapter) liveTint else dimTint,
                    modifier = Modifier.size(21.dp),
                )
            }
            // Preklad: klik neprepina rovnou, ale otevre sheet s nastavenim jazyku a
            // vsim souvisejicim (uzivatelsky pozadavek) - "Dalsi moznosti" tlacitko tim
            // padem odpadlo, tohle je ted jediny vstup do stejneho obsahu.
            IconButton(onClick = { showMore = true }) {
                Icon(
                    TablerIcons.Language,
                    contentDescription = stringResource(R.string.reader_translate_settings_desc),
                    tint = when {
                        isTranslating -> Color(0xFFFFB74D)
                        translateMode -> Color(0xFF4FC3F7)
                        else          -> liveTint
                    },
                    modifier = Modifier.size(21.dp),
                )
            }
            // Domu - primy skok do Knihovny (uzivatelsky pozadavek, presne uprostred listy -
            // prostredni z 5 ikon, ne hned vedle sipky vpravo).
            IconButton(onClick = onNavigateHome) {
                Icon(
                    TablerIcons.Home,
                    contentDescription = stringResource(R.string.reader_home_desc),
                    tint = liveTint,
                    modifier = Modifier.size(21.dp),
                )
            }
            IconButton(onClick = { showBrightness = !showBrightness }) {
                Icon(
                    TablerIcons.Sun,
                    contentDescription = stringResource(R.string.reader_brightness_desc),
                    tint = if (showBrightness) Color(0xFFFFD54F) else liveTint,
                    modifier = Modifier.size(21.dp),
                )
            }
            // Dalsi kapitola - vedome posledni ikona v rade (uzivatelsky pozadavek presunout
            // ji na konec).
            IconButton(onClick = onNavigateNext, enabled = hasNextChapter) {
                Icon(
                    TablerIcons.ArrowRight,
                    contentDescription = stringResource(R.string.reader_next_chapter_desc),
                    tint = if (hasNextChapter) liveTint else dimTint,
                    modifier = Modifier.size(21.dp),
                )
            }
        }
    }

    if (showMore) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showMore = false },
            sheetState = sheetState,
            containerColor = Color(0xFF111B35),
        ) {
            ReaderAdvancedSheetContent(
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                onSourceLanguageChange = onSourceLanguageChange,
                onTargetLanguageChange = onTargetLanguageChange,
                onShowGlossary = onShowGlossary,
                onShowComments = onShowComments,
                commentsSupported = commentsSupported,
                onSignInForTranslation = onSignInForTranslation,
                pageCount = pageCount,
                currentPage = currentPage,
                onJumpToPage = onJumpToPage,
                readerOrientation = readerOrientation,
                onSetReaderOrientation = onSetReaderOrientation,
                translateMode = translateMode,
                isTranslating = isTranslating,
                onToggleTranslate = onToggleTranslate,
                batchTranslating = batchTranslating,
                batchProgress = batchProgress,
                showOriginal = showOriginal,
                onToggleShowOriginal = onToggleShowOriginal,
                onTranslateAll = onTranslateAll,
                onCancelBatch = onCancelBatch,
                translationProgress = translationProgress,
                nextChapterPreloading = nextChapterPreloading,
                onSleepTimerClick = onSleepTimerClick,
                incognitoMode = incognitoMode,
                onToggleIncognito = onToggleIncognito,
                isPageBookmarked = isPageBookmarked,
                onToggleBookmark = onToggleBookmark,
                onOpenBookmarks = { showMore = false; onOpenBookmarks() },
                autoScrollActive = autoScrollActive,
                onToggleAutoScroll = { showMore = false; onToggleAutoScroll() },
            )
        }
    }
}

/**
 * Odhlášenému uživateli proxy AI překlad neposkytne a zbyde jen základní překlad. Bez téhle zprávy by
 * slabší výsledek vypadal jako chyba aplikace.
 */
@Composable
internal fun BasicTranslationNotice(onSignIn: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(Color.White.copy(alpha = 0.07f))
            .clickable(role = Role.Button, onClick = onSignIn)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.reader_translation_basic_only),
            color = Color.White.copy(alpha = 0.8f),
            fontSize = 12.sp,
            lineHeight = 16.sp,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            stringResource(R.string.account_signin_button),
            color = Color(0xFF4FC3F7),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

// ── Pokročilé nastavení čtečky (jazyky, scrubber, orientace, hromadný překlad,
// překlad zapnuto/vypnuto, panel-po-panelu, časovač spánku, inkognito) ────────
// Dřív žilo přímo v [ReaderBottomPanel] nebo v horní liště, teď je to obsah
// bottom sheetu otevíraného kliknutím na ikonu překladu.

@Composable
private fun ReaderAdvancedSheetContent(
    sourceLanguage: String,
    targetLanguage: String,
    onSourceLanguageChange: (String) -> Unit,
    onTargetLanguageChange: (String) -> Unit,
    onShowGlossary: () -> Unit,
    onShowComments: () -> Unit = {},
    commentsSupported: Boolean = false,
    onSignInForTranslation: (() -> Unit)? = null,
    pageCount: Int,
    currentPage: Int,
    onJumpToPage: (Int) -> Unit,
    readerOrientation: String,
    onSetReaderOrientation: (String) -> Unit,
    translateMode: Boolean,
    isTranslating: Boolean,
    onToggleTranslate: () -> Unit,
    batchTranslating: Boolean,
    batchProgress: TranslationProgress?,
    showOriginal: Boolean,
    onToggleShowOriginal: () -> Unit,
    onTranslateAll: () -> Unit,
    onCancelBatch: () -> Unit,
    translationProgress: TranslationProgress?,
    nextChapterPreloading: Boolean = false,
    onSleepTimerClick: () -> Unit,
    incognitoMode: Boolean,
    onToggleIncognito: () -> Unit,
    isPageBookmarked: Boolean = false,
    onToggleBookmark: () -> Unit = {},
    onOpenBookmarks: () -> Unit = {},
    autoScrollActive: Boolean = false,
    onToggleAutoScroll: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        // Rychle prepinace presunute z horni listy (casovac spanku, inkognito) -
        // drivejsi verze je mela jako samostatne ikony nahore.
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onSleepTimerClick) {
                Icon(
                    TablerIcons.Moon,
                    contentDescription = stringResource(R.string.reader_sleep_timer_title),
                    tint = Color.White.copy(alpha = 0.7f),
                )
            }
            IconButton(onClick = onToggleIncognito) {
                Icon(
                    if (incognitoMode) TablerIcons.EyeOff else TablerIcons.Eye,
                    contentDescription = stringResource(if (incognitoMode) R.string.reader_incognito_off_desc else R.string.reader_incognito_on_desc),
                    tint = if (incognitoMode) Color(0xFFCE93D8) else Color.White.copy(alpha = 0.5f),
                )
            }
            IconButton(onClick = onToggleBookmark) {
                Icon(
                    TablerIcons.Bookmark,
                    contentDescription = stringResource(if (isPageBookmarked) R.string.reader_bookmark_remove_desc else R.string.reader_bookmark_add_desc),
                    tint = if (isPageBookmarked) Color(0xFFFACC15) else Color.White.copy(alpha = 0.55f),
                )
            }
            IconButton(onClick = onOpenBookmarks) {
                Icon(
                    TablerIcons.ListCheck,
                    contentDescription = stringResource(R.string.reader_bookmarks_list_title),
                    tint = Color.White.copy(alpha = 0.7f),
                )
            }
            IconButton(onClick = onToggleAutoScroll) {
                Icon(
                    TablerIcons.PlayerPlay,
                    contentDescription = stringResource(if (autoScrollActive) R.string.reader_autoscroll_stop_desc else R.string.reader_autoscroll_start_desc),
                    tint = if (autoScrollActive) Color(0xFF38BDF8) else Color.White.copy(alpha = 0.55f),
                )
            }
        }
        HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
        Spacer(Modifier.height(8.dp))

        // Preklad zapnuto/vypnuto pro TUTO kapitolu (nezavisle na "Prelozit vse" nize).
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                TablerIcons.Language,
                contentDescription = null,
                tint = when {
                    isTranslating -> Color(0xFFFFB74D)
                    translateMode -> Color(0xFF4FC3F7)
                    else          -> Color.White.copy(alpha = 0.7f)
                },
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(
                    when {
                        isTranslating -> R.string.reader_stop_translation_desc
                        translateMode -> R.string.reader_hide_translation_desc
                        else          -> R.string.reader_translate_chapter_action_desc
                    },
                ),
                color = Color.White,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
            )
            Switch(
                checked = translateMode,
                onCheckedChange = { onToggleTranslate() },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color(0xFF4FC3F7),
                    checkedTrackColor = Color(0xFF4FC3F7).copy(alpha = 0.4f),
                    uncheckedThumbColor = Color.White,
                    uncheckedTrackColor = Color.White.copy(alpha = 0.2f),
                ),
            )
        }

        // Výběr zdrojového a cílového jazyka překladu
        var showSourceMenu by remember { mutableStateOf(false) }
        var showTargetMenu by remember { mutableStateOf(false) }
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(stringResource(R.string.reader_translation_label), color = Color.White.copy(alpha = 0.5f), fontSize = 11.sp)
            Spacer(Modifier.width(6.dp))
            Box {
                Text(
                    text = localizedLanguageName(sourceLanguage),
                    color = Color(0xFF4FC3F7),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.White.copy(alpha = 0.1f))
                        .clickable { showSourceMenu = true }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                DropdownMenu(
                    expanded = showSourceMenu,
                    onDismissRequest = { showSourceMenu = false },
                    modifier = Modifier.background(Color(0xFF1A2340)),
                ) {
                    LanguageMap.displayNames.forEach { lang ->
                        DropdownMenuItem(
                            text = { Text(localizedLanguageName(lang), color = if (lang == sourceLanguage) Color(0xFF4FC3F7) else Color.White, fontSize = 13.sp) },
                            onClick = { onSourceLanguageChange(lang); showSourceMenu = false },
                        )
                    }
                }
            }
            Text(" → ", color = Color.White.copy(alpha = 0.5f), fontSize = 13.sp)
            Box {
                Text(
                    text = localizedLanguageName(targetLanguage),
                    color = Color(0xFF81C784),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.White.copy(alpha = 0.1f))
                        .clickable { showTargetMenu = true }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                DropdownMenu(
                    expanded = showTargetMenu,
                    onDismissRequest = { showTargetMenu = false },
                    modifier = Modifier.background(Color(0xFF1A2340)),
                ) {
                    LanguageMap.displayNames.filter { it != "Auto" }.forEach { lang ->
                        DropdownMenuItem(
                            text = { Text(localizedLanguageName(lang), color = if (lang == targetLanguage) Color(0xFF81C784) else Color.White, fontSize = 13.sp) },
                            onClick = { onTargetLanguageChange(lang); showTargetMenu = false },
                        )
                    }
                }
            }
            Spacer(Modifier.width(6.dp))
            Text(
                stringResource(R.string.reader_glossary_button),
                color = Accent,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.White.copy(alpha = 0.1f))
                    .clickable(onClick = onShowGlossary)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
            if (commentsSupported) {
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(R.string.reader_comments_button),
                    color = Accent,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.White.copy(alpha = 0.1f))
                        .clickable(onClick = onShowComments)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }

        onSignInForTranslation?.let { BasicTranslationNotice(onSignIn = it, modifier = Modifier.padding(vertical = 4.dp)) }

        // Page scrubber
        if (pageCount > 1) {
            var sliderPage by remember(currentPage) { mutableStateOf(currentPage.toFloat()) }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${(sliderPage + 1).toInt()}",
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 11.sp,
                    modifier = Modifier.width(28.dp),
                    textAlign = TextAlign.Center,
                )
                Slider(
                    value = sliderPage,
                    onValueChange = { sliderPage = it },
                    onValueChangeFinished = { onJumpToPage(sliderPage.toInt()) },
                    valueRange = 0f..(pageCount - 1).toFloat(),
                    steps = 0,
                    modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = Accent,
                        activeTrackColor = Accent,
                        inactiveTrackColor = Color.White.copy(alpha = 0.2f),
                    ),
                )
                Text(
                    text = "$pageCount",
                    color = Color.White.copy(alpha = 0.6f),
                    fontSize = 11.sp,
                    modifier = Modifier.width(28.dp),
                    textAlign = TextAlign.Center,
                )
            }
        }

        // Orientace + volume klávesy
        Row(
            modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.reader_orientation_label), color = Color.White.copy(alpha = 0.45f), fontSize = 11.sp)
            Spacer(Modifier.width(4.dp))
            listOf(
                "free" to stringResource(R.string.reader_orientation_auto),
                "portrait" to stringResource(R.string.reader_orientation_portrait),
                "landscape" to stringResource(R.string.reader_orientation_landscape),
            ).forEach { (value, label) ->
                androidx.compose.material3.TextButton(
                    onClick = { onSetReaderOrientation(value) },
                    modifier = Modifier.height(28.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = if (readerOrientation == value) Accent else Color.White.copy(alpha = 0.45f),
                    ),
                ) { Text(label, fontSize = 11.sp) }
            }
        }

        // Hromadný překlad — tlačítko + progress + přepínač originál/překlad
        if (translateMode && !batchTranslating) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.reader_translation_word), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = !showOriginal,
                        onCheckedChange = { onToggleShowOriginal() },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF4FC3F7),
                            checkedTrackColor = Color(0xFF4FC3F7).copy(alpha = 0.4f),
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = Color.White.copy(alpha = 0.2f),
                        ),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.reader_original_toggle), color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                }
            }
        }

        if (batchTranslating) {
            batchProgress?.let { progress ->
                // OCR fáze má vlastní label - jinak čítač "zamrzl" na X/Y dokud běželo
                // rozpoznávání zbývajících stránek (live test: ~10 min na 14/24).
                val labelRes = if (progress.ocrStage) R.string.reader_translate_ocr_progress
                               else R.string.reader_translate_all_progress
                Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(labelRes, progress.done, progress.total), color = Color.White, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                    IconButton(onClick = onCancelBatch) {
                        Icon(TablerIcons.X, contentDescription = stringResource(R.string.common_cancel), tint = Color(0xFFFFB74D), modifier = Modifier.size(18.dp))
                    }
                }
                LinearProgressIndicator(
                    progress = { if (progress.total > 0) progress.done.toFloat() / progress.total else 0f },
                    modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                    color = Color(0xFFFFB74D),
                    trackColor = Color.White.copy(alpha = 0.2f),
                )
            }
        } else if (!translateMode) {
            OutlinedButton(
                onClick = onTranslateAll,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFF4FC3F7).copy(alpha = 0.6f)),
            ) {
                Icon(TablerIcons.Language, contentDescription = null, tint = Color(0xFF4FC3F7), modifier = Modifier.size(16.dp).padding(end = 4.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.reader_translate_all_button), color = Color(0xFF4FC3F7), fontSize = 13.sp)
            }
        }

        // Progress překladu aktuální stránky (pokud aktivní)
        if (translationProgress != null) {
            translationProgress.let { progress ->
                val labelRes = if (progress.ocrStage) R.string.reader_translate_ocr_progress
                               else R.string.reader_translating_progress
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(labelRes, progress.done, progress.total), color = Color.White, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                    if (progress.total > 0) {
                        Text("${(progress.done * 100f / progress.total).toInt()} %", color = Color(0xFF4FC3F7), style = MaterialTheme.typography.labelMedium)
                    }
                }
                LinearProgressIndicator(
                    progress = { if (progress.total > 0) progress.done.toFloat() / progress.total else 0f },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    color = Color(0xFF4FC3F7),
                    trackColor = Color.White.copy(alpha = 0.2f),
                )
            }
        }

        // D1 - surfacing ticheho prefetchu: pristi kapitola se prave preklada na pozadi,
        // prechod na ni pak bude bez cekani. Ciste informativni, zadna interakce.
        if (nextChapterPreloading && translationProgress == null) {
            Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    TablerIcons.Language,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.5f),
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    stringResource(R.string.reader_next_chapter_preloading),
                    color = Color.White.copy(alpha = 0.5f),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

// ── Přepínač zdrojů (agregovaný ComicK režim) ─────────────────────────────

/** Stav pro tlačítko/sheet přepínače zdrojů v [ReaderTopBar] - sbalí VM kolekce
 *  i callbacky, ať signatura čtečky neroste po jednom parametru. */
data class SourceSwitchState(
    val rows: List<ReaderViewModel.SourceSwitchRow>,
    /** Full sweep zdrojů běží na pozadí (stará/chybějící cache) - "Hledám další…". */
    val scanning: Boolean,
    /** Probíhá samotné přepnutí (openPreview + skok na kapitolu). */
    val switching: Boolean,
    /** Sheet se otevřel - VM naplní řádky z cache / spustí rescan. */
    val onOpen: () -> Unit,
    val onSelect: (ReaderViewModel.SourceSwitchRow) -> Unit,
    /** Otevřený sheet drzi horni/spodni panel (jinak auto-hide zavre i sheet). */
    val onSheetVisibilityChange: (Boolean) -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourceSwitchSheet(
    state: SourceSwitchState,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF111B35),
    ) {
        Text(
            text = stringResource(R.string.reader_sources_sheet_title),
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.55f),
            contentPadding = PaddingValues(bottom = 32.dp),
        ) {
            items(state.rows, key = { "${it.sourceId}::${it.mangaUrl}" }) { row ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (row.isCurrent) Modifier.background(Accent.copy(alpha = 0.18f)) else Modifier)
                        .clickable(enabled = !row.isCurrent && !state.switching) {
                            state.onSelect(row)
                        }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = row.sourceName,
                            color = if (row.isCurrent) Color(0xFFB39DFF) else Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (!row.hasCurrentChapter) {
                                stringResource(R.string.reader_source_missing_chapter)
                            } else if (row.minChapter != null && row.maxChapter != null) {
                                stringResource(
                                    R.string.reader_source_chapters_range,
                                    trimChapterNumber(row.minChapter),
                                    trimChapterNumber(row.maxChapter),
                                    row.chapterCount,
                                )
                            } else {
                                stringResource(R.string.reader_source_chapters_count, row.chapterCount)
                            },
                            color = if (row.hasCurrentChapter) Color.White.copy(alpha = 0.55f) else Color(0xFFE57373).copy(alpha = 0.9f),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (row.isCurrent) {
                        Icon(
                            TablerIcons.Check,
                            contentDescription = null,
                            tint = Accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                HorizontalDivider(color = Color.White.copy(alpha = 0.05f))
            }
            if (state.scanning) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = Color.White.copy(alpha = 0.6f),
                        )
                        Text(
                            text = stringResource(R.string.reader_source_scanning),
                            color = Color.White.copy(alpha = 0.55f),
                            fontSize = 12.sp,
                        )
                    }
                }
            }
            if (state.rows.isEmpty() && !state.scanning) {
                item {
                    Text(
                        text = stringResource(R.string.reader_source_none),
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}

/** "12.0" -> "12", "12.5" -> "12.5" - hezčí zápis rozsahu kapitol v sheetu. */
private fun trimChapterNumber(n: Float): String =
    if (n == n.toLong().toFloat()) n.toLong().toString() else n.toString()
