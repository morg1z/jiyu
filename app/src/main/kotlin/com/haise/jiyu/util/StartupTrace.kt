package com.haise.jiyu.util

import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.haise.jiyu.BuildConfig

/**
 * Startovací stopa (JIYU-103/106): monotónní milníky od startu procesu, debug-only
 * logcat výstup pod tagem `StartupTrace` — měření cold/warm startu přes adb bez
 * dohadování, co v kritické cestě stojí čas. Nula-alokační v release (guard na
 * DEBUG, volání jsou inline-prostá). Hodnoty jsou relativní k
 * [Process.getStartElapsedRealtime], takže zahrnují i dobu před prvním řádkem
 * Application.onCreate (class loading, ContentProvider init, Hilt).
 */
object StartupTrace {
    private val t0 = Process.getStartElapsedRealtime()

    fun mark(what: String) {
        if (!BuildConfig.DEBUG) return
        Log.i("StartupTrace", "$what +${SystemClock.elapsedRealtime() - t0} ms")
    }
}
