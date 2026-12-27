package com.haise.jiyu.update

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.os.Environment
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.haise.jiyu.di.ApiHttpClient
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.util.report
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Stav stahování aktualizace zobrazovaný přímo v appce. */
sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState
    /** [progress] 0-100, nebo -1 dokud server nezná celkovou velikost souboru. */
    data class Downloading(val progress: Int) : UpdateDownloadState
    data object ReadyToInstall : UpdateDownloadState
    /** [reason] používá kódy kompatibilní s [AboutSettingsScreen] (`1009` = málo místa,
     * [ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED] = neplatný podpis / SHA-256 / URL). */
    data class Failed(val reason: Int?) : UpdateDownloadState
}

/**
 * SEC-8: povolené cíle přesměrování (301/302/303/307/308) z GitHub Releases download URL.
 * Počáteční URL musí vždy projít [isAllowedApkUrl] (`github.com/morg1z/jiyu/releases/download/...`);
 * GitHub poté standardně přesměruje na podepsaný CDN asset na `*.githubusercontent.com`.
 * Každý hop přesměrování musí zůstat na HTTPS, bez userinfo a výhradně na GitHub doménách.
 */
internal fun isAllowedApkRedirectUrl(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.scheme != "https" || uri.userInfo != null) return false
    val host = uri.host?.lowercase()?.trimEnd('.') ?: return false
    return host == "github.com" ||
        host.endsWith(".github.com") ||
        host == "githubusercontent.com" ||
        host.endsWith(".githubusercontent.com")
}

internal sealed interface ApkDownloadResult {
    data class Success(val file: File, val sha256: String) : ApkDownloadResult
    data class Failure(val reason: Int?, val cause: Throwable? = null) : ApkDownloadResult
}

/**
 * Čistě JVM-testovatelné streamované stažení APK přes OkHttp do soukromého dočasného souboru
 * s průběžným výpočtem SHA-256, ruční validací každého přesměrování a pevným bajtovým stropem.
 */
