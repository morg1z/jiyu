package com.haise.jiyu.translate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * On-device verifikace RapidOCR rescue - primarne reprodukce nativniho SIGSEGV, ktery
 * 2026-12-20 shodil appku pri prvnim realnem pouziti: paralelni OCR workeri volali
 * recLine soubezne, xnnpack + dynamicka sirka vstupu = buffer overflow v libonnxruntime
 * (tombstone v logcatu, MTE zarizeni). Fix = serializovany inferenceLock + bez xnnpack.
 *
 * Tenhle test PRED opravou pada nativnim crashem (zabije cely test process - pozna se
 * podle crashed instrumentation), po oprave musi projit. Zaroven overuje, ze recognition
 * na androidim onnxruntime opravdu cte (JVM testy pokryvaji jen JVM variantu knihovny).
 *
 * Model musi byt na zarizeni stazeny (files/models/ppocrv6_rec_small.onnx) - bud z
 * realneho pouziti, nebo se stahne pres RapidOcrModelManager (test pocka).
 *
 * Spusteni: ./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.haise.jiyu.translate.RapidOcrOnDeviceTest
 */
@RunWith(AndroidJUnit4::class)
class RapidOcrOnDeviceTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    /**
     * Replika produkcni zateze: 6 paralelnich vlaken (jako OCR workeri), kazde 30 iteraci,
     * nahodne sirky line cropu (dynamicky shape per radek). Bez inferenceLocku + xnnpack
     * tohle na telefonu zabilo proces behem prvnich sekund.
     */
    @Test
    fun concurrentInferenceDoesNotCrash() {
        ensureModel()
        val threads = 6
        val iterations = 30
        val pool = Executors.newFixedThreadPool(threads)
        val startGate = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = AtomicInteger(0)
        val rng = Random(42)
        // Ruzne sirky = ruzne input shapes - presne to, co xnnpack replanning zatrapilo.
        val bitmaps = (0 until 12).map { i ->
            makeTextLineBitmap(width = 150 + i * 55, height = 14 + i % 6)
        }
        repeat(threads) { t ->
            pool.execute {
                try {
                    startGate.await()
                    repeat(iterations) { i ->
                        val bmp = bitmaps[(t * 7 + i) % bitmaps.size]
                        // recLine nesmi crashnout; null (nizka confidence) je legitimni vysledek.
                        RapidOcrRecognizer.recLine(context, bmp)
                    }
                } catch (e: Throwable) {
                    failures.incrementAndGet()
                    e.printStackTrace()
                } finally {
                    done.countDown()
                }
            }
        }
        startGate.countDown()
        assertTrue("inference hammer timeout", done.await(180, TimeUnit.SECONDS))
        pool.shutdown()
        assertTrue("recLine hazi vyjimky (${failures.get()} vlaken)", failures.get() == 0)
    }

    /**
     * Recognition smoke test na zarizeni: napiseme cinsky text systemovym fontem do bitmapy
     * a overime, ze ho PP-OCRv6 skutecne precte zpet na CJK znaky. JVM testy bezi na JVM
     * onnxruntime - android build muze mit jine nativni chovani, proto smoke i tady.
     */
    @Test
    fun recognizesDrawnCjkText() {
        ensureModel()
        val bmp = makeTextLineBitmap("圣祖山脉之外的世界", width = 340, height = 20)
        val rec = RapidOcrRecognizer.recLine(context, bmp)
        if (rec == null) fail("recLine vratil null - model nepojde nebo inference selhala")
        rec!!
        assertTrue("prazdny vystup", rec.first.isNotBlank())
        val cjk = rec.first.count { it.code in 0x4E00..0x9FFF }
        assertTrue("vystup neni CJK: '${rec.first}'", cjk >= 2)
    }

    private fun ensureModel() {
        if (!RapidOcrRecognizer.isReady(context)) {
            // Model nestahly - v testu synchronne stahnout (site na zarizeni je).
            val mgr = RapidOcrModelManager
            val result = kotlinx.coroutines.runBlocking { mgr.ensureDownloaded(context, okhttp3.OkHttpClient()) }
            assertTrue("model download failed: $result", result)
        }
        assertTrue("model not ready", RapidOcrRecognizer.isReady(context))
    }

    /** Radek textu jako bitmapa - cerny text na bilem, podobne realnym bubble cropum. */
    private fun makeTextLineBitmap(text: String = "测试文本内容abc", width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = height * 0.78f
        }
        canvas.drawText(text, 2f, height * 0.82f, paint)
        return bmp
    }
}
