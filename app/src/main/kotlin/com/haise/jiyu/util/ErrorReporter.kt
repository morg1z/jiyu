package com.haise.jiyu.util

import android.util.Log
import com.google.firebase.Firebase
import com.google.firebase.crashlytics.crashlytics
import com.haise.jiyu.BuildConfig
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/**
 * Jediné místo, kudy se hlásí zachycené (nefatální) výjimky.
 *
 * Proč vůbec existuje: kód měl přes 400 míst se vzorem `catch (_: Exception) { ... }`,
 * které chybu spolkly beze stopy, a přitom NULA volání `Log.e`/`recordException`. Když
 * uživatel nahlásil rozbitý překlad nebo mrtvý zdroj, nebylo se od čeho odpíchnout -
 * každá diagnóza znamenala znovu postavit emulátor a ručně dovnitř vpíchnout dočasné
 * logování. Crashlytics je v projektu zapojený, ale sám o sobě zachytí jen tvrdé pády;
 * přesně ty spolknuté výjimky, které se projeví jako "nefunguje to", k němu nikdy
 * nedorazily.
 *
 * Záměrně NEHLÁSÍ všechno - viz [isExpectedNoise]. Výpadek sítě nebo timeout je u appky,
 * která leze na desítky cizích webů, normální provozní stav, ne chyba k prošetření;
 * kdyby šly do Crashlytics taky, skutečné chyby by se v nich utopily.
 *
 * Všechny zprávy, kontexty i breadcrumby před zápisem do logcatu a Crashlytics procházejí
 * přes [sanitizeSensitiveText], aby nemohly uniknout OAuth tokeny, cookies, JWT ani API klíče.
 */
object ErrorReporter {

    private const val TAG = "Jiyu"

    private val URL_USERINFO_REGEX = Regex("""(https?://)([^/\s@:]+:[^/\s@]+)@""", RegexOption.IGNORE_CASE)
    private val AUTH_HEADER_REGEX = Regex(
        """\b(authorization|proxy-authorization|x-goog-api-key|x-api-key)\s*[:=]\s*(?:bearer\s+|basic\s+)?[^\s,;'"}\]]+""",
        RegexOption.IGNORE_CASE,
    )
    private val COOKIE_HEADER_REGEX = Regex(
        """\b(set-cookie|cookie)\s*[:=]\s*[^\r\n]+""",
        RegexOption.IGNORE_CASE,
    )
    private val BEARER_BASIC_REGEX = Regex(
        """\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{8,}""",
        RegexOption.IGNORE_CASE,
    )
    private val JWT_REGEX = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\b""")
    private val QUERY_SECRET_REGEX = Regex(
        """([?&#\s,;]|^)(access_token|refresh_token|id_token|api_key|apikey|token|password|passwd|secret|client_secret|code_verifier|session_token|code)=([^&#\s,;'"}\]]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val PROVIDER_KEY_REGEX = Regex(
        """\b(?:sk-[A-Za-z0-9_-]{16,}|gsk_[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{20,}|sb_secret_[A-Za-z0-9_-]{16,}|sbp_[A-Za-z0-9_-]{16,})\b""",
    )

    /**
     * Zamaskuje potenciální tajemství (Bearer/Basic tokeny, JWT, Authorization/Cookie hlavičky,
     * URL userinfo, citlivé query/form parametry a API klíče) dřív, než se text dostane do
     * logcatu nebo Firebase Crashlytics.
     */
    internal fun sanitizeSensitiveText(input: String): String {
        if (input.isEmpty()) return input
        var out = URL_USERINFO_REGEX.replace(input) { "${it.groupValues[1]}[REDACTED]@" }
        out = AUTH_HEADER_REGEX.replace(out) { "${it.groupValues[1]}: [REDACTED]" }
        out = COOKIE_HEADER_REGEX.replace(out) { "${it.groupValues[1]}: [REDACTED]" }
        out = BEARER_BASIC_REGEX.replace(out) { "${it.groupValues[1]} [REDACTED]" }
        out = JWT_REGEX.replace(out, "[REDACTED_JWT]")
        out = QUERY_SECRET_REGEX.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}=[REDACTED]" }
        out = PROVIDER_KEY_REGEX.replace(out, "[REDACTED_KEY]")
        return out
    }

    /**
     * Pokud zpráva výjimky (nebo některé příčiny v `cause` řetězci) obsahuje citlivé údaje,
     * vrátí sanitizovanou kopii se zachovaným původním jménem třídy a stack tracem.
     * Pokud nic citlivého neobsahuje, vrací původní instanci beze změny.
     */
    internal fun sanitizeThrowable(t: Throwable): Throwable =
        sanitizeThrowableInternal(t, mutableSetOf())

