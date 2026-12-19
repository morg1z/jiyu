package com.haise.jiyu.translate

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Jazyková matice GoogleWeb tieru na reálném zařízení - sandbox/host IP bývá u GT
 * throttled (429), zatímco telefon má čistou reputaci, takže smysluplné měření dostupnosti
 * endpointu napříč jazyky jde jen odsud.
 *
 * Ověřuje dvě věci:
 *  1) každý cílový jazyk, který UI nabízí (viz LanguageMap.displayNames), má funkční
 *     GT kód a endpoint pro něj vrací překlad (ne null),
 *  2) zdrojové CJK jazyky (ja/ko/zh-CN/zh-TW) se překládají do češtiny - tedy že OCR
 *     hypotéza "detekovaný jazyk -> GT zvládne" platí end-to-end.
 */
@RunWith(AndroidJUnit4::class)
class GoogleWebMatrixOnDeviceTest {

    private fun client() = GoogleWebTranslateClient(OkHttpClient())

    @Test
    fun everyTargetLanguageOfferedInUiTranslates() = runBlocking {
        val targets = listOf(
            "English", "Czech", "Indonesian", "Japanese", "Korean",
            "Chinese", "Chinese (Traditional)", "French", "Spanish", "Portuguese",
            "German", "Russian", "Polish",
        )
        val failures = mutableListOf<String>()
        for (target in targets) {
            val result = client().translate(
                texts = listOf("The sword is not for revenge."),
                sourceLanguage = "English",
                targetLanguage = target,
            )
            val first = result?.firstOrNull()
            Log.i("GTMatrix", "en->$target: $first")
            // en->en je degenerovaný pár: "překlad" do stejného jazyka JE originál a prázdná/
            // null odpověď by byla chyba. U ostatních cílů verbatim echo znamená neúspěch.
            val ok = if (target == "English") {
                !first.isNullOrBlank()
            } else {
                !first.isNullOrBlank() && first != "The sword is not for revenge."
            }
            if (!ok) {
                failures += "$target -> ${first ?: "null"}"
            }
        }
        assertTrue("nefunkční cílové jazyky: $failures", failures.isEmpty())
    }

    @Test
    fun cjkSourceLanguagesTranslateToCzech() = runBlocking {
        val cases = listOf(
            "復讐のためじゃない" to "Japanese",
            "복수를 위해서가 아니야" to "Korean",
            "这不是为了复仇" to "Chinese",
            "這不是為了復仇" to "Chinese (Traditional)",
        )
        val failures = mutableListOf<String>()
        for ((text, source) in cases) {
            val result = client().translate(
                texts = listOf(text),
                sourceLanguage = source,
                targetLanguage = "Czech",
            )
            val first = result?.firstOrNull()
            Log.i("GTMatrix", "$source->cs: $first")
            if (first.isNullOrBlank() || first == text) {
                failures += "$source -> ${first ?: "null"}"
            }
        }
        assertTrue("nefunkční zdrojové jazyky: $failures", failures.isEmpty())
    }

    @Test
    fun autoSourceDetectsAndTranslates() = runBlocking {
        // Reálná cesta: scanlation/webtoon obsah jede se sourceLanguage = "Auto".
        val result = client().translate(
            texts = listOf("I won't forgive you.", "これは復讐だ"),
            sourceLanguage = "Auto",
            targetLanguage = "Czech",
        )
        Log.i("GTMatrix", "auto->cs: $result")
        assertNotNull(result)
        assertTrue(result?.size == 2)
        val first = result?.get(0)
        assertTrue("anglický vstup se má přeložit: $first",
            first != null && first != "I won't forgive you.")
    }
}
