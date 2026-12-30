package com.haise.jiyu.ui.navigation

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import androidx.navigation.navDeepLink
import com.haise.jiyu.ui.account.AccountScreen
import com.haise.jiyu.ui.account.ResetPasswordScreen
import com.haise.jiyu.ui.browse.BrowseScreen
import com.haise.jiyu.ui.browse.SourceBrowseScreen
import com.haise.jiyu.ui.comickhome.ComicKBrowseScreen
import com.haise.jiyu.ui.comickhome.ComicKHomeScreen
import com.haise.jiyu.ui.comickhome.ComicKSectionScreen
import com.haise.jiyu.ui.css.CustomCssScreen
import com.haise.jiyu.ui.detail.MangaDetailInfoScreen
import com.haise.jiyu.ui.detail.MangaDetailScreen
import com.haise.jiyu.ui.downloads.DownloadManagerScreen
import com.haise.jiyu.ui.group.GroupScreen
import com.haise.jiyu.ui.library.LibraryScreen
import com.haise.jiyu.ui.library.LibrarySection
import com.haise.jiyu.ui.library.LibrarySectionScreen
import com.haise.jiyu.ui.library.MyListScreen
import com.haise.jiyu.ui.adulthome.AdultHomeScreen
import com.haise.jiyu.ui.adultresolver.AdultResolverScreen
import com.haise.jiyu.ui.novelhome.NovelHomeScreen
import com.haise.jiyu.ui.comichome.ComicHomeScreen
import com.haise.jiyu.ui.comicresolver.ComicResolverScreen
import com.haise.jiyu.ui.novelresolver.NovelResolverScreen
import com.haise.jiyu.ui.onboarding.OnboardingScreen
import com.haise.jiyu.ui.qr.MangaQrScreen
import com.haise.jiyu.ui.reader.ReaderScreen
import com.haise.jiyu.ui.resolver.SourceResolverScreen
import com.haise.jiyu.ui.search.GlobalSearchScreen
import com.haise.jiyu.ui.settings.AboutSettingsScreen
import com.haise.jiyu.ui.settings.AppearanceSettingsScreen
import com.haise.jiyu.ui.settings.BackupSettingsScreen
import com.haise.jiyu.ui.settings.DownloadsSettingsScreen
import com.haise.jiyu.ui.settings.PrivacySettingsScreen
import com.haise.jiyu.ui.settings.ReaderSettingsScreen
import com.haise.jiyu.ui.settings.ServicesSettingsScreen
import com.haise.jiyu.ui.settings.SettingsScreen
import com.haise.jiyu.ui.settings.SourceCatalogScreen
import com.haise.jiyu.ui.settings.SourcesSettingsScreen
import com.haise.jiyu.ui.settings.StorageSettingsScreen
import com.haise.jiyu.ui.settings.TapZoneSettingsScreen
import com.haise.jiyu.ui.settings.UpdateCheckSettingsScreen
import com.haise.jiyu.ui.duplicates.DuplicateDetectorScreen
import com.haise.jiyu.ui.stats.ExtendedStatsScreen
import com.haise.jiyu.ui.theme.JiyuMotion
import com.haise.jiyu.ui.updates.UpdatesHistoryScreen

// Argumenty cílů, které jde otevřít odkazem zvenčí (notifikace, widget, QR kód, jiná appka).
// Navigation převádí text "null" v odkazu na skutečný null a u nenulovatelného argumentu na něm
// spadne ještě před vytvořením obrazovky - proto nullable; prázdné id řeší ViewModely.
internal val detailArguments = listOf(navArgument("mangaId") { type = NavType.StringType; nullable = true })
internal val detailDeepLinks = listOf(navDeepLink { uriPattern = "jiyu://manga?mangaId={mangaId}" })

internal val readerArguments = listOf(
    navArgument("chapterId") { type = NavType.StringType; nullable = true },
    navArgument("incognito") { type = NavType.BoolType; defaultValue = false },
    navArgument("page") { type = NavType.IntType; defaultValue = -1 },
)

