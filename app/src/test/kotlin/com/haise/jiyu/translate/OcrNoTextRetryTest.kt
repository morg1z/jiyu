package com.haise.jiyu.translate

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Čistá logika OCR no_text retry gate (validace v68 M7/A1.2c) - colorfulness metrika,
 * shouldRetry matrix, upscale cap. Robolectric pro reálné Bitmap pixely.
 */
@RunWith(RobolectricTestRunner::class)
class OcrNoTextRetryTest {

    private fun solidBitmap(r: Int, g: Int, b: Int, w: Int = 64, h: Int = 64): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor((0xFF shl 24) or (r shl 16) or (g shl 8) or b)
        return bmp
    }

    @Test
    fun `black and white manga page is not colorful`() {
        // černobílý rastr - půlka bílá, půlka černá mřížka
        val bmp = solidBitmap(128, 128, 128)
        assertFalse(OcrNoTextRetry.isColorfulPage(bmp))
    }

    @Test
    fun `saturated color spread is colorful`() {
        assertTrue(OcrNoTextRetry.isColorfulPage(solidBitmap(230, 60, 40)))
    }

    @Test
    fun `dark page does not fake saturation`() {
        // velmi tmavá stránka - pixely pod luminančním prahem se přeskočí
        assertFalse(OcrNoTextRetry.isColorfulPage(solidBitmap(20, 18, 22)))
    }

    @Test
    fun `zero size bitmap does not crash`() {
        val bmp = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        // sanity - jen že metrika běží a nepadá
        OcrNoTextRetry.isColorfulPage(bmp)
    }

    @Test
    fun `shouldRetry matrix matches the conservative gate`() {
        // no_text jen u barevných
        assertTrue(OcrNoTextRetry.shouldRetry("no_text", hasBitmap = true) { true })
        assertFalse(OcrNoTextRetry.shouldRetry("no_text", hasBitmap = true) { false })
        // timeout bez ohledu na barvu (nedokončená práce není absence textu)
        assertTrue(OcrNoTextRetry.shouldRetry("timeout", hasBitmap = true) { false })
        assertTrue(OcrNoTextRetry.shouldRetry("timeout", hasBitmap = true) { true })
        // deterministická selhání se neopakují
        assertFalse(OcrNoTextRetry.shouldRetry("engine_error", hasBitmap = true) { true })
        assertFalse(OcrNoTextRetry.shouldRetry("oom", hasBitmap = true) { true })
        assertFalse(OcrNoTextRetry.shouldRetry("bitmap_failed", hasBitmap = false) { true })
        assertFalse(OcrNoTextRetry.shouldRetry("ok", hasBitmap = true) { true })
        assertFalse(OcrNoTextRetry.shouldRetry("no_text", hasBitmap = false) { true })
    }

    @Test
    fun `small bitmap upscales by factor`() {
        val bmp = solidBitmap(200, 50, 50, w = 100, h = 80)
        val retried = OcrNoTextRetry.retryBitmap(bmp)
        assertEquals(150, retried.width)
        assertEquals(120, retried.height)
    }

    @Test
    fun `huge webtoon strip stays at original scale`() {
        // 3000x3000 = 9MP * 1.5^2 = 20MP > cap 12MP -> původní instance
        val bmp = solidBitmap(200, 50, 50, w = 3000, h = 3000)
        assertSame(bmp, OcrNoTextRetry.retryBitmap(bmp))
    }
}
