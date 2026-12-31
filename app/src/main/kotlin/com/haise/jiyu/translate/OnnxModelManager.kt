package com.haise.jiyu.translate

import android.content.Context
import android.util.Log
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.util.executeCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

enum class OnnxModelGroup { CORE_BUBBLE_INPAINT, MANGA_OCR_JA }

data class OnnxModelSpec(
    val fileName: String,
    val url: String,
    val expectedSizeBytes: Long,
    val expectedSha256: String,
    val group: OnnxModelGroup,
)

sealed interface OnnxDownloadState {
    data object Idle : OnnxDownloadState
    data class Downloading(
        val currentFile: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val fileIndex: Int,
        val totalFiles: Int,
    ) : OnnxDownloadState
    data object Ready : OnnxDownloadState
    data class Error(val fileName: String) : OnnxDownloadState
}

/**
 * Byte-for-byte identical on-demand delivery for the 6 ONNX translation models previously
 * bundled in `app/src/main/assets/models/` (~291 MiB). Every file is pinned to its exact
 * byte size and SHA-256 hash so quality and behavior are 100.00% identical while shrinking
 * the APK to ~60 MB and removing duplicate flash extraction overhead.
 *
 * Models are stored directly in `filesDir/models/<fileName>` — the exact path used by
 * [ensureModelFileFromAsset], so users upgrading from a bundled APK keep their existing
 * models without re-downloading a single byte.
 */
internal object OnnxModelManager {

    private const val TAG = "OnnxModelManager"
    private const val BASE_URL = "https://github.com/morg1z/jiyu/releases/download/onnx-models-v1"
    private const val PROGRESS_EMIT_INTERVAL_MS = 150L
    private const val MAX_DOWNLOAD_ATTEMPTS = 3
    private const val RETRY_BACKOFF_MS = 1_500L

    /**
     * Builds a dedicated streaming client for multi-megabyte ONNX downloads:
     * removes the source client's 150s callTimeout, 50 MB HTTP cache, and
     * scraping/rate-limit interceptors while retaining DNS, proxy, TLS specs,
     * and the shared connection pool. Stalled connections still time out via
     * readTimeout(60s).
     */
    internal fun streamingClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .cache(null)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .apply {
            interceptors().clear()
            networkInterceptors().clear()
        }
        .build()

    val ALL_SPECS: List<OnnxModelSpec> = listOf(
        OnnxModelSpec(
            fileName = "bubble_mask_segmenter.onnx",
            url = "$BASE_URL/bubble_mask_segmenter.onnx",
            expectedSizeBytes = 108_982_949L,
            expectedSha256 = "36c26bdefe150226acd9669772e9ff5a011fa0dd4622469b49d3d5e359f3251c",
            group = OnnxModelGroup.CORE_BUBBLE_INPAINT,
        ),
        OnnxModelSpec(
            fileName = "comic_bubble_detector.onnx",
            url = "$BASE_URL/comic_bubble_detector.onnx",
            expectedSizeBytes = 103_627_861L,
            expectedSha256 = "b6c8c680dc0996e149462e835876d165a52fca648d298c3c2f065552fa066a8e",
            group = OnnxModelGroup.CORE_BUBBLE_INPAINT,
        ),
        OnnxModelSpec(
            fileName = "migan_inpaint.onnx",
            url = "$BASE_URL/migan_inpaint.onnx",
            expectedSizeBytes = 28_079_181L,
            expectedSha256 = "6f1f3530a1a2324b19752018ce756088b07973cda8d7d890034ace5c8a48c40b",
            group = OnnxModelGroup.CORE_BUBBLE_INPAINT,
        ),
        OnnxModelSpec(
            fileName = "manga_ocr_encoder.onnx",
            url = "$BASE_URL/manga_ocr_encoder.onnx",
            expectedSizeBytes = 17_070_003L,
            expectedSha256 = "d1fb455a07c1508cc56a4f4e15e2ed74aca9a4d78fd220ecc0ff39625d67e1b3",
            group = OnnxModelGroup.MANGA_OCR_JA,
        ),
        OnnxModelSpec(
            fileName = "manga_ocr_decoder_init.onnx",
            url = "$BASE_URL/manga_ocr_decoder_init.onnx",
            expectedSizeBytes = 24_875_052L,
            expectedSha256 = "612f97e22848620fb36fcac611467689cb4213d91f2d84f6a19042ad57d475f1",
            group = OnnxModelGroup.MANGA_OCR_JA,
        ),
        OnnxModelSpec(
            fileName = "manga_ocr_decoder_step.onnx",
            url = "$BASE_URL/manga_ocr_decoder_step.onnx",
            expectedSizeBytes = 22_776_797L,
            expectedSha256 = "a244b814a3a669190f9eae737960997633597cfa055fa186347e872bee834bc9",
            group = OnnxModelGroup.MANGA_OCR_JA,
        ),
    )