// Notifikace o nove kapitole i "pokracovat ve cteni" widget dosud vedly vzdy jen
// na detail mangy, i kdyz uz presne vedely, kterou konkretni kapitolu chteji
// otevrit (nahlaseno v auditu).
internal val readerDeepLinks = listOf(navDeepLink { uriPattern = "jiyu://reader?chapterId={chapterId}" })

internal object Routes {
    const val ONBOARDING    = "onboarding"
    const val LIBRARY       = "library"
    const val MY_LIST       = "my_list"
    const val UPDATES       = "updates"
    const val BROWSE        = "browse"
    const val SOURCE_BROWSE = "source_browse/{sourceId}?tag={tag}&author={author}"
    const val SOURCE_WEB    = "source_web?url={url}"
    const val DETAIL        = "detail/{mangaId}"
    const val DETAIL_INFO   = "detail_info/{mangaId}"
    const val READER        = "reader/{chapterId}?incognito={incognito}&page={page}"
    const val SETTINGS      = "settings"
    const val DOWNLOADS     = "downloads"
    const val HISTORY       = "history"
    const val CATALOG       = "catalog"
    const val ACCOUNT       = "account"
    const val RESET_PASSWORD = "reset_password"
    const val GLOBAL_SEARCH = "global_search?q={q}"
    const val STATS         = "stats"
    const val LIBRARY_SECTION = "library_section/{section}?type={type}"
    const val CUSTOM_CSS    = "custom_css"
    const val DUPLICATES    = "duplicates"
    const val TAP_ZONES     = "tap_zones"
    const val QR            = "qr/{mangaId}?title={mangaTitle}"
    const val SOURCE_RESOLVER = "source_resolver/{chapterId}?incognito={incognito}"
    const val GROUP = "group/{slug}?title={title}"
    const val COMICK_HOME = "comick_home"
    const val COMICK_SECTION = "comick_section/{section}?window={window}&title={title}"
    const val COMICK_BROWSE = "comick_browse"
    const val NOVEL_HOME = "novel_home"
    const val NOVEL_RESOLVER = "novel_resolver/{title}?sourceId={sourceId}&url={url}&coverUrl={coverUrl}"
    const val COMIC_HOME = "comic_home"
    const val COMIC_RESOLVER = "comic_resolver/{title}?sourceId={sourceId}&url={url}&coverUrl={coverUrl}"
    const val ADULT_HOME = "adult_home"
    const val ADULT_RESOLVER = "adult_resolver/{title}?sourceId={sourceId}&url={url}&coverUrl={coverUrl}"

    // ── Podstránky Nastavení (kategorie) ─────────────────────────────────
    const val SETTINGS_APPEARANCE   = "settings_appearance"
    const val SETTINGS_SOURCES      = "settings_sources"
    const val SETTINGS_READER       = "settings_reader"
    const val SETTINGS_STORAGE      = "settings_storage"
    const val SETTINGS_DOWNLOADS    = "settings_downloads"
    const val SETTINGS_UPDATE_CHECK = "settings_update_check"
    const val SETTINGS_SERVICES     = "settings_services"
    const val SETTINGS_BACKUP       = "settings_backup"
    const val SETTINGS_PRIVACY      = "settings_privacy"
    const val SETTINGS_ABOUT        = "settings_about"

    /** Cesta nese název konstanty [LibrarySection] - proto se ty konstanty nesmí přejmenovat. */
    fun librarySection(section: LibrarySection, type: String = "ALL") = "library_section/${section.name}?type=$type"

    fun detail(mangaId: String) = "detail/${android.net.Uri.encode(mangaId)}"
    fun detailInfo(mangaId: String) = "detail_info/${android.net.Uri.encode(mangaId)}"
    fun sourceBrowse(sourceId: String, tag: String? = null, author: String? = null): String {
        val base = "source_browse/${android.net.Uri.encode(sourceId)}"
        val params = buildList {
            if (tag != null) add("tag=${android.net.Uri.encode(tag)}")
            if (author != null) add("author=${android.net.Uri.encode(author)}")
        }
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }
    fun sourceWeb(url: String) = "source_web?url=${android.net.Uri.encode(url)}"

