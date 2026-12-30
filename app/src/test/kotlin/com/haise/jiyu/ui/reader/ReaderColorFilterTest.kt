package com.haise.jiyu.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderColorFilterTest {

    @Test
    fun `disabled or neutral config is identity and yields null Compose ColorFilter`() {
        assertTrue(ReaderColorFilterConfig.DEFAULT.isIdentity())
        assertNull(ReaderColorFilterConfig.DEFAULT.toComposeColorFilter())

        val neutralEnabled = ReaderColorFilterConfig(enabled = true, brightness = 0f, contrast = 1f, warmTint = 0f)
        assertTrue(neutralEnabled.isIdentity())
        assertNull(neutralEnabled.toComposeColorFilter())
    }

    @Test
    fun `presets are non-identity and build valid 20-element color matrices`() {
        for (preset in listOf(
            ReaderColorFilterConfig.WARM_BOOK,
            ReaderColorFilterConfig.GRAYSCALE,
            ReaderColorFilterConfig.INVERT,
        )) {
            assertFalse(preset.isIdentity())
            assertEquals(20, preset.toColorMatrix().size)
            assertNotNull(preset.toComposeColorFilter())
        }
        val invert = ReaderColorFilterConfig.INVERT.toColorMatrix()
        assertEquals(-1f, invert[0], 0.001f)
        assertEquals(255f, invert[4], 0.001f)
    }

    @Test
    fun `serialize and deserialize round-trip and coerce out-of-range values`() {
        val cfg = ReaderColorFilterConfig(
            enabled = true,
            brightness = 0.25f,
            contrast = 1.4f,
            invert = true,
            grayscale = true,
            warmTint = 0.7f,
        )
        val restored = ReaderColorFilterConfig.deserialize(cfg.serialize())
        assertEquals(cfg, restored)

        val clamped = ReaderColorFilterConfig.deserialize("e=1;b=9.9;c=0.01;i=0;g=0;w=-5.0")
        assertEquals(ReaderColorFilterConfig.MAX_BRIGHTNESS, clamped.brightness, 0.001f)
        assertEquals(ReaderColorFilterConfig.MIN_CONTRAST, clamped.contrast, 0.001f)
        assertEquals(0f, clamped.warmTint, 0.001f)

        assertEquals(ReaderColorFilterConfig.DEFAULT, ReaderColorFilterConfig.deserialize("garbled"))
    }
}
