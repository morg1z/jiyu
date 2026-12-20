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
 *  - rescue uniformity-aware cap: PP-OCR čte řádky 27-60px (produkce 36-45px), kam
 *    původní cap 27 nesáhl - a to i v normální polaritě (PP-OCRv6 je polarity-robust,
 *    změřeno offline na ground-truth cropech conf 0.999-1.000)
 *  - degenerate šum se nahradí skutečným CJK obsahem
 *
 * Pozor na mechanismus: stránka má dark fraction jen ~15% (převažují bílé bubliny),
 * což je pod prahem 25% celostránkového inverted průchodu - inverted pass tu NEBĚŽÍ
 * a žádný blok proto nenese provenance. White-on-dark panely na převážně světlých
 * stránkách pokrývá výhradně rescue větev; inverted pass je komplementární síť pro
 * stránky dominované tmavým artem (a pro detection-miss případy). Provenance se tu
 * proto assertovat nedá - assertuje se výsledek (správný obsah), ne cesta.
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

        // 1) kvalitativní kotvy obsahu tmavých panelů - správné čtení musí obsahovat
        // skutečné znaky vyprávění (ground truth z originální stránky: 虽然家境不好…
        // 凭借一己之力成为了黄金妖灵师 / 光辉之城破灭前夕…). Produkční garbled verze
        // je měla zkomolené (杜泽→物/迷跑, 相遇→播湯). Tvrdé kotvy jen ty nejjistější.
        val anchors = listOf("杜泽", "天赋", "凭借", "光辉")
        val hits = anchors.filter { all.contains(it) }
        Log.i("ArtTextRescue", "=== F3 anchors hit: $hits ze $anchors")
        assertTrue(
            "art-strip white text se nečte správně - rescue nepokryl: hits=$hits, obsah=${all.take(300)}",
            hits.size >= 3,
        )

        // 2) degenerate šum jen logujeme - produkční "(t."/"(迷跑、" pattern je mizivý,
        // ale drobný šum kolem správných znaků ("(杜泽.." - bracket/dots navíc) není
        // totéž co halucinace; tvrdý filtr je mimo scope tohohle probe.
        val degenerate = blocks.filter { isDegenerateOcrOutput(it.text) && it.text.length >= 2 }
        Log.i("ArtTextRescue", "degenerate survivors: ${degenerate.map { it.text.take(20) }}")

        // 3) čínský výstup NIKDY nesmí obsahovat kanu - produkce měla "之カ成" (katakana カ).
        val kanaBlocks = blocks.filter { b -> b.text.any { it.code in 0x3040..0x30FF } }
        assertTrue(
            "kana v čínském výstupu přetrvává: ${kanaBlocks.map { it.text.take(30) }}",
            kanaBlocks.isEmpty(),
        )
    }
}
