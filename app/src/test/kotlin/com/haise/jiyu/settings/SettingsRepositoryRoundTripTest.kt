package com.haise.jiyu.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Systematický audit "funguje každé nastavení": pro každý getter/setter pár v
 * [SettingsRepository] ověřuje výchozí hodnotu a round-trip (zapsat → přečíst
 * zpět). FakeDataStore používá skutečné Preferences, takže test zachytí i chyby
 * typu "setter píše pod jiným klíčem než getter čte" nebo špatný typ.
 */
class SettingsRepositoryRoundTripTest {

    private fun repository() = SettingsRepository(FakeDataStore())

    // ── Překlad ──────────────────────────────────────────────────────────────

    @Test
    fun `target and source language round-trip`() = runTest {
        val s = repository()
        assertEquals("Czech", s.targetLanguage.first())
        assertEquals("Auto", s.sourceLanguage.first())

        s.setTargetLanguage("English"); s.setSourceLanguage("Japanese")

        assertEquals("English", s.targetLanguage.first())
        assertEquals("Japanese", s.sourceLanguage.first())
    }

    @Test
    fun `sfx and art-text translation modes are independent and round-trip with safe fallback`() = runTest {
        val store = FakeDataStore()
        val s = SettingsRepository(store)
        assertEquals(com.haise.jiyu.translate.SfxTranslationMode.KEEP_ORIGINAL, s.sfxTranslationMode.first())
        assertEquals(com.haise.jiyu.translate.ArtTextTranslationMode.TRANSLATE, s.artTextTranslationMode.first())

        // Změna SFX nesmí ovlivnit art-text a naopak
        s.setSfxTranslationMode(com.haise.jiyu.translate.SfxTranslationMode.ANNOTATE)
        assertEquals(com.haise.jiyu.translate.SfxTranslationMode.ANNOTATE, s.sfxTranslationMode.first())
        assertEquals(com.haise.jiyu.translate.ArtTextTranslationMode.TRANSLATE, s.artTextTranslationMode.first())

        s.setArtTextTranslationMode(com.haise.jiyu.translate.ArtTextTranslationMode.KEEP_ORIGINAL)
        assertEquals(com.haise.jiyu.translate.SfxTranslationMode.ANNOTATE, s.sfxTranslationMode.first())
        assertEquals(com.haise.jiyu.translate.ArtTextTranslationMode.KEEP_ORIGINAL, s.artTextTranslationMode.first())

        s.setSfxTranslationMode(com.haise.jiyu.translate.SfxTranslationMode.TRANSLATE)
        s.setArtTextTranslationMode(com.haise.jiyu.translate.ArtTextTranslationMode.ANNOTATE)
        assertEquals(com.haise.jiyu.translate.SfxTranslationMode.TRANSLATE, s.sfxTranslationMode.first())
        assertEquals(com.haise.jiyu.translate.ArtTextTranslationMode.ANNOTATE, s.artTextTranslationMode.first())

        // Neznámá/poškozená hodnota v DataStore bezpečně spadne na výchozí
        store.edit {
            it[SettingsKeys.SFX_TRANSLATION_MODE] = "corrupt"
            it[SettingsKeys.ART_TEXT_TRANSLATION_MODE] = "corrupt"
        }
        assertEquals(com.haise.jiyu.translate.SfxTranslationMode.DEFAULT, s.sfxTranslationMode.first())
        assertEquals(com.haise.jiyu.translate.ArtTextTranslationMode.DEFAULT, s.artTextTranslationMode.first())
    }

    @Test
    fun `novel reader appearance survives a restart`() = runTest {
        val s = repository()
        assertEquals(NovelAppearance(), s.novelAppearance.first())

        val chosen = NovelAppearance(fontSize = 21f, lineSpacing = 2.1f, background = 2)
        s.setNovelAppearance(chosen)
        assertEquals(chosen, s.novelAppearance.first())
    }

    // ── Fontové oblasti (JIYU-123) ───────────────────────────────────────────

    @Test
    fun `font areas are independent - ui font change never overwrites novel or heading`() = runTest {
        val s = repository()
        s.setGlassStyle(false)
        // Original style: novel and heading inherit the UI font.
        assertEquals(com.haise.jiyu.ui.theme.UiFont.SYSTEM.key, s.novelFont.first())
        assertEquals(com.haise.jiyu.ui.theme.UiFont.SYSTEM.key, s.headingFont.first())

        // zmena UI fontu nesmi prepsat ctecí ani nadpisovy font - klicovy invariant specu
        s.setUiFont("doto")
        assertEquals(com.haise.jiyu.ui.theme.UiFont.SYSTEM.key, s.novelFont.first())
        assertEquals(com.haise.jiyu.ui.theme.UiFont.SYSTEM.key, s.headingFont.first())

        // nezavisle round-tripy
        s.setNovelFont("inter"); s.setHeadingFont("exo2")
        assertEquals("inter", s.novelFont.first())
        assertEquals("exo2", s.headingFont.first())
        assertEquals("doto", s.uiFont.first())

        // zmena novel fontu nesmi ovlivnit heading ani ui
        s.setNovelFont("manrope")
        assertEquals("exo2", s.headingFont.first())
        assertEquals("doto", s.uiFont.first())
    }
    @Test
    fun `imported fonts json round-trip`() = runTest {
        val s = repository()
        assertEquals("", s.importedFontsJson.first())
        val json = """[{"id":"ab12","name":"Test","file":"imported_ab12.ttf","size":100}]"""
        s.setImportedFontsJson(json)
        assertEquals(json, s.importedFontsJson.first())
    }