    private val specsByName: Map<String, OnnxModelSpec> = ALL_SPECS.associateBy { it.fileName }
    private val downloadMutex = Mutex()
    private val _downloadState = MutableStateFlow<OnnxDownloadState>(OnnxDownloadState.Idle)
    val downloadState: StateFlow<OnnxDownloadState> = _downloadState.asStateFlow()

    fun specFor(fileName: String): OnnxModelSpec? = specsByName[fileName]

    fun modelFile(context: Context, fileName: String): File =
        File(File(context.filesDir, "models").apply { if (!exists()) mkdirs() }, fileName)

    fun isModelReady(context: Context, spec: OnnxModelSpec): Boolean {
        val f = modelFile(context, spec.fileName)
        return f.isFile && f.length() == spec.expectedSizeBytes
    }

    fun specsFor(includeJapaneseOcr: Boolean, includeAll: Boolean = false): List<OnnxModelSpec> =
        if (includeAll || includeJapaneseOcr) ALL_SPECS
        else ALL_SPECS.filter { it.group == OnnxModelGroup.CORE_BUBBLE_INPAINT }

    fun areModelsReady(context: Context, includeJapaneseOcr: Boolean): Boolean =
        specsFor(includeJapaneseOcr = includeJapaneseOcr).all { isModelReady(context, it) }

    fun readyCount(context: Context): Int = ALL_SPECS.count { isModelReady(context, it) }

    fun downloadedBytes(context: Context): Long {
        var total = ALL_SPECS.sumOf { spec ->
            val f = modelFile(context, spec.fileName)
            if (f.isFile) f.length() else 0L
        }
        val rapid = RapidOcrModelManager.modelFile(context)
        if (rapid.isFile) total += rapid.length()
        return total
    }

    suspend fun ensureModelDownloaded(
        context: Context,
        httpClient: OkHttpClient,
        fileName: String,
    ): Boolean {
        val spec = specFor(fileName) ?: return false
        return ensureModelsDownloaded(
            context = context,
            httpClient = httpClient,
            includeJapaneseOcr = spec.group == OnnxModelGroup.MANGA_OCR_JA,
            specsOverride = listOf(spec),
        )
    }

    suspend fun ensureModelsDownloaded(
        context: Context,
        httpClient: OkHttpClient,
        includeJapaneseOcr: Boolean,
        includeAll: Boolean = false,
        specsOverride: List<OnnxModelSpec>? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        downloadMutex.withLock {
            val targets = specsOverride ?: specsFor(includeJapaneseOcr = includeJapaneseOcr, includeAll = includeAll)
            val missing = targets.filterNot { isModelReady(context, it) }
            if (missing.isEmpty()) {
                _downloadState.value = OnnxDownloadState.Ready
                return@withLock true
            }
            val totalMissingBytes = missing.sumOf { it.expectedSizeBytes }.coerceAtLeast(1L)
            var bytesDoneBeforeCurrent = 0L
            val client = streamingClient(httpClient)
            for ((index, spec) in missing.withIndex()) {
                val ok = downloadSingleModel(
                    context = context,
                    httpClient = client,
                    spec = spec,
                    bytesDoneBeforeCurrent = bytesDoneBeforeCurrent,
                    totalBytes = totalMissingBytes,
                    fileIndex = index + 1,
                    totalFiles = missing.size,
                )
                if (!ok) {
                    _downloadState.value = OnnxDownloadState.Error(spec.fileName)
                    return@withLock false
                }
                bytesDoneBeforeCurrent += spec.expectedSizeBytes
            }
            NeuralInpaint.resetDisabled()
            _downloadState.value = OnnxDownloadState.Ready
            true
        }
    }

