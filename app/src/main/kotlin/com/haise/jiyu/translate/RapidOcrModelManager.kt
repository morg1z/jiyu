package com.haise.jiyu.translate

import android.content.Context
import android.util.Log
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.util.executeCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest

/**
 * On-demand stahovani PP-OCRv6 rec modelu - 21MB se do APK nebundluje (zhubnuti 198->68MB
 * by to o tretinu vratilo zpet), stahne se jednou pri prvnim pouziti a pak funguje offline
 * navzdy. Stejny zivotni cyklus jako ML Kit modely dorucovane Play Services.
 *
 * Hosting: ModelScope RapidAI/RapidOCR repozitar, pinovana verze v3.10.0 - verejny GET
 * bez klice/uctu. Integrita je pinovana velikosti AND sha256 vypoctenym z referencniho
 * stazeni 2026-12-20 - corrupted/pulka downloadu se pozna deterministicteji nez jen
 * "session na souboru spadla".
 *
 * Bezpecnostni uvaha: stahovat spustitelny obsah z internetu je privilegium - sha256 pin
 * znamena, ze i kompromitace CDN/modelu hostingu neda utocnikovi kontrolu nad tim, co se
 * v appce spusti (dokud neprenastavime konstantu, coz je code review zmena jako kazda jina).
 */
internal object RapidOcrModelManager {

    private const val TAG = "RapidOcrModelManager"

    private const val MODEL_URL =
        "https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/onnx/PP-OCRv6/rec/PP-OCRv6_rec_small.onnx"

    /** Referencni velikost+hash z 2026-12-20 stazeni (viz dokumentaci tridy). */
    const val EXPECTED_SIZE_BYTES = 21_234_383L
    private const val EXPECTED_SHA256 = "6f327246b50388f3c176ae304bd95767ea6dc0c9ae92153ef8cbe210b3c14884"

    private const val MODEL_FILE_NAME = "ppocrv6_rec_small.onnx"

    fun modelFile(context: Context): File = File(File(context.filesDir, "models").apply { if (!exists()) mkdirs() }, MODEL_FILE_NAME)

    /** true = stazeny a integrity-verifikovany model je pripraveny. */
    fun isDownloaded(context: Context): Boolean {
        val f = modelFile(context)
        return f.exists() && f.length() == EXPECTED_SIZE_BYTES
    }

    /**
     * Stahne model, pokud chybi nebo nesedi velikost (corrupted predchozi pokus).
     * Vrati true = model je po navratu pripraveny; false = download selhal (sit, platebni
     * rezim CDN zmeny - volajici fallbackuje na chainu bez rapidocr, nic se nedeje).
     *
     * Bezi na IO dispatcheru, ~21MB - na wifi par vterin az desitek vterin. Zapis je
     * atomicky pres .tmp+rename jako [ensureModelFileFromAsset].
     */
    suspend fun ensureDownloaded(context: Context, httpClient: OkHttpClient): Boolean = withContext(Dispatchers.IO) {
        val outFile = modelFile(context)
        if (outFile.exists() && outFile.length() == EXPECTED_SIZE_BYTES) return@withContext true
        val tmpFile = File(outFile.parentFile, "$MODEL_FILE_NAME.tmp")
        try {
            val client = OnnxModelManager.streamingClient(httpClient)
            val request = Request.Builder().url(MODEL_URL).build()
            val success = client.newCall(request).executeCancellable { resp ->
                if (!resp.isSuccessful) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "download HTTP ${resp.code}")
                    return@executeCancellable false
                }
                val body = resp.body ?: return@executeCancellable false
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                body.byteStream().use { input ->
                    tmpFile.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            total += read
                        }
                    }
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                if (total != EXPECTED_SIZE_BYTES || hex != EXPECTED_SHA256) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "integrity mismatch: size=$total sha=$hex")
                    return@executeCancellable false
                }
                true
            }
            if (success == true && tmpFile.exists()) {
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                if (BuildConfig.DEBUG) Log.d(TAG, "model ready: ${outFile.length()} bytes")
                true
            } else {
                tmpFile.delete()
                false
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (BuildConfig.DEBUG) Log.d(TAG, "download failed: ${e.message}")
            tmpFile.delete()
            false
        }
    }

    /** Smaze stazeny model (uvolneni mista v nastaveni / reinstall-flow). */
    fun delete(context: Context) {
        modelFile(context).delete()
        RapidOcrRecognizer.reset()
    }
}
