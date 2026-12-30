package com.haise.jiyu.ui.reader

import com.haise.jiyu.ui.components.JiyuLoadingIndicator

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.haise.jiyu.util.findActivity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.hilt.navigation.compose.hiltViewModel
import android.content.Intent
import com.haise.jiyu.R
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    onFindSource: () -> Unit = {},
    onOpenManga: (String) -> Unit = {},
    onNavigateHome: () -> Unit = {},
    onOpenAccount: () -> Unit = {},
    viewModel: ReaderViewModel = hiltViewModel(),
) {
    val pages               by viewModel.pages.collectAsStateWithLifecycle()
    val pageReferer         by viewModel.pageReferer.collectAsStateWithLifecycle()
    val comickUnavailable   by viewModel.comickUnavailable.collectAsStateWithLifecycle()
    val loading             by viewModel.loading.collectAsStateWithLifecycle()
    val translateMode       by viewModel.translateMode.collectAsStateWithLifecycle()
    val translationProgress by viewModel.translationProgress.collectAsStateWithLifecycle()
    val nextChapterPreloading by viewModel.nextChapterPreloading.collectAsStateWithLifecycle()
    val translationDegraded by viewModel.currentPageDegraded.collectAsStateWithLifecycle()
    val translatedPages     by viewModel.translatedPages.collectAsStateWithLifecycle()
    val translatedPagesByChapter by viewModel.translatedPagesByChapter.collectAsStateWithLifecycle()
    val translateFailedPages by viewModel.translateFailedPages.collectAsStateWithLifecycle()
    val translateNoTextPages by viewModel.translateNoTextPages.collectAsStateWithLifecycle()
    val batchTranslating    by viewModel.batchTranslating.collectAsStateWithLifecycle()
    val batchProgress       by viewModel.batchProgress.collectAsStateWithLifecycle()
    val showOriginal        by viewModel.showOriginal.collectAsStateWithLifecycle()
    val reverseLayout       by viewModel.reverseLayout.collectAsStateWithLifecycle()
    // Per-manga "Webtoon" override z detailu titulu - ReaderContent musi cist tuhle
    // kombinovanou hodnotu, ne surove settings.readingMode, jinak je override mrtvy
    // (audit RD-1).
    val isWebtoonMode       by viewModel.isWebtoonMode.collectAsStateWithLifecycle()
    val currentPage         by viewModel.currentPage.collectAsStateWithLifecycle()
    val hasPrevChapter      by viewModel.hasPrevChapter.collectAsStateWithLifecycle()
    val hasNextChapter      by viewModel.hasNextChapter.collectAsStateWithLifecycle()
    val chapterTitle        by viewModel.chapterTitle.collectAsStateWithLifecycle()
    val mangaTitle           by viewModel.mangaTitle.collectAsStateWithLifecycle()
    val mangaId              by viewModel.mangaId.collectAsStateWithLifecycle()
    val currentChapterId     by viewModel.currentChapterId.collectAsStateWithLifecycle()
    val sourceLanguage      by viewModel.sourceLanguage.collectAsStateWithLifecycle()
    val targetLanguage      by viewModel.targetLanguage.collectAsStateWithLifecycle()
    val tapZonesEnabled     by viewModel.tapZonesEnabled.collectAsStateWithLifecycle()
    val readerTextScale     by viewModel.readerTextScale.collectAsStateWithLifecycle()
    val doublePageSpread    by viewModel.doublePageSpread.collectAsStateWithLifecycle()
    val translationError    by viewModel.translationError.collectAsStateWithLifecycle()
    val comickParent        by viewModel.comickParent.collectAsStateWithLifecycle()
    val sourceSwitchRows    by viewModel.sourceSwitchRows.collectAsStateWithLifecycle()
    val sourceScanning      by viewModel.sourceScanning.collectAsStateWithLifecycle()
    val sourceSwitching     by viewModel.sourceSwitching.collectAsStateWithLifecycle()
    val fallbackNotice     by viewModel.fallbackNotice.collectAsStateWithLifecycle()
    val editionTransitionNotice by viewModel.editionTransitionNotice.collectAsStateWithLifecycle()
    val unavailableGapPrompt by viewModel.unavailableGapPrompt.collectAsStateWithLifecycle()
    val webtoonEndGap       by viewModel.webtoonEndGap.collectAsStateWithLifecycle()
    val fullscreenEnabled   by viewModel.fullscreenEnabled.collectAsStateWithLifecycle()
    val readerTheme         by viewModel.readerTheme.collectAsStateWithLifecycle()
    val isOfflineChapter    by viewModel.isOfflineChapter.collectAsStateWithLifecycle()
    val chapterProgress     by viewModel.chapterProgress.collectAsStateWithLifecycle()
    val spreadPageIndices   by viewModel.spreadPageIndices.collectAsStateWithLifecycle()
    val sleepTimerRemaining  by viewModel.sleepTimerRemaining.collectAsStateWithLifecycle()
    val oledMode             by viewModel.oledMode.collectAsStateWithLifecycle()
    val pageCurlEnabled      by viewModel.pageCurlEnabled.collectAsStateWithLifecycle()
    val novelFontKey         by viewModel.novelFont.collectAsStateWithLifecycle()
    val novelAppearance      by viewModel.novelAppearance.collectAsStateWithLifecycle()
    val curlStyle            by viewModel.curlStyle.collectAsStateWithLifecycle()
    val incognitoMode        by viewModel.incognitoMode.collectAsStateWithLifecycle()
    val isNsfwContent        by viewModel.isNsfwContent.collectAsStateWithLifecycle()
    val showNsfwIncognitoPrompt by viewModel.showNsfwIncognitoPrompt.collectAsStateWithLifecycle()
    val privacyTracker       = com.haise.jiyu.ui.security.LocalPrivacySessionTracker.current
    LaunchedEffect(privacyTracker, incognitoMode) {
        privacyTracker?.setReaderIncognitoActive(incognitoMode)
    }
    LaunchedEffect(privacyTracker, isNsfwContent) {
        if (isNsfwContent) privacyTracker?.enterNsfwScope("reader_nsfw")
        else privacyTracker?.exitNsfwScope("reader_nsfw")
    }
    DisposableEffect(privacyTracker) {
        onDispose {
            privacyTracker?.setReaderIncognitoActive(false)
            privacyTracker?.exitNsfwScope("reader_nsfw")
        }
    }
    val sessionElapsed       by viewModel.sessionElapsed.collectAsStateWithLifecycle()
    val tapZoneGrid          by viewModel.tapZoneGrid.collectAsStateWithLifecycle()
    val longTapZoneGrid      by viewModel.longTapZoneGrid.collectAsStateWithLifecycle()
    val globalColorFilter    by viewModel.globalColorFilter.collectAsStateWithLifecycle()
    val mangaColorFilterOverride by viewModel.mangaColorFilterOverride.collectAsStateWithLifecycle()
    val effectiveColorFilter by viewModel.effectiveColorFilter.collectAsStateWithLifecycle()
    val composeColorFilter   = remember(effectiveColorFilter) { effectiveColorFilter.toComposeColorFilter() }
    val autoScrollActive     by viewModel.autoScrollActive.collectAsStateWithLifecycle()
    val autoScrollSpeed      by viewModel.autoScrollSpeed.collectAsStateWithLifecycle()
    val autoScrollInterval   by viewModel.autoScrollPageIntervalSec.collectAsStateWithLifecycle()
    val mangaBookmarks       by viewModel.mangaBookmarks.collectAsStateWithLifecycle()
    val isPageBookmarked     by viewModel.isCurrentPageBookmarked.collectAsStateWithLifecycle()
    var showBookmarksSheet   by rememberSaveable { mutableStateOf(false) }
    val webtoonScrollSpeed   by viewModel.webtoonScrollSpeed.collectAsStateWithLifecycle()
    val isNovelSource        by viewModel.isNovelSource.collectAsStateWithLifecycle()
    val isApiKeyConfigured = viewModel.isApiKeyConfigured
    val basicTranslationOnly by viewModel.basicTranslationOnly.collectAsStateWithLifecycle()
    val onSignInForTranslation = onOpenAccount.takeIf { basicTranslationOnly }
    val novelText            by viewModel.novelText.collectAsStateWithLifecycle()
    val novelTranslateMode   by viewModel.novelTranslateMode.collectAsStateWithLifecycle()
    val novelTranslatedText  by viewModel.novelTranslatedText.collectAsStateWithLifecycle()
    val novelTranslating     by viewModel.novelTranslating.collectAsStateWithLifecycle()
    val glossary             by viewModel.glossary.collectAsStateWithLifecycle()
    val glossarySuggestions by viewModel.glossarySuggestions.collectAsStateWithLifecycle()
    val chapterComments       by viewModel.chapterComments.collectAsStateWithLifecycle()
    val commentsLoading       by viewModel.commentsLoading.collectAsStateWithLifecycle()
    val commentsSupported     by viewModel.commentsSupported.collectAsStateWithLifecycle()
    val pageScale            by viewModel.pageScale.collectAsStateWithLifecycle()
    val jumpToPage           by viewModel.jumpToPage.collectAsStateWithLifecycle()
    val allChapters          by viewModel.allChaptersFlow.collectAsStateWithLifecycle()
    val autoNextChapter      by viewModel.autoNextChapter.collectAsStateWithLifecycle()
    val cropBorders          by viewModel.cropBorders.collectAsStateWithLifecycle()
    val webtoonScrollOffset  by viewModel.webtoonScrollOffset.collectAsStateWithLifecycle()
    val volumeKeysNav        by viewModel.volumeKeysNav.collectAsStateWithLifecycle()
    val keepScreenOn         by viewModel.keepScreenOn.collectAsStateWithLifecycle()
    val readerOrientation    by viewModel.readerOrientation.collectAsStateWithLifecycle()
    val controlsVisible      by viewModel.controlsVisible.collectAsStateWithLifecycle()
    val flippedBubbles       by viewModel.flippedBubbles.collectAsStateWithLifecycle()
    val webtoonSegments      by viewModel.webtoonSegments.collectAsStateWithLifecycle()
    val webtoonAppending     by viewModel.webtoonAppendingNext.collectAsStateWithLifecycle()
    val webtoonPrepending    by viewModel.webtoonPrependingPrev.collectAsStateWithLifecycle()
    val limitPrefetch        by viewModel.limitPrefetch.collectAsStateWithLifecycle()
    val webtoonEpoch         by viewModel.webtoonEpoch.collectAsStateWithLifecycle()
    // "Nekonecne cteni" - sdilene nastaveni webtoonu i paged rezimu (segmenty se
    // seskládaji na jeden plochy proud stranek, viz ReaderContent.useInfinitePaged).
    val infiniteScrollEnabled by viewModel.infiniteScrollEnabled.collectAsStateWithLifecycle()
    // Zbyvajici nastaveni pro sheet ctecky (ozubene kolo v horni liste).
    val readingMode          by viewModel.readingMode.collectAsStateWithLifecycle()
    val readingDirection     by viewModel.readingDirection.collectAsStateWithLifecycle()
    val mangaDirectionOverride by viewModel.mangaDirectionOverride.collectAsStateWithLifecycle()
    val skipReadChapters     by viewModel.skipReadChapters.collectAsStateWithLifecycle()
    val sfxTranslationMode   by viewModel.sfxTranslationMode.collectAsStateWithLifecycle()
    val artTextTranslationMode by viewModel.artTextTranslationMode.collectAsStateWithLifecycle()

    var showSleepTimerDialog by rememberSaveable { mutableStateOf(false) }
    var showReaderSettingsSheet by rememberSaveable { mutableStateOf(false) }

    // Otevreny sheet nastaveni ctecky drzi controls viditelne (stejny hold jako
    // prekladovy sheet ve spodni liste) - jinak by po 5s auto-hide schoval listy
    // i s otevrenym sheetem pod sebou.
    LaunchedEffect(showReaderSettingsSheet) {
        viewModel.onAdvancedSheetVisibilityChanged(showReaderSettingsSheet)
    }
    // Ručně opravovaná bublina: (index stránky, původní text, aktuální překlad). Původní text
    // je identita bubliny napříč přepočty - viz manualEditId.
    var bubbleEdit by rememberSaveable(stateSaver = BubbleEditState.Saver) { mutableStateOf<BubbleEditState?>(null) }
    val activity = LocalView.current.context.findActivity()

    // Čtečku zavírá až tenhle sběratel, ne lambda předaná do časovače. Ta totiž putovala do
    // singletonu, který ji držel po celou dobu odpočtu i poté, co uživatel ze čtečky odešel -
    // a spolu s ní i celou Activity. Takhle je Activity potřeba jen ve chvíli, kdy odpočet
    // opravdu doběhne, a to už tady nikdo neposlouchá, pokud čtečka mezitím zmizela.
    LaunchedEffect(Unit) {
        viewModel.sleepTimerFinished.collect { activity?.finish() }
    }

    // Sleep timer dialog
    if (showSleepTimerDialog) {
        AlertDialog(
            onDismissRequest = { showSleepTimerDialog = false },
            title = { Text(stringResource(R.string.reader_sleep_timer_title), color = Color.White) },
            text = {
                Column {
                    Text(stringResource(R.string.reader_sleep_timer_close_after), color = Color(0xFFB0BEC5), fontSize = 13.sp)
                    Spacer(Modifier.height(12.dp))
                    listOf(
                        15 to stringResource(R.string.reader_sleep_timer_15min),
                        30 to stringResource(R.string.reader_sleep_timer_30min),
                        45 to stringResource(R.string.reader_sleep_timer_45min),
                        60 to stringResource(R.string.reader_sleep_timer_1h),
                    ).forEach { (min, label) ->
                        TextButton(onClick = {
                            viewModel.startSleepTimer(min)
                            showSleepTimerDialog = false
                        }, modifier = Modifier.fillMaxWidth()) { Text(label, color = Color.White) }
                    }
                    // Sbíraná hodnota z ř. 82, ne syrové StateFlow.value - to se přečte jen
                    // jednou při složení a Compose se pak nedozví, že se časovač změnil,
                    // takže tlačítko "zrušit" v otevřeném dialogu nereagovalo na spuštění
                    // ani doběhnutí časovače.
                    if (sleepTimerRemaining != null) {
                        TextButton(onClick = { viewModel.cancelSleepTimer(); showSleepTimerDialog = false }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.reader_sleep_timer_cancel), color = Color(0xFFEF9A9A))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSleepTimerDialog = false }) { Text(stringResource(R.string.common_close), color = Color(0xFFB0BEC5)) } },
            containerColor = Color(0xFF1A1B35),
        )
    }

    // Fullscreen immersive (podle nastavení čtečky); mimo čtečku appka lišty
    // schovává vždy (viz MainActivity), takže po odchodu je necháváme schované
    val view = LocalView.current
    DisposableEffect(fullscreenEnabled) {
        val window = view.context.findActivity()?.window ?: return@DisposableEffect onDispose {}
        val ctrl = WindowCompat.getInsetsController(window, view)
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (fullscreenEnabled) ctrl.hide(WindowInsetsCompat.Type.systemBars())
        else ctrl.show(WindowInsetsCompat.Type.systemBars())
        onDispose { ctrl.hide(WindowInsetsCompat.Type.systemBars()) }
    }

    DisposableEffect(keepScreenOn) {
        val window = view.context.findActivity()?.window ?: return@DisposableEffect onDispose {}
        if (keepScreenOn) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    DisposableEffect(readerOrientation) {
        val act = view.context.findActivity() ?: return@DisposableEffect onDispose {}
        act.requestedOrientation = when (readerOrientation) {
            "portrait"  -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else        -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        onDispose { act.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
    }

    LaunchedEffect(translationError) {
        if (translationError != null) {
            delay(4_000L)
            viewModel.clearTranslationError()
        }
    }

    LaunchedEffect(fallbackNotice) {
        if (fallbackNotice != null) {
            delay(4_000L)
            viewModel.clearFallbackNotice()
        }
    }

    LaunchedEffect(editionTransitionNotice) {
        if (editionTransitionNotice != null) {
            delay(4_500L)
            viewModel.clearEditionTransitionNotice()
        }
    }

    val bgColor = if (oledMode) Color.Black else when (readerTheme) {
        "sepia" -> Color(0xFF1A0E05)
        "paper" -> Color(0xFF1A1510)
        else    -> Color.Black
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val shareChooserTitle = stringResource(R.string.reader_share_page_chooser)
    val incognitoBadgeText = stringResource(R.string.reader_incognito_badge)

    Box(
        modifier = Modifier.fillMaxSize().background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        when {
            loading      -> JiyuLoadingIndicator()
            isNovelSource -> NovelContent(
                // JIYU-123: nezavisly font noveloveho cteni - SYSTEM null = dedicnost
                // theme (chovani pred zmenou); vlastni volba se aplikuje jen na text
                // tela, chrome (titulky, tlacitka) zustava v UI fontu.
                fontFamily = remember(novelFontKey) {
                    com.haise.jiyu.ui.theme.fontFamilyForKey(context, novelFontKey)
                },
                appearance = novelAppearance,
                onAppearanceChange = { viewModel.setNovelAppearance(it) },
                text = novelText,
                chapterTitle = chapterTitle,
                hasPrev = hasPrevChapter,
                hasNext = hasNextChapter,
                onPrev = { viewModel.navigatePrev() },
                onNext = { viewModel.navigateNext() },
                translateMode = novelTranslateMode,
                translatedText = novelTranslatedText,
                translating = novelTranslating,
                onToggleTranslate = { viewModel.toggleNovelTranslate() },
                onRetranslate = { viewModel.retranslateNovelChapter() },
                onSignInForTranslation = onSignInForTranslation,
                onEditParagraph = { index, newText -> viewModel.saveNovelParagraphEdit(index, newText) },
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                onSourceLanguageChange = { viewModel.setSourceLanguage(it) },
                onTargetLanguageChange = { viewModel.setTargetLanguage(it) },
                glossary = glossary,
                onAddGlossaryEntry = { source, target, protectExact -> viewModel.addGlossaryEntry(source, target, protectExact) },
                onToggleGlossaryProtectExact = { viewModel.toggleGlossaryProtectExact(it) },
                onRemoveGlossaryEntry = { viewModel.removeGlossaryEntry(it) },
                glossarySuggestions = glossarySuggestions,
                onDismissGlossarySuggestion = { viewModel.dismissGlossarySuggestion(it) },
                pageCurlEnabled = pageCurlEnabled,
                curlStyle = curlStyle,
                autoNextChapter = autoNextChapter,
                // Audit RD-6: obnoveni a persist postupu i u novel (drive se nikdy
                // nezapisoval lastPageRead/lastScrollOffset/read/historie).
                initialIndex = currentPage,
                initialScrollOffset = webtoonScrollOffset,
                onProgressChanged = { idx, off, total -> viewModel.onNovelProgressChanged(idx, off, total) },
            )
            comickUnavailable -> {
                // Uzivatel nemusi wall potvrzovat rucne - nevyresolvovana ComicK kapitola
                // se automaticky prehodi do vyberu zdroje (resolver sam otevre nejlepsi
                // kandidata; s resolvedMangaId na titulu jen overi zapamatovany zdroj).
                // Auto-pokus bezi jednou: navrat ze sweepu bez resolvovani (back) ukaze
                // wall s tlacitkem misto zacykleni navigace.
                var autoResolveAttempted by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    if (!autoResolveAttempted) {
                        autoResolveAttempted = true
                        onFindSource()
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        stringResource(R.string.detail_comick_read_unavailable),
                        color = Color.White,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    Button(onClick = onFindSource, modifier = Modifier.padding(top = 16.dp)) {
                        Text(stringResource(R.string.reader_comick_find_source))
                    }
                }
            }
            pages.isEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.reader_chapter_load_failed), color = Color.White)
                val previewOnly by viewModel.chapterPreviewOnly.collectAsStateWithLifecycle()
                if (previewOnly) {
                    Text(
                        stringResource(R.string.reader_chapter_preview_only),
                        color = Color.White.copy(alpha = 0.7f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        modifier = Modifier.padding(start = 32.dp, end = 32.dp, top = 8.dp),
                    )
                }
                // Akce podle typu chyby (Vyřešit ověření Cloudflare, nová adresa zdroje...).
                val chapterAction by viewModel.chapterErrorAction.collectAsStateWithLifecycle()
                val action = chapterAction
                if (action != null && action !is com.haise.jiyu.util.ErrorAction.OpenSourceWeb) {
                    Button(onClick = { viewModel.performChapterErrorAction() }, modifier = Modifier.padding(top = 16.dp)) {
                        Text(
                            when (action) {
                                is com.haise.jiyu.util.ErrorAction.SolveCloudflare ->
                                    stringResource(R.string.error_action_solve_cloudflare)
                                is com.haise.jiyu.util.ErrorAction.UseNewDomain ->
                                    stringResource(R.string.error_action_use_new_domain, action.host)
                                else -> ""
                            },
                        )
                    }
                }
            }
            else -> ReaderContent(
                pages = pages,
                // Seed = ziva pozice (currentPage), ne ulozene initialPage: pri prepnuti
                // reader modu (paged<->webtoon) se nova ctecka zkomponuje a ma chytit
                // aktualni stranku, ne stranku pri otevreni kapitoly (audit RD-3).
                // Pri prvnim otevreni kapitoly se hodnoty rovnaji (loadChapter je
                // nastavuje stejne), takze se tim nic nemeni.
                initialPage = currentPage,
                currentPage = currentPage,
                translateMode = translateMode,
                translationProgress = translationProgress,
                nextChapterPreloading = nextChapterPreloading,
                translatedPages = translatedPages,
                translatedPagesByChapter = translatedPagesByChapter,
                batchTranslating = batchTranslating,
                batchProgress = batchProgress,
                showOriginal = showOriginal,
                reverseLayout = reverseLayout,
                webtoonMode = isWebtoonMode,
                chapterTitle = chapterTitle,
                mangaTitle = mangaTitle,
                onOpenManga = { mangaId?.let(onOpenManga) },
                onNavigateHome = onNavigateHome,
                hasPrevChapter = hasPrevChapter,
                hasNextChapter = hasNextChapter,
                controlsVisible = controlsVisible,
                onToggleControlsVisible = { viewModel.toggleControlsVisible() },
                onToggleTranslate = { viewModel.toggleTranslate() },
                onTranslateAll = { viewModel.translateAllPages() },
                onCancelBatch = { viewModel.cancelBatchTranslation() },
                onToggleShowOriginal = { viewModel.toggleShowOriginal() },
                onPageChanged = { viewModel.onPageChanged(it) },
                onNavigatePrev = { viewModel.navigatePrev() },
                onNavigateNext = { viewModel.navigateNext() },
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                onSourceLanguageChange = { viewModel.setSourceLanguage(it) },
                onTargetLanguageChange = { viewModel.setTargetLanguage(it) },
                tapZonesEnabled = tapZonesEnabled,
                tapZoneGrid = tapZoneGrid,
                textScale = readerTextScale,
                doublePageSpread = doublePageSpread,
                readerTheme = readerTheme,
                isOfflineChapter = isOfflineChapter,
                chapterProgress = chapterProgress,
                spreadPageIndices = spreadPageIndices,
                onSharePage = { pageUrl ->
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, pageUrl)
                    }
                    context.startActivity(Intent.createChooser(intent, shareChooserTitle))
                },
                onSleepTimerClick = { showSleepTimerDialog = true },
                oledMode = oledMode,
                incognitoMode = incognitoMode,
                onToggleIncognito = { viewModel.toggleIncognito() },
                onAdvancedSheetVisibilityChanged = { viewModel.onAdvancedSheetVisibilityChanged(it) },
                onEdgeScrubActive = { viewModel.onEdgeScrubActive(it) },
                sessionElapsed = sessionElapsed,
                webtoonScrollSpeed = webtoonScrollSpeed,
                pageScale = pageScale,
                jumpToPage = jumpToPage,
                onJumpToPage = { viewModel.jumpToPage(it) },
                onJumpConsumed = { viewModel.clearJump() },
                allChapters = allChapters,
                currentChapterId = currentChapterId,
                onJumpToChapter = { viewModel.jumpToChapter(it) },
                onResetChapter = { currentChapterId?.let { viewModel.jumpToChapter(it) } },
                // Prepinac zdroju - jen u agregovaneho ComicK titulu (rodic
                // nalezeny); jinak null a tlacitko se neukaze.
                sourceSwitch = comickParent?.let {
                    SourceSwitchState(
                        rows = sourceSwitchRows,
                        scanning = sourceScanning,
                        switching = sourceSwitching,
                        onOpen = { viewModel.openSourceSwitcher() },
                        onSelect = { row -> viewModel.switchSource(row) },
                        onSheetVisibilityChange = { viewModel.onSourceSheetVisibilityChanged(it) },
                    )
                },
                webtoonSegments = webtoonSegments,
                onNeedMoreWebtoonSegments = { viewModel.appendNextWebtoonSegment() },
                // Zpetne nekonecne cteni - dolnatahnout PREDCHOZI kapitolu na zacatek
                // proudu (symetrie k appendu na konec).
                onNeedPrevWebtoonSegments = { viewModel.prependPreviousWebtoonSegment() },
                webtoonEpoch = webtoonEpoch,
                // Paged nekonecne cteni - plochy index hlaseny cteckou, mapovani
                // na (chapterId, lokalni) + dolnatizeni segmentu resi ViewModel.
                infiniteScrollEnabled = infiniteScrollEnabled,
                onPagedFlatPageChanged = { viewModel.onPagedFlatPageChanged(it) },
                onWebtoonVisibleChapterChanged = { id, localIndex, localOffset ->
                    viewModel.onWebtoonVisibleChapterChanged(id, localIndex, localOffset)
                },
                webtoonAppendingNextChapter = webtoonAppending,
                webtoonPrependingPrevChapter = webtoonPrepending,
                autoNextChapter = autoNextChapter,
                onAutoNextChapter = { viewModel.navigateNext() },
                cropBorders = cropBorders,
                webtoonScrollOffset = webtoonScrollOffset,
                volumeKeysNav = volumeKeysNav,
                readerOrientation = readerOrientation,
                onSetReaderOrientation = { viewModel.setReaderOrientation(it) },
                glossary = glossary,
                onAddGlossaryEntry = { source, target, protectExact -> viewModel.addGlossaryEntry(source, target, protectExact) },
                onToggleGlossaryProtectExact = { viewModel.toggleGlossaryProtectExact(it) },
                onRemoveGlossaryEntry = { viewModel.removeGlossaryEntry(it) },
                glossarySuggestions = glossarySuggestions,
                onDismissGlossarySuggestion = { viewModel.dismissGlossarySuggestion(it) },
                chapterComments = chapterComments,
                commentsLoading = commentsLoading,
                commentsSupported = commentsSupported,
                onShowComments = { viewModel.loadChapterComments() },
                flippedBubbles = flippedBubbles,
                onToggleBubbleFlip = { chId, pageIndex, bubbleIndex -> viewModel.toggleBubbleFlip(chId, pageIndex, bubbleIndex) },
                onEditBubble = { chId, pageIndex, originalText, currentText, offsetXDp, offsetYDp, centerX, centerY ->
                    bubbleEdit = BubbleEditState(chId, pageIndex, originalText, currentText, offsetXDp, offsetYDp, centerX, centerY)
                },
                translateFailedPages = translateFailedPages,
                translateNoTextPages = translateNoTextPages,
                onRetranslatePage = { chId, pageIndex -> viewModel.retranslatePage(chId, pageIndex) },
                onImageReadyRetryFailed = { chId, pageIndex -> viewModel.autoRetranslateOnImageReady(chId, pageIndex) },
                onPagePermanentlyFailed = { chId, pageIndex -> viewModel.onPagePermanentlyFailed(chId, pageIndex) },
                onDeviceWarningText = if (!isApiKeyConfigured && translateMode) stringResource(R.string.reader_on_device_warning) else null,
                pageCurlEnabled = pageCurlEnabled,
                curlStyle = curlStyle,
                referer = pageReferer,
                onOpenSettings = { showReaderSettingsSheet = true },
                longTapZoneGrid = longTapZoneGrid,
                colorFilter = composeColorFilter,
                isPageBookmarked = isPageBookmarked,
                onToggleBookmark = { viewModel.toggleCurrentPageBookmark() },
                onOpenBookmarks = { showBookmarksSheet = true },
                autoScrollActive = autoScrollActive,
                autoScrollSpeed = autoScrollSpeed,
                autoScrollPageIntervalSec = autoScrollInterval,
                onToggleAutoScroll = { viewModel.toggleAutoScroll() },
                onPageDimensions = { w, h -> viewModel.reportPageDimensions(w, h) },
                onSignInForTranslation = onSignInForTranslation,
                webtoonEndGap = webtoonEndGap,
                onSkipWebtoonEndGap = { viewModel.confirmSkipWebtoonEndGap() },
                onStayAtWebtoonEndGap = { viewModel.acknowledgeStayAtWebtoonEndGap() },
                limitPrefetch = limitPrefetch,
            )
        }

        // Sheet nastaveni ctecky - zije tady (ne v ReaderContent), protoze potrebuje
        // ViewModel kolekce i settery najednou a sheet musi prezit i schovane listy
        // (je mimo AnimatedVisibility controls, stejne jako sleep timer dialog).
        if (showReaderSettingsSheet) {
            ReaderSettingsSheet(
                mangaDirectionOverride = mangaDirectionOverride,
                onMangaDirectionChange = { viewModel.setMangaReaderDirection(it) },
                readingMode = readingMode,
                onReadingModeChange = { viewModel.setReadingMode(it) },
                readingDirection = readingDirection,
                onReadingDirectionChange = { viewModel.setReadingDirection(it) },
                pageScale = pageScale,
                onPageScaleChange = { viewModel.setPageScale(it) },
                doublePageSpread = doublePageSpread,
                onDoublePageSpreadChange = { viewModel.setDoublePageSpread(it) },
                cropBorders = cropBorders,
                onCropBordersChange = { viewModel.setCropBorders(it) },
                oledMode = oledMode,
                onOledModeChange = { viewModel.setOledMode(it) },
                fullscreenEnabled = fullscreenEnabled,
                onFullscreenChange = { viewModel.setFullscreenEnabled(it) },
                webtoonScrollSpeed = webtoonScrollSpeed,
                onWebtoonScrollSpeedChange = { viewModel.setWebtoonScrollSpeed(it) },
                tapZonesEnabled = tapZonesEnabled,
                onTapZonesChange = { viewModel.setTapZonesEnabled(it) },
                volumeKeysNav = volumeKeysNav,
                onVolumeKeysNavChange = { viewModel.setVolumeKeysNav(it) },
                keepScreenOn = keepScreenOn,
                onKeepScreenOnChange = { viewModel.setKeepScreenOn(it) },
                skipReadChapters = skipReadChapters,
                onSkipReadChaptersChange = { viewModel.setSkipReadChapters(it) },
                autoNextChapter = autoNextChapter,
                onAutoNextChapterChange = { viewModel.setAutoNextChapter(it) },
                infiniteScrollEnabled = infiniteScrollEnabled,
                onInfiniteScrollChange = { viewModel.setInfiniteScrollEnabled(it) },
                pageCurlEnabled = pageCurlEnabled,
                onPageCurlChange = { viewModel.setPageCurlEnabled(it) },
                curlStyle = curlStyle,
                onCurlStyleChange = { viewModel.setCurlStyle(it) },
                readerTheme = readerTheme,
                onReaderThemeChange = { viewModel.setReaderTheme(it) },
                textScale = readerTextScale,
                onTextScaleChange = { viewModel.setReaderTextScale(it) },
                sfxMode = sfxTranslationMode,
                onSfxModeChange = { viewModel.setSfxTranslationMode(it) },
                artTextMode = artTextTranslationMode,
                onArtTextModeChange = { viewModel.setArtTextTranslationMode(it) },
                colorFilter = mangaColorFilterOverride ?: globalColorFilter,
                isColorFilterPerManga = mangaColorFilterOverride != null,
                onColorFilterScopeChange = { perManga ->
                    viewModel.setMangaColorFilterOverride(if (perManga) globalColorFilter else null)
                },
                onColorFilterChange = { updated ->
                    if (mangaColorFilterOverride != null) viewModel.setMangaColorFilterOverride(updated)
                    else viewModel.setGlobalColorFilter(updated)
                },
                onResetColorFilterOverride = { viewModel.setMangaColorFilterOverride(null) },
                autoScrollSpeed = autoScrollSpeed,
                onAutoScrollSpeedChange = { viewModel.setAutoScrollSpeed(it) },
                autoScrollPageIntervalSec = autoScrollInterval,
                onAutoScrollPageIntervalChange = { viewModel.setAutoScrollPageIntervalSec(it) },
                onDismiss = { showReaderSettingsSheet = false },
            )
        }

        bubbleEdit?.let { edit ->
            BubbleEditDialog(
                originalText = edit.originalText,
                currentText = edit.currentText,
                initialOffsetXDp = edit.offsetXDp,
                initialOffsetYDp = edit.offsetYDp,
                onDismiss = { bubbleEdit = null },
                onSave = { newText, offsetXDp, offsetYDp ->
                    viewModel.saveBubbleEdit(edit.chapterId, edit.pageIndex, edit.originalText, newText, offsetXDp, offsetYDp, edit.centerX, edit.centerY)
                    bubbleEdit = null
                },
                onRetranslatePage = {
                    viewModel.retranslatePage(edit.chapterId, edit.pageIndex)
                    bubbleEdit = null
                },
            )
        }

        // Floating ONNX model download banner when first translation downloads pinned models
        val onnxDownloadState by com.haise.jiyu.translate.OnnxModelManager.downloadState.collectAsStateWithLifecycle()
        val activeOnnxDownload = onnxDownloadState as? com.haise.jiyu.translate.OnnxDownloadState.Downloading
        if (activeOnnxDownload != null) {
            val fraction = (activeOnnxDownload.downloadedBytes.toFloat() / activeOnnxDownload.totalBytes.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
            val pct = (fraction * 100f).toInt()
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(top = 12.dp, start = 16.dp, end = 16.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xEE111B35))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = stringResource(R.string.onnx_download_banner, activeOnnxDownload.fileIndex, activeOnnxDownload.totalFiles, pct),
                    color = Color.White,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(6.dp))
                androidx.compose.material3.LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Floating auto-scroll control pill while active
        if (autoScrollActive) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(bottom = 16.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xEE111B35))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { viewModel.setAutoScrollSpeed((autoScrollSpeed - 0.25f).coerceAtLeast(0.25f)) }) {
                    Text("-", color = Color.White, fontWeight = FontWeight.Bold)
                }
                Text(
                    text = String.format("%.2fx", autoScrollSpeed),
                    color = Color.White,
                    fontSize = 12.sp,
                )
                TextButton(onClick = { viewModel.setAutoScrollSpeed((autoScrollSpeed + 0.25f).coerceAtMost(3.0f)) }) {
                    Text("+", color = Color.White, fontWeight = FontWeight.Bold)
                }
                TextButton(onClick = { viewModel.stopAutoScroll() }) {
                    Text(stringResource(R.string.common_cancel), color = Color(0xFF38BDF8), fontSize = 12.sp)
                }
            }
        }

        if (showBookmarksSheet) {
            androidx.compose.material3.ModalBottomSheet(
                onDismissRequest = { showBookmarksSheet = false },
                containerColor = Color(0xFF111B35),
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                    Text(
                        text = stringResource(R.string.reader_bookmarks_list_title),
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                    if (mangaBookmarks.isEmpty()) {
                        Text(
                            text = stringResource(R.string.reader_bookmarks_empty),
                            color = Color.White.copy(alpha = 0.6f),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    } else {
                        androidx.compose.foundation.lazy.LazyColumn(
                            modifier = Modifier.fillMaxWidth().height(320.dp),
                        ) {
                            items(mangaBookmarks.size, key = { mangaBookmarks[it].id }) { idx ->
                                val bm = mangaBookmarks[idx]
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            showBookmarksSheet = false
                                            viewModel.jumpToBookmark(bm)
                                        }
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    coil.compose.AsyncImage(
                                        model = bm.pageUrl,
                                        contentDescription = null,
                                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                        modifier = Modifier.size(48.dp, 64.dp).clip(RoundedCornerShape(6.dp)),
                                    )
                                    Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                        Text(bm.chapterName, color = Color.White, fontSize = 13.sp, maxLines = 1)
                                        Text(
                                            stringResource(R.string.reader_bookmark_page_label, bm.pageIndex + 1),
                                            color = Color.White.copy(alpha = 0.65f),
                                            fontSize = 11.sp,
                                        )
                                    }
                                    TextButton(onClick = { viewModel.deleteBookmark(bm.id) }) {
                                        Text(stringResource(R.string.common_delete), color = Color(0xFFF87171), fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Incognito badge
        if (incognitoMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF6D28D9).copy(alpha = 0.85f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    incognitoBadgeText,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        if (showNsfwIncognitoPrompt) {
            AlertDialog(
                onDismissRequest = { viewModel.confirmNsfwIncognito(false) },
                title = { Text(stringResource(R.string.reader_nsfw_incognito_title)) },
                text = { Text(stringResource(R.string.reader_nsfw_incognito_message)) },
                confirmButton = {
                    TextButton(onClick = { viewModel.confirmNsfwIncognito(true) }) {
                        Text(stringResource(R.string.reader_nsfw_incognito_enable))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.confirmNsfwIncognito(false) }) {
                        Text(stringResource(R.string.reader_nsfw_incognito_continue))
                    }
                },
            )
        }

        // Sleep timer badge
        sleepTimerRemaining?.let { rem ->
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF4A1580).copy(alpha = 0.85f))
                    .clickable { showSleepTimerDialog = true }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text(
                    "💤 ${rem / 60}:${(rem % 60).toString().padStart(2, '0')}",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        AnimatedVisibility(
            visible = translationError != null,
            enter = fadeIn() + slideInVertically(),
            exit = fadeOut() + slideOutVertically(),
            modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFFB71C1C).copy(alpha = 0.92f))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(translationError.orEmpty(), color = Color.White, fontSize = 13.sp)
            }
        }

        unavailableGapPrompt?.let { gap ->
            val title = if (gap.isRange) {
                stringResource(R.string.reader_gap_missing_range, gap.missingFrom, gap.missingTo)
            } else {
                stringResource(R.string.reader_gap_missing_single, gap.missingFrom)
            }
            val body = when {
                gap.unavailableOffline && !gap.offlineEditionLabel.isNullOrBlank() ->
                    stringResource(R.string.reader_gap_offline_edition, gap.offlineEditionLabel)
                gap.isRange -> stringResource(R.string.reader_gap_unavailable_range_desc)
                else -> stringResource(R.string.reader_gap_unavailable_desc)
            }
            AlertDialog(
                onDismissRequest = { viewModel.dismissGapPrompt() },
                title = { Text(title, color = Color.White, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column {
                        Text(body, color = Color(0xFFB0BEC5), fontSize = 13.sp)
                        if (!gap.skipEditionLabel.isNullOrBlank() && !gap.skipTargetName.isNullOrBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.reader_gap_skip_other_edition_hint, gap.skipEditionLabel),
                                color = Color(0xFFB39DDB),
                                fontSize = 12.sp,
                            )
                        }
                    }
                },
                confirmButton = {
                    if (gap.skipTargetChapterId != null && !gap.skipTargetName.isNullOrBlank()) {
                        Button(onClick = { viewModel.confirmSkipGapPrompt() }) {
                            Text(stringResource(R.string.reader_gap_skip_to, gap.skipTargetName))
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismissGapPrompt() }) {
                        Text(stringResource(R.string.reader_gap_stay), color = Color(0xFFB0BEC5))
                    }
                },
                containerColor = Color(0xFF1A1B35),
            )
        }

        AnimatedVisibility(
            visible = fallbackNotice != null,
            enter = fadeIn() + slideInVertically(),
            exit = fadeOut() + slideOutVertically(),
            modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF37474F).copy(alpha = 0.92f))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(fallbackNotice.orEmpty(), color = Color.White, fontSize = 13.sp)
            }
        }

        // Indikace přechodu do jiného vydání kanonické grupy (JIYU-30) v pageru / infinite paged.
        AnimatedVisibility(
            visible = editionTransitionNotice != null,
            enter = fadeIn() + slideInVertically(),
            exit = fadeOut() + slideOutVertically(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = if (fallbackNotice != null) 54.dp else 8.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF4A1580).copy(alpha = 0.94f))
                    .clickable { viewModel.clearEditionTransitionNotice() }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(editionTransitionNotice.orEmpty(), color = Color.White, fontSize = 13.sp)
            }
        }

        // Stránka přeložená degradovaným záložním modelem proxy (vyčerpaná kvóta
        // primárního - viz TranslatedBlock.degraded). NENÍ to error banner - jen
        // decentní indikátor, že kvalita je dočasně omezená. Drží, dokud je
        // aktuální stránka degradovaná (flag přežívá i v cache).
        AnimatedVisibility(
            visible = translateMode && !showOriginal && translationDegraded,
            enter = fadeIn() + slideInVertically(),
            exit = fadeOut() + slideOutVertically(),
            modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 48.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF6D4C00).copy(alpha = 0.92f))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    stringResource(R.string.reader_translation_degraded),
                    color = Color.White,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