    // ── Vzhled ───────────────────────────────────────────────────────────────

    @Test
    fun `theme, library grid, columns and default category round-trip`() = runTest {
        val s = repository()
        assertEquals(ThemeOption.SYSTEM, s.theme.first())
        assertTrue(s.libraryGridMode.first())
        assertEquals(3, s.libraryGridColumns.first())
        assertNull(s.defaultCategoryId.first())

        s.setTheme(ThemeOption.LIGHT); s.setLibraryGridMode(false)
        s.setLibraryGridColumns(4); s.setDefaultCategoryId("cat-1")

        assertEquals(ThemeOption.LIGHT, s.theme.first())
        assertFalse(s.libraryGridMode.first())
        assertEquals(4, s.libraryGridColumns.first())
        assertEquals("cat-1", s.defaultCategoryId.first())

        s.setDefaultCategoryId(null)
        assertNull("null musí klíč odebrat", s.defaultCategoryId.first())
    }

    @Test
    fun `style survives recreation independently of layout, accent and explicit font choices`() = runTest {
        val store = FakeDataStore()
        val s = SettingsRepository(store)
        assertTrue(s.glassStyle.first())
        // Vychozi heading font je SYSTEM (sdili UI font) v obou stylech - drivejsi
        // glass->doto default znamenal, ze globalni font neplatil pro nadpisy (bug
        // nahlaseny uzivatelem). Nezavisla volba zustava jako explicitni opt-in.
        assertEquals("system", s.headingFont.first())
        s.setLibraryLayoutMode(LibraryLayoutMode.CLASSIC)
        s.setThemeAccent("h:180")
        s.setGlassStyle(false)
        val restored = SettingsRepository(store)
        assertFalse(restored.glassStyle.first())
        assertEquals("system", restored.headingFont.first())
        assertEquals(LibraryLayoutMode.CLASSIC, restored.libraryLayoutMode.first())
        restored.setHeadingFont("system")
        restored.setGlassStyle(true)
        assertEquals("system", restored.headingFont.first())
        assertEquals("h:180", restored.themeAccent.first())
        assertEquals(LibraryLayoutMode.CLASSIC, restored.libraryLayoutMode.first())
        restored.setLibraryLayoutMode(LibraryLayoutMode.MODERN)
        assertTrue(restored.glassStyle.first())
    }

    @Test
    fun `library layout mode defaults to modern, round-trips and falls back safely`() = runTest {
        val store = FakeDataStore()
        val s = SettingsRepository(store)
        assertEquals(LibraryLayoutMode.MODERN, s.libraryLayoutMode.first())

        s.setLibraryLayoutMode(LibraryLayoutMode.CLASSIC)
        assertEquals(LibraryLayoutMode.CLASSIC, s.libraryLayoutMode.first())

        s.setLibraryLayoutMode(LibraryLayoutMode.MODERN)
        assertEquals(LibraryLayoutMode.MODERN, s.libraryLayoutMode.first())

        // Neznámá nebo poškozená hodnota v DataStore bezpečně padne na výchozí modern.
        store.edit { it[SettingsKeys.LIBRARY_LAYOUT_MODE] = "unknown_legacy" }
        assertEquals(LibraryLayoutMode.MODERN, s.libraryLayoutMode.first())
    }

    // ── Čtečka ───────────────────────────────────────────────────────────────

    @Test
    fun `reader direction, mode, theme, orientation, scale round-trip`() = runTest {
        val s = repository()
        assertEquals(ReadingDirection.LTR, s.readingDirection.first())
        assertEquals(ReadingMode.MANGA, s.readingMode.first())
        assertEquals(ReaderTheme.DARK, s.readerTheme.first())
        assertEquals("free", s.readerOrientation.first())
        assertEquals("fit_width", s.pageScale.first())

        s.setReadingDirection(ReadingDirection.RTL)
        s.setReadingMode(ReadingMode.WEBTOON)
        s.setReaderTheme(ReaderTheme.SEPIA)
        s.setReaderOrientation("landscape")
        s.setPageScale("fit_screen")

        assertEquals(ReadingDirection.RTL, s.readingDirection.first())
        assertEquals(ReadingMode.WEBTOON, s.readingMode.first())
        assertEquals(ReaderTheme.SEPIA, s.readerTheme.first())
        assertEquals("landscape", s.readerOrientation.first())
        assertEquals("fit_screen", s.pageScale.first())
    }

