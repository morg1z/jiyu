package com.haise.jiyu.auth

import android.content.Context
import androidx.annotation.StringRes
import com.haise.jiyu.R
import com.haise.jiyu.util.toFriendlyMessage
import io.github.jan.supabase.exceptions.HttpRequestException
import io.github.jan.supabase.exceptions.RestException
import java.io.IOException

/**
 * Srozumitelná hláška k chybě přihlášení. `message` od Supabase je anglická a nese i adresu
 * a hlavičky požadavku, takže se uživateli nikdy neukazuje celá.
 */
internal fun Throwable.toAuthMessage(context: Context): String = when (this) {
    is RestException -> context.getString(authErrorText(message.orEmpty()))
    is HttpRequestException -> IOException(this).toFriendlyMessage(context)
    else -> toFriendlyMessage(context)
}

/** Rozlišuje podle kódu i podle věty - starší odpovědi serveru kód neobsahují. */
@StringRes
internal fun authErrorText(message: String): Int {
    // Za prvním řádkem následuje URL a hlavičky; "email" nebo "password" v nich nic neznamená.
    val reason = message.lineSequence().firstOrNull().orEmpty().lowercase()
    fun has(vararg parts: String) = parts.any { it in reason }
    return when {
        has("invalid login credentials", "invalid_credentials") -> R.string.auth_error_wrong_password
        has("email not confirmed", "email_not_confirmed") -> R.string.auth_error_not_confirmed
        has("rate limit", "rate_limit", "for security purposes") -> R.string.auth_error_rate_limit
        has("password should", "weak_password") -> R.string.auth_error_weak_password
        has("already registered", "user_already_exists", "email_exists") -> R.string.auth_error_email_taken
        has("validate email", "email_address_invalid") -> R.string.auth_error_invalid_email
        has("not authorized", "not_authorized", "disabled", "not allowed", "sending confirmation") ->
            R.string.auth_error_email_unavailable
        else -> R.string.account_error_login_generic
    }
}