    /**
     * Cesta, na kterou vede záložka "Procházet" - závisí na režimu appky (Task 4,
     * docs/superpowers/specs/2026-08-05-comick-aggregated-mode-design.md). V ComicK
     * režimu appka nevykresluje jinak stejnou cestu, ale rovnou naviguje/zvýrazňuje
     * jinou cestu (source_browse/comick) - jinak by se rozbilo zvýraznění aktivní
     * záložky, které porovnává přesnou shodu cesty.
     */
    val BROWSE_ROUTES: Set<String> = setOf(BROWSE, COMICK_HOME, NOVEL_HOME, COMIC_HOME, ADULT_HOME)

    fun browseRoute(appMode: String): String = when (appMode) {
        com.haise.jiyu.settings.AppMode.COMICK -> COMICK_HOME
        com.haise.jiyu.settings.AppMode.NOVEL  -> NOVEL_HOME
        com.haise.jiyu.settings.AppMode.COMIC  -> COMIC_HOME
        com.haise.jiyu.settings.AppMode.ADULT  -> ADULT_HOME
        else -> BROWSE
    }
    fun reader(chapterId: String, incognito: Boolean = false, page: Int = -1) =
        "reader/${android.net.Uri.encode(chapterId)}?incognito=$incognito&page=$page"
    fun sourceResolver(chapterId: String, incognito: Boolean = false) =
        "source_resolver/${android.net.Uri.encode(chapterId)}?incognito=$incognito"
    fun group(slug: String, title: String) =
        "group/${android.net.Uri.encode(slug)}?title=${android.net.Uri.encode(title)}"
    fun comickSection(section: String, window: String?, title: String) =
        "comick_section/${android.net.Uri.encode(section)}?window=${android.net.Uri.encode(window ?: "")}&title=${android.net.Uri.encode(title)}"
    fun novelResolver(
        title: String,
        sourceId: String? = null,
        url: String? = null,
        coverUrl: String? = null,
    ): String {
        val base = "novel_resolver/${android.net.Uri.encode(title)}"
        val params = buildList {
            if (!sourceId.isNullOrBlank()) add("sourceId=${android.net.Uri.encode(sourceId)}")
            if (!url.isNullOrBlank()) add("url=${android.net.Uri.encode(url)}")
            if (!coverUrl.isNullOrBlank()) add("coverUrl=${android.net.Uri.encode(coverUrl)}")
        }
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }
    fun comicResolver(
        title: String,
        sourceId: String? = null,
        url: String? = null,
        coverUrl: String? = null,
    ): String {
        val base = "comic_resolver/${android.net.Uri.encode(title)}"
        val params = buildList {
            if (!sourceId.isNullOrBlank()) add("sourceId=${android.net.Uri.encode(sourceId)}")
            if (!url.isNullOrBlank()) add("url=${android.net.Uri.encode(url)}")
            if (!coverUrl.isNullOrBlank()) add("coverUrl=${android.net.Uri.encode(coverUrl)}")
        }
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }
    fun adultResolver(
        title: String,
        sourceId: String? = null,
        url: String? = null,
        coverUrl: String? = null,
    ): String {
        val base = "adult_resolver/${android.net.Uri.encode(title)}"
        val params = buildList {
            if (!sourceId.isNullOrBlank()) add("sourceId=${android.net.Uri.encode(sourceId)}")
            if (!url.isNullOrBlank()) add("url=${android.net.Uri.encode(url)}")
            if (!coverUrl.isNullOrBlank()) add("coverUrl=${android.net.Uri.encode(coverUrl)}")
        }
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }
    fun globalSearch(query: String? = null) =
        if (query.isNullOrBlank()) "global_search?q=" else "global_search?q=${android.net.Uri.encode(query)}"
    fun qr(mangaId: String, mangaTitle: String) =
        "qr/${android.net.Uri.encode(mangaId)}?title=${android.net.Uri.encode(mangaTitle)}"
}

