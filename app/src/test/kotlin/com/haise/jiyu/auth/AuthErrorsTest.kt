package com.haise.jiyu.auth

import com.haise.jiyu.R
import org.junit.Assert.assertEquals
import org.junit.Test

class AuthErrorsTest {
    /** Tvar zprávy z RestException: důvod, pod ním adresa a hlavičky požadavku. */
    private fun message(reason: String) =
        "$reason\nURL: https://x.supabase.co/auth/v1/token?grant_type=password\nHeaders: [apikey=[rate limit]]\nHttp Method: POST"

    @Test
    fun `known reasons map to their own text`() {
        mapOf(
            "Invalid login credentials" to R.string.auth_error_wrong_password,
            "Email not confirmed" to R.string.auth_error_not_confirmed,
            "email rate limit exceeded" to R.string.auth_error_rate_limit,
            "For security purposes, you can only request this after 42 seconds." to R.string.auth_error_rate_limit,
            "Password should be at least 6 characters." to R.string.auth_error_weak_password,
            "User already registered" to R.string.auth_error_email_taken,
            "Unable to validate email address: invalid format" to R.string.auth_error_invalid_email,
            "Email address \"a@b.cz\" is not authorized" to R.string.auth_error_email_unavailable,
            "Email signups are disabled" to R.string.auth_error_email_unavailable,
        ).forEach { (reason, expected) -> assertEquals(reason, expected, authErrorText(message(reason))) }
    }

    @Test
    fun `an unknown reason falls back to the generic text and ignores the request headers`() {
        assertEquals(R.string.account_error_login_generic, authErrorText(message("Database error")))
    }
}
