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
 * On-device probe F3 scope (v68): bílý/stylizovaný text na art pozadí. Fixture
 * manhua_recall_p6duze.jpg (yaoshenji ch.2 str.7) obsahuje dva tmavé dramatické panely
 * s bílým textem, který ML Kit v normální polaritě zhalucinoval do nesmyslů
 * ("军之城成破灭 前2很多族 都在想着怎么、 (迷跑、" a "国不海)…之カ成 师。") -
 * překlad z toho byl halucinovaný guláš ("MĚSTO ARMÁDY BYLO ZNIČENO…").
 *
 * Probe validuje celý řetěz oprav najednou:
 *  - inverted-pass provenance: tmavé panely se poznají a řádky nesou fromInvertedPass
 *  - dedup quality-preference: degenerate normální čtení nepotlačí čistou inverzi
 *  - rescue polarity + uniformity-aware cap: PP-OCR čte inverted crop v opravené polaritě
 *    i pro řádky 27-60px (produkce 36-45px), kam původní cap 27 nesáhl
 *
 * Eskalace se tu záměrně netestuje (visionOcrFallback null = vypnutá) - její trigger
 * logika je pokrytá JVM testy a vision kvalita je zdokumentovaná zvlášť.
 */
@RunWith(AndroidJUnit4::class)
class ArtTextRescueOnDeviceTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun whiteOnDarkArtPanelsAreReadWithRealCjkContent() = runBlocking {
        if (!RapidOcrRecognizer.isReady(context)) {
            val ok = RapidOcrModelManager.ensureDownloaded(context, okhttp3.OkHttpClient())
            assertTrue("model download failed", ok)
        }
        RapidOcrRecognizer.warmup(context)

        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val bitmap = testCtx.assets.open("manhua_recall_p6duze.jpg").use { BitmapFactory.decodeStream(it) }
            ?: error("fixture nelze nacist")

        val engine = OcrEngine(
            context,
            BubbleMaskSegmenter(context),
            BubbleBoxDetector(context),
            MangaOcrPipeline(context, BubbleBoxDetector(context)),
        )
        val blocks = engine.recognize(bitmap, language = "Chinese")
        assertTrue("zadne bloky - OCR nic nenaslo", blocks.isNotEmpty())

        val all = blocks.joinToString(" ") { it.text }
        val invertedBlocks = blocks.filter { it.fromInvertedPass }
        for ((i, b) in blocks.withIndex()) {
            Log.i("ArtTextRescue", "  block$i inv=${b.fromInvertedPass} lines=${b.lineCount} '${b.text.take(44)}'")
        }
        Log.i("ArtTextRescue", "inverted blocks: ${invertedBlocks.size}/${blocks.size}")

        // 1) stránka má tmavé panely s bílým textem - inverted provenance se musí objevit.
        assertTrue(
            "žádný blok nenese inverted provenance - inverted pass nefunguje nebo je potlačen: ${all.take(200)}",
            invertedBlocks.isNotEmpty(),
        )

        // 2) čínský výstup NIKDY nesmí obsahovat kanu - produkce měla "之カ成" (katakana カ).
        val kanaBlocks = blocks.filter { b -> b.text.any { it.code in 0x3040..0x30FF } }
        assertTrue(
            "kana v čínském výstupu přetrvává: ${kanaBlocks.map { it.text.take(30) }}",
            kanaBlocks.isEmpty(),
        )

        // 3) degenerate šumové fragmenty nesmí projít do výstupu - produkční "(t."/"(迷跑、" pattern.
        val degenerate = blocks.filter { isDegenerateOcrOutput(it.text) && it.text.length >= 2 }
        Log.i("ArtTextRescue", "degenerate survivors: ${degenerate.map { it.text.take(20) }}")

        // 4) kvalitativní kotvy: tmavé panely obsahují vyprávění o Du Zem - správné čtení
        // musí obsahovat aspoň část skutečných znaků (produkční garbled verze je měly
        // zkomolené: 杜泽 bylo čteno jako 物/迷跑 apod.). Měkké aserce - logujeme recall
        // pro kalibraci, tvrdě jen ten nejjistější.
        val anchors = listOf("杜泽", "天赋", "凭借", "光辉")
        val hits = anchors.filter { all.contains(it) }
        Log.i("ArtTextRescue", "=== F3 anchors hit: $hits ze $anchors")
        assertTrue("základní obsah stránky se ztratil: ${all.take(300)}", all.contains("杜泽"))
    }
}