    @Test
    fun `reader toggles round-trip`() = runTest {
        val s = repository()
        assertTrue(s.fullscreenEnabled.first())
        assertFalse(s.oledMode.first())
        assertTrue(s.volumeKeysNav.first())
        assertTrue(s.keepScreenOn.first())
        assertFalse(s.skipReadChapters.first())
        assertFalse(s.cropBorders.first())
        assertFalse(s.doublePageSpread.first())
        assertFalse(s.autoNextChapter.first())
        assertFalse(s.infiniteScrollEnabled.first())

        s.setFullscreenEnabled(false); s.setOledMode(true)
        s.setVolumeKeysNav(false); s.setKeepScreenOn(false)
        s.setSkipReadChapters(true); s.setCropBorders(true)
        s.setDoublePageSpread(true); s.setAutoNextChapter(true)
        s.setInfiniteScrollEnabled(true)

        assertFalse(s.fullscreenEnabled.first()); assertTrue(s.oledMode.first())
        assertFalse(s.volumeKeysNav.first()); assertFalse(s.keepScreenOn.first())
        assertTrue(s.skipReadChapters.first()); assertTrue(s.cropBorders.first())
        assertTrue(s.doublePageSpread.first()); assertTrue(s.autoNextChapter.first())
        assertTrue(s.infiniteScrollEnabled.first())
    }

    @Test
    fun `tap zones - enable, grid - round-trip`() = runTest {
        val s = repository()
        assertTrue(s.tapZonesEnabled.first())
        assertEquals("", s.tapZoneGrid.first())

        s.setTapZonesEnabled(false)
        s.setTapZoneGrid("2x3:prev,menu,next")

        assertFalse(s.tapZonesEnabled.first())
        assertEquals("2x3:prev,menu,next", s.tapZoneGrid.first())
    }

    @Test
    fun `mangadex chapter language defaults to English and round-trips independently of OCR source language`() = runTest {
        // Audit SET-5: katalogovy jazyk MangaDexu je zvlastni nastaveni - zmena OCR
        // sourceLanguage na nej nesmi sahnout.
        val s = repository()
        assertEquals("English", s.mangadexChapterLanguage.first())

        s.setSourceLanguage("Japanese")
        assertEquals("English", s.mangadexChapterLanguage.first())

        s.setMangadexChapterLanguage("Spanish")
        assertEquals("Spanish", s.mangadexChapterLanguage.first())
        assertEquals("Japanese", s.sourceLanguage.first())
    }

    @Test
    fun `webtoon speed and reader text scale round-trip`() = runTest {
        val s = repository()
        assertEquals(1.0f, s.webtoonScrollSpeed.first())
        assertEquals(1f, s.readerTextScale.first())

        s.setWebtoonScrollSpeed(2.5f); s.setReaderTextScale(1.4f)

        assertEquals(2.5f, s.webtoonScrollSpeed.first())
        assertEquals(1.4f, s.readerTextScale.first())
    }

    @Test
    fun `hidden sources and saved filter presets round-trip`() = runTest {
        val s = repository()
        assertEquals(emptySet<String>(), s.hiddenSourceIds.first())
        assertEquals("", s.savedFilterPresetsRaw.first())

        s.setSourceHidden("mangadex", true)
        s.setSourceHidden("comix", true)
        assertEquals(setOf("mangadex", "comix"), s.hiddenSourceIds.first())

        s.setSourceHidden("mangadex", false)
        assertEquals(setOf("comix"), s.hiddenSourceIds.first())

        s.clearHiddenSources()
        assertEquals(emptySet<String>(), s.hiddenSourceIds.first())

        val raw = """[{"id":"1","scopeKey":"comick","name":"Test","filterJson":"{}","createdAt":1}]"""
        s.setSavedFilterPresetsRaw(raw)
        assertEquals(raw, s.savedFilterPresetsRaw.first())
    }

    @Test
    fun `page curl + style round-trip`() = runTest {
        val s = repository()
        assertFalse(s.pageCurlEnabled.first())
        assertEquals(CurlStyleSetting.CLASSIC, s.curlStyle.first())

        s.setPageCurlEnabled(true); s.setCurlStyle(CurlStyleSetting.ROLL)

        assertTrue(s.pageCurlEnabled.first())
        assertEquals(CurlStyleSetting.ROLL, s.curlStyle.first())
    }

    @Test
    fun `preload switches default to on and round-trip`() = runTest {
        val s = repository()
        assertTrue(s.preloadNextNovelChapter.first())
        assertTrue(s.preloadNextChapterManga.first())
        assertTrue(s.preloadNextChapterWifiOnly.first())

        s.setPreloadNextNovelChapter(false)
        s.setPreloadNextChapterManga(false)
        s.setPreloadNextChapterWifiOnly(false)

        assertFalse(s.preloadNextNovelChapter.first())
        assertFalse(s.preloadNextChapterManga.first())
        assertFalse(s.preloadNextChapterWifiOnly.first())
    }

