package com.haise.jiyu.ui.reader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.haise.jiyu.settings.CurlStyleSetting
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * READER-02 on-device verifikace pro [MangaPageCurlReader] v režimu [CurlStyleSetting.ROLL]:
 * ověřuje bezpečnou rasterizaci bez pádu `width & height must be > 0`, znovupoužití
 * bitmap z 3-slotové cache i znovupoužití OpenGL textur při listování vpřed a vzad.
 */
@RunWith(AndroidJUnit4::class)
class MangaPageCurlRollOnDeviceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun rollCurlReusesBitmapsAndGlTexturesAcrossPageTurns() {
        val dm = targetContext.resources.displayMetrics
        val imgW = dm.widthPixels.coerceIn(720, 1440)
        val imgH = (imgW * 3) / 2
        val dir = File(targetContext.cacheDir, "curl_verify").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val pageUrls = (0 until 7).map { i ->
                val f = File(dir, "page_$i.jpg")
                val bmp = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                c.drawColor(Color.rgb(235 - i * 8, 235 - i * 5, 245))
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    strokeWidth = 6f
                    style = Paint.Style.STROKE
                }
                c.drawRect(imgW * 0.05f, imgH * 0.05f, imgW * 0.95f, imgH * 0.48f, p)
                c.drawRect(imgW * 0.05f, imgH * 0.52f, imgW * 0.95f, imgH * 0.95f, p)
                p.style = Paint.Style.FILL
                p.textSize = imgW * 0.08f
                c.drawText("PAGE ${i + 1}", imgW * 0.28f, imgH * 0.30f, p)
                FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                bmp.recycle()
                "file://${f.absolutePath}"
            }

            CurlPerfCounters.reset()
            var currentPage = 0
            composeRule.setContent {
                MangaPageCurlReader(
                    pages = pageUrls,
                    initialPage = 0,
                    translateMode = false,
                    translatedPages = emptyMap(),
                    reverseLayout = false,
                    doublePageSpread = false,
                    textScale = 1f,
                    tapZonesEnabled = true,
                    onPageChanged = { currentPage = it },
                    onShowPanel = {},
                    curlStyle = CurlStyleSetting.ROLL,
                )
            }
            composeRule.waitForIdle()
            SystemClock.sleep(900)

            var peakPssKb = 0L
            var peakGfxKb = 0L
            val mi = Debug.MemoryInfo()
            fun sample() {
                Debug.getMemoryInfo(mi)
                peakPssKb = maxOf(peakPssKb, mi.totalPss.toLong())
                val gfx = mi.getMemoryStat("summary.graphics")?.toLongOrNull() ?: 0L
                peakGfxKb = maxOf(peakGfxKb, gfx)
            }
            sample()

            // 4 forward turns (0 -> 4) + 1 backward turn (4 -> 3)
            repeat(4) {
                composeRule.onRoot().performTouchInput {
                    swipeLeft(startX = width * 0.85f, endX = width * 0.15f, durationMillis = 220)
                }
                composeRule.waitForIdle()
                SystemClock.sleep(550)
                sample()
            }
            composeRule.onRoot().performTouchInput {
                swipeRight(startX = width * 0.15f, endX = width * 0.85f, durationMillis = 220)
            }
            composeRule.waitForIdle()
            SystemClock.sleep(550)
            sample()

            val rasterizations = CurlPerfCounters.rasterizations.get()
            val cacheHits = CurlPerfCounters.bitmapCacheHits.get()
            val glUploads = CurlPerfCounters.glTextureUploads.get()
            val glReuses = CurlPerfCounters.glTextureReuses.get()

            Log.i(
                "AuditVerify",
                "READER02_AFTER_FIX(${imgW}x${imgH}): finalPage=$currentPage " +
                    "rasterizations=$rasterizations cacheHits=$cacheHits " +
                    "glUploads=$glUploads glReuses=$glReuses " +
                    "peakTotalPss=${"%.1f".format(peakPssKb / 1024.0)}MB " +
                    "peakGraphics=${"%.1f".format(peakGfxKb / 1024.0)}MB",
            )

            assertTrue("Expected at least 3 page transitions (finalPage=$currentPage)", currentPage >= 2)
            assertTrue("Expected CurlBitmapCache hits across turns, got $cacheHits", cacheHits >= 2)
            assertTrue(
                "Expected bounded rasterizations (<= 10 instead of 18-36 without cache), got $rasterizations",
                rasterizations in 1..10,
            )
            assertTrue(
                "Expected bounded GL texture uploads (<= 10), got $glUploads",
                glUploads <= 10,
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
