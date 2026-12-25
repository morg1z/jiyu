package com.haise.jiyu.util

import android.content.Context
import android.os.Looper
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowWebView
import java.util.concurrent.atomic.AtomicInteger

/** WebView mimo okno neprovede nic, co si naplánuje přes sebe - po timeoutu proto dřív zůstal v paměti (CF-08). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [WebViewJsRunnerTest.CountingWebView::class])
class WebViewJsRunnerTest {

    @Implements(WebView::class)
    class CountingWebView : ShadowWebView() {
        @Implementation
        override fun destroy() {
            destroyed.incrementAndGet()
            super.destroy()
        }
    }

    @Test
    fun `hidden webview is released after a timeout`() {
        destroyed.set(0)
        val runner = WebViewJsRunner(ApplicationProvider.getApplicationContext<Context>())
        // Stránka se v Robolectricu nikdy nenačte, takže vyhodnocení skončí timeoutem.
        val result = CoroutineScope(Dispatchers.Default).async { runner.evaluate("https://example.com/", "return 1", 200) }

        val deadline = System.nanoTime() + 10_000_000_000L
        while ((!result.isCompleted || destroyed.get() == 0) && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }

        assertTrue(result.isCompleted)
        assertNull(result.getCompleted())
        assertEquals(1, destroyed.get())
    }

    companion object {
        private val destroyed = AtomicInteger()
    }
}