    // ── Stahování ────────────────────────────────────────────────────────────

    @Test
    fun `download settings round-trip`() = runTest {
        val s = repository()
        assertFalse(s.downloadOnlyWifi.first())
        assertEquals(3, s.parallelDownloads.first())
        assertFalse(s.autoDeleteRead.first())
        assertEquals(0, s.autoDeleteDelayDays.first())
        assertFalse(s.saveAsCbz.first())
        assertNull(s.downloadFolderUri.first())

        s.setDownloadOnlyWifi(true); s.setParallelDownloads(5)
        s.setAutoDeleteRead(true); s.setAutoDeleteDelayDays(7)
        s.setSaveAsCbz(true); s.setDownloadFolderUri("content://dl")

        assertTrue(s.downloadOnlyWifi.first())
        assertEquals(5, s.parallelDownloads.first())
        assertTrue(s.autoDeleteRead.first())
        assertEquals(7, s.autoDeleteDelayDays.first())
        assertTrue(s.saveAsCbz.first())
        assertEquals("content://dl", s.downloadFolderUri.first())

        s.setDownloadFolderUri(null)
        assertNull("null musí klíč odebrat", s.downloadFolderUri.first())
    }

    // ── Aktualizace + notifikace ─────────────────────────────────────────────

    @Test
    fun `update interval and notification switches round-trip`() = runTest {
        val s = repository()
        assertEquals(12L, s.updateIntervalHours.first())
        assertTrue(s.notifyNewChapters.first())
        assertTrue(s.notifyDownloads.first())

        s.setUpdateIntervalHours(6)
        s.setNotifyNewChapters(false); s.setNotifyDownloads(false)

        assertEquals(6L, s.updateIntervalHours.first())
        assertFalse(s.notifyNewChapters.first())
        assertFalse(s.notifyDownloads.first())
    }

    // ── Proxy / image proxy / BYOK ───────────────────────────────────────────

    @Test
    fun `image proxy switch round-trip`() = runTest {
        val s = repository()
        assertFalse(s.imageProxyEnabled.first())
        s.setImageProxyEnabled(true)
        assertTrue(s.imageProxyEnabled.first())
    }

    @Test
    fun `proxy - default null, full set, clear removes everything`() = runTest {
        val s = repository()
        assertNull(s.proxy.first())

        s.setProxy(StoredProxy("SOCKS5", "10.0.0.1", 1080, "joe"))
        val stored = s.proxy.first()
        assertEquals(StoredProxy("SOCKS5", "10.0.0.1", 1080, "joe"), stored)

        s.setProxy(StoredProxy("HTTP", "10.0.0.2", 8080, null))
        val noUser = s.proxy.first()
        assertNull("proxy bez uživatele nemá smět zůstat staré jméno", noUser?.user)

        s.setProxy(null)
        assertNull(s.proxy.first())
    }

    @Test
    fun `byok config round-trip`() = runTest {
        val s = repository()
        assertFalse(s.byokEnabled.first())
        assertEquals("", s.byokBaseUrl.first())
        assertEquals("", s.byokModel.first())

        s.setByokEnabled(true); s.setByokBaseUrl("http://localhost:1234/v1"); s.setByokModel("llama")

        assertTrue(s.byokEnabled.first())
        assertEquals("http://localhost:1234/v1", s.byokBaseUrl.first())
        assertEquals("llama", s.byokModel.first())
    }

    // ── Zdroje ───────────────────────────────────────────────────────────────

    @Test
    fun `favorite sources toggle adds and removes`() = runTest {
        val s = repository()
        assertTrue(s.favoriteSourceIds.first().isEmpty())

        s.toggleFavoriteSource("mangadex"); s.toggleFavoriteSource("comick")

        assertEquals(setOf("mangadex", "comick"), s.favoriteSourceIds.first())

        s.toggleFavoriteSource("mangadex")
        assertEquals(setOf("comick"), s.favoriteSourceIds.first())
    }

    @Test
    fun `source domain overrides - set, multi-source, per-source and last removal`() = runTest {
        val s = repository()
        assertTrue(s.sourceDomainOverrides.first().isEmpty())

        s.setSourceDomainOverride("mangadex", "md.example.com")
        s.setSourceDomainOverride("comick", "ck.example.com")
        assertEquals(
            mapOf("mangadex" to "md.example.com", "comick" to "ck.example.com"),
            s.sourceDomainOverrides.first(),
        )

        s.setSourceDomainOverride("mangadex", null)
        assertEquals(mapOf("comick" to "ck.example.com"), s.sourceDomainOverrides.first())

        s.setSourceDomainOverride("comick", null)
        assertTrue("poslední odebraná doména musí smazat celý klíč", s.sourceDomainOverrides.first().isEmpty())
    }

