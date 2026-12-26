package com.haise.jiyu.ui.reader

import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Klíč rasterizované stránky / dvoustránkového spreadu pro curl čtečku (READER-02).
 * Obsahuje jen data konkrétní skupiny (ne celou mapu `translatedPages`), takže dokončení
 * překladu cizí stránky klíč nezneplatní a přechod na sousední stránku může hotovou
 * bitmapu přímo převzít mezi sloty `prev` / `current` / `next`.
 */
internal data class CurlLayerKey(
    val epoch: Any,
    val indices: List<Int>,
    val translateMode: Boolean,
    val translationSignature: Any?,
    val widthPx: Int,
    val heightPx: Int,
    val renderSignature: Any? = null,
)

/**
 * Omezená 3-slotová cache rasterizovaných bitmap pro curl režim (READER-02).
 * Při přechodu o stránku vpřed/vzad ušetří 2 ze 3 celoobrazovkových `toImageBitmap()` kopií
 * i 2 ze 3 OpenGL nahrání textury a přes [retainOnly] okamžitě uvolní stránky mimo
 * aktivní okno `{prev, current, next}`.
 */
internal class CurlBitmapCache<K : Any, V : Any>(
    private val maxEntries: Int = 3,
) {
    private val entries = LinkedHashMap<K, V>(maxEntries + 1, 0.75f, true)

    val size: Int get() = entries.size

    fun get(key: K): V? = entries[key]

    fun put(key: K, value: V) {
        entries[key] = value
        trimToLimit()
    }

    fun retainOnly(activeKeys: Set<K>) {
        if (activeKeys.isEmpty()) {
            entries.clear()
            return
        }
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            if (it.next().key !in activeKeys) it.remove()
        }
        trimToLimit()
    }

    fun clear() = entries.clear()

    private fun trimToLimit() {
        while (entries.size > maxEntries) {
            val oldest = entries.entries.iterator().next().key
            entries.remove(oldest)
        }
    }
}

/**
 * Lehké čítače pro ověření úspory rasterizací a GL uploadů v testech a on-device benchmarku (READER-02).
 */
internal object CurlPerfCounters {
    val rasterizations = AtomicInteger(0)
    val bitmapCacheHits = AtomicInteger(0)
    val glTextureUploads = AtomicInteger(0)
    val glTextureReuses = AtomicInteger(0)

    fun reset() {
        rasterizations.set(0)
        bitmapCacheHits.set(0)
        glTextureUploads.set(0)
        glTextureReuses.set(0)
    }
}

/**
 * Bezpečně převede [GraphicsLayer] na [ImageBitmap] (READER-02):
 * ověří kladné rozměry vrstvy (případně počká jeden snímek na první draw pass)
 * a zabrání pádu `IllegalArgumentException: width & height must be > 0` na Android 17 / Compose.
 */
internal suspend fun safeLayerToImageBitmap(layer: GraphicsLayer): ImageBitmap? {
    if (layer.size.width <= 0 || layer.size.height <= 0) {
        withFrameNanos { }
    }
    if (layer.size.width <= 0 || layer.size.height <= 0) return null
    return runCatching { layer.toImageBitmap() }.getOrNull()
}