    private suspend fun downloadSingleModel(
        context: Context,
        httpClient: OkHttpClient,
        spec: OnnxModelSpec,
        bytesDoneBeforeCurrent: Long,
        totalBytes: Long,
        fileIndex: Int,
        totalFiles: Int,
    ): Boolean {
        val outFile = modelFile(context, spec.fileName)
        if (outFile.isFile && outFile.length() == spec.expectedSizeBytes) return true
        val tmpFile = File(outFile.parentFile, "${spec.fileName}.tmp")
        if (tmpFile.isFile && tmpFile.length() > spec.expectedSizeBytes) {
            tmpFile.delete()
        }
        for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
            var keepPartialOnIoError = false
            try {
                val resumeFrom = if (tmpFile.isFile && tmpFile.length() in 1 until spec.expectedSizeBytes) {
                    tmpFile.length()
                } else {
                    0L
                }
                _downloadState.value = OnnxDownloadState.Downloading(
                    currentFile = spec.fileName,
                    downloadedBytes = (bytesDoneBeforeCurrent + resumeFrom).coerceAtMost(totalBytes),
                    totalBytes = totalBytes,
                    fileIndex = fileIndex,
                    totalFiles = totalFiles,
                )
                val reqBuilder = Request.Builder().url(spec.url)
                if (resumeFrom > 0L) {
                    reqBuilder.header("Range", "bytes=$resumeFrom-")
                }
                val streamResult = httpClient.newCall(reqBuilder.build()).executeCancellable { resp ->
                    if (resp.code == 416) {
                        tmpFile.delete()
                        return@executeCancellable StreamOutcome.RETRY
                    }
                    if (!resp.isSuccessful) {
                        if (BuildConfig.DEBUG) Log.d(TAG, "download HTTP ${resp.code} for ${spec.fileName} (attempt $attempt)")
                        return@executeCancellable StreamOutcome.RETRY
                    }
                    val body = resp.body ?: return@executeCancellable StreamOutcome.RETRY
                    val appending = resp.code == 206 && resumeFrom > 0L
                    var fileTotal = if (appending) resumeFrom else 0L
                    var lastEmitMs = System.currentTimeMillis()
                    keepPartialOnIoError = true
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile, appending).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                fileTotal += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                    lastEmitMs = now
                                    _downloadState.value = OnnxDownloadState.Downloading(
                                        currentFile = spec.fileName,
                                        downloadedBytes = (bytesDoneBeforeCurrent + fileTotal).coerceAtMost(totalBytes),
                                        totalBytes = totalBytes,
                                        fileIndex = fileIndex,
                                        totalFiles = totalFiles,
                                    )
                                }
                            }
                        }
                    }
                    StreamOutcome.STREAMED
                }
                if (streamResult == StreamOutcome.STREAMED && tmpFile.isFile) {
                    val actualSize = tmpFile.length()
                    val hex = sha256OfFile(tmpFile)
                    if (actualSize == spec.expectedSizeBytes && hex.equals(spec.expectedSha256, ignoreCase = true)) {
                        if (!tmpFile.renameTo(outFile)) {
                            tmpFile.copyTo(outFile, overwrite = true)
                            tmpFile.delete()
                        }
                        return true
                    }
                    if (BuildConfig.DEBUG) {
                        Log.d(TAG, "integrity mismatch for ${spec.fileName}: size=$actualSize (want ${spec.expectedSizeBytes}) sha=$hex")
                    }
                    tmpFile.delete()
                    keepPartialOnIoError = false
                }
            } catch (e: CancellationException) {
                tmpFile.delete()
                throw e
            } catch (e: IOException) {
                if (BuildConfig.DEBUG) Log.d(TAG, "download IO error for ${spec.fileName} (attempt $attempt): ${e.message}")
                if (!keepPartialOnIoError || (tmpFile.isFile && tmpFile.length() > spec.expectedSizeBytes)) {
                    tmpFile.delete()
                }
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.d(TAG, "download failed for ${spec.fileName} (attempt $attempt): ${e.message}")
                tmpFile.delete()
                return false
            }
            if (attempt < MAX_DOWNLOAD_ATTEMPTS) {
                delay(RETRY_BACKOFF_MS)
            }
        }
        tmpFile.delete()
        return false
    }

    private enum class StreamOutcome { STREAMED, RETRY }

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun deleteAllDownloadedModels(context: Context) {
        ALL_SPECS.forEach { spec ->
            val f = modelFile(context, spec.fileName)
            if (f.exists()) f.delete()
            File(f.parentFile, "${spec.fileName}.tmp").delete()
        }
        RapidOcrModelManager.delete(context)
        IdleReleased.releaseAllIdle()
        NeuralInpaint.resetDisabled()
        _downloadState.value = OnnxDownloadState.Idle
    }
}