    @Test
    fun `domain overrides codec ignores malformed lines`() = runTest {
        val raw = "ok\tgood.example.com\nnoTab\ntabAtEnd\t\n\temptyKey\nsecond\ttwo.example.com"
        val decoded = decodeDomainOverrides(raw)
        assertEquals(mapOf("ok" to "good.example.com", "second" to "two.example.com"), decoded)
        assertEquals(raw.split("\n").filter { it.startsWith("ok\t") || it.startsWith("second\t") }.joinToString("\n"), encodeDomainOverrides(decoded))
    }

    // ── ComicK Aktualizace preferences ───────────────────────────────────────

    @Test
    fun `comick updates preferences - defaults and round-trip`() = runTest {
        val s = repository()
        assertEquals(setOf("jp", "kr", "cn", "others"), s.comickUpdatesCountries.first())
        assertEquals(setOf("0", "1", "2", "3", "4"), s.comickUpdatesDemographics.first())
        assertTrue("mature opt-in výchozí prázdný", s.comickUpdatesMatureFlags.first().isEmpty())

        s.setComickUpdatesCountries(setOf("jp", "kr"))
        s.setComickUpdatesDemographics(setOf("1"))
        s.setComickUpdatesMatureFlags(setOf("suggestive"))

        assertEquals(setOf("jp", "kr"), s.comickUpdatesCountries.first())
        assertEquals(setOf("1"), s.comickUpdatesDemographics.first())
        assertEquals(setOf("suggestive"), s.comickUpdatesMatureFlags.first())
    }

    // ── Záloha ───────────────────────────────────────────────────────────────

    @Test
    fun `backup settings round-trip`() = runTest {
        val s = repository()
        assertFalse(s.autoBackupEnabled.first())
        assertNull(s.backupFolderUri.first())

        s.setAutoBackupEnabled(true); s.setBackupFolderUri("content://backup")

        assertTrue(s.autoBackupEnabled.first())
        assertEquals("content://backup", s.backupFolderUri.first())

        s.setBackupFolderUri(null)
        assertNull(s.backupFolderUri.first())
    }

    // ── Soukromí ─────────────────────────────────────────────────────────────

    @Test
    fun `crash reporting defaults off and round-trips`() = runTest {
        val s = repository()
        assertFalse("crash reporting je opt-in", s.crashReporting.first())
        s.setCrashReporting(true)
        assertTrue(s.crashReporting.first())
    }

    // ── Onboarding / app mode ────────────────────────────────────────────────

    @Test
    fun `onboarding flag flips to done`() = runTest {
        val s = repository()
        assertFalse(s.onboardingCompleted.first())
        s.setOnboardingCompleted()
        assertTrue(s.onboardingCompleted.first())
    }

    @Test
    fun `app mode accepts all five modes`() = runTest {
        val s = repository()
        assertEquals(AppMode.SOURCES, s.appMode.first())
        for (mode in listOf(AppMode.COMICK, AppMode.NOVEL, AppMode.COMIC, AppMode.ADULT, AppMode.SOURCES)) {
            s.setAppMode(mode)
            assertEquals(mode, s.appMode.first())
        }
    }

    @Test
    fun `aggregated modes - toggles are independent, disabling active falls back`() = runTest {
        val s = repository()
        // Čerstvá instalace (appMode=SOURCES, klíč AGGREGATED_MODES chybí) = nic povoleno.
        assertEquals(emptySet<String>(), s.aggregatedModes.first())

        // Dva toggly zapnuté zároveň - vzájemně se nevylučují.
        s.setAggregatedModeEnabled(AppMode.COMICK, true)
        s.setAggregatedModeEnabled(AppMode.NOVEL, true)
        assertEquals(setOf(AppMode.COMICK, AppMode.NOVEL), s.aggregatedModes.first())
        // Zapnutí režimu ho rovnou aktivuje.
        assertEquals(AppMode.NOVEL, s.appMode.first())

        // Vypnutí aktivního režimu padne zpět na klasické zdroje, druhý zůstane povolený.
        s.setAggregatedModeEnabled(AppMode.NOVEL, false)
        assertEquals(setOf(AppMode.COMICK), s.aggregatedModes.first())
        assertEquals(AppMode.SOURCES, s.appMode.first())
    }

    @Test
    fun `aggregated modes - legacy install derives set from active appMode`() = runTest {
        // Stará instalace má jen APP_MODE, AGGREGATED_MODES se odvodí z ní -
        // aktivní režim musí být povolený, jinak by sheet nenabídl to, co běží.
        val ds = FakeDataStore()
        ds.edit { it[SettingsKeys.APP_MODE] = AppMode.COMIC }
        val s = SettingsRepository(ds)

        assertEquals(setOf(AppMode.COMIC), s.aggregatedModes.first())
    }

