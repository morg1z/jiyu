package com.haise.jiyu.translate

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Zamyká A/B validační seam (F): lane filtr + cache-key salt. Kritický invariant je
 * zpětná kompatibilita - vypnutý override MUSÍ vyrábět bitově stejné klíče jako před
 * zavedením saltu, jinak by se zahodila existující cache všech uživatelů.
 */
class TranslationLaneOverrideTest {

    @After
    fun reset() {
        TranslationLaneOverride.gtOnly = false
    }

    @Test
    fun `vypnuty override povoluje vsechny lanes`() {
        TranslationLaneOverride.gtOnly = false
        assertTrue(TranslationLaneOverride.laneAllowed("gemini"))
        assertTrue(TranslationLaneOverride.laneAllowed("google_web"))
        assertTrue(TranslationLaneOverride.laneAllowed("mlkit"))
        assertTrue(TranslationLaneOverride.laneAllowed("repair_groq"))
    }

    @Test
    fun `zapnuty override povoluje jen keyless MT lanes`() {
        TranslationLaneOverride.gtOnly = true
        assertTrue(TranslationLaneOverride.laneAllowed("google_web"))
        assertTrue(TranslationLaneOverride.laneAllowed("mlkit"))
        assertFalse(TranslationLaneOverride.laneAllowed("gemini"))
        assertFalse(TranslationLaneOverride.laneAllowed("openrouter_ultra"))
        assertFalse(TranslationLaneOverride.laneAllowed("groq"))
        assertFalse(TranslationLaneOverride.laneAllowed("ovh_direct"))
        assertFalse(TranslationLaneOverride.laneAllowed("byok"))
        // repair lanes jsou LLM - v GT armu taky nesmi palit kvotu
        assertFalse(TranslationLaneOverride.laneAllowed("repair_groq"))
        assertFalse(TranslationLaneOverride.laneAllowed("repair_openrouter"))
    }

    @Test
    fun `vypnuty override vyrabi identicky page klic jako pred saltem`() {
        TranslationLaneOverride.gtOnly = false
        assertEquals(
            "ch1::3::Auto::Czech::v${TranslateRepository.PIPELINE_VERSION}",
            pageCacheKey("ch1", 3, "Czech", "Auto"),
        )
        assertEquals(
            "ch1::3::Auto::Czech::v${TranslateRepository.PIPELINE_VERSION}::sfx",
            pageCacheKey("ch1", 3, "Czech", "Auto", includeSfx = true),
        )
    }

    @Test
    fun `zapnuty override prida gt salt do page klice`() {
        TranslationLaneOverride.gtOnly = true
        assertEquals(
            "ch1::3::Auto::Czech::v${TranslateRepository.PIPELINE_VERSION}::gt",
            pageCacheKey("ch1", 3, "Czech", "Auto"),
        )
        assertEquals(
            "ch1::3::Auto::Czech::v${TranslateRepository.PIPELINE_VERSION}::sfx::gt",
            pageCacheKey("ch1", 3, "Czech", "Auto", includeSfx = true),
        )
    }

    @Test
    fun `novel klic je soleny stejnym pravidlem`() {
        TranslationLaneOverride.gtOnly = false
        val plain = novelCacheKey("ch1", "Auto", "Czech")
        assertEquals("ch1::Auto::Czech::v${TranslateRepository.PIPELINE_VERSION}", plain)
        TranslationLaneOverride.gtOnly = true
        assertEquals("$plain::gt", novelCacheKey("ch1", "Auto", "Czech"))
    }

    @Test
    fun `army produkuji vzajemne odlisne klice = koexistence v cache`() {
        TranslationLaneOverride.gtOnly = false
        val armB = pageCacheKey("ch1", 0, "Czech", "Auto")
        TranslationLaneOverride.gtOnly = true
        val armA = pageCacheKey("ch1", 0, "Czech", "Auto")
        assertTrue(armA != armB)
    }
}
