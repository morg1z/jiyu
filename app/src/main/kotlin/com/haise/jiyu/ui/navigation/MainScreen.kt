package com.haise.jiyu.ui.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.haise.jiyu.ui.theme.LocalDockClearance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.currentBackStackEntryAsState
import com.haise.jiyu.R
import com.haise.jiyu.settings.AppMode
import com.haise.jiyu.ui.components.FeatureTipSheet
import com.haise.jiyu.ui.theme.JiyuMotion
import com.haise.jiyu.ui.theme.TextPrimary
import com.haise.jiyu.ui.theme.NightBlue
import com.haise.jiyu.ui.theme.DeepSpace
import com.haise.jiyu.ui.theme.TextSecondary
import com.haise.jiyu.ui.theme.Violet
import compose.icons.TablerIcons
import compose.icons.tablericons.Book
import compose.icons.tablericons.Bookmark
import compose.icons.tablericons.Check
import compose.icons.tablericons.Flame
import compose.icons.tablericons.Search
import compose.icons.tablericons.Settings
import compose.icons.tablericons.Stack
import compose.icons.tablericons.World

/** Kolik ms po opusteni zalozky jeste appka pri navratu obnovi rozkliknuty stav. */
private const val GRACE_PERIOD_MS = 4_000L

/** Radky ve sheetu pro prepinani rezimu Prochazet (dlouhy stisk na zalozce). */
private data class BrowseModeRow(val mode: String, val labelRes: Int, val icon: ImageVector)