    @Test
    fun `aggregated modes - direct sheet selection enables mode on fresh install`() = runTest {
        // Čerstvá instalace nemá klíč AGGREGATED_MODES vůbec. Přímé ťapnutí na
        // viditelný režim v BrowseModeSheetu ho proto musí povolit, ne jen aktivovat.
        val s = repository()
        assertEquals(emptySet<String>(), s.aggregatedModes.first())

        s.setAppMode(AppMode.COMIC)

        assertEquals(setOf(AppMode.COMIC), s.aggregatedModes.first())
        assertEquals(AppMode.COMIC, s.appMode.first())
    }

    @Test
    fun `aggregated modes - setAppMode keeps active mode inside enabled set`() = runTest {
        val s = repository()
        s.setAggregatedModeEnabled(AppMode.NOVEL, true)

        // Jakýkoli volající (onboarding, deep link) nastaví aktivní režim, který
        // v povolené sadě chybí -> doplní se, aby stav nebyl nekonzistentní.
        s.setAppMode(AppMode.COMIC)
        assertEquals(setOf(AppMode.NOVEL, AppMode.COMIC), s.aggregatedModes.first())
        assertEquals(AppMode.COMIC, s.appMode.first())
    }

    @Test
    fun `aggregated modes - sources and unknown values are ignored`() = runTest {
        val s = repository()
        s.setAggregatedModeEnabled(AppMode.SOURCES, true)
        s.setAggregatedModeEnabled("bogus-mode", true)
        assertTrue(s.aggregatedModes.first().isEmpty())
    }

    @Test
    fun `aggregated modes - revoking 18+ confirmation disables adult mode and resets active mode`() = runTest {
        val s = repository()
        s.setAggregatedModeEnabled(AppMode.COMICK, true)
        s.setAggregatedModeEnabled(AppMode.ADULT, true)
        assertEquals(setOf(AppMode.COMICK, AppMode.ADULT), s.aggregatedModes.first())
        assertEquals(AppMode.ADULT, s.appMode.first())

        s.setAdultConfirmed(false)

        assertEquals(setOf(AppMode.COMICK), s.aggregatedModes.first())
        assertEquals(AppMode.SOURCES, s.appMode.first())
    }

    // ── Hledání ──────────────────────────────────────────────────────────────

    @Test
    fun `saved searches - newest first, no duplicates, capped at ten, removable`() = runTest {
        val s = repository()
        assertTrue(s.savedSearches.first().isEmpty())

        s.addSavedSearch("one piece"); s.addSavedSearch("berserk")
        assertEquals(listOf("berserk", "one piece"), s.savedSearches.first())

        s.addSavedSearch("one piece")
        assertEquals("duplicita se nepřidá", listOf("berserk", "one piece"), s.savedSearches.first())

        repeat(12) { s.addSavedSearch("q$it") }
        assertEquals(10, s.savedSearches.first().size)

        s.removeSavedSearch("q11")
        assertFalse(s.savedSearches.first().contains("q11"))
        assertEquals(9, s.savedSearches.first().size)
    }

    @Test
    fun `comick search history - re-query moves to front, capped, removable`() = runTest {
        val s = repository()
        assertTrue(s.comickSearchHistory.first().isEmpty())

        s.addComickSearchHistory("a"); s.addComickSearchHistory("b")
        assertEquals(listOf("b", "a"), s.comickSearchHistory.first())

        s.addComickSearchHistory("a")
        assertEquals("opakovaný dotaz skočí dopředu", listOf("a", "b"), s.comickSearchHistory.first())

        repeat(12) { s.addComickSearchHistory("h$it") }
        assertEquals(10, s.comickSearchHistory.first().size)

        s.removeComickSearchHistory("h11")
        assertFalse(s.comickSearchHistory.first().contains("h11"))
    }

    // ── Statistiky čtení ─────────────────────────────────────────────────────

    @Test
    fun `reading time accumulates total and today`() = runTest {
        val s = repository()
        assertEquals(0L, s.totalReadingTimeMs.first())
        assertEquals(0L, s.todayReadingTimeMs.first())

        s.addReadingTime(60_000); s.addReadingTime(30_000)

        assertEquals(90_000L, s.totalReadingTimeMs.first())
        assertEquals("stejný den se sčítá", 90_000L, s.todayReadingTimeMs.first())
    }

    @Test
    fun `today reading time is zero when stored day is yesterday`() = runTest {
        val ds = FakeDataStore()
        ds.edit { prefs ->
            prefs[SettingsKeys.DAILY_READING_DAY] = java.time.LocalDate.now().minusDays(1).toString()
            prefs[SettingsKeys.DAILY_READING_TIME] = 45_000L
        }
        val s = SettingsRepository(ds)

        assertEquals("včerejší čas se do dneška nepočítá", 0L, s.todayReadingTimeMs.first())
    }

    // ── Streak ───────────────────────────────────────────────────────────────

    @Test
    fun `reading streak - first read starts at one`() = runTest {
        val s = repository()
        s.updateReadingStreak()
        assertEquals(1, s.readingStreak.first())
    }