/**
 * Rucni oprava prekladu jedne bubliny.
 *
 * Puvodni text je vidiet jen pro orientaci a neda se menit - je to identita bubliny napric
 * prepocty (viz manualEditId), takze zmena by opravu odpojila od bubliny, ke ktere patri.
 *
 * Prazdne pole opravu ZRUSI a vrati strojovy preklad - proto tu neni tlacitko "smazat" navic.
 */
/** Stav otevřeného [BubbleEditDialog] - viz [BubbleOverlayLayer.onEditBubble]. */
private data class BubbleEditState(
    // chapterId je nutne - v nekonecnem webtoon scrollu muze long-press na bublinu
    // patrit odscrollanemu segmentu JINE kapitoly, nez je aktualni; bez nej by se
    // oprava zapsala pod currentChapterId (audit RD-4).
    val chapterId: String,
    val pageIndex: Int,
    val originalText: String,
    val currentText: String,
    val offsetXDp: Float,
    val offsetYDp: Float,
    // Relativni stred bubliny - geometricka identita pro rozliseni duplicitnich
    // replik se stejnym textem (JIYU-06).
    val centerX: Float,
    val centerY: Float,
) {
    companion object {
        val Saver: Saver<BubbleEditState?, Any> = listSaver(
            save = { state -> if (state == null) emptyList() else listOf(state.chapterId, state.pageIndex, state.originalText, state.currentText, state.offsetXDp, state.offsetYDp, state.centerX, state.centerY) },
            restore = { list ->
                // Defensivne na velikost - stav ulozeny starsi verzi bez centerX/Y by
                // jinak po upgrade spadl na indexu mimo rozsah; zahodit dialog je levnejsi.
                if (list.size < 8) null
                else BubbleEditState(list[0] as String, list[1] as Int, list[2] as String, list[3] as String, list[4] as Float, list[5] as Float, list[6] as Float, list[7] as Float)
            },
        )
    }
}

