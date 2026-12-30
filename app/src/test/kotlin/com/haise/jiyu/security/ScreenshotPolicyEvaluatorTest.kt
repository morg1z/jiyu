package com.haise.jiyu.security

import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.settings.ScreenshotPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotPolicyEvaluatorTest {

    private fun eval(policy: String, locked: Boolean = false, incognito: Boolean = false, nsfw: Boolean = false) =
        ScreenshotPolicyEvaluator.shouldSetFlagSecure(policy, PrivacySignal(locked, incognito, nsfw))

    @Test
    fun `locked app always enables FLAG_SECURE regardless of policy`() {
        for (policy in listOf(
            ScreenshotPolicy.ALLOW,
            ScreenshotPolicy.BLOCK_NSFW,
            ScreenshotPolicy.BLOCK_INCOGNITO,
            ScreenshotPolicy.BLOCK_ALL,
        )) {
            assertTrue("policy=$policy must block when locked", eval(policy, locked = true))
        }
    }

    @Test
    fun `all four modes match expected matrix when unlocked`() {
        assertFalse(eval(ScreenshotPolicy.ALLOW, incognito = true, nsfw = true))

        assertFalse(eval(ScreenshotPolicy.BLOCK_NSFW, incognito = true, nsfw = false))
        assertTrue(eval(ScreenshotPolicy.BLOCK_NSFW, incognito = false, nsfw = true))

        assertFalse(eval(ScreenshotPolicy.BLOCK_INCOGNITO, incognito = false, nsfw = true))
        assertTrue(eval(ScreenshotPolicy.BLOCK_INCOGNITO, incognito = true, nsfw = false))

        assertTrue(eval(ScreenshotPolicy.BLOCK_ALL, incognito = false, nsfw = false))
    }

    @Test
    fun `isMangaNsfw detects adult sources and adult genre tokens`() {
        val sfwManga = MangaEntity(
            id = "s::1", sourceId = "s", url = "/1", title = "One Piece",
            coverUrl = null, description = null, status = null, genres = "Action, Adventure, Comedy",
        )
        assertFalse(ScreenshotPolicyEvaluator.isMangaNsfw(sfwManga, sourceIsAdult = false))
        assertTrue(ScreenshotPolicyEvaluator.isMangaNsfw(sfwManga, sourceIsAdult = true))

        for (genre in listOf("Adult", "Hentai", "Smut", "Erotica", "Pornographic", "18+", "NSFW")) {
            val m = sfwManga.copy(genres = "Drama; $genre , Slice of Life")
            assertTrue("genre=$genre should be detected as NSFW", ScreenshotPolicyEvaluator.isMangaNsfw(m, false))
        }

        // Substring safety: "adulthood" must not trigger "adult".
        val nonMatch = sfwManga.copy(genres = "Adulthood, Drama")
        assertFalse(ScreenshotPolicyEvaluator.isMangaNsfw(nonMatch, false))
    }

    @Test
    fun `PrivacySessionTracker handles overlapping scopes without flickering`() {
        val tracker = PrivacySessionTracker()
        assertFalse(tracker.isNsfwActive.value)
        tracker.enterNsfwScope("adult_route")
        tracker.enterNsfwScope("detail_nsfw")
        assertTrue(tracker.isNsfwActive.value)
        tracker.exitNsfwScope("adult_route")
        assertTrue("detail_nsfw is still active", tracker.isNsfwActive.value)
        tracker.exitNsfwScope("detail_nsfw")
        assertFalse(tracker.isNsfwActive.value)

        tracker.setReaderIncognitoActive(true)
        assertTrue(tracker.isReaderIncognitoActive.value)
        tracker.setReaderIncognitoActive(false)
        assertFalse(tracker.isReaderIncognitoActive.value)
    }
}
