package com.haise.jiyu.source.interceptor

import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SilentWebViewAccessibilityTest {

    @Test
    fun `SilentWebView hides itself and virtual DOM tree from accessibility and autofill`() {
        val view = SilentWebView(ApplicationProvider.getApplicationContext())

        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, view.importantForAccessibility)
        assertFalse(view.isImportantForAccessibility)
        assertFalse(view.isFocusable)
        assertFalse(view.isFocusableInTouchMode)
        assertFalse(view.isClickable)
        assertNull(view.accessibilityNodeProvider)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, view.importantForAutofill)
        }
        assertFalse(view.dispatchPopulateAccessibilityEvent(AccessibilityEvent.obtain()))
    }

    @Test
    fun `SilentWebView ignores user touches while forwarding synthetic tap events`() {
        val view = SilentWebView(ApplicationProvider.getApplicationContext())
        var receivedSyntheticTouch = false
        view.setOnTouchListener { _, _ ->
            receivedSyntheticTouch = true
            true
        }

        val now = SystemClock.uptimeMillis()
        val userDown = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        assertFalse(view.dispatchTouchEvent(userDown))
        assertFalse(receivedSyntheticTouch)
        userDown.recycle()

        val syntheticDown = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        view.tap(syntheticDown)
        assertTrue(receivedSyntheticTouch)
        syntheticDown.recycle()

        // After tap() completes, real touches must stay blocked again.
        receivedSyntheticTouch = false
        val afterDown = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        assertFalse(view.dispatchTouchEvent(afterDown))
        assertFalse(receivedSyntheticTouch)
        afterDown.recycle()
    }
}
