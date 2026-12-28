package com.haise.jiyu.update

import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.haise.jiyu.di.ApiHttpClient
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

data class UpdateInfo(
    val version: String,
    val releaseUrl: String,
    val notes: String,
    val apkUrl: String?,
    /** SHA-256 otisk APK assetu, pokud ho release poznámky obsahují - viz [extractSha256FromReleaseNotes]. */
    val sha256: String?,
)

/**
 * Výsledek kontroly aktualizací (UPD-L1) — odlišuje skutečné „máš nejnovější verzi“
 * od výpadku sítě, rate-limitu GitHub API či neplatné odpovědi.
 */
sealed interface UpdateCheckResult {
    data class Available(val info: UpdateInfo) : UpdateCheckResult
    data object UpToDate : UpdateCheckResult
    data class Error(val cause: Throwable) : UpdateCheckResult
}

/** Vytaženo mimo třídu, aby šlo testovat bez OkHttpClient mocku - stejný vzor jako `SourceResolverViewModel`'s top-level `internal fun`. */
internal fun isNewerVersion(remote: String, current: String): Boolean {
    val r = remote.split(".").mapNotNull { it.toIntOrNull() }
    val c = current.split(".").mapNotNull { it.toIntOrNull() }
    for (i in 0 until maxOf(r.size, c.size)) {
        val rv = r.getOrElse(i) { 0 }
        val cv = c.getOrElse(i) { 0 }
        if (rv != cv) return rv > cv
    }
    return false
}

/**
 * Vytáhne SHA-256 otisk APK z release poznámek, pokud ho obsahují (konvence: řádek jako
 * "sha256: <64 hex znaků>" nebo "SHA-256: <...>"). Parsuje se z PLNÉHO textu release body,
 * ne z [UpdateInfo.notes] (ten je zkrácený na 500 znaků jen pro zobrazení - digest by tak
 * mohl zmizet, kdyby release poznámky byly delší). `null`, když release žádný digest
 * neobsahuje (starší vydání před zavedením týhle konvence). [ApkUpdateInstaller]
 * i v takovém případě vyžaduje shodu balíčku a podpisového certifikátu.
 */
internal fun extractSha256FromReleaseNotes(body: String): String? =
    Regex("(?i)sha-?256[:\\s]*([0-9a-fA-F]{64})").find(body)?.groupValues?.get(1)?.lowercase()

/**
 * SEC-8: `browser_download_url` z release JSONu pustíme jen když vede přes HTTPS přímo
 * na repozitář `github.com/morg1z/jiyu/releases/download/...` (bez cizích repozitářů,
 * bez userinfo a bez path traversal segmentů `..`).
 */
internal fun isAllowedApkUrl(url: String): Boolean {
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    if (uri.scheme != "https" || uri.userInfo != null) return false
    val host = uri.host?.lowercase() ?: return false
    if (host != "github.com") return false
    val path = uri.rawPath ?: return false
    if (!path.startsWith("/morg1z/jiyu/releases/download/")) return false
    if (path.split('/').any { it == ".." }) return false
    return path.length > "/morg1z/jiyu/releases/download/".length
}

/** Ověří `html_url` release stránky před otevřením v prohlížeči (`ACTION_VIEW`). */
internal fun isAllowedReleaseUrl(url: String): Boolean {
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
    if (uri.scheme != "https" || uri.userInfo != null) return false
    val host = uri.host?.lowercase() ?: return false
    val path = uri.rawPath ?: return false
    return host == "github.com" &&
        path.startsWith("/morg1z/jiyu/releases") &&
        path.split('/').none { it == ".." }
}

/**
 * Kontroluje nejnovější GitHub Release repozitáře jako jednoduchou náhradu
 * Play Store auto-update mechanismu (appka není publikovaná na Play Store).
 */
@Singleton
class UpdateChecker internal constructor(
    private val client: OkHttpClient,
    private val releasesUrl: String,
) {
    @Inject constructor(@ApiHttpClient client: OkHttpClient) : this(client, RELEASES_URL)

    companion object {
        private const val RELEASES_URL = "https://api.github.com/repos/morg1z/jiyu/releases/latest"
        private const val FALLBACK_RELEASES_HTML_URL = "https://github.com/morg1z/jiyu/releases"
    }

    /**
     * Kontroluje nejnovější GitHub Release a rozlišuje stav [UpdateCheckResult.UpToDate]
     * od síťové/HTTP/parsovací chyby [UpdateCheckResult.Error] (UPD-L1).
     */
    suspend fun checkForUpdateResult(currentVersion: String): UpdateCheckResult = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(releasesUrl)
                .header("Accept", "application/vnd.github+json")
                .build()
            val body = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext UpdateCheckResult.Error(
                        IOException("HTTP ${resp.code} from $releasesUrl")
                    )
                }
                resp.body?.string()
            }
            if (body.isNullOrBlank()) {
                return@withContext UpdateCheckResult.Error(IOException("Empty release metadata response"))
            }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").removePrefix("v").trim()
            if (tag.isEmpty()) {
                return@withContext UpdateCheckResult.Error(IOException("Missing tag_name in release metadata"))
            }
            val fullNotes = json.optString("body")
            val notes = fullNotes.take(500)
            val sha256 = extractSha256FromReleaseNotes(fullNotes)
            val url = json.optString("html_url").takeIf { isAllowedReleaseUrl(it) } ?: FALLBACK_RELEASES_HTML_URL
            val assets = json.optJSONArray("assets")
            var apkUrl: String? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                        // SEC-8: jen github.com/https - cizi host se zahodi, APK se
                        // pak stáhne jen přes releaseUrl (otevřený release v prohlížeči
                        // nepoužíváme, ale uživatel může APK vyhledat ručně).
                        apkUrl = asset.optString("browser_download_url").takeIf { isAllowedApkUrl(it) }
                        break
                    }
                }
            }
            if (isNewerVersion(tag, currentVersion)) {
                UpdateCheckResult.Available(UpdateInfo(tag, url, notes, apkUrl, sha256))
            } else {
                UpdateCheckResult.UpToDate
            }
        } catch (e: Exception) {
            e.rethrowIfControl()
            UpdateCheckResult.Error(e)
        }
    }

    suspend fun checkForUpdate(currentVersion: String): UpdateInfo? =
        (checkForUpdateResult(currentVersion) as? UpdateCheckResult.Available)?.info
}
