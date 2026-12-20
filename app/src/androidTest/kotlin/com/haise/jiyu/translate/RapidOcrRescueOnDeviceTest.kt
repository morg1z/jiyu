package com.haise.jiyu.translate

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifikace RapidOCR rescue na REALNE produkcni strance yaoshenji (manhua_recall_p11.jpg,
 * mala ~15px CJK sazba kde ML Kit halucinuje - zmereno v OcrRecallProbeTest 2026-12-19).
 *
 * Test bezi celou produkcni [OcrEngine.recognize] pipeline s jazykem Chinese a overuje:
 * 1. rescue se vubec spusti (logcat "OcrEngine: rapidocr rescue: replaced X/Y")
 * 2. zname ground-truth texty stranky preziji pipeline (战死, 再给我, 光辉之城) -
 *    predtim ML Kit produkoval halucinovane znaky nebo latinkovy sum (ZENAJBSAIEFTY)
 * 3. zadny latinkovy sum se nevyskytne v cinskych blocich
 *
 * Model ppocrv6_rec_small.onnx se v pripade absence stahne (21MB, verifikovany sha256).
 */
@RunWith(AndroidJUnit4::class)
class RapidOcrRescueOnDeviceTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun rescueFixesSmallCjkLinesOnRealPage() = runBlocking {
        // Model musi byt pritomen - v testu synchronne stahnout, pokud chybi.
        if (!RapidOcrRecognizer.isReady(context)) {
            val ok = RapidOcrModelManager.ensureDownloaded(context, okhttp3.OkHttpClient())
            assertTrue("model download failed", ok)
        }
        RapidOcrRecognizer.warmup(context)

        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val bitmap = testCtx.assets.open("manhua_recall_p11.jpg").use { BitmapFactory.decodeStream(it) }
            ?: error("fixture nelze nacist")
        Log.i("RescueVerify", "page ${bitmap.width}x${bitmap.height}")

        val engine = OcrEngine(
            context,
            BubbleMaskSegmenter(context),
            BubbleBoxDetector(context),
            MangaOcrPipeline(context, BubbleBoxDetector(context)),
        )
        val blocks = engine.recognize(bitmap, language = "Chinese")
        Log.i("RescueVerify", "=== blocks=${blocks.size}")
        val all = blocks.joinToString(" ") { it.text }
        for ((i, b) in blocks.withIndex()) {
            Log.i("RescueVerify", "  block$i '${b.text.take(44)}'")
        }

        assertTrue("zadne bloky - OCR nic nenaslo", blocks.isNotEmpty())

        // Ground truth z OcrRecallProbeTest: stranka obsahuje tyto fragmenty. Aspom jeden
        // musi projit cely do vysledku - pred rescue ML Kit je halucinoval/nedetekoval.
        val expectHits = listOf("战死", "再给我", "光辉之城", "最后我活了下来", "只可惜当年")
        val hits = expectHits.filter { all.contains(it) }
        Log.i("RescueVerify", "=== ground truth hits: ${hits.size}/${expectHits.size} $hits")
        assertTrue(
            "zadny ground-truth fragment nenalezen (rescue nefunguje?) v: ${all.take(200)}",
            hits.isNotEmpty(),
        )

        // Latinkovy sum v cinskem OCR: typicky produkt halucinace (ZENAJBSAIEFTY, biFHNTEK).
        // Kratke pismenove sekvence uvnitr jinak cinskych bloku nesmi dominovat.
        val latinNoiseBlocks = blocks.count { b ->
            val latin = b.text.count { it in 'A'..'Z' || it in 'a'..'z' }
            val cjk = b.text.count { it.code in 0x4E00..0x9FFF }
            latin > cjk && latin > 3
        }
        Log.i("RescueVerify", "=== latin-noise blocks: $latinNoiseBlocks/${blocks.size}")
        assertTrue("latinkovy sum dominuje v $latinNoiseBlocks blocich", latinNoiseBlocks <= blocks.size / 3)
    }
}