@Composable
fun MainScreen(
    navController: androidx.navigation.NavHostController,
    startDestination: String = Routes.LIBRARY,
    viewModel: MainViewModel = hiltViewModel(),
) {
    val newChaptersCount by viewModel.newChaptersCount.collectAsStateWithLifecycle()
    val appMode by viewModel.appMode.collectAsStateWithLifecycle()
    val tabs = mainTabs(appMode)
    val navBackStack by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStack?.destination?.route
    val currentTab = tabs.firstOrNull { it.route == currentRoute }?.route

    // The graph is flat: a detail screen keeps the tab it came from. Also
    // follow system Back and links to tab roots, not just taps on the dock.
    var activeTabRoute by rememberSaveable { mutableStateOf(Routes.LIBRARY) }
    LaunchedEffect(currentTab) { if (currentTab != null) activeTabRoute = currentTab }
    // Kdy jsme naposledy z ktere zalozky odesli - viz GRACE_PERIOD_MS nize.
    val tabLeftAt = remember { mutableMapOf<String, Long>() }

    val browseRoute = Routes.browseRoute(appMode)
    LaunchedEffect(appMode, currentRoute) {
        if (activeTabRoute in Routes.BROWSE_ROUTES && activeTabRoute != browseRoute) {
            activeTabRoute = browseRoute
        }
        val cur = currentRoute
        if (cur != null && cur in Routes.BROWSE_ROUTES && cur != browseRoute) {
            activeTabRoute = browseRoute
            navController.navigate(browseRoute) {
                popUpTo(cur) { inclusive = true }
                launchSingleTop = true
            }
        }
    }
    var showModeSheet by remember { mutableStateOf(false) }
    var showBrowseTip by remember { mutableStateOf(false) }

    // Jednorazovy tip pri prvnim vstupu na zalozku Prochazet - flag je per
    // funkce (ne z ONBOARDING_COMPLETED), takze se ukaze i uzivatelum, kteri
    // onboarding prosli davno pred pridanim prepinace rezimu.
    val browseModeTipShown by viewModel.browseModeTipShown.collectAsStateWithLifecycle()
    LaunchedEffect(currentRoute, browseModeTipShown) {
        if (!browseModeTipShown && currentRoute == browseRoute) showBrowseTip = true
    }

    // Ne-18+ režimy jsou v sheetu viditelné hned - tap je zároveň aktivuje přes
    // setAppMode, takže nový uživatel nemusí nejdřív do Nastavení. 18+ zůstává
    // gated přes ověření věku i explicitní povolení v Nastavení.
    val aggregatedModes by viewModel.aggregatedModes.collectAsStateWithLifecycle()
    val isAdult by viewModel.isAdult.collectAsStateWithLifecycle()
    // Styl docku: auto sleduje GLOBALNI vizualni styl (ne per-page prepisy - dock je
    // sdileny chrome napric zalozkami a jeho morfovani pri prepinani tabu uzivatel
    // vnimaval jako bug). classic/pill vynucuje variantu nezavisle na stylu.
    val dockStyleSetting by viewModel.dockStyle.collectAsStateWithLifecycle()
    val glassStyleGlobal by viewModel.glassStyleGlobal.collectAsStateWithLifecycle()
    val browseModeRows = listOf(
        BrowseModeRow(AppMode.SOURCES, R.string.settings_sources_mode_sources_title, TablerIcons.World),
        BrowseModeRow(AppMode.COMICK,  R.string.settings_sources_mode_comick_title,  TablerIcons.Book),
        BrowseModeRow(AppMode.NOVEL,   R.string.settings_sources_mode_novel_title,   TablerIcons.Bookmark),
        BrowseModeRow(AppMode.COMIC,   R.string.settings_sources_mode_comic_title,   TablerIcons.Stack),
    ) + listOf(
        BrowseModeRow(AppMode.ADULT,   R.string.settings_sources_mode_adult_title,   TablerIcons.Flame),
    ).filter { it.mode in aggregatedModes && isAdult }

    val showNavBar = currentRoute != null &&
        !currentRoute.startsWith(Routes.READER.substringBefore("{")) &&
        !currentRoute.startsWith(Routes.QR.substringBefore("{")) &&
        currentRoute != Routes.ONBOARDING &&
        currentRoute != Routes.GLOBAL_SEARCH &&
        currentRoute != Routes.STATS &&
        currentRoute != Routes.CUSTOM_CSS &&
        currentRoute != Routes.DOWNLOADS &&
        currentRoute != Routes.ACCOUNT &&
        currentRoute != Routes.CATALOG

    Scaffold(
        // DeepSpace je tematicky adaptivni a screenGradient kazde obrazovky v nem konci -
        // plocha pod dokem tak navazuje bez viditelneho cerneho pruhu (driv Transparent =
        // cerné pozadi okna, ktere pod plovoucim dokem vypadalo jako nevyuzity pas).
        containerColor = DeepSpace,
        // Kazda obrazovka uz sama resi status bar padding (statusBarsPadding()
        // v hlavicce) a bottom nav bar uz sam pocita navigationBars inset -
        // vychozi Scaffold.contentWindowInsets (systemBars) by to zdvojilo
        // a vytvorilo velkou prazdnou mezeru nahore na kazde obrazovce.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            val adaptive = com.haise.jiyu.ui.theme.LocalAdaptiveLayout.current
            val onDockSelect: (String) -> Unit = { route ->
                // A short detour to another tab should not discard an open detail.
                val now = System.currentTimeMillis()
                if (activeTabRoute != route) tabLeftAt[activeTabRoute] = now
                val leftAt = tabLeftAt[route]
                activeTabRoute = route
                navController.navigate(route) {
                    popUpTo(Routes.LIBRARY) { saveState = true }
                    launchSingleTop = true
                    restoreState = leftAt != null && now - leftAt < GRACE_PERIOD_MS
                }
            }
            val browseModeSwitcherState = remember(appMode, browseModeRows.size) {
                BrowseModeSwitcherState(
                    activeMode = appMode,
                    enabledCount = browseModeRows.size,
                    onOpenPicker = { showModeSheet = true },
                )
            }

            if (adaptive.useNavigationRail && showNavBar) {
                Row(Modifier.fillMaxSize()) {
                    JiyuNavigationRail(
                        tabs = tabs,
                        selectedRoute = currentTab ?: activeTabRoute,
                        newChaptersCount = newChaptersCount,
                        onBrowseLongClick = { showModeSheet = true },
                        onSelect = onDockSelect,
                    )
                    Box(Modifier.weight(1f).fillMaxSize()) {
                        CompositionLocalProvider(
                            LocalDockClearance provides 0.dp,
                            LocalBrowseModeSwitcher provides browseModeSwitcherState,
                        ) {
                            JiyuNavGraph(navController = navController, startDestination = startDestination, appMode = appMode)
                        }
                    }
                }
            } else {
                // Vyska docku se meri na jeho overlay obalu a publikuje pres LocalDockClearance -
                // scrollovaci kontejnery tak misto hardcoded "96dp + navBottom" kopii pouzivaji
                // skutecnou vysku prave viditelne varianty docku (viz DockAware.kt).
                var dockHeightPx by remember { mutableIntStateOf(0) }
                val dockClearance = with(LocalDensity.current) {
                    if (showNavBar) dockHeightPx.toDp() else 0.dp
                }
                CompositionLocalProvider(
                    LocalDockClearance provides dockClearance,
                    LocalBrowseModeSwitcher provides browseModeSwitcherState,
                ) {
                    JiyuNavGraph(navController = navController, startDestination = startDestination, appMode = appMode)
                }
                // Dock je prekryv nad obsahem - obrazovky sahaji edge-to-edge az ke spodni
                // hrane displeje a jejich obsah je videt kolem plovouci pilulky i za ni.
                val moveDock = JiyuMotion.allowMovement()
                AnimatedVisibility(
                    visible = showNavBar,
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    enter = if (moveDock) {
                        slideInVertically(JiyuMotion.screenEnterOffset) { it } + fadeIn(JiyuMotion.screenEnterFloat)
                    } else {
                        EnterTransition.None
                    },
                    exit = if (moveDock) {
                        slideOutVertically(JiyuMotion.screenExitOffset) { it } + fadeOut(JiyuMotion.screenExitFloat)
                    } else {
                        ExitTransition.None
                    },
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .testTag("main_dock_container")
                            .onSizeChanged { dockHeightPx = it.height },
                    ) {
                        // Varianta docku: auto = podle GLOBALNIHO stylu aplikace (konstantni
                        // napric zalozkami), explicitni volba z Vzhledu vzdy vyhraje. Tim je
                        // pilulka dostupna i v puvodnim stylu a listina i ve sklenenem.
                        val usePillDock = when (dockStyleSetting) {
                            com.haise.jiyu.settings.DockStyle.PILL -> true
                            com.haise.jiyu.settings.DockStyle.CLASSIC -> false
                            else -> glassStyleGlobal
                        }
                        if (!usePillDock) ClassicDock(
                            tabs = tabs,
                            selectedRoute = currentTab ?: activeTabRoute,
                            newChaptersCount = newChaptersCount,
                            onBrowseLongClick = { showModeSheet = true },
                            onSelect = onDockSelect,
                        ) else MainDock(
                            tabs = tabs,
                            selectedRoute = currentTab ?: activeTabRoute,
                            newChaptersCount = newChaptersCount,
                            onBrowseLongClick = { showModeSheet = true },
                            onSelect = onDockSelect,
                        )
                    }
                }
            }
        }
    }

    if (showBrowseTip && !showModeSheet) {
        FeatureTipSheet(
            title = stringResource(R.string.tip_browse_title),
            body = stringResource(R.string.tip_browse_body),
            icon = TablerIcons.Search,
            onDismiss = {
                showBrowseTip = false
                viewModel.setBrowseModeTipShown()
            },
        )
    }

    if (showModeSheet) {
        BrowseModeSheet(
            appMode = appMode,
            rows = browseModeRows,
            onDismiss = { showModeSheet = false },
            onManageModes = {
                showModeSheet = false
                activeTabRoute = Routes.SETTINGS
                navController.navigate(Routes.SETTINGS_SOURCES) {
                    launchSingleTop = true
                }
            },
            onPick = { mode ->
                showModeSheet = false
                if (mode != appMode) {
                    viewModel.setAppMode(mode)
                    val route = Routes.browseRoute(mode)
                    activeTabRoute = route
                    navController.navigate(route) {
                        popUpTo(Routes.LIBRARY) { inclusive = false }
                        launchSingleTop = true
                    }
                }
            },
        )
    }
}

/** Mala tabulka pro prepnuti agregovaneho rezimu - otevira se dlouhym stiskem na zalozce Prochazet. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowseModeSheet(
    appMode: String,
    rows: List<BrowseModeRow>,
    onDismiss: () -> Unit,
    onManageModes: () -> Unit,
    onPick: (String) -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = NightBlue,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            Text(
                text = stringResource(R.string.browse_mode_sheet_title),
                color = Violet,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.sp,
            )
            Spacer(Modifier.height(10.dp))
            rows.forEach { row ->
                val active = row.mode == appMode
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = { onPick(row.mode) })
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = row.icon,
                        contentDescription = null,
                        tint = if (active) Violet else TextSecondary,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(Modifier.size(14.dp))
                    Text(
                        text = stringResource(row.labelRes),
                        color = if (active) Violet else TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    if (active) {
                        Icon(
                            imageVector = TablerIcons.Check,
                            contentDescription = null,
                            tint = Violet,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onManageModes)
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = TablerIcons.Settings,
                    contentDescription = null,
                    tint = TextSecondary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.size(14.dp))
                Text(
                    text = stringResource(R.string.browse_mode_manage_in_settings),
                    color = TextSecondary,
                    fontSize = 14.sp,
                )
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
