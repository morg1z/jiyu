package com.haise.jiyu.translate

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * OCR-13 on-device verifikace: dlouhý tmavý webtoon pruh s bílým písmem (spouští
 * invertovaný OCR průchod) projde slicovaným ML Kit průchodem bez OOM a rozpozná text
 * nahoře, na hranicích řezů, uprostřed i dole. Na zařízeních s >= 2 GiB volné RAM
 * (např. SM-S948B) používá plný rozměr 1600×20000 px (128 MB); na menším CI emulátoru
 * 1000×10000 px (40 MB, stále 10:1 a > 8 MP -> aktivuje slicování).
 */
@RunWith(AndroidJUnit4::class)
class TallStripInvertedOcrOnDeviceTest {

    private val targetContext get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun tallDarkWebtoonStripRecognizesWhiteTextWithoutOom(): Unit = runBlocking {
        val am = targetContext.getSystemService<ActivityManager>()
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val fullScale = memInfo.availMem >= 3L * 1024 * 1024 * 1024
        val w = if (fullScale) 1600 else 1000
        val h = if (fullScale) 20000 else 10000

        val engine = OcrEngine(
            targetContext,
            BubbleMaskSegmenter(targetContext),
            BubbleBoxDetector(targetContext),
            MangaOcrPipeline(targetContext, BubbleBoxDetector(targetContext)),
        )
        // Předehřát ML Kit + ONNX modely na drobné 128×128 bitmapě, aby měření nativního
        // přírůstku čistě izolovalo pracovní paměť 1600×20000 pruhu (bez jednorázového ~550 MB
        // studeného načtení ONNX vah).
        val warm = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        try {
            engine.recognize(warm, language = "English")
        } finally {
            warm.recycle()
        }
        System.gc()
        SystemClock.sleep(250)
        val afterWarmupNative = Debug.getNativeHeapAllocatedSize()

        val strip = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(strip)
        canvas.drawColor(Color.rgb(12, 12, 16))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = if (fullScale) 72f else 54f
            isFakeBoldText = true
        }
        val phrases = listOf(
            0.03f to "TOP PANEL DARK DIALOGUE",
            0.16f to "SEAM ONE WHITE LETTERING",
            0.32f to "SEAM TWO ACTION SPEECH",
            0.50f to "MIDDLE CHAPTER REVEAL",
            0.75f to "LOWER DRAMATIC MONOLOGUE",
            0.96f to "BOTTOM FINALE CLIFFHANGER",
        )
        for ((yFrac, line) in phrases) {
            canvas.drawText(line, w * 0.08f, h * yFrac, paint)
        }
        val afterStripNative = Debug.getNativeHeapAllocatedSize()

        val peakNativeAlloc = AtomicLong(afterStripNative)
        val peakTotalPssKb = AtomicLong(0L)
        val peakNativePssKb = AtomicLong(0L)
        val sampling = AtomicBoolean(true)
        val sampler = thread(name = "ocr13-verify-sampler") {
            val mi = Debug.MemoryInfo()
            while (sampling.get()) {
                val na = Debug.getNativeHeapAllocatedSize()
                if (na > peakNativeAlloc.get()) peakNativeAlloc.set(na)
                Debug.getMemoryInfo(mi)
                if (mi.totalPss.toLong() > peakTotalPssKb.get()) peakTotalPssKb.set(mi.totalPss.toLong())
                if (mi.nativePss.toLong() > peakNativePssKb.get()) peakNativePssKb.set(mi.nativePss.toLong())
                SystemClock.sleep(50)
            }
        }

        val t0 = SystemClock.uptimeMillis()
        val blocks = try {
            engine.recognize(strip, language = "English")
        } finally {
            sampling.set(false)
            sampler.join(2_000)
            strip.recycle()
        }
        val durMs = SystemClock.uptimeMillis() - t0
        val afterMi = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val spikeAboveStripMb = (peakNativeAlloc.get() - afterStripNative) / 1048576.0
        Log.i(
            "AuditVerify",
            "OCR13_AFTER_FIX(${w}x${h}): durMs=$durMs blocks=${blocks.size} " +
                "afterWarmupNative=${"%.1f".format(afterWarmupNative / 1048576.0)}MB " +
                "afterStripNative=${"%.1f".format(afterStripNative / 1048576.0)}MB " +
                "peakNativeAlloc=${"%.1f".format(peakNativeAlloc.get() / 1048576.0)}MB " +
                "spikeAboveStrip=${"%.1f".format(spikeAboveStripMb)}MB " +
                "peakTotalPss=${"%.1f".format(peakTotalPssKb.get() / 1024.0)}MB " +
                "peakNativePss=${"%.1f".format(peakNativePssKb.get() / 1024.0)}MB " +
                "afterTotalPss=${"%.1f".format(afterMi.totalPss / 1024.0)}MB",
        )

        val combined = blocks.joinToString(" ") { it.text.uppercase() }
        for (keyword in listOf("DIALOGUE", "SEAM ONE", "SEAM TWO", "REVEAL", "MONOLOGUE", "CLIFFHANGER")) {
            assertTrue(
                "Expected '$keyword' in sliced inverted OCR output, got: $combined",
                combined.contains(keyword),
            )
        }
        Unit
    }
}