@Composable
fun JiyuNavGraph(
    navController: NavHostController,
    startDestination: String = Routes.LIBRARY,
    appMode: String,
) {
    val tabs = mainTabs(appMode)
    val allowMotion by rememberUpdatedState(JiyuMotion.allowMovement())
    NavHost(
        navController = navController,
        startDestination = startDestination,
        // Jednotné fluidní sdílené-osové přechody pro push/pop obrazovek (nahrazuje
        // pomalý 700ms default crossfade z Navigation Compose).
        enterTransition = {
            if (!allowMotion) {
                EnterTransition.None
            } else {
                slideInHorizontally(JiyuMotion.screenEnterOffset) { (it * 0.08f).toInt() } +
                    fadeIn(JiyuMotion.screenEnterFloat)
            }
        },
        exitTransition = {
            if (!allowMotion) {
                ExitTransition.None
            } else {
                slideOutHorizontally(JiyuMotion.screenExitOffset) { -(it * 0.04f).toInt() } +
                    fadeOut(tween(JiyuMotion.SCREEN_EXIT_MS, easing = JiyuMotion.emphasizedDecelerate), targetAlpha = 0.88f)
            }
        },
        popEnterTransition = {
            if (!allowMotion) {
                EnterTransition.None
            } else {
                slideInHorizontally(JiyuMotion.screenEnterOffset) { -(it * 0.04f).toInt() } +
                    fadeIn(JiyuMotion.screenEnterFloat, initialAlpha = 0.88f)
            }
        },
        popExitTransition = {
            if (!allowMotion) {
                ExitTransition.None
            } else {
                slideOutHorizontally(JiyuMotion.screenExitOffset) { (it * 0.08f).toInt() } +
                    fadeOut(JiyuMotion.screenExitFloat)
            }
        },
    ) {
        // Plynulý crossfade + jemný micro-scale pro přepínání záložek v docku; push/pop
        // podstránek (detail, čtečka, nastavení) dědí sdílený horizontální přechod výše.
        fun tab(route: String, screen: @Composable () -> Unit) {
            composable(
                route = route,
                enterTransition = {
                    if (tabs.any { it.route == initialState.destination.route }) {
                        if (!allowMotion) fadeIn(snap())
                        else fadeIn(JiyuMotion.tabFadeSpec) + scaleIn(JiyuMotion.tabFadeSpec, initialScale = 0.985f)
                    } else null
                },
                exitTransition = {
                    if (tabs.any { it.route == targetState.destination.route }) {
                        if (!allowMotion) fadeOut(snap()) else fadeOut(JiyuMotion.tabFadeSpec)
                    } else null
                },
                popEnterTransition = {
                    if (tabs.any { it.route == initialState.destination.route }) {
                        if (!allowMotion) fadeIn(snap())
                        else fadeIn(JiyuMotion.tabFadeSpec) + scaleIn(JiyuMotion.tabFadeSpec, initialScale = 0.985f)
                    } else null
                },
                popExitTransition = {
                    if (tabs.any { it.route == targetState.destination.route }) {
                        if (!allowMotion) fadeOut(snap()) else fadeOut(JiyuMotion.tabFadeSpec)
                    } else null
                },
            ) { screen() }
        }

        composable(Routes.ONBOARDING) {
            OnboardingScreen(
                onFinish = {
                    navController.navigate(Routes.LIBRARY) {
                        popUpTo(Routes.ONBOARDING) { inclusive = true }
                    }
                }
            )
        }

        tab(Routes.LIBRARY) {
            LibraryScreen(
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                onOpenBrowse = { navController.navigate(Routes.browseRoute(appMode)) },
                onOpenChapter = { chapterId -> navController.navigate(Routes.reader(chapterId)) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenStats = { navController.navigate(Routes.STATS) },
                onOpenSection = { section, type -> navController.navigate(Routes.librarySection(section, type)) },
            )
        }

        composable(
            route = Routes.LIBRARY_SECTION,
            arguments = listOf(
                navArgument("section") { type = NavType.StringType },
                navArgument("type") { type = NavType.StringType; defaultValue = "ALL" },
            ),
        ) { entry ->
            // Neznámý název sekce (stará zkratka, ručně zadaná cesta) skončí na "pokračovat
            // ve čtení" místo pádu - je to ta sekce, kterou uživatel otevírá nejčastěji.
            val section = entry.arguments?.getString("section")
                ?.let { name -> LibrarySection.entries.firstOrNull { it.name == name } }
                ?: LibrarySection.CONTINUE_READING
            LibrarySectionScreen(
                section = section,
                contentType = entry.arguments?.getString("type") ?: "ALL",
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                onOpenChapter = { chapterId -> navController.navigate(Routes.reader(chapterId)) },
            )
        }

        tab(Routes.MY_LIST) {
            MyListScreen(
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                onOpenBrowse = { navController.navigate(Routes.browseRoute(appMode)) },
                onOpenChapter = { chapterId -> navController.navigate(Routes.reader(chapterId)) },
                onOpenStats = { navController.navigate(Routes.STATS) },
            )
        }

        tab(Routes.UPDATES) {
            UpdatesHistoryScreen(
                onOpenChapter = { chapterId -> navController.navigate(Routes.reader(chapterId)) },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
            )
        }

        tab(Routes.BROWSE) {
            BrowseScreen(
                onOpenSource = { sourceId -> navController.navigate(Routes.sourceBrowse(sourceId)) },
                onGlobalSearch = { navController.navigate(Routes.globalSearch()) },
            )
        }

        composable(
            route = Routes.SOURCE_BROWSE,
            arguments = listOf(
                navArgument("sourceId") { type = NavType.StringType },
                navArgument("tag") { type = NavType.StringType; nullable = true; defaultValue = null },
                navArgument("author") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) {
            SourceBrowseScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                onOpenSourceWeb = { url -> navController.navigate(Routes.sourceWeb(url)) },
            )
        }

        composable(
            route = Routes.SOURCE_WEB,
            arguments = listOf(navArgument("url") { type = NavType.StringType }),
        ) { backStackEntry ->
            com.haise.jiyu.ui.source.SourceWebScreen(
                url = backStackEntry.arguments?.getString("url").orEmpty(),
                onDone = { navController.popBackStack() },
            )
        }

        composable(
            route = Routes.DETAIL,
            arguments = detailArguments,
            deepLinks = detailDeepLinks,
        ) { backStackEntry ->
            val mangaId = backStackEntry.arguments?.getString("mangaId")
            MangaDetailScreen(
                onBack = { navController.popBackStack() },
                onOpenChapter = { chapterId -> navController.navigate(Routes.reader(chapterId)) },
                onOpenChapterIncognito = { chapterId -> navController.navigate(Routes.reader(chapterId, incognito = true)) },
                onOpenBookmark = { chapterId, pageIndex -> navController.navigate(Routes.reader(chapterId, page = pageIndex)) },
                onOpenQr = { id, title -> navController.navigate(Routes.qr(id, title)) },
                onOpenDetails = { mangaId?.let { navController.navigate(Routes.detailInfo(it)) } },
                onResolveChapter = { chapterId, incognito -> navController.navigate(Routes.sourceResolver(chapterId, incognito)) },
                onOpenGroup = { slug, title -> navController.navigate(Routes.group(slug, title)) },
                onOpenManga = { id -> navController.navigate(Routes.detail(id)) },
                onOpenTag = { sourceId, tag -> navController.navigate(Routes.sourceBrowse(sourceId, tag = tag)) },
                onOpenAuthor = { sourceId, author -> navController.navigate(Routes.sourceBrowse(sourceId, author = author)) },
                onMigratedToManga = { newId ->
                    navController.navigate(Routes.detail(newId)) {
                        popUpTo(Routes.DETAIL) { inclusive = true }
                    }
                },
            )
        }

        composable(
            route = Routes.DETAIL_INFO,
            arguments = listOf(navArgument("mangaId") { type = NavType.StringType }),
        ) {
            MangaDetailInfoScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                onOpenTag = { sourceId, tag -> navController.navigate(Routes.sourceBrowse(sourceId, tag = tag)) },
                onOpenAuthor = { sourceId, author -> navController.navigate(Routes.sourceBrowse(sourceId, author = author)) },
            )
        }

        composable(
            route = Routes.READER,
            arguments = readerArguments,
            deepLinks = readerDeepLinks,
            enterTransition = { if (!allowMotion) EnterTransition.None else fadeIn(JiyuMotion.screenEnterFloat) },
            exitTransition = { if (!allowMotion) ExitTransition.None else fadeOut(JiyuMotion.screenExitFloat) },
            popEnterTransition = { if (!allowMotion) EnterTransition.None else fadeIn(JiyuMotion.screenEnterFloat) },
            popExitTransition = { if (!allowMotion) ExitTransition.None else fadeOut(JiyuMotion.screenExitFloat) },
        ) { backStackEntry ->
            val chapterId = backStackEntry.arguments?.getString("chapterId")
            ReaderScreen(
                onFindSource = { chapterId?.let { navController.navigate(Routes.sourceResolver(it)) } },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                onNavigateHome = {
                    navController.navigate(Routes.LIBRARY) {
                        popUpTo(Routes.LIBRARY) { inclusive = true }
                        launchSingleTop = true
                    }
                },
                onOpenAccount = { navController.navigate(Routes.ACCOUNT) },
            )
        }

        composable(
            route = Routes.SOURCE_RESOLVER,
            arguments = listOf(
                navArgument("chapterId") { type = NavType.StringType },
                navArgument("incognito") { type = NavType.BoolType; defaultValue = false },
            ),
        ) {
            SourceResolverScreen(
                onBack = { navController.popBackStack() },
                onOpenChapter = { chapterId, incognito ->
                    navController.navigate(Routes.reader(chapterId, incognito)) {
                        popUpTo(Routes.SOURCE_RESOLVER) { inclusive = true }
                    }
                },
                onSearchManually = { query -> navController.navigate(Routes.globalSearch(query)) },
            )
        }

        composable(
            route = Routes.GROUP,
            arguments = listOf(
                navArgument("slug") { type = NavType.StringType },
                navArgument("title") { type = NavType.StringType; defaultValue = "" },
            ),
        ) {
            GroupScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
            )
        }

        tab(Routes.COMICK_HOME) {
            ComicKHomeScreen(
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                onOpenBrowse = { navController.navigate(Routes.COMICK_BROWSE) },
                onOpenSection = { section, window, title -> navController.navigate(Routes.comickSection(section, window, title)) },
            )
        }

        composable(
            route = Routes.COMICK_SECTION,
            arguments = listOf(
                navArgument("section") { type = NavType.StringType },
                navArgument("window") { type = NavType.StringType; defaultValue = "" },
                navArgument("title") { type = NavType.StringType; defaultValue = "" },
            ),
        ) {
            ComicKSectionScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
            )
        }

        // ── Novela: agregovaný režim pro novelové zdroje ────────────────────
        tab(Routes.NOVEL_HOME) {
            NovelHomeScreen(
                onOpenEntry = { manga ->
                    navController.navigate(
                        Routes.novelResolver(
                            title = manga.title,
                            sourceId = manga.sourceId,
                            url = manga.url,
                            coverUrl = manga.coverUrl,
                        ),
                    )
                },
            )
        }

        // ── Komiks: agregovaný režim pro komiksové zdroje ───────────────────
        tab(Routes.COMIC_HOME) {
            ComicHomeScreen(
                onOpenEntry = { manga ->
                    navController.navigate(
                        Routes.comicResolver(
                            title = manga.title,
                            sourceId = manga.sourceId,
                            url = manga.url,
                            coverUrl = manga.coverUrl,
                        ),
                    )
                },
            )
        }

        composable(
            route = Routes.COMIC_RESOLVER,
            arguments = listOf(
                navArgument("title") { type = NavType.StringType },
                navArgument("sourceId") { type = NavType.StringType; defaultValue = "" },
                navArgument("url") { type = NavType.StringType; defaultValue = "" },
                navArgument("coverUrl") { type = NavType.StringType; defaultValue = "" },
            ),
        ) {
            ComicResolverScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId ->
                    navController.navigate(Routes.detail(mangaId)) {
                        popUpTo(Routes.COMIC_RESOLVER) { inclusive = true }
                    }
                },
                onSearchManually = { query -> navController.navigate(Routes.globalSearch(query)) },
            )
        }

        composable(
            route = Routes.NOVEL_RESOLVER,
            arguments = listOf(
                navArgument("title") { type = NavType.StringType },
                navArgument("sourceId") { type = NavType.StringType; defaultValue = "" },
                navArgument("url") { type = NavType.StringType; defaultValue = "" },
                navArgument("coverUrl") { type = NavType.StringType; defaultValue = "" },
            ),
        ) {
            NovelResolverScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId ->
                    navController.navigate(Routes.detail(mangaId)) {
                        popUpTo(Routes.NOVEL_RESOLVER) { inclusive = true }
                    }
                },
                onSearchManually = { query -> navController.navigate(Routes.globalSearch(query)) },
            )
        }

        // ── 18+: agregovaný režim výhradně pro 18+ zdroje ───────────────────
        tab(Routes.ADULT_HOME) {
            AdultHomeScreen(
                onOpenEntry = { manga ->
                    navController.navigate(
                        Routes.adultResolver(
                            title = manga.title,
                            sourceId = manga.sourceId,
                            url = manga.url,
                            coverUrl = manga.coverUrl,
                        ),
                    )
                },
            )
        }

        composable(
            route = Routes.ADULT_RESOLVER,
            arguments = listOf(
                navArgument("title") { type = NavType.StringType },
                navArgument("sourceId") { type = NavType.StringType; defaultValue = "" },
                navArgument("url") { type = NavType.StringType; defaultValue = "" },
                navArgument("coverUrl") { type = NavType.StringType; defaultValue = "" },
            ),
        ) {
            AdultResolverScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId ->
                    navController.navigate(Routes.detail(mangaId)) {
                        popUpTo(Routes.ADULT_RESOLVER) { inclusive = true }
                    }
                },
                onSearchManually = { query -> navController.navigate(Routes.globalSearch(query)) },
            )
        }

        composable(Routes.COMICK_BROWSE) {
            ComicKBrowseScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
            )
        }

        tab(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenAccount = { navController.navigate(Routes.ACCOUNT) },
                onOpenAppearance = { navController.navigate(Routes.SETTINGS_APPEARANCE) },
                onOpenSources = { navController.navigate(Routes.SETTINGS_SOURCES) },
                onOpenReaderSettings = { navController.navigate(Routes.SETTINGS_READER) },
                onOpenStorage = { navController.navigate(Routes.SETTINGS_STORAGE) },
                onOpenDownloadsSettings = { navController.navigate(Routes.SETTINGS_DOWNLOADS) },
                onOpenUpdateCheck = { navController.navigate(Routes.SETTINGS_UPDATE_CHECK) },
                onOpenServices = { navController.navigate(Routes.SETTINGS_SERVICES) },
                onOpenBackup = { navController.navigate(Routes.SETTINGS_BACKUP) },
                onOpenDuplicates = { navController.navigate(Routes.DUPLICATES) },
                onOpenPrivacy = { navController.navigate(Routes.SETTINGS_PRIVACY) },
                onOpenAbout = { navController.navigate(Routes.SETTINGS_ABOUT) },
                onOpenTapZones = { navController.navigate(Routes.TAP_ZONES) },
                onOpenSourceCatalog = { navController.navigate(Routes.CATALOG) },
                onOpenCustomCss = { navController.navigate(Routes.CUSTOM_CSS) },
                onOpenDownloadManager = { navController.navigate(Routes.DOWNLOADS) },
            )
        }

        composable(Routes.SETTINGS_APPEARANCE) {
            AppearanceSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_SOURCES) {
            SourcesSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenSourceCatalog = { navController.navigate(Routes.CATALOG) },
                onOpenCustomCss = { navController.navigate(Routes.CUSTOM_CSS) },
            )
        }

        composable(Routes.SETTINGS_READER) {
            ReaderSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenTapZones = { navController.navigate(Routes.TAP_ZONES) },
            )
        }

        composable(Routes.SETTINGS_STORAGE) {
            StorageSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_DOWNLOADS) {
            DownloadsSettingsScreen(
                onBack = { navController.popBackStack() },
                onOpenDownloadManager = { navController.navigate(Routes.DOWNLOADS) },
            )
        }

        composable(Routes.SETTINGS_UPDATE_CHECK) {
            UpdateCheckSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_SERVICES) {
            ServicesSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_BACKUP) {
            BackupSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_PRIVACY) {
            PrivacySettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.SETTINGS_ABOUT) {
            AboutSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.TAP_ZONES) {
            TapZoneSettingsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.ACCOUNT) {
            AccountScreen(onBack = { navController.popBackStack() })
        }

        // Cíl odkazu z resetovacího e-mailu (jiyu://auth → handleDeeplinks v MainActivity).
        composable(Routes.RESET_PASSWORD) {
            ResetPasswordScreen(onDone = {
                // Návrat na Účet (ne zpět v historii - před tím nemusí být, link přichází zvenčí)
                navController.navigate(Routes.ACCOUNT) {
                    popUpTo(Routes.LIBRARY)
                }
            })
        }

        composable(Routes.CATALOG) {
            SourceCatalogScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.DOWNLOADS) {
            DownloadManagerScreen(onBack = { navController.popBackStack() })
        }

        // Historie uz neni samostatna zalozka v docku (slot zabralo Nastaveni) - route
        // zustava pro deep linky/widgety a otevira sloucenou obrazovku s aktivnim segmentem.
        composable(Routes.HISTORY) {
            UpdatesHistoryScreen(
                onOpenChapter = { chapterId -> navController.navigate(Routes.reader(chapterId)) },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                initialSegment = 1,
            )
        }

        composable(
            route = Routes.GLOBAL_SEARCH,
            arguments = listOf(navArgument("q") { type = NavType.StringType; defaultValue = "" }),
        ) { backStackEntry ->
            val initialQuery = backStackEntry.arguments?.getString("q").orEmpty()
            GlobalSearchScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
                initialQuery = initialQuery,
            )
        }

        composable(Routes.STATS) {
            ExtendedStatsScreen(
                onBack = { navController.popBackStack() },
            )
        }

        composable(Routes.CUSTOM_CSS) {
            CustomCssScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.DUPLICATES) {
            DuplicateDetectorScreen(
                onBack = { navController.popBackStack() },
                onOpenManga = { mangaId -> navController.navigate(Routes.detail(mangaId)) },
            )
        }

        composable(
            route = Routes.QR,
            arguments = listOf(
                navArgument("mangaId") { type = NavType.StringType },
                navArgument("mangaTitle") { type = NavType.StringType; defaultValue = "" },
            ),
        ) { backStack ->
            val mangaId = backStack.arguments?.getString("mangaId") ?: ""
            val mangaTitle = backStack.arguments?.getString("mangaTitle") ?: ""
            MangaQrScreen(
                mangaId = mangaId,
                mangaTitle = mangaTitle,
                onBack = { navController.popBackStack() },
            )
        }
    }
}