    @Test
    fun `reading streak - same day does not increment`() = runTest {
        val ds = FakeDataStore()
        ds.edit { prefs ->
            prefs[SettingsKeys.LAST_READ_DATE] = java.time.LocalDate.now().toString()
            prefs[SettingsKeys.READING_STREAK_DAYS] = 5
        }
        val s = SettingsRepository(ds)
        s.updateReadingStreak()
        assertEquals(5, s.readingStreak.first())
    }

    @Test
    fun `reading streak - consecutive day increments`() = runTest {
        val ds = FakeDataStore()
        ds.edit { prefs ->
            prefs[SettingsKeys.LAST_READ_DATE] = java.time.LocalDate.now().minusDays(1).toString()
            prefs[SettingsKeys.READING_STREAK_DAYS] = 5
        }
        val s = SettingsRepository(ds)
        s.updateReadingStreak()
        assertEquals(6, s.readingStreak.first())
    }

    @Test
    fun `reading streak - gap resets to one`() = runTest {
        val ds = FakeDataStore()
        ds.edit { prefs ->
            prefs[SettingsKeys.LAST_READ_DATE] = java.time.LocalDate.now().minusDays(4).toString()
            prefs[SettingsKeys.READING_STREAK_DAYS] = 9
        }
        val s = SettingsRepository(ds)
        s.updateReadingStreak()
        assertEquals(1, s.readingStreak.first())
    }

    // ── Sync / knihovna interní stav ─────────────────────────────────────────

    @Test
    fun `pending removed manga ids add and clear subset`() = runTest {
        val s = repository()
        assertTrue(s.pendingRemovedMangaIds.first().isEmpty())

        s.addPendingRemovedMangaId("m1"); s.addPendingRemovedMangaId("m2"); s.addPendingRemovedMangaId("m1")
        assertEquals(setOf("m1", "m2"), s.pendingRemovedMangaIds.first())

        s.clearPendingRemovedMangaIds(setOf("m1"))
        assertEquals(setOf("m2"), s.pendingRemovedMangaIds.first())
    }

    @Test
    fun `local data owner and sync push timestamp round-trip`() = runTest {
        val s = repository()
        assertNull(s.localDataOwnerId.first())
        assertEquals(0L, s.syncLastChapterPushAt.first())
        assertEquals(0L, s.syncLastMangaPullSeq.first())
        assertEquals(0L, s.syncLastChapterPullSeq.first())
        assertTrue(s.syncPendingChapterMangaIds.first().isEmpty())

        s.setLocalDataOwnerId("user-7")
        s.setSyncLastChapterPushAt(123_456L)
        s.updateSyncPullState(mangaSeq = 42L, chapterSeq = 999L, pendingChapterMangaIds = setOf("m1", "m2"))

        assertEquals("user-7", s.localDataOwnerId.first())
        assertEquals(123_456L, s.syncLastChapterPushAt.first())
        assertEquals(42L, s.syncLastMangaPullSeq.first())
        assertEquals(999L, s.syncLastChapterPullSeq.first())
        assertEquals(setOf("m1", "m2"), s.syncPendingChapterMangaIds.first())

        s.resetSyncPullState()
        assertEquals(0L, s.syncLastMangaPullSeq.first())
        assertEquals(0L, s.syncLastChapterPullSeq.first())
        assertTrue(s.syncPendingChapterMangaIds.first().isEmpty())
    }

    @Test
    fun `anilist id map round-trip`() = runTest {
        val s = repository()
        assertEquals("{}", s.aniListIdMap.first())
        s.saveAniListIdMap("""{"a":1}""")
        assertEquals("""{"a":1}""", s.aniListIdMap.first())
    }

    @Test
    fun `new chapters counter adds and clears`() = runTest {
        val s = repository()
        assertEquals(0, s.newChaptersCount.first())
        s.addNewChapters(3); s.addNewChapters(2)
        assertEquals(5, s.newChaptersCount.first())
        s.clearNewChapters()
        assertEquals(0, s.newChaptersCount.first())
    }

    @Test
    fun `pending update download id set and cleared`() = runTest {
        val s = repository()
        assertNull(s.pendingUpdateDownloadId.first())
        s.setPendingUpdateDownloadId(42)
        assertEquals(42L, s.pendingUpdateDownloadId.first())
        s.setPendingUpdateDownloadId(null)
        assertNull("null musí klíč odebrat", s.pendingUpdateDownloadId.first())
    }

    // ── Vlastní obsah čtečky ─────────────────────────────────────────────────

