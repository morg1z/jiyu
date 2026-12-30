package com.haise.jiyu.security

import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.settings.ScreenshotPolicy

data class PrivacySignal(
    val isAppLocked: Boolean,
    val isIncognitoActive: Boolean,
    val isNsfwContent: Boolean,
)

/**
 * Pure evaluator determining whether `WindowManager.LayoutParams.FLAG_SECURE` must be set.
 */
object ScreenshotPolicyEvaluator {
    private val NSFW_GENRE_TOKENS = setOf(
        "adult",
        "hentai",
        "smut",
        "erotica",
        "pornographic",
        "18+",
        "nsfw",
    )

    fun shouldSetFlagSecure(policy: String, signal: PrivacySignal): Boolean {
        // Recents snapshot must never leak content while the app lock screen is active.
        if (signal.isAppLocked) return true
        return when (policy) {
            ScreenshotPolicy.BLOCK_ALL -> true
            ScreenshotPolicy.BLOCK_INCOGNITO -> signal.isIncognitoActive
            ScreenshotPolicy.BLOCK_NSFW -> signal.isNsfwContent
            else -> false
        }
    }

    fun isMangaNsfw(manga: MangaEntity?, sourceIsAdult: Boolean): Boolean {
        if (sourceIsAdult) return true
        val genres = manga?.genres.orEmpty()
        if (genres.isBlank()) return false
        return genres.split(',', ';')
            .map { it.trim().lowercase() }
            .any { it in NSFW_GENRE_TOKENS }
    }
}
