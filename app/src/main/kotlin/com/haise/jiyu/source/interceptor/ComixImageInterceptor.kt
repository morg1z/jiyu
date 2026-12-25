package com.haise.jiyu.source.interceptor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import com.haise.jiyu.source.comix.ComixScramble
import com.haise.jiyu.util.ImageDecodeGuards
import com.haise.jiyu.util.ImageTooLargeException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.ByteArrayOutputStream

/**
 * Dešifruje obrázky stránek comix.to. CDN chrání stránky dvěma nezávisle skladatelnými
 * vrstvami, poznatelnými z response hlaviček (viz [ComixScramble]):
 *
 *  - `x-enc-*`: XOR stream nad prvními `x-enc-len` bajty. Server ho aplikuje na každou
 *    čtvrtou stránku a hlavičky odemkne jen když request nese `Origin: https://comix.to`
 *    - proto zdroj tyhle URL označuje fragmentem `#enc-scrambled` (po síti se neposílá).
 *  - `x-scramble-*`: obrázek rozřezaný na 5×5 dlaždice a přeházený seedovanou permutací.
 *    Server hlavičky vrací jen když request má `v3` query flag a NEMÁ `Origin` - přesný
 *    opak legacy vrstvy; proto je Origin jen u `#enc-scrambled` URL.
 *
 * Interceptor sedí na sdíleném `@ImageHttpClient`, takže dešifruje stejně pro čtečku
 * (Coil) i pro offline stahování (`ChapterDownloadWorker`). Cache kolize chráněného a
 * nechráněného obsahu nehrozí - Coil klíčuje podle celé URL včetně fragmentu.
 */
class ComixImageInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val host = request.url.host
        if (!isComixHost(host) && !isComixCdnHost(host, request.url.encodedPath)) return chain.proceed(request)

        if (request.url.fragment == ComixScramble.LEGACY_FRAGMENT && request.header("Origin") == null) {
            request = request.newBuilder().header("Origin", "https://comix.li").build()
        }

        var response = chain.proceed(request)
        if (response.code == 404) {
            response = retryPathFallbacks(chain, request, response)
        }
        if (!response.isSuccessful) return response

        val plan = ComixScramble.planFromHeaders { name -> response.header(name) }
            ?: return response

        val body = response.body ?: return response
        var bytes = ImageDecodeGuards.readBoundedBytes(body)
        if (plan.hasXor) {
            bytes = ComixScramble.decodeXor(bytes, plan.encSeed, plan.encLen, plan.encAlgo)
        }

        var contentType = response.header("Content-Type") ?: "image/webp"
        if (plan.hasGrid) {
            val scrambled = ImageDecodeGuards.decodeBoundedByteArrayOrNull(bytes)
            if (scrambled != null) {
                var restored: Bitmap? = null
                try {
                    restored = restoreTiles(scrambled, plan.gridSeed, plan.gridAlgo)
                    if (restored != null) {
                        val out = ByteArrayOutputStream(bytes.size.coerceAtMost(1024 * 1024))
                        restored.compress(Bitmap.CompressFormat.PNG, 100, out)
                        bytes = out.toByteArray()
                        contentType = "image/png"
                    }
                } catch (oom: OutOfMemoryError) {
                    throw ImageTooLargeException("Nedostatek paměti při rozskládání obrázku", oom)
                } finally {
                    // scrambled i restored se recykluji VZDY - i pri selhani/OOM.
                    if (restored != null && restored !== scrambled) restored.recycle()
                    scrambled.recycle()
                }
            }
        }

        return response.newBuilder()
            .body(bytes.toResponseBody(contentType.toMediaType()))
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .build()
    }

    // domena se 2026-12 premistila z .to na .li
    private fun isComixHost(host: String): Boolean = host == "comix.li" || host.endsWith(".comix.li")

    /**
     * Nove CDN domeny cteciho retezce po redesignu 2026-12: rotujici `{prefix}.{jmeno}.site/hi/{token}`
     * (pq4/1xx/... x everydaylittlemoments/thestevieblog/...). Pokryvame jen pozadavky
     * s cestou `/hi/`, ne cele `.site` TLD - viz PAGES_CAPTURE v ComixScripts.
     */
    private fun isComixCdnHost(host: String, path: String): Boolean =
        host.endsWith(".site") && path.startsWith("/hi/")

    /** CDN drží stejný obrázek pod několika zaměnitelnými segmenty cesty (`/i5/`, `/si/`,
     * `/i/`, `/sii/`, `/ii/`) a ten z page listu nemusí existovat - na 404 se zkouší
     * postupně všechny varianty, než se vzdá. */
    private fun retryPathFallbacks(chain: Interceptor.Chain, request: Request, response: Response): Response {
        val url = request.url.toString()
        val fallbacks = ComixScramble.PATH_FALLBACKS
            .map { url.replaceFirst(ComixScramble.PATH_FALLBACK_REGEX, it) }
            .filter { it != url }
        if (fallbacks.isEmpty()) return response

        var last = response
        for (fallbackUrl in fallbacks) {
            last.close()
            last = chain.proceed(request.newBuilder().url(fallbackUrl).build())
            if (last.code != 404) break
        }
        return last
    }

    /** Poskládá 5×5 dlaždice zpátky. `order[srcIdx]` = kam dlaždice srcIdx patří. */
    private fun restoreTiles(scrambled: Bitmap, seed: Int, algo: String?): Bitmap? {
        val width = scrambled.width
        val height = scrambled.height
        if (width < ComixScramble.GRID || height < ComixScramble.GRID) return null
        val tileW = width / ComixScramble.GRID
        val tileH = height / ComixScramble.GRID
        val order = ComixScramble.gridOrder(seed, algo)

        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        // Nejprv cely obrazek - zachova okrajove pixely z celociselneho deleni dlazdic.
        canvas.drawBitmap(scrambled, 0f, 0f, null)
        val srcRect = Rect()
        val dstRect = Rect()
        for (srcIdx in 0 until ComixScramble.NUM_TILES) {
            val dstIdx = order[srcIdx]
            srcRect.set(
                (srcIdx % ComixScramble.GRID) * tileW, (srcIdx / ComixScramble.GRID) * tileH,
                (srcIdx % ComixScramble.GRID + 1) * tileW, (srcIdx / ComixScramble.GRID + 1) * tileH,
            )
            dstRect.set(
                (dstIdx % ComixScramble.GRID) * tileW, (dstIdx / ComixScramble.GRID) * tileH,
                (dstIdx % ComixScramble.GRID + 1) * tileW, (dstIdx / ComixScramble.GRID + 1) * tileH,
            )
            canvas.drawBitmap(scrambled, srcRect, dstRect, null)
        }
        return output
    }
}
