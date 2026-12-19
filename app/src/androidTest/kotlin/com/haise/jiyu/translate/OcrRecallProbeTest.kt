package com.haise.jiyu.translate

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Meri recall cinskeho recognizeru na strance 11 yaoshenji, kde produkcni beh
 * v58/v59 nechal dva ciste texty zcela bez detekce (ocrRaw=3): bila bublina
 * '战死那一刻…再给我一次机会' dole a bily caption strip '光辉之城破灭…' uprostred.
 * Glyfy jsou v originalu kompletni (nezlejzene slicem), ale drobne (~15px) -
 * hypotéza: pod prahem detekce ML Kit. Probe proto srovna originalni meritko
 * vs 2x upscale a strip (11+12 spojene), at je jasne, jestli tiling/upscaling
 * recall vubec zlepsi, nebo je to limit modelu.
 *
 * Vysledky v logcatu pod znackou "OcrRecall".
 */
@RunWith(AndroidJUnit4::class)
class OcrRecallProbeTest {

    private suspend fun recognize(bitmap: Bitmap, client: com.google.mlkit.vision.text.TextRecognizer): Text {
        val image = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { cont ->
            client.process(image)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
    }

    @Test
    fun recallOnMissedPage() = runBlocking {
        val client = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val expect = listOf("战死", "再给我", "光辉之城破灭", "最后我活了下来", "只可惜当年")

        data class Variant(val tag: String, val asset: String, val scale: Float)
        val variants = listOf(
            Variant("p11_orig", "manhua_recall_p11.jpg", 1f),
            Variant("p11_up2x", "manhua_recall_p11.jpg", 2f),
            Variant("strip_orig", "manhua_recall_strip.jpg", 1f),
        )
        for (v in variants) {
            val raw = ctx.assets.open(v.asset).use { BitmapFactory.decodeStream(it) }
            if (raw == null) { Log.e("OcrRecall", "${v.asset}: nelze nacist"); continue }
            val bmp = if (v.scale != 1f)
                Bitmap.createScaledBitmap(raw, (raw.width * v.scale).toInt(), (raw.height * v.scale).toInt(), true)
            else raw
            val result = try { recognize(bmp, client) } catch (e: Exception) {
                Log.e("OcrRecall", "${v.tag}: ERR ${e.message}"); continue
            }
            // p11_orig zaroven otestuje tiling-ekvivalent: dolni 45% stranky v plnem
            // rozliseni (tam je nezdetekovana bublina) - kdyz crop najde bublinu a cela
            // stranka ne, recall problem je o relativni velikosti glyfu a tiling/upscale
            // ho oba resi; kdyz ani crop ne, je to limit modelu.
            if (v.tag == "p11_orig") {
                val cropH = (bmp.height * 0.45f).toInt()
                val crop = Bitmap.createBitmap(bmp, 0, bmp.height - cropH, bmp.width, cropH)
                val cr = try { recognize(crop, client) } catch (e: Exception) { null }
                if (cr != null) {
                    val allC = cr.textBlocks.flatMap { it.lines }.map { it.text }.joinToString(" ")
                    val hitsC = expect.map { "$it=${if (allC.contains(it)) "HIT" else "miss"}" }.joinToString(" ")
                    Log.i("OcrRecall", "=== p11_cropbottom45 (${crop.width}x${crop.height}) blocks=${cr.textBlocks.size} $hitsC")
                    for (tb in cr.textBlocks) for (line in tb.lines) {
                        Log.i("OcrRecall", "  cropline [${line.boundingBox}] ${line.text.take(34)}")
                    }
                }
            }
            val all = result.textBlocks.flatMap { it.lines }.map { it.text }.joinToString(" ")
            val hits = expect.map { "$it=${if (all.contains(it)) "HIT" else "miss"}" }.joinToString(" ")
            Log.i("OcrRecall", "=== ${v.tag} (${bmp.width}x${bmp.height}) blocks=${result.textBlocks.size} $hits")
            for (tb in result.textBlocks) {
                for (line in tb.lines) {
                    val r = line.boundingBox
                    Log.i("OcrRecall", "  line [$r] ${line.text.take(34)}")
                }
            }
        }
    }
}
