package com.haise.jiyu.translate

import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Meri, co SKUTECNE ML Kit modely najdou na realne tradicne-cinske manhua strance
 * (Twmanga yaoshenji - primes do /sdcard/Download predem). Duvod: auto-detekce
 * vybirala na cinskych strankach japanstinu/korejstinu/latinku, protoze kazdy model
 * nad cizimi glyfy halucinuje vlastni pismo a skorovani nema kalibraci - dukaz
 * z diagnostiky: hangul v OCR vystupu tradicni cinstiny ('F대호표E물교곱거').
 *
 * Vysledky v logcatu pod znackou "CjkProbe": pro kazdy model pocet znaku v Han/kana/
 * hangul/latinka a vzorek textu.
 */
@RunWith(AndroidJUnit4::class)
class CjkRecognizerProbeTest {

    private suspend fun recognize(bitmap: android.graphics.Bitmap, client: com.google.mlkit.vision.text.TextRecognizer): String {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = suspendCancellableCoroutine { cont ->
            client.process(image)
                .addOnSuccessListener { cont.resume(it) }
                .addOnFailureListener { cont.resumeWithException(it) }
        }
        return result.text
    }

    private fun scriptStats(text: String): String {
        var han = 0; var hira = 0; var kata = 0; var hangul = 0; var latin = 0; var other = 0
        for (c in text) {
            if (c.isWhitespace()) continue
            when (Character.UnicodeScript.of(c.code)) {
                Character.UnicodeScript.HAN -> han++
                Character.UnicodeScript.HIRAGANA -> hira++
                Character.UnicodeScript.KATAKANA -> kata++
                Character.UnicodeScript.HANGUL -> hangul++
                Character.UnicodeScript.LATIN -> latin++
                else -> other++
            }
        }
        return "han=$han hira=$hira kata=$kata hangul=$hangul latin=$latin other=$other"
    }

    @Test
    fun probeRecognizersOnRealManhuaPage() = runBlocking {
        val clients = mapOf(
            "latin" to TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS),
            "japanese" to TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()),
            "korean" to TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()),
            "chinese" to TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()),
        )
        for (page in listOf("manhua_p3.jpg", "manhua_p4.jpg", "manhua_p5.jpg")) {
            val ctx = InstrumentationRegistry.getInstrumentation().context
            val bitmap = ctx.assets.open(page).use { BitmapFactory.decodeStream(it) }
            if (bitmap == null) { Log.e("CjkProbe", "$page: nelze nacist"); continue }
            Log.i("CjkProbe", "=== $page (${bitmap.width}x${bitmap.height}) ===")
            for ((name, client) in clients) {
                val text = try { recognize(bitmap, client) } catch (e: Exception) { "ERR ${e.message}" }
                Log.i("CjkProbe", "$page/$name: ${scriptStats(text)}")
                Log.i("CjkProbe", "$page/$name sample: ${text.replace("\n", " | ").take(150)}")
            }
        }
    }
}