internal fun streamVerifiedApkDownload(
    baseClient: OkHttpClient,
    initialUrl: String,
    tmpFile: File,
    expectedSha256: String?,
    maxBytes: Long = ApkUpdateInstaller.MAX_APK_BYTES,
    validateInitialUrl: (String) -> Boolean = ::isAllowedApkUrl,
    validateRedirectUrl: (String) -> Boolean = ::isAllowedApkRedirectUrl,
    onProgress: (Int) -> Unit = {},
): ApkDownloadResult {
    if (!validateInitialUrl(initialUrl)) {
        return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
    }
    if (expectedSha256 != null && !Regex("^[0-9a-fA-F]{64}$").matches(expectedSha256)) {
        return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
    }

    val downloadClient = baseClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.MINUTES)
        .build()

    var currentUrl = initialUrl
    var hops = 0
    while (hops <= ApkUpdateInstaller.MAX_REDIRECT_HOPS) {
        val request = Request.Builder()
            .url(currentUrl)
            .header("Accept", "application/vnd.android.package-archive, application/octet-stream")
            .build()
        downloadClient.newCall(request).execute().use { response ->
            if (response.code in listOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                    ?: return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
                val resolved = response.request.url.resolve(location)?.toString()
                    ?: return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
                if (!validateRedirectUrl(resolved)) {
                    return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
                }
                currentUrl = resolved
                hops++
                return@use
            }
            if (!response.isSuccessful) {
                return ApkDownloadResult.Failure(null, IOException("HTTP ${response.code} downloading update APK"))
            }
            val body = response.body
                ?: return ApkDownloadResult.Failure(null, IOException("Empty update APK response body"))
            val totalBytes = body.contentLength()
            if (totalBytes > maxBytes) {
                return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
            }
            tmpFile.parentFile?.mkdirs()
            if (tmpFile.exists()) tmpFile.delete()

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReportedProgress = -2
            try {
                body.byteStream().use { input ->
                    tmpFile.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            downloaded += read
                            if (downloaded > maxBytes) {
                                tmpFile.delete()
                                return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
                            }
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                            val progress = if (totalBytes > 0) {
                                ((downloaded * 100) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }
                            if (progress != lastReportedProgress) {
                                lastReportedProgress = progress
                                onProgress(progress)
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                tmpFile.delete()
                val msg = e.message.orEmpty()
                val reason = if (msg.contains("ENOSPC", ignoreCase = true) || msg.contains("No space", ignoreCase = true)) {
                    DownloadManager.ERROR_INSUFFICIENT_SPACE
                } else {
                    null
                }
                return ApkDownloadResult.Failure(reason, e)
            }

            if (downloaded == 0L) {
                tmpFile.delete()
                return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
            }

            val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
            if (expectedSha256 != null && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
                tmpFile.delete()
                return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
            }
            return ApkDownloadResult.Success(tmpFile, actualSha256)
        }
    }
    return ApkDownloadResult.Failure(ApkUpdateInstaller.REASON_INTEGRITY_CHECK_FAILED)
}

/**
 * Stažení a ověřená instalace aktualizace přímo do soukromého úložiště aplikace (`filesDir/updates/`).
 *
 * Proč bez systémového DownloadManageru do `ExternalFilesDir`:
 * 1) `ExternalFilesDir` je přístupné dalším aplikacím se storage oprávněními (TOCTOU riziko
 *    mezi ověřením SHA-256 a otevřením systémového instalátoru).
 * 2) Přímé stažení přes [@ApiHttpClient] garantuje HTTPS bez scrapovacích interceptorů/proxy/cookies
 *    a kontroluje každý hop přesměrování na oficiální GitHub domény.
 * 3) Před spuštěním systémového instalátoru se vždy ověří nejen volitelný SHA-256 z release
 *    poznámek, ale také shoda `packageName` a podpisového certifikátu staženého APK s právě
 *    nainstalovanou aplikací.
 */
@Singleton
class ApkUpdateInstaller @Inject constructor(
    private val settings: SettingsRepository,
    @param:ApiHttpClient private val httpClient: OkHttpClient,
) {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var downloadJob: Job? = null

    private val _downloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    /**
     * Nezávislé na [downloadState] - uživatel může kompaktní banner schovat
     * (viz [dismissOverlay]), zatímco stahování dál běží a Nastavení ukazuje postup.
     */
    private val _overlayVisible = MutableStateFlow(false)
    val overlayVisible: StateFlow<Boolean> = _overlayVisible.asStateFlow()

    /**
     * Stáhne APK do soukromé složky `filesDir/updates/`, ověří integritu (SHA-256 + podpisový
     * certifikát proti nainstalované appce) a teprve poté vydá jednorázové `FileProvider` URI
     * systémovému instalátoru balíčků.
     */
    fun startDownload(context: Context, apkUrl: String, version: String, expectedSha256: String?) {
        if (_downloadState.value is UpdateDownloadState.Downloading) return
        val appContext = context.applicationContext
        downloadJob?.cancel()
        _downloadState.value = UpdateDownloadState.Downloading(0)
        _overlayVisible.value = true
        downloadJob = scope.launch {
            try {
                cleanupLegacyDownloads(appContext)
                val updatesDir = File(appContext.filesDir, UPDATES_DIR).apply { mkdirs() }
                val tmpFile = File(updatesDir, TMP_APK_FILE_NAME)
                val finalFile = File(updatesDir, APK_FILE_NAME)
                tmpFile.delete()
                finalFile.delete()

                val result = withContext(Dispatchers.IO) {
                    streamVerifiedApkDownload(
                        baseClient = httpClient,
                        initialUrl = apkUrl,
                        tmpFile = tmpFile,
                        expectedSha256 = expectedSha256,
                        onProgress = { progress ->
                            _downloadState.value = UpdateDownloadState.Downloading(progress)
                        },
                    )
                }

                when (result) {
                    is ApkDownloadResult.Failure -> {
                        tmpFile.delete()
                        result.cause?.report("update:download:$version")
                        _downloadState.value = UpdateDownloadState.Failed(reason = result.reason)
                    }
                    is ApkDownloadResult.Success -> {
                        val signatureMatches = withContext(Dispatchers.IO) {
                            verifyApkMatchesInstalledSigner(appContext, result.file)
                        }
                        if (!signatureMatches) {
                            result.file.delete()
                            _downloadState.value = UpdateDownloadState.Failed(reason = REASON_INTEGRITY_CHECK_FAILED)
                            return@launch
                        }
                        val moved = withContext(Dispatchers.IO) {
                            if (finalFile.exists()) finalFile.delete()
                            result.file.renameTo(finalFile) || run {
                                result.file.copyTo(finalFile, overwrite = true)
                                result.file.delete()
                                finalFile.exists()
                            }
                        }
                        if (!moved) {
                            result.file.delete()
                            finalFile.delete()
                            _downloadState.value = UpdateDownloadState.Failed(reason = null)
                            return@launch
                        }
                        _downloadState.value = UpdateDownloadState.ReadyToInstall
                        installDownloadedFile(appContext, finalFile)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.report("update:startDownload")
                _downloadState.value = UpdateDownloadState.Failed(reason = null)
            }
        }
    }

    /** Skryje overlay bez zrušení běžícího stahování. */
    fun dismissOverlay() {
        _overlayVisible.value = false
    }

    /** false = uživatel ještě nepovolil appce instalovat balíčky (Android 8+). */
    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /** Otevře systémové nastavení, kde uživatel povolí instalaci z této appky. */
    fun requestInstallPermission(context: Context) {
        val intent = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            .setData("package:${context.packageName}".toUri())
        context.startActivity(intent)
    }

    /**
     * Uklidí případné staré záznamy/soubory po předchozím DownloadManager mechanismu
     * (`pendingUpdateDownloadId` a soubor v `ExternalFilesDir/Downloads`).
     */
    private suspend fun cleanupLegacyDownloads(context: Context) {
        withContext(Dispatchers.IO) {
            settings.pendingUpdateDownloadId.first()?.let { oldId ->
                runCatching {
                    val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                    manager?.remove(oldId)
                }
                settings.setPendingUpdateDownloadId(null)
            }
            runCatching {
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?.resolve(APK_FILE_NAME)
                    ?.takeIf { it.exists() }
                    ?.delete()
            }
        }
    }

    /**
     * Ověří, že stažený APK archiv patří stejnému `packageName` a je podepsaný stejným
     * certifikátem jako aktuálně běžící instalace aplikace.
     */
    private fun verifyApkMatchesInstalledSigner(context: Context, apkFile: File): Boolean {
        if (!apkFile.isFile) return false
        val pm = context.packageManager
        val flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags) ?: return false
        if (archiveInfo.packageName != context.packageName) return false
        val installedInfo = runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull() ?: return false
        val archiveSigners = signerDigests(archiveInfo.signingInfo)
        val installedSigners = signerDigests(installedInfo.signingInfo)
        return archiveSigners.isNotEmpty() && archiveSigners == installedSigners
    }

    private fun signerDigests(signingInfo: SigningInfo?): Set<String> {
        if (signingInfo == null) return emptySet()
        val signers = if (signingInfo.hasMultipleSigners()) {
            signingInfo.apkContentsSigners
        } else {
            signingInfo.signingCertificateHistory ?: signingInfo.apkContentsSigners
        } ?: return emptySet()
        val digest = MessageDigest.getInstance("SHA-256")
        return signers.map { sig ->
            digest.reset()
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /** Otevře systémový instalátor balíčků nad ověřeným soukromým APK přes FileProvider. */
    private fun installDownloadedFile(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        }
        context.startActivity(intent)
    }

    companion object {
        /** Sentinel pro [UpdateDownloadState.Failed.reason] - neshoda SHA-256, podpisu nebo URL.
         * Záporná hodnota nekoliduje s `DownloadManager.ERROR_*` kódy (ty jsou kladné). */
        const val REASON_INTEGRITY_CHECK_FAILED = -1
        internal const val UPDATES_DIR = "updates"
        internal const val APK_FILE_NAME = "jiyu-update.apk"
        internal const val TMP_APK_FILE_NAME = "jiyu-update.apk.tmp"
        internal const val MAX_APK_BYTES = 512L * 1024 * 1024 // 512 MB horní pojistka
        internal const val MAX_REDIRECT_HOPS = 5
    }
}