@Composable
private fun BubbleEditDialog(
    originalText: String,
    currentText: String,
    initialOffsetXDp: Float = 0f,
    initialOffsetYDp: Float = 0f,
    onDismiss: () -> Unit,
    onSave: (text: String, offsetXDp: Float, offsetYDp: Float) -> Unit,
    onRetranslatePage: () -> Unit = {},
) {
    var text by remember(originalText) { mutableStateOf(currentText) }
    var offsetX by remember(originalText) { mutableFloatStateOf(initialOffsetXDp) }
    var offsetY by remember(originalText) { mutableFloatStateOf(initialOffsetYDp) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reader_edit_bubble_title)) },
        text = {
            Column {
                Text(
                    text = originalText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.reader_edit_bubble_label)) },
                    supportingText = { Text(stringResource(R.string.reader_edit_bubble_hint)) },
                )
                // Rucni oprava vys resi JEDNU bublinu - tohle je pro pripad, kdy je spatne
                // vic bublin naraz (zacykleny/spatnojazycny model vystup, viz
                // TranslationMerge) a rucni oprava kazde zvlast by byla otravna. Stejny
                // long-press gesto, ktere uz otevrelo tenhle dialog (viz ReaderScreen.kt) -
                // zadny novy gesto navic.
                TextButton(onClick = onRetranslatePage, modifier = Modifier.padding(top = 4.dp)) {
                    Text(stringResource(R.string.reader_retranslate_page))
                }

                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.reader_bubble_position_label), style = MaterialTheme.typography.labelMedium)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 6.dp)) {
                    BubblePositionPad(
                        offsetXDp = offsetX,
                        offsetYDp = offsetY,
                        onOffsetChange = { newX, newY -> offsetX = newX; offsetY = newY },
                    )
                    TextButton(onClick = { offsetX = 0f; offsetY = 0f }) {
                        Text(stringResource(R.string.reader_bubble_position_reset))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text, offsetX, offsetY) }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/**
 * Malý čtvercový "touchpad" pro ruční doladění pozice bubliny (viz
 * [com.haise.jiyu.translate.TranslatedBlock.offsetXDp]/`offsetYDp`) - tečka uprostřed = beze
 * změny, tažením se posune a hodnota se čte přímo jako Dp posun (1:1 s tažením, ořízlé na
 * [PAD_RADIUS_DP] na obě strany). Schválně UVNITŘ modálního dialogu, ne přímo tažením po
 * stránce - `AlertDialog` blokuje interakci s podkladem pod sebou, takže tažení "za bublinou"
 * na skutečné stránce by muselo řešit souběh s pinch-zoom/tap gesty
 * WebtoonReaderu/MangaReaderu (viz plán, položka 11 - přesně tenhle střet plán sám čeká).
 * Tenhle návrh se mu úplně vyhne za cenu, že chybí živý náhled bubliny při tažení - jen
 * relativní posun tečky v padu.
 */
@Composable
private fun BubblePositionPad(
    offsetXDp: Float,
    offsetYDp: Float,
    onOffsetChange: (offsetXDp: Float, offsetYDp: Float) -> Unit,
) {
    val density = LocalDensity.current
    val currentOffsetX = rememberUpdatedState(offsetXDp)
    val currentOffsetY = rememberUpdatedState(offsetYDp)
    Box(
        modifier = Modifier
            .size(PAD_SIZE_DP)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    val dxDp = with(density) { dragAmount.x.toDp().value }
                    val dyDp = with(density) { dragAmount.y.toDp().value }
                    val newX = (currentOffsetX.value + dxDp).coerceIn(-PAD_RADIUS_DP, PAD_RADIUS_DP)
                    val newY = (currentOffsetY.value + dyDp).coerceIn(-PAD_RADIUS_DP, PAD_RADIUS_DP)
                    onOffsetChange(newX, newY)
                }
            },
    ) {
        Box(
            modifier = Modifier
                .size(16.dp)
                .align(Alignment.Center)
                .offset(x = offsetXDp.dp, y = offsetYDp.dp)
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

private val PAD_SIZE_DP = 96.dp
private const val PAD_RADIUS_DP = 48f
