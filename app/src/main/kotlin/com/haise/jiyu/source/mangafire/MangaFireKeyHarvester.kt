package com.haise.jiyu.source.mangafire

import java.io.IOException

/** HMAC/AES materiál z aktuálního veřejného `polyfill-*.js` bundlu MangaFire. */
data class MangaFireKeyMaterial(
    val prefix: String,
    val signHex: String,
    val dataHex: String,
) {
    fun toKeyBundle(): String = MangaFireVrfSigner.bundleFromHex(prefix, signHex, dataHex)
}

/**
 * Dynamická sklížečka rotujících v2 klíčů. Rozhraní existuje kvůli JVM testům;
 * produkční implementace používá izolované WebView a přísný host allowlist.
 */
interface MangaFireKeyHarvester {
    suspend fun harvest(): MangaFireKeyMaterial

    companion object {
        val UNAVAILABLE: MangaFireKeyHarvester = object : MangaFireKeyHarvester {
            override suspend fun harvest(): MangaFireKeyMaterial =
                throw IOException("MangaFire key harvester is unavailable")
        }
    }
}