    private fun sanitizeThrowableInternal(t: Throwable, visited: MutableSet<Throwable>): Throwable {
        if (!visited.add(t)) return SanitizedThrowable(t.javaClass.name, "[repeated exception]", null)
        val rawMsg = t.message
        val safeMsg = rawMsg?.let(::sanitizeSensitiveText)
        val rawCause = t.cause
        val safeCause = rawCause?.let { sanitizeThrowableInternal(it, visited) }
        val suppressed = t.suppressed
        val safeSuppressed = suppressed.map { sanitizeThrowableInternal(it, visited) }
        if (safeMsg == rawMsg && safeCause === rawCause &&
            suppressed.indices.all { suppressed[it] === safeSuppressed[it] }
        ) return t
        return SanitizedThrowable(
            originalClassName = t::class.java.name,
            message = safeMsg,
            cause = safeCause,
        ).apply {
            stackTrace = t.stackTrace
            safeSuppressed.forEach { addSuppressed(it) }
        }
    }

    private class SanitizedThrowable(
        private val originalClassName: String,
        message: String?,
        cause: Throwable?,
    ) : RuntimeException(message, cause) {
        override fun toString(): String =
            if (message.isNullOrEmpty()) originalClassName else "$originalClassName: $message"
    }

    /**
     * Chyby, které nejsou defekt v appce, ale běžný stav okolního světa - nemá smysl je
     * posílat do Crashlytics. Do logu jdou dál (jen tišeji), aby byly vidět při lokálním
     * ladění.
     *
     * [CancellationException] je tu proto, že zrušení korutiny (uživatel odlistoval pryč,
     * ViewModel zanikl) NENÍ chyba - je to normální řízení toku, a hlásit ho by znamenalo
     * zaplavit dashboard pokaždé, když někdo zavře čtečku.
     */
    internal fun isExpectedNoise(t: Throwable): Boolean = when (t) {
        is CancellationException -> true
        is UnknownHostException -> true
        is SocketTimeoutException -> true
        is InterruptedIOException -> true
        is IOException -> true
        else -> false
    }

    /**
     * Nahlásí zachycenou výjimku. [context] má říct, CO se nepovedlo a u čeho - ne jen
     * "chyba", ale třeba "ocr:page=12" nebo "source:mangapark:chapterList" - v Crashlytics
     * je to jediné, podle čeho se dá nález zařadit.
     */
    fun report(context: String, t: Throwable) {
        val safeContext = sanitizeSensitiveText(context)
        val noise = isExpectedNoise(t)
        if (noise) {
            Log.d(TAG, "$safeContext: ${t.friendlyLabel()}")
            return
        }
        val safeThrowable = sanitizeThrowable(t)
        Log.e(TAG, safeContext, safeThrowable)
        if (!BuildConfig.FIREBASE_ENABLED) return
        runCatching {
            Firebase.crashlytics.log(safeContext)
            Firebase.crashlytics.recordException(safeThrowable)
        }
    }

    /** Krátký popis do logu - u očekávaného šumu nechceme celý stack trace. */
    private fun Throwable.friendlyLabel(): String =
        "${this::class.simpleName}: ${sanitizeSensitiveText(message.orEmpty()).take(120)}"

    /**
     * Ne-fatal stopa pro inkonzistentní stavy, které "nemají nastat", ale nejsou
     * výjimka - nenajde se kapitola v seznamu, zvláštní přechod stavu atd.
     * Zaloguje se (Log.w) a připne jako Crashlytics breadcrumb: při případném
     * pozdějším crashi nebo reportu je vidět, že stav nastal a kde - jde čistě
     * o vystopování, žádná Crashlytics issue se nevytváří.
     */
    fun breadcrumb(context: String, detail: String) {
        val msg = "${sanitizeSensitiveText(context)}: ${sanitizeSensitiveText(detail)}"
        Log.w(TAG, msg)
        if (!BuildConfig.FIREBASE_ENABLED) return
        runCatching { Firebase.crashlytics.log(msg.take(500)) }
    }
}

/**
 * Zkratka pro [ErrorReporter.report] použitelná přímo v `catch` bloku:
 * `catch (e: Exception) { e.report("translate:chapter") ; null }`
 */
fun Throwable.report(context: String) = ErrorReporter.report(context, this)
