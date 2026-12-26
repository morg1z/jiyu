package com.haise.jiyu.util

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.haise.jiyu.R
import com.haise.jiyu.source.SourceRateLimitedException
import org.json.JSONException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale

/**
 * Strukturovaný popis uživatelské chyby odvozený z výjimky (audit UI-09).
 * [Resource] odkazuje přímo do `strings.xml` ve všech lokalizacích, takže text respektuje
 * aktivní jazyk aplikace; [Literal] nese vlastní text výjimky (např. [SourceParseException]).
 */
sealed interface FriendlyError {
    data class Resource(
        @param:StringRes val resId: Int,
        val args: List<Any> = emptyList(),
    ) : FriendlyError

    data class Literal(val message: String) : FriendlyError
}

/**
 * Překládá [FriendlyError] na lokalizovaný řetězec přes `Application` kontext inicializovaný
 * v `JiyuApp.onCreate` a aktivní per-app locale z [AppCompatDelegate.getApplicationLocales].
 * Bez Android kontextu (čisté JVM jednotkové testy bez Robolectricu) se použije výchozí
 * fallback odpovídající `res/values/strings.xml`.
 */
object FriendlyErrorResolver {
    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    internal fun resetForTest() {
        appContext = null
    }

    fun getString(context: Context, @StringRes resId: Int, vararg args: Any): String {
        val localized = localizedContext(context)
        return if (args.isEmpty()) localized.getString(resId)
        else localized.getString(resId, *args)
    }

    fun resolve(error: FriendlyError, context: Context? = appContext): String = when (error) {
        is FriendlyError.Literal -> error.message
        is FriendlyError.Resource -> {
            val ctx = context ?: appContext
            if (ctx != null) {
                try {
                    val localized = localizedContext(ctx)
                    val resolved = if (error.args.isEmpty()) localized.getString(error.resId)
                    else localized.getString(error.resId, *error.args.toTypedArray())
                    resolved.ifBlank { jvmFallback(error) }
                } catch (_: Exception) {
                    jvmFallback(error)
                }
            } else {
                jvmFallback(error)
            }
        }
    }

    private fun localizedContext(base: Context): Context {
        val chosen = activeAppLocale(base) ?: return base
        val config = Configuration(base.resources.configuration)
        config.setLocale(chosen)
        return base.createConfigurationContext(config)
    }

    private fun activeAppLocale(base: Context): Locale? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val platformLocales = try {
                base.getSystemService(LocaleManager::class.java)?.applicationLocales
            } catch (_: Throwable) {
                null
            }
            if (platformLocales != null && !platformLocales.isEmpty) return platformLocales[0]
        }
        val compatLocales = try {
            AppCompatDelegate.getApplicationLocales()
        } catch (_: Throwable) {
            LocaleListCompat.getEmptyLocaleList()
        }
        return if (!compatLocales.isEmpty) compatLocales[0] else null
    }

    private fun jvmFallback(error: FriendlyError.Resource): String {
        val template = JVM_DEFAULT_TEMPLATES[error.resId] ?: return error.args.joinToString(" ")
        return if (error.args.isEmpty()) template else String.format(template, *error.args.toTypedArray())
    }

    // Výhradně pro bezkontextové JVM testy (v běžící aplikaci je vždy inicializován appContext
    // a řetězce se čtou z res/values{,-en,-es,-fr}/strings.xml).
    private val JVM_DEFAULT_TEMPLATES: Map<Int, String> = mapOf(
        R.string.error_rate_limited_seconds to "Příliš mnoho požadavků - zkus to znovu za %1\$ds",
        R.string.error_rate_limited_generic to "Příliš mnoho požadavků - zkus to znovu za chvíli",
        R.string.error_no_network to "Bez připojení k internetu",
        R.string.error_unknown_host to "Server nedostupný nebo špatná adresa zdroje",
        R.string.error_timeout to "Vypršel časový limit připojení",
        R.string.error_cloudflare_blocked to "Web zablokoval přístup z tohoto zařízení (ochrana proti robotům)",
        R.string.error_cloudflare_protected to "Web je chráněný Cloudflare - ověření se nepodařilo, zkus „Vyřešit ověření“",
        R.string.error_chapter_preview_only to "Zdroj poskytuje mimo svůj web jen ukázku kapitoly",
        R.string.error_auth_required to "Zdroj vyžaduje přihlášení",
        R.string.error_interactive_action_required to "Zdroj vyžaduje akci na webu",
        R.string.error_source_moved to "Web se přestěhoval na %1\$s",
        R.string.error_invalid_response to "Web vrátil neplatnou odpověď (možná změnil strukturu)",
        R.string.error_http_forbidden to "Web zamítl přístup (HTTP 403)",
        R.string.error_http_not_found to "Stránka na webu neexistuje (HTTP %1\$d)",
        R.string.error_http_server to "Server zdroje má výpadek (HTTP %1\$d)",
        R.string.error_http_generic to "Web vrátil chybu (HTTP %1\$d)",
        R.string.error_network_generic to "Chyba sítě - zkontroluj připojení k internetu",
        R.string.error_unexpected to "Neočekávaná chyba (%1\$s)",
    )
}

