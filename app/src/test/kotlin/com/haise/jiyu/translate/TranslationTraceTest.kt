package com.haise.jiyu.translate

import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Forenzní stopa překladu (translationSource / untranslatedReason / lintFlaggedTokens /
 * repairAttempts) a per-lane timing wrapper [timedLane]:
 *
 * - [timedLane] je čistá observabilita - výsledek, null, rate-limit i obecná výjimka
 *   musí projít beze změny chování (jen se zaloguje outcome + elapsed ms).
 * - Cache codec stopu záměrně NESERIALIZUJE - je to runtime forenzika překladové
 *   session, ne obsahová data. Round-trip ji zahodí a blok se chová jako dřív.
 */
class TranslationTraceTest {

    private fun block(text: String) =
        TranslatedBlock(originalText = text, translatedText = text, leftF = 0f, topF = 0f, rightF = 0.1f, bottomF = 0.1f)

    // ── timedLane pass-through ──

    @Test
    fun `timedLane returns the lane result untouched`() = runBlocking {
        val expected = listOf(block("hit"))
        val result = timedLane("test") { expected }
        assertTrue(result === expected)
    }

    @Test
    fun `timedLane passes null through as a miss`() = runBlocking {
        val result: List<TranslatedBlock>? = timedLane("test") { null }
        assertEquals(null, result)
    }

    @Test
    fun `timedLane rethrows rate limit so the chain can fall through`() = runBlocking {
        try {
            timedLane("test") { throw RateLimitedException() }
            fail("expected RateLimitedException to propagate")
        } catch (_: RateLimitedException) {
            // očekávané - chaina na rate limit reaguje zkusem další lane
        }
    }

    @Test
    fun `timedLane rethrows unexpected exceptions unchanged`() = runBlocking {
        val boom = IllegalStateException("boom")
        try {
            timedLane("test") { throw boom }
            fail("expected the original exception to propagate")
        } catch (e: IllegalStateException) {
            assertTrue(e === boom)
        }
    }

    @Test
    fun `timedLane rethrows cancellation without swallowing it`() = runBlocking {
        try {
            timedLane("test") { throw CancellationException("cancelled") }
            fail("expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // očekávané - cancellation nikdy nesmí být spolknutá logovacím wrapperem
        }
    }

    // ── Cache codec stopu neserializuje ──

    @Test
    fun `cache round trip drops the translation trace but keeps content`() {
        val traced = block("original").copy(
            translatedText = "překlad",
            isUntranslated = true,
            translationSource = "groq",
            untranslatedReason = "lint",
            lintFlaggedTokens = "tianze,shengling",
            repairAttempts = 2,
        )
        val json = listOf(traced).toCacheJson()

        // Stopa se do JSONu vubec nezapíše - je to runtime forenzika session,
        // ne obsah; cache má držet jen to, co rozhoduje vykreslení.
        assertTrue("translationSource must not serialize", !json.contains("groq"))
        assertTrue("lint tokens must not serialize", !json.contains("tianze"))

        val restored = TranslatedPageEntity(id = "test::0::en::Czech::v0", blocksJson = json).toBlocks()!!.single()
        assertEquals("original", restored.originalText)
        assertEquals("překlad", restored.translatedText)
        assertTrue(restored.isUntranslated)
        // Po návratu z cache je stopa prázdná - cached stránka nemá živou session,
        // kterou by popisovala (obsah rozhoduje, ne původ).
        assertEquals(null, restored.translationSource)
        assertEquals(null, restored.untranslatedReason)
        assertEquals(null, restored.lintFlaggedTokens)
        assertEquals(0, restored.repairAttempts)
    }
}
