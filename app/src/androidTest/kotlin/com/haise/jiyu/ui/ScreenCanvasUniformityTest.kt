package com.haise.jiyu.ui

import androidx.compose.ui.test.hasText
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
 * Regresní stráž pozadí obrazovek ("black bars / seams" se uživately vracely 3x).
 *
 * Co hlídá a proč:
 *  1. ŽÁDNÉ HORIZONTÁLNÍ ŠVY v margin zónách. Karty/obsah mají horizontální odsazení,
 *     takže úzký sloupec u levého okraje (x < 2 % šířky) obsah NIKDY nevyplní - je tam
 *     čisté platno. Jakýkoli per-screen band/scrim/gradient sahající od kraje ke kraji
 *     se v něm projeví jako skok jasu mezi sousedními řádky. Plynulý vertikální gradient
 *     screenCanvas skoky nedělá (drift ~1/765 na řádek), tvrdý šev ano.
 *  2. JEDNOTNÉ PLÁTNO NAPŘÍČ TABY. Všechny hlavní taby musí sdílet stejný canvas
 *     profil - když si některá obrazovka začne malovat vlastní pozadí (stalo se:
 *     LibraryScreen měl vlastní LibraryGlass gradient), jas marginů se při přepnutí
 *     tabu změní a uživatel to vnímá jako "pruh se vrátil".
 *
 * Dock zóna (spodních ~13 % výšky) se z měření vynechává - plovoucí dock je legitimní
 * prvek sahající do marginů. Reader a onboarding se záměrně netestují (jiný režim pozadí).
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class ScreenCanvasUniformityTest {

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
        // Perf testy (LibraryPerfTest apod.) seeduji 1000+ titulu do sdilene jiyu.db a po
        // sobe neuklidí - bez wipe je MyList zaplneny a jeho radky/covery zasahuji do
        // mereneho margin pasu (reprodukovano lokalne: byte-identicka cisla s CI failure
        // - List seams y=1048/1516, spread 127 v y=0.8). Canvas test proto meri prazdny
        // stav: maximalne exponovane platno a nezavislost na poradi testu v suite.
        // Zapis jde pres Hilt singleton = stejnou instanci jako appka, takze Room
        // invalidace okamzite prekresli UI do empty stavu.
        db.openHelper.writableDatabase.execSQL("UPDATE manga SET inLibrary = 0")
    }

    private fun text(resId: Int): String = composeRule.activity.getString(resId)

    private data class ScanResult(
        val jumps: List<Pair<Int, Int>>, // (y, delta) tvrdých švů v marginu
        val profile: Map<Double, Int>,   // relativní y (0-1) -> jas marginu
        val asciiMap: String,            // luminanční mapa screenshotu pro diagnostiku
    )

    /**
     * Luminační mapa screenshotu jako hex-grid (0-F po 48/765 jasu, řádek = pás výšky).
     * Souborová cesta pro screenshoty je na API 34 emulatoru strukturálně mrtvá
     * (scoped storage schová i shellu), takže diagnostika cestuje přímo v textu
     * assertionu - 24x36 buněk staci k identifikaci prekryvu/obsahu v marginach.
     */
    private fun asciiLumMap(bitmap: android.graphics.Bitmap): String {
        val cols = 24; val rows = 36
        val cw = bitmap.width / cols; val rh = bitmap.height / rows
        val sb = StringBuilder()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                var sum = 0; var n = 0
                for (dy in 0 until rh step rh.coerceAtLeast(1) / 2 + 1) {
                    for (dx in 0 until cw step cw.coerceAtLeast(1) / 2 + 1) {
                        val p = bitmap.getPixel(c * cw + dx, r * rh + dy)
                        sum += ((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)
                        n++
                    }
                }
                val v = if (n > 0) sum / n else 0
                sb.append("0123456789ABCDEF"[(v * 15 / 765).coerceIn(0, 15)])
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    /** Jas (součet RGB) margin sloupce v řádce - průměr přes několik sub-pixel vzorků. */
    private fun scan(tabLabel: String): ScanResult {
        // Capture hlavniho compose okna (ne framebufferu!): framebuffer systemoveho
        // screenshotu obsahuje SYSTEM overlaye (immersive-mode "Got it" hint na cerstvych
        // zarizenich, status bar glyphs) i app dialogy (CF challenge) - vsechno cizi pixely
        // nezavisle na canvasu, ktere test znehodnoti. Compose Popup/Dialog okna jsou
        // separatni windowy, takze capture hlavniho okna je cisty: jen app canvas.
        // Rootu je typicky vic (popup windowy) - vybere se nejvetsi (fullscreen hlavni).
        val interactions = composeRule.onAllNodes(isRoot())
        val nodes = interactions.fetchSemanticsNodes()
        var bestIdx = 0
        var bestArea = 0f
        nodes.forEachIndexed { i, n ->
            val area = n.boundsInRoot.width * n.boundsInRoot.height
            if (area > bestArea) {
                bestArea = area
                bestIdx = i
            }
        }
        val bitmap = interactions[bestIdx].captureToImage().asAndroidBitmap()

        val w = bitmap.width
        val h = bitmap.height
        val xs = listOf(
            (w * 0.004f).toInt().coerceAtLeast(1),
            (w * 0.010f).toInt().coerceAtLeast(2),
            (w * 0.016f).toInt().coerceAtLeast(3),
        )
        fun marginLum(y: Int): Int {
            var sum = 0
            for (x in xs) {
                val c = bitmap.getPixel(x, y)
                sum += ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
            }
            return sum / xs.size
        }
        val dockZoneStart = (h * 0.87f).toInt()
        val jumps = mutableListOf<Pair<Int, Int>>()
        var prev = marginLum(0)
        var y = 2
        while (y < dockZoneStart) {
            val v = marginLum(y)
            if (kotlin.math.abs(v - prev) > 18) {
                jumps.add(y to v - prev)
            }
            prev = v
            y += 2
        }
        val profile = linkedMapOf<Double, Int>()
        for (frac in listOf(0.02, 0.2, 0.5, 0.8)) {
            profile[frac] = marginLum((h * frac).toInt())
        }
        return ScanResult(jumps, profile, asciiLumMap(bitmap))
    }

    private fun openTab(labelRes: Int) {
        composeRule.onNodeWithText(text(labelRes)).performClick()
        composeRule.waitForIdle()
        // animace přechodu + případný doscroll - počkat na ustálení
        Thread.sleep(700)
        composeRule.waitForIdle()
    }

    private val tabResolvers = listOf(
        R.string.main_screen_tab_library,
        R.string.main_screen_tab_list,
        R.string.main_screen_tab_browse,
        R.string.main_screen_tab_updates,
        R.string.main_screen_tab_settings,
    )

    @Test
    fun marginsHaveNoHorizontalSeamsOnMainTabs() {
        val failures = StringBuilder()
        val maps = StringBuilder()
        for (tabRes in tabResolvers) {
            openTab(tabRes)
            val scan = scan(text(tabRes))
            maps.append('\n').append(text(tabRes)).append(':').append('\n').append(scan.asciiMap)
            if (scan.jumps.isNotEmpty()) {
                failures.append(text(tabRes)).append(": seams at ")
                    .append(scan.jumps.take(4).joinToString { "y=${it.first}(d${it.second})" })
                    .append("; ")
            }
        }
        assertTrue(
            "horizontal seam artifacts in screen margins: $failures\n$maps",
            failures.isEmpty(),
        )
    }

    @Test
    fun mainTabsShareUniformCanvasProfile() {
        val profiles = mutableMapOf<String, Map<Double, Int>>()
        val maps = StringBuilder()
        for (tabRes in tabResolvers) {
            openTab(tabRes)
            val scan = scan(text(tabRes))
            profiles[text(tabRes)] = scan.profile
            maps.append('\n').append(text(tabRes)).append(':').append('\n').append(scan.asciiMap)
        }
        val failures = StringBuilder()
        for (frac in listOf(0.02, 0.2, 0.5, 0.8)) {
            val values = profiles.map { it.key to (it.value[frac] ?: 0) }
            val min = values.minOf { it.second }
            val max = values.maxOf { it.second }
            if (max - min > 10) {
                failures.append("y=$frac spread ${max - min} (")
                    .append(values.joinToString { "${it.first}=${it.second}" })
                    .append("); ")
            }
        }
        assertTrue(
            "main tabs diverge in canvas background profile: $failures\n$maps",
            failures.isEmpty(),
        )
    }
}
