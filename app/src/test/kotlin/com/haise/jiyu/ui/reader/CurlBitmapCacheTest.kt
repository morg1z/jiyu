package com.haise.jiyu.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Jednotkové testy 3-slotové cache a klíčů rasterizace curl čtečky (audit READER-02).
 */
class CurlBitmapCacheTest {

    private fun key(page: Int, translated: Any? = null) = CurlLayerKey(
        epoch = 1,
        indices = listOf(page),
        translateMode = translated != null,
        translationSignature = translated,
        widthPx = 1440,
        heightPx = 3120,
    )

    @Test
    fun `forward and backward page turns reuse two of three cached slots and evict stale page`() {
        val cache = CurlBitmapCache<CurlLayerKey, String>(maxEntries = 3)
        val k0 = key(0)
        val k1 = key(1)
        val k2 = key(2)
        val k3 = key(3)

        // Initial mount on page 0: current=0, next=1
        cache.put(k0, "bmp0")
        cache.put(k1, "bmp1")
        assertEquals(2, cache.size)

        // Turn 0 -> 1: prev=0 (HIT), current=1 (HIT), next=2 (new)
        cache.retainOnly(setOf(k0, k1, k2))
        assertSame("bmp0", cache.get(k0))
        assertSame("bmp1", cache.get(k1))
        assertNull(cache.get(k2))
        cache.put(k2, "bmp2")
        assertEquals(3, cache.size)

        // Turn 1 -> 2: prev=1 (HIT), current=2 (HIT), next=3 (new); page 0 evicted immediately
        cache.retainOnly(setOf(k1, k2, k3))
        assertNull("Page 0 outside [prev, current, next] must be evicted immediately", cache.get(k0))
        assertSame("bmp1", cache.get(k1))
        assertSame("bmp2", cache.get(k2))
        cache.put(k3, "bmp3")
        assertEquals(3, cache.size)
    }

    @Test
    fun `maxEntries cap prevents unbounded growth even without explicit retainOnly`() {
        val cache = CurlBitmapCache<CurlLayerKey, String>(maxEntries = 3)
        cache.put(key(0), "bmp0")
        cache.put(key(1), "bmp1")
        cache.put(key(2), "bmp2")
        cache.put(key(3), "bmp3")
        assertEquals(3, cache.size)
        assertNull(cache.get(key(0)))
        assertNotNull(cache.get(key(3)))
    }

    @Test
    fun `unrelated page translation emissions leave group CurlLayerKey unchanged`() {
        val page0KeyBefore = key(0, translated = listOf(Triple("Ahoj", false, false)))
        val page0KeyAfterOtherPageTranslated = key(0, translated = listOf(Triple("Ahoj", false, false)))
        val page0KeyAfterOwnPageTranslated = key(0, translated = listOf(Triple("Nazdar", false, false)))

        assertEquals(page0KeyBefore, page0KeyAfterOtherPageTranslated)
        assertNotEquals(page0KeyBefore, page0KeyAfterOwnPageTranslated)
    }

    @Test
    fun `changing display renderSignature invalidates cached CurlLayerKey`() {
        val normal = key(0).copy(renderSignature = listOf("Fit", false, 1.0f))
        val cropped = key(0).copy(renderSignature = listOf("Fit", true, 1.0f))
        assertNotEquals(normal, cropped)
    }
}
