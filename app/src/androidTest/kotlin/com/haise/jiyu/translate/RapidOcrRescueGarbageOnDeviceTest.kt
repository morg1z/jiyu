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
 * Regresní on-device test produkční díry yaoshenji ch.2 str.7 (fixture
 * manhua_recall_p6duze.jpg = přesně ta stránka): ML Kit malou bublinu 杜泽……
 * v pravém horním panelu přečetl jako `(t.` - a protože gate rescue stál na
 * cjkRatio VÝSTUPU, rescue se nikdy nespustil (kruhová závislost: čím hůř ML Kit
 * selhal, tím méně pravděpodobné, že rescue zkusí). Bublina pak jako SFX skip
 * zůstala navždy nepřeložená.
 *
 * Fix rozšiřuje gate o letter-density diskriminaci (interpunkční garbage se rescuuje,
 * slovní latin ne) a zvedá výškový práh 24→27px (produkční řádek měl 24,9px).
 * Test ověřuje, že 杜泽 projde celou produkční pipelinou do výsledných bloků.
 */
@RunWith(AndroidJUnit4::class)
class RapidOcrRescueGarbageOnDeviceTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun rescueReadsDuzeBubbleThatMlKitHallucinatedAsPunctuation() = runBlocking {
        if (!RapidOcrRecognizer.isReady(context)) {
            val ok = RapidOcrModelManager.ensureDownloaded(context, okhttp3.OkHttpClient())
            assertTrue("model download failed", ok)
        }
        RapidOcrRecognizer.warmup(context)

        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val bitmap = testCtx.assets.open("manhua_recall_p6duze.jpg").use { BitmapFactory.decodeStream(it) }
            ?: error("fixture nelze nacist")
        Log.i("RescueGarbage", "page ${bitmap.width}x${bitmap.height}")

        val engine = OcrEngine(
            context,
            BubbleMaskSegmenter(context),
            BubbleBoxDetector(context),
            MangaOcrPipeline(context, BubbleBoxDetector(context)),
        )
        val blocks = engine.recognize(bitmap, language = "Chinese")
        val all = blocks.joinToString(" ") { it.text }
        for ((i, b) in blocks.withIndex()) {
            Log.i("RescueGarbage", "  block$i '${b.text.take(44)}'")
        }

        assertTrue("zadne bloky - OCR nic nenaslo", blocks.isNotEmpty())

        // Hlavní regrese: 杜泽…… musí být přečteno. Před fixem výstup byl "(t."
        // a rescue se nespustil (latinkový výstup + řádek 24,9px nad prahem 24).
        assertTrue(
            "杜泽 nenalezen - rescue garbage díra přetrvává v: ${all.take(300)}",
            all.contains("杜泽"),
        )

        // Kontrolní ground truth zbytku stránky (velké čisté bubliny - čtla je i původní pipeline):
        val anchors = listOf("奋战到最后", "神圣世家")
        val hits = anchors.filter { all.contains(it) }
        Log.i("RescueGarbage", "=== anchors: $hits")
        assertTrue("základní obsah stránky se ztratil: ${all.take(300)}", hits.isNotEmpty())
    }
}
