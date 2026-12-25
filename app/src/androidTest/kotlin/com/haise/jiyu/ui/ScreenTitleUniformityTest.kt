package com.haise.jiyu.ui

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.haise.jiyu.MainActivity
import com.haise.jiyu.R
import com.haise.jiyu.data.db.AppDatabase
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import javax.inject.Inject
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Regresni straz jednotne polohy titulku hlavnich tabu (pozadavek uzivatele
 * 2026-12-25: "nadpisy vlevo nahore jsou pokazde polozene jinak i jinaci velikosti -
 * chci stejnou polohu, stejne misto"). Historicky se titulky opravovaly odhadem
 * per-obrazovku a divergence se vracela, protoze nic nemerilo vysledek napric taby.
 *
 * Test cte pozici titulkoveho textu na kazdem z 5 hlavnich tabu a assertuje, ze
 * levy okraj (x), horni okraj (y) i vyska jsou napric taby identicke v ramci
 * male tolerance (antialiasing/sub-pixel rounding). Knihovna zobrazuje brand "JIYU"
 * misto nazvu tabu - geometrie ale musi byt stejna jako vsude.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class ScreenTitleUniformityTest {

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
    lateinit var db: AppDatabase

    @Before
    fun setUp() {
        hiltRule.inject()
        // Stejny duvod jako v ScreenCanvasUniformityTest - seed z perf testu nesmi
        // ovlivnit stav obrazovek.
        db.openHelper.writableDatabase.execSQL("UPDATE manga SET inLibrary = 0")
    }

    private fun text(resId: Int): String = composeRule.activity.getString(resId)

    private data class TitleMetrics(val x: Float, val y: Float, val height: Float)

    @Test
    fun mainTabTitlesSharePositionAndSize() {
        // (tab label, title text) - Knihovna zobrazuje brand JIYU
        val tabs = listOf(
            text(R.string.main_screen_tab_library) to "JIYU",
            text(R.string.main_screen_tab_list) to text(R.string.mylist_title),
            text(R.string.main_screen_tab_browse) to text(R.string.browse_title),
            text(R.string.main_screen_tab_updates) to text(R.string.activity_heading),
            text(R.string.main_screen_tab_settings) to text(R.string.settings_title),
        )
        val metrics = LinkedHashMap<String, TitleMetrics>()
        for ((tab, title) in tabs) {
            composeRule.onNodeWithText(tab).performClick()
            composeRule.waitForIdle()
            Thread.sleep(700)
            composeRule.waitForIdle()
            // Text titulku se muze shodovat s textem dock tabu (Prochazet, Nastaveni) -
            // z vsech shod bereme nejvyssi uzel (titulek je vzdy nahore, dock dole).
            val bounds = composeRule.onAllNodesWithText(title)
                .fetchSemanticsNodes()
                .map { node -> node.boundsInRoot }
                .minByOrNull { rect -> rect.top }
            assertTrue("title '$title' not found on tab '$tab'", bounds != null)
            metrics[tab] = TitleMetrics(bounds!!.left, bounds.top, bounds.bottom - bounds.top)
        }
        val reference = metrics.values.first()
        val tolerance = 4f // px - subpixel rounding napric fonty/texty
        val failures = StringBuilder()
        for ((tab, m) in metrics) {
            if (kotlin.math.abs(m.x - reference.x) > tolerance ||
                kotlin.math.abs(m.y - reference.y) > tolerance ||
                kotlin.math.abs(m.height - reference.height) > tolerance
            ) {
                failures.append("$tab: x=${m.x} y=${m.y} h=${m.height} vs ref x=${reference.x} y=${reference.y} h=${reference.height}; ")
            }
        }
        val dump = metrics.entries.joinToString("\n") { (t, m) -> "$t: x=${m.x} y=${m.y} h=${m.height}" }
        assertTrue("main tab titles diverge in position/size: $failures\n$dump", failures.isEmpty())
    }
}
