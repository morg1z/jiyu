package com.haise.jiyu.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.haise.jiyu.MainActivity
import com.haise.jiyu.R
import com.haise.jiyu.settings.DockStyle
import com.haise.jiyu.settings.SettingsRepository
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import javax.inject.Inject

/**
 * Regresni straz pozadavku uzivatele 2026-12-25: "nesmi se stat nikde, ze polozka
 * zustane schovana pod dockem - vzdy musim byt schopen sjet tak, aby dock byl
 * na spodu kde konci policka". Historie: kopirovane hardcoded "96dp + navBottom"
 * paddingy nesedely na zadnou variantu docku, pak centralni LocalDockClearance
 * mereni - ale nikdy nebyl test, ktery overi VYSLEDEK na konci skutecneho seznamu.
 *
 * Test sjede Prochazet (jedinny zarucene naplneny seznam na cerstve instalaci -
 * registry zdroju je staticke) az na konec a assertuje, ze spodni hrana posledni
 * obsahove polozky je NAD horni hranou docku - tedy ze obsah pri maximalnim
 * scrollu konci nad dokem a nic nezustava schovane pod nim.
 *
 * Poznamka k overlayum: v polovine scrollu obsah pod dokem videt JE (overlay
 * efekt je zadany design) - proto se meri az po najeti na uplny konec seznamu.
 * Validace (2026-12-25, emulator): negativni kontrola s paddingem 8.dp misto
 * dockContentBottomPadding() selhala presne na teto aserci (bottom=2379 vs dock
 * top ~2186, posledni polozka Oasis Translations pod dokem = reprodukce hlaseneho
 * bugu), se spravnym paddingem prochazi.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class DockEndClearanceTest {

    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

    @get:Rule(order = 1)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 2)
    val onboardingRule = OnboardingCompletedRule()

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @After
    fun tearDown() {
        runBlocking {
            settingsRepository.setDockStyle(DockStyle.AUTO)
            settingsRepository.setGlassStyle(true)
        }
    }

    private fun text(resId: Int): String = composeRule.activity.getString(resId)

    @Test
    fun lastBrowseItemClearsDockAtMaxScroll() {
        runBlocking {
            settingsRepository.setGlassStyle(true)
            settingsRepository.setDockStyle(DockStyle.PILL)
        }
        assertBrowseLastItemClearsDock()
    }

    @Test
    fun lastBrowseItemClearsClassicDockAtMaxScroll() {
        runBlocking {
            settingsRepository.setGlassStyle(true)
            settingsRepository.setDockStyle(DockStyle.CLASSIC)
        }
        assertBrowseLastItemClearsDock()
    }

    private fun assertBrowseLastItemClearsDock() {
        composeRule.waitForIdle()
        composeRule.onNodeWithText(text(R.string.main_screen_tab_browse)).performClick()
        composeRule.waitForIdle()
        Thread.sleep(1500)
        composeRule.waitForIdle()

        // Pripadny feature-tip sheet pri prvnim vstupu na Prochazet odklepnout
        // (prekryva obsah a kazil by mereni) - na cerstvych CI emulatorech se ukazuje vzdy.
        for (label in listOf("Rozumím", "Got it")) {
            val tips = composeRule.onAllNodesWithText(label).fetchSemanticsNodes()
            if (tips.isNotEmpty()) {
                composeRule.onAllNodesWithText(label)[0].performClick()
                composeRule.waitForIdle()
            }
        }
        // Viditelny CF dialog z background fetchu (modalni, obsahuje "Zavřít"/"Close") -
        // zavrit, jinak jeho texty zkontaminuji scan obsahu. Neviditelny solver overlay
        // do compose semantiky nepromita zadny text, takze nemeri vubec.
        for (label in listOf("Zavřít", "Close")) {
            val nodes = composeRule.onAllNodesWithText(label).fetchSemanticsNodes()
            if (nodes.isNotEmpty()) {
                composeRule.onAllNodesWithText(label)[0].performClick()
                composeRule.waitForIdle()
            }
        }

        // Deterministicka navigace na konec: lazy kontejner implementuje ScrollToIndex
        // semantics akci. Pocet polozek zjistime z chybove hlasky out-of-bounds probe
        // (hlaska obsahuje presny rozsah), pak scrollneme na posledni index primo -
        // zadne flaky swipy bez momenta.
        val scrollable = composeRule.onAllNodes(androidx.compose.ui.test.hasScrollToIndexAction())[0]
        var lastIndex = -1
        try {
            scrollable.performScrollToIndex(1 shl 20)
        } catch (e: Exception) {
            // out-of-bounds probe hazei IllegalArgumentException s presnym rozsahem
            // ve zprave "[0, N)" - jediny pristupny zdroj poctu polozek bez internich tagu
            val m = Regex("""\[0, (\d+)\)""").find(e.message.orEmpty())
            if (m != null) lastIndex = m.groupValues[1].toInt() - 1
        }
        assertTrue("could not determine browse item count for scroll-to-end", lastIndex > 0)
        scrollable.performScrollToIndex(lastIndex)
        composeRule.waitForIdle()
        Thread.sleep(600)
        composeRule.waitForIdle()
        // jeste jeden doklep na uplny konec - posledni index muze byt v horizontu
        // s ostatky predchozich radku, proto assertujeme az po ustaleni
        composeRule.waitForIdle()

        // Skutecna horni hrana docku primo z obaloveho kontejneru (bez aproximace
        // z tab labelu, kde mergeDescendants vraci uz horni hranu celeho tabu).
        val dockTop = composeRule.onNodeWithTag("main_dock_container")
            .fetchSemanticsNode().boundsInRoot.top

        // Nejvyssi spodni hrana obsahu: skenujeme POUZE podstrom scroll kontejneru.
        // Scan celeho root stromu je nekorektni - dock chrome (tab labely, badge
        // neprectenych aktualizaci "99+Aktivita" apod.) je text taky a textove
        // exkluze nepostacuji, protoze badge kompozit neni exact-match tab labelu
        // (v CI to failovalo: perf testy naseeduji databazi, badge existuje a scan
        // ho reportoval jako "content" bottom=2360). Dock neni potomkem scroll
        // kontejneru, takze podstromova exkluze kontaminaci vylucuje konstrukcne.
        var lowestContentBottom = 0f
        var lowestLabel = ""
        val scrollableNode = scrollable.fetchSemanticsNode()
        val stack = ArrayDeque(listOf(scrollableNode))
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val txt = if (node.config.contains(SemanticsProperties.Text)) {
                node.config[SemanticsProperties.Text].joinToString("") { t -> t.text }
            } else ""
            if (txt.length > 4) {
                val b = node.boundsInRoot
                if (b.bottom > lowestContentBottom) {
                    lowestContentBottom = b.bottom
                    lowestLabel = txt.take(30)
                }
            }
            node.children.forEach { c -> stack.addLast(c) }
        }

        assertTrue(
            "content must end above dock at max scroll: lowest content '$lowestLabel' " +
                "bottom=$lowestContentBottom vs dock top=$dockTop",
            lowestContentBottom < dockTop,
        )
    }

    @Test
    fun lastSettingsItemClearsPillDockAtMaxScroll() {
        runBlocking {
            settingsRepository.setGlassStyle(true)
            settingsRepository.setDockStyle(DockStyle.PILL)
        }
        assertSettingsAboutClearsDock(expectMinDockHeightDp = null)
    }

    @Test
    fun lastSettingsItemClearsClassicDockAtMaxScroll() {
        runBlocking {
            settingsRepository.setGlassStyle(true)
            settingsRepository.setDockStyle(DockStyle.CLASSIC)
        }
        // Klasicky dock musi byt o neco vyssi nez drivejsich 52dp (>= 64dp vcetne linky/paddingu).
        assertSettingsAboutClearsDock(expectMinDockHeightDp = 64f)
    }

    @Test
    fun classicSettingsShowsGroupedSectionsAndClearsClassicDock() {
        runBlocking {
            settingsRepository.setGlassStyle(false)
            settingsRepository.setDockStyle(DockStyle.CLASSIC)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(text(R.string.main_screen_tab_settings)).performClick()
        composeRule.waitForIdle()

        // Klasické nastavení má identické skupinové rozložení jako Glass (GlassHeading sekce Prostředí, Knihovna a data, Další).
        assertTrue(
            "Classic settings must render Environment section header",
            composeRule.onAllNodesWithText(text(R.string.settings_environment), ignoreCase = true).fetchSemanticsNodes().isNotEmpty(),
        )
        assertSettingsAboutClearsDock(expectMinDockHeightDp = 64f, alreadyOnSettings = true)
    }

    private fun assertSettingsAboutClearsDock(
        expectMinDockHeightDp: Float?,
        alreadyOnSettings: Boolean = false,
    ) {
        composeRule.waitForIdle()
        if (!alreadyOnSettings) {
            composeRule.onNodeWithText(text(R.string.main_screen_tab_settings)).performClick()
            composeRule.waitForIdle()
        }

        // Scroll az na uplny konec nastaveni (maxValue).
        composeRule.onNodeWithTag("settings_scroll")
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        composeRule.waitForIdle()

        val dockBounds = composeRule.onNodeWithTag("main_dock_container")
            .fetchSemanticsNode().boundsInRoot
        assertTrue("dock must be laid out with non-zero height", dockBounds.height > 0f)
        if (expectMinDockHeightDp != null) {
            val minPx = expectMinDockHeightDp * composeRule.activity.resources.displayMetrics.density
            assertTrue(
                "classic dock height ${dockBounds.height}px should be >= ${minPx}px (${expectMinDockHeightDp}dp)",
                dockBounds.height >= minPx,
            )
        }

        // Klikaci Row slucuje potomky, takze aboutRowBounds pokryva cely radek vcetne paddingu.
        val aboutRowBounds = composeRule.onNodeWithText(text(R.string.settings_main_about_title))
            .fetchSemanticsNode().boundsInRoot
        val aboutSubtitleBounds = composeRule.onNodeWithText(
            text(R.string.settings_main_about_subtitle),
            useUnmergedTree = true,
        ).fetchSemanticsNode().boundsInRoot

        assertTrue(
            "About row bottom=${aboutRowBounds.bottom} must sit above dock top=${dockBounds.top}",
            aboutRowBounds.bottom < dockBounds.top,
        )
        assertTrue(
            "About subtitle bottom=${aboutSubtitleBounds.bottom} must sit above dock top=${dockBounds.top}",
            aboutSubtitleBounds.bottom < dockBounds.top,
        )
    }
}
