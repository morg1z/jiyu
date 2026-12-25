package com.haise.jiyu.auth

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.gotrue.SessionStatus
import io.github.jan.supabase.gotrue.auth
import io.github.jan.supabase.gotrue.providers.Google
import io.github.jan.supabase.gotrue.providers.builtin.IDToken
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

data class JiyuUser(
    val id: String,
    val email: String?,
    val displayName: String?,
    val avatarUrl: String?,
)

/**
 * Vytaženo mimo [AuthRepository.currentUser] jako čistá funkce, aby šla otestovat
 * bez mockování `SupabaseClient.auth` extension property (třetí-stranová Kotlin
 * Multiplatform DSL, kterou MockK nejde spolehlivě mockovat).
 */
internal fun SessionStatus.toJiyuUser(): JiyuUser? = when (this) {
    is SessionStatus.Authenticated -> {
        val user = session.user ?: return null
        JiyuUser(
            id = user.id,
            email = user.email,
            displayName = user.userMetadata?.get("full_name")?.jsonPrimitive?.contentOrNull,
            avatarUrl = user.userMetadata?.get("avatar_url")?.jsonPrimitive?.contentOrNull,
        )
    }
    else -> null
}

/**
 * Jen skutečné odhlášení. Načítání relace a výpadek sítě se nepočítají - přihlášenému by jinak
 * problikla výzva k přihlášení.
 */
internal fun SessionStatus.isSignedOut(): Boolean = this == SessionStatus.NotAuthenticated

@Singleton
class AuthRepository @Inject constructor(private val supabase: SupabaseClient) {

    val currentUser: Flow<JiyuUser?> = supabase.auth.sessionStatus.map { it.toJiyuUser() }

    val signedOut: Flow<Boolean> = supabase.auth.sessionStatus.map { it.isSignedOut() }

    fun currentUserId(): String? = supabase.auth.currentSessionOrNull()?.user?.id

    suspend fun signInWithGoogle(idToken: String, nonce: String) {
        supabase.auth.signInWith(IDToken) {
            this.idToken = idToken
            this.nonce = nonce
            provider = Google
        }
    }

    suspend fun signOut() = supabase.auth.signOut()

    suspend fun signInWithEmail(email: String, password: String) {
        supabase.auth.signInWith(io.github.jan.supabase.gotrue.providers.builtin.Email) {
            this.email = email
            this.password = password
        }
    }

    /**
     * Bez [EMAIL_CONFIRMED_LINK] by potvrzovací odkaz skončil na site_url projektu, tedy na
     * localhostu.
     *
     * @return false, když je potřeba nejdřív potvrdit e-mail (účet vznikl, ale nikdo není přihlášený).
     */
    suspend fun signUpWithEmail(email: String, password: String): Boolean {
        supabase.auth.signUpWith(
            io.github.jan.supabase.gotrue.providers.builtin.Email,
            redirectUrl = EMAIL_CONFIRMED_LINK,
        ) {
            this.email = email
            this.password = password
        }
        return currentUserId() != null
    }

    /**
     * Odkaz v e-mailu míří na `jiyu://auth` (musí být povolený v Supabase → Authentication →
     * URL Configuration → Redirect URLs, jinak GoTrue redirect ignoruje a použije site_url).
     * Deep link chytí MainActivity → handleDeeplinks importuje recovery session →
     * ResetPasswordScreen pak zavolá [updatePassword].
     */
    suspend fun resetPassword(email: String) {
        supabase.auth.resetPasswordForEmail(email, redirectUrl = "jiyu://auth")
    }

    /** Nastaví nové heslo v rámci recovery session (po handleDeeplinks je uživatel přihlášený). */
    suspend fun updatePassword(newPassword: String) {
        supabase.auth.modifyUser { password = newPassword }
    }
}

/** Kam vede potvrzovací odkaz z registračního e-mailu - obsluhuje ho MainActivity. */
internal const val EMAIL_CONFIRMED_LINK = "jiyu://email-confirmed"