    @Test
    fun `custom css, font url round-trip`() = runTest {
        val s = repository()
        assertEquals("", s.customCss.first())
        assertEquals("", s.customFontUrl.first())

        s.setCustomCss("body{color:red}"); s.setCustomFontUrl("https://f.example/font.ttf")

        assertEquals("body{color:red}", s.customCss.first())
        assertEquals("https://f.example/font.ttf", s.customFontUrl.first())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `unrelated preference writes do not re-emit unchanged theme flows`() = runTest {
        val s = repository()
        val themes = mutableListOf<String>()
        val glass = mutableListOf<Boolean>()
        val accents = mutableListOf<String>()

        val job1 = launch { s.theme.collect { themes += it } }
        val job2 = launch { s.glassStyle.collect { glass += it } }
        val job3 = launch { s.effectiveThemeAccent.collect { accents += it } }
        runCurrent()

        assertEquals(listOf(ThemeOption.SYSTEM), themes)
        assertEquals(listOf(true), glass)
        assertEquals(listOf(AccentOption.VIOLET), accents)

        // Unrelated high-frequency writes (reading timer, sync watermark, search history)
        s.addReadingTime(60_000L)
        s.setSyncLastChapterPushAt(123_456L)
        s.addComickSearchHistory("solo")
        runCurrent()

        assertEquals("theme must not re-emit on unrelated writes", 1, themes.size)
        assertEquals("glassStyle must not re-emit on unrelated writes", 1, glass.size)
        assertEquals("effectiveThemeAccent must not re-emit on unrelated writes", 1, accents.size)

        // Actual theme change still propagates immediately.
        s.setTheme(ThemeOption.DARK)
        runCurrent()
        assertEquals(listOf(ThemeOption.SYSTEM, ThemeOption.DARK), themes)

        job1.cancel()
        job2.cancel()
        job3.cancel()
    }

    @Test
    fun `privacy and security preferences round-trip with expected defaults`() = runTest {
        val s = repository()
        assertEquals(false, s.appLockEnabled.first())
        assertEquals(true, s.appLockBiometric.first())
        assertEquals(0, s.appLockTimeoutSec.first())
        assertEquals(ScreenshotPolicy.ALLOW, s.screenshotPolicy.first())
        assertEquals(false, s.globalIncognito.first())
        assertEquals(AutoIncognitoNsfw.OFF, s.autoIncognitoNsfw.first())

        s.setAppLockEnabled(true)
        s.setAppLockBiometric(false)
        s.setAppLockTimeoutSec(60)
        s.setScreenshotPolicy(ScreenshotPolicy.BLOCK_INCOGNITO)
        s.setGlobalIncognito(true)
        s.setAutoIncognitoNsfw(AutoIncognitoNsfw.ASK)

        assertEquals(true, s.appLockEnabled.first())
        assertEquals(false, s.appLockBiometric.first())
        assertEquals(60, s.appLockTimeoutSec.first())
        assertEquals(ScreenshotPolicy.BLOCK_INCOGNITO, s.screenshotPolicy.first())
        assertEquals(true, s.globalIncognito.first())
        assertEquals(AutoIncognitoNsfw.ASK, s.autoIncognitoNsfw.first())

        // Negative timeout coerces to 0 (immediate lock).
        s.setAppLockTimeoutSec(-10)
        assertEquals(0, s.appLockTimeoutSec.first())
    }

    @Test
    fun `wave 3 reader upgrade preferences round-trip and coerce ranges`() = runTest {
        val s = repository()
        assertEquals("", s.readerColorFilter.first())
        assertEquals(emptyMap<String, String>(), s.mangaColorFilterOverrides.first())
        assertEquals(1.0f, s.autoScrollSpeed.first(), 0.001f)
        assertEquals(6, s.autoScrollPageIntervalSec.first())
        assertEquals("", s.longTapZoneGrid.first())

        s.setReaderColorFilter("e=1;b=0.1;c=1.2;i=0;g=0;w=0.5")
        s.setMangaColorFilterOverride("src::m1", "e=1;b=0.0;c=1.0;i=1;g=0;w=0.0")
        s.setAutoScrollSpeed(2.5f)
        s.setAutoScrollPageIntervalSec(12)
        s.setLongTapZoneGrid("NONE,NONE,NONE,NONE,TOGGLE_BOOKMARK,NONE,NONE,NONE,NONE")

        assertEquals("e=1;b=0.1;c=1.2;i=0;g=0;w=0.5", s.readerColorFilter.first())
        assertEquals("e=1;b=0.0;c=1.0;i=1;g=0;w=0.0", s.mangaColorFilterOverrides.first()["src::m1"])
        assertEquals(2.5f, s.autoScrollSpeed.first(), 0.001f)
        assertEquals(12, s.autoScrollPageIntervalSec.first())
        assertTrue(s.longTapZoneGrid.first().contains("TOGGLE_BOOKMARK"))

        s.setMangaColorFilterOverride("src::m1", null)
        assertEquals(emptyMap<String, String>(), s.mangaColorFilterOverrides.first())

        s.setAutoScrollSpeed(99f)
        s.setAutoScrollPageIntervalSec(1)
        assertEquals(3.0f, s.autoScrollSpeed.first(), 0.001f)
        assertEquals(2, s.autoScrollPageIntervalSec.first())
    }
}