/** Mapuje výjimku ze zdroje/sítě na typovaný [FriendlyError] bez závislosti na jazyku. */
fun Throwable.toFriendlyError(): FriendlyError = when (this) {
    is SourceRateLimitedException -> if (retryAfterMs > 0) {
        FriendlyError.Resource(R.string.error_rate_limited_seconds, listOf((retryAfterMs / 1000).coerceAtLeast(1)))
    } else {
        FriendlyError.Resource(R.string.error_rate_limited_generic)
    }
    is NoNetworkException                 -> FriendlyError.Resource(R.string.error_no_network)
    is UnknownHostException               -> FriendlyError.Resource(R.string.error_unknown_host)
    is SocketTimeoutException             -> FriendlyError.Resource(R.string.error_timeout)
    is CloudflareBlockedException         -> FriendlyError.Resource(R.string.error_cloudflare_blocked)
    is CloudflareProtectedException       -> FriendlyError.Resource(R.string.error_cloudflare_protected)
    is SourceParseException               -> FriendlyError.Literal(userMessage)
    is ChapterPreviewOnlyException        -> FriendlyError.Resource(R.string.error_chapter_preview_only)
    is AuthRequiredException              -> FriendlyError.Resource(R.string.error_auth_required)
    is InteractiveActionRequiredException -> FriendlyError.Resource(R.string.error_interactive_action_required)
    is SourceMovedException               -> FriendlyError.Resource(R.string.error_source_moved, listOf(newHost))
    is JSONException                      -> FriendlyError.Resource(R.string.error_invalid_response)
    is IOException                        -> when (val code = httpStatusCode()) {
        null -> FriendlyError.Resource(R.string.error_network_generic)
        403 -> FriendlyError.Resource(R.string.error_http_forbidden)
        404, 410 -> FriendlyError.Resource(R.string.error_http_not_found, listOf(code))
        in 500..599 -> FriendlyError.Resource(R.string.error_http_server, listOf(code))
        else -> FriendlyError.Resource(R.string.error_http_generic, listOf(code))
    }
    else -> message?.takeIf { it.isNotBlank() }?.let(FriendlyError::Literal)
        ?: FriendlyError.Resource(R.string.error_unexpected, listOf(this::class.simpleName ?: "Error"))
}

/**
 * Mapuje výjimky ze zdrojů a sítě na srozumitelnou lokalizovanou hlášku podle [context]
 * (nebo aktivního aplikačního kontextu z [FriendlyErrorResolver]).
 */
fun Throwable.toFriendlyMessage(context: Context): String =
    FriendlyErrorResolver.resolve(toFriendlyError(), context)

fun Throwable.toFriendlyMessage(): String =
    FriendlyErrorResolver.resolve(toFriendlyError())
