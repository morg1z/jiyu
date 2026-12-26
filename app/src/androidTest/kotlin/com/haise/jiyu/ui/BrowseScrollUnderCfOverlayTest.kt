package com.haise.jiyu.ui

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.haise.jiyu.MainActivity
import com.haise.jiyu.R
import com.haise.jiyu.source.interceptor.CloudflareChallengeBridge
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * UI-06 regresní guard (ověřeno na reálném SM-S948B):
 * Ověřuje, že reálné systémové dotykové swipy (`Instrumentation.sendPointerSync` přes
 * WindowManager) na obrazovce Procházet posunou seznam dolů i zpět nahoru v okamžiku,
 * kdy je nad aplikací fyzicky připojený celoobrazovkový neviditelný `SilentWebView` z
 * `CloudflareChallengeHost`.
 *
 * Během aktivního `SilentWebView` záměrně nevolá `fetchSemanticsNodes()` (jeho interní
 * `Espresso.onIdle()` se může dostat do livelocku s aktivním Chromium WebView); místo toho
 * přímo přes `decorView` ověří přítomnost a plné rozměry `SilentWebView` před i po dotyku
 * a výslednou pozici hlavičky přečte z Compose semantiky hned po odpojení překryvu.
 * Používá lokální `data:text/html` stránku, takže nevyžaduje externí síť.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class BrowseScrollUnderCfOverlayTest {

    @get:Rule(order = 0)
    val permissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

    @get:Rule(order = 1)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 2)
    val onboardingRule = OnboardingCompletedRule()

    @get:Rule(order = 3)
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Before
    fun setUp() = hiltRule.inject()

    private fun text(resId: Int): String = composeRule.activity.getString(resId)

    private fun sendWindowVerticalSwipe(fromYFrac: Float, toYFrac: Float, steps: Int = 22, durationMs: Long = 380L) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val decor = composeRule.activity.window.decorView
        val x = decor.width * 0.5f
        val y0 = decor.height * fromYFrac
        val y1 = decor.height * toYFrac
        val downTime = SystemClock.uptimeMillis()

        fun dispatch(action: Int, eventTime: Long, y: Float) {
            inst.runOnMainSync {
                val ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0).apply {
                    source = InputDevice.SOURCE_TOUCHSCREEN
                }
                try {
                    decor.dispatchTouchEvent(ev)
                } finally {
                    ev.recycle()
                }
            }
        }

        // Dispatch přímo do DecorView projde celým reálným Android ViewGroup stromem
        // (DecorView -> AndroidComposeView -> AndroidViewsHandler -> SilentWebView.dispatchTouchEvent
        // -> Compose LazyVerticalGrid), ale nespadne na API 34 emulátoru kvůli systémovému
        // oknu ImmersiveModeConfirmation (IllegalArgumentException: window not owned by uid).
        dispatch(MotionEvent.ACTION_DOWN, downTime, y0)
        val stepDelay = (durationMs / steps).coerceAtLeast(5L)
        for (i in 1..steps) {
            val t = i.toFloat() / steps
            val y = y0 + (y1 - y0) * t
            dispatch(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis(), y)
            SystemClock.sleep(stepDelay)
        }
        // Krátké podržení prstu na cíli před puštěním vynuluje rychlost flingu (deterministický
        // posun nezávislý na frikci zařízení a bez nárazu do horního EdgeEffect overscrollu).
        SystemClock.sleep(100)
        dispatch(MotionEvent.ACTION_MOVE, SystemClock.uptimeMillis(), y1)
        dispatch(MotionEvent.ACTION_UP, SystemClock.uptimeMillis(), y1)
    }

    /** Najde hlavičku „Procházet“ v horní polovině displeje (odliší ji od štítku ve spodním doku). */
    private fun browseHeaderTopY(): Float? {
        val halfH = composeRule.activity.resources.displayMetrics.heightPixels * 0.5f
        return composeRule.onAllNodesWithText(text(R.string.browse_title), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .map { it.boundsInRoot.top }
            .firstOrNull { it < halfH }
    }

    /** Vrátí `(width, height)` připojeného `SilentWebView` v `decorView`, nebo `null`, pokud žádný není. */
    private fun attachedSilentWebViewSize(): Pair<Int, Int>? {
        val result = AtomicReference<Pair<Int, Int>?>(null)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            fun find(view: View): WebView? {
                if (view is WebView && view.javaClass.simpleName == "SilentWebView" && view.isAttachedToWindow) {
                    return view
                }
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) {
                        find(view.getChildAt(i))?.let { return it }
                    }
                }
                return null
            }
            val wv = find(composeRule.activity.window.decorView)
            if (wv != null) result.set(wv.width to wv.height)
        }
        return result.get()
    }

    /** Posune Compose frame clock o jeden snímek bez blokujícího `Espresso.onIdle()`. */
    private fun pumpComposeFrame() {
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.mainClock.advanceTimeByFrame()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    /** Spustí skutečný `SilentWebView` překryv, provede [action] nad živým překryvem a čistě jej uvolní. */
    private fun withLiveSilentWebViewOverlay(action: () -> Unit) {
        val html = "<html><head><title>Just a moment...</title></head><body><div class='cf-turnstile'></div></body></html>"
        val dataUrl = "data:text/html;charset=utf-8," + Uri.encode(html)
        val cancelled = AtomicBoolean(false)
        val worker = thread(name = "cf-overlay-scroll-test") {
            CloudflareChallengeBridge.awaitUserSolve(
                url = dataUrl,
                host = "scroll-test.invalid",
                timeoutSeconds = 12L,
                isCancelled = { cancelled.get() },
            )
        }
        try {
            val mountDeadline = SystemClock.uptimeMillis() + 5_000L
            var size = attachedSilentWebViewSize()
            while ((size == null || size.first <= 0 || size.second <= 0) && SystemClock.uptimeMillis() < mountDeadline) {
                pumpComposeFrame()
                SystemClock.sleep(50)
                size = attachedSilentWebViewSize()
            }
            assertNotNull("SilentWebView must be physically attached to decorView", size)
            assertTrue(
                "SilentWebView must be full-screen (got $size)",
                size!!.first > 0 && size.second > 0,
            )
            // Nechat WebView dokončit úvodní layout/load, aby překryv běžel v ostrém stavu.
            SystemClock.sleep(400)

            action()

            assertNotNull(
                "SilentWebView must remain attached throughout real OS swipes",
                attachedSilentWebViewSize(),
            )
        } finally {
            cancelled.set(true)
            CloudflareChallengeBridge.pending.value?.let { CloudflareChallengeBridge.resolve(it.id, null) }
            worker.join(4_000)
            val detachDeadline = SystemClock.uptimeMillis() + 3_000L
            while (attachedSilentWebViewSize() != null && SystemClock.uptimeMillis() < detachDeadline) {
                pumpComposeFrame()
                SystemClock.sleep(50)
            }
        }
    }

    @Test
    fun browseScrollsWithRealOsSwipesWhileInvisibleCfWebViewIsActive() {
        composeRule.awaitText(text(R.string.library_search_placeholder))
        composeRule.onAllNodesWithText(text(R.string.main_screen_tab_browse)).onFirst().performClick()
        composeRule.awaitText(text(R.string.browse_title))
        composeRule.waitForIdle()

        // Jednorázový FeatureTipSheet při prvním vstupu zavřít (modal sheet blokuje pozadí záměrně).
        val gotIt = text(R.string.feature_tip_got_it)
        if (composeRule.onAllNodesWithText(gotIt).fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithText(gotIt).performClick()
            composeRule.waitForIdle()
        }
        // Pokud z předchozího testu v CI sadě zůstal viditelný CF dialog, zavřít ho.
        for (label in listOf("Zavřít", "Close")) {
            val nodes = composeRule.onAllNodesWithText(label).fetchSemanticsNodes()
            if (nodes.isNotEmpty()) {
                composeRule.onAllNodesWithText(label).onFirst().performClick()
                composeRule.waitForIdle()
            }
        }
        CloudflareChallengeBridge.pending.value?.let { CloudflareChallengeBridge.resolve(it.id, null) }

        val initialTop = browseHeaderTopY()
        assertNotNull("Browse header should start visible at top", initialTop)

        // Fáze 1: posun dolů (~40 % výšky displeje, bez flingu) pod aktivním celoobrazovkovým SilentWebView.
        withLiveSilentWebViewOverlay {
            sendWindowVerticalSwipe(fromYFrac = 0.70f, toYFrac = 0.30f, steps = 22, durationMs = 360L)
            SystemClock.sleep(300)
        }
        val topAfterDown = browseHeaderTopY()
        assertNull(
            "Browse header must scroll out of top half under live SilentWebView overlay (top=$topAfterDown)",
            topAfterDown,
        )

        // Fáze 2: návrat nahoru (~39 % výšky displeje — těsně pod hranou 0 bez horního EdgeEffect
        // overscrollu) pod aktivním celoobrazovkovým SilentWebView.
        withLiveSilentWebViewOverlay {
            sendWindowVerticalSwipe(fromYFrac = 0.31f, toYFrac = 0.70f, steps = 22, durationMs = 360L)
            SystemClock.sleep(300)
        }
        val topAfterUp = browseHeaderTopY()
        assertNotNull(
            "Browse header must return to top on reverse OS swipe under live SilentWebView overlay",
            topAfterUp,
        )
        Log.i("AuditVerify", "UI06_AFTER_FIX: initialTop=$initialTop afterDown=$topAfterDown afterUp=$topAfterUp")
    }
}
