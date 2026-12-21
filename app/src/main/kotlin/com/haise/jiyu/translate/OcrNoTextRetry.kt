package com.haise.jiyu.translate

import android.graphics.Bitmap

/**
 * Automatický OCR retry stránek ocr_no_text s jinými parametry (validace v68 M7/A1.2c):
 * barevné color-spread stránky mangy (ch.1 pg2-3) dávaly flaky no_text - v jednom běhu
 * nic, v jiném bubbles=3/5. Zdroje nestability jsou dva a retry kryje oba:
 *
 *  1) DETEKČNÍ SLEPOTA: stylizovaný lettering na pestrém podkladu YOLO hodnotí nejistě
 *     a defaultní práh (0.25) ho zahodí dřív, než ho manga-ocr zkusí přečíst. Retry běží
 *     se sníženým prahem [RETRY_YOLO_CONF] a upscalovanou bitmapou (větší glyfy = víc
 *     signálu pro ML Kit i manga-ocr cropy; souřadnice jsou relativní, takže upscale
 *     je pro konzumenty transparentní).
 *  2) TIMEOUT RACE: OCR modelů je deterministických, ale stránkový budget není -
 *     pod zátěží zařízení se timeout strefí do nedokončené stránky. Druhý průchod
 *     startuje s teplými modely/caches a výrazně rychlejší cestou, takže se vejde.
 *
 * Gate je konzervativní - retry jen když má smysl:
 *  - outcome "timeout"/"no_text" s prázdným výsledkem (partial s výsledky se používá,
 *    engine_error/oom/bitmap_failed jsou deterministické nebo bez bitmapy - retry
 *    by jen dvojnásobně platil za stejné selhání),
 *  - no_text navíc jen u BAREVNÝCH stránek: černobílá art-only stránka bez textu je
 *    legitimní obsah (manga jich má víc) a retry by za ní platil CPU naprázdno;
 *    barevná stránka v jinak černobílé manze je spread s vysokou pravděpodobností
 *    titulkového/stylizovaného textu. Timeout se retryuje bez ohledu na barvu -
 *    nedokončená práce není důkaz absence textu.
 *
 * První průchod se nemění, takže existující cache zůstává konzistentní a PIPELINE_VERSION
 * bump není potřeba: no_text stránky se nikdy necachovaly, retry jen doplňuje nové záznamy.
 */
internal object OcrNoTextRetry {

    /** Snížený YOLO confidence práh retry průchodu - polovina defaultu (0.25). */
    const val RETRY_YOLO_CONF = 0.12f

    /** Upscale faktor retry bitmapy - větší glyfy pro ML Kit/manga-ocr cropy. */
    const val UPSCALE_FACTOR = 1.5f

    /**
     * Strop pixelů upscalované bitmapy - webtoon strip (800x15000) by se 1.5x nafoukl
     * na 27MP (>100MB v ARGB), což je OOM recept právě na zařízeních, kde OCR flaky
     * nejvíc. Nad stropem retry běží na původním měřítku - snížený práh pomáhá i tak.
     */
    const val MAX_UPSCALED_PIXELS = 12_000_000

    /** Prah střední saturace pro "barevnou" stránku - černobílá manga sedí hluboko pod ním. */
    const val COLORFUL_SATURATION_THRESHOLD = 0.16f

    /**
     * Je stránka barevná? Vzorkovací mřížka 16x16, střední HSV saturace pixelů
     * s luminancí >0.15 (ve stínech je saturace numericky nestabilní - tmavá černá
     * by otherwise generovala falešnou "saturaci" z šumu). Černobílá manga stránka
     * má střed saturace blízko nule; barevný spread/color page anime sazby se sytostí
     * výrazně nad prahem.
     */
    fun isColorfulPage(bitmap: Bitmap): Boolean {
        // Defenzivní try/catch: sampling běží na horké cestě překladové dávky a výjimka
        // by přes runOrderedWorkerPool zabila sourozenecké workery. Nejhorší případ je
        // konzervativní "nebarevná" (retry se prostě přeskočí, jako před zavedením).
        try {
            if (bitmap.width <= 0 || bitmap.height <= 0) return false
            val grid = 16
            var saturated = 0f
            var counted = 0
            for (gy in 0 until grid) {
                for (gx in 0 until grid) {
                    val x = (bitmap.width * (gx + 0.5f) / grid).toInt().coerceIn(0, bitmap.width - 1)
                    val y = (bitmap.height * (gy + 0.5f) / grid).toInt().coerceIn(0, bitmap.height - 1)
                    val c = bitmap.getPixel(x, y)
                    val r = (c shr 16 and 0xFF) / 255f
                    val g = (c shr 8 and 0xFF) / 255f
                    val b = (c and 0xFF) / 255f
                    val max = maxOf(r, g, b)
                    val min = minOf(r, g, b)
                    if (max <= 0.15f) continue
                    counted++
                    saturated += if (max == 0f) 0f else (max - min) / max
                }
            }
            if (counted == 0) return false
            return saturated / counted >= COLORFUL_SATURATION_THRESHOLD
        } catch (e: Exception) {
            return false
        }
    }

    /**
     * Má se stránka retryovat s jinými OCR parametry? Viz gate v dokumentaci objektu.
     * [outcome] je diagnostický outcome prvního průchodu ("no_text"/"timeout"/...).
     */
    fun shouldRetry(outcome: String, hasBitmap: Boolean, colorful: () -> Boolean): Boolean {
        if (!hasBitmap) return false
        return when (outcome) {
            // OCR doběhlo a nic nenašlo - legitimní u art-only, podezřelé u barevných.
            // Saturace se počítá LENIVĚ jen pro tuto větev - timeout/engine cesty
            // bitmapu nesampleují vůbec (a testovací mocky ji tak nemusí stubovat).
            "no_text" -> colorful()
            // Timeout s prázdným partial - nedokončená práce, ne absence textu.
            // Teplé modely druhý průchod zrychlí natolik, že se obvykle vejde.
            "timeout" -> true
            else -> false
        }
    }

    /**
     * Bitmapa pro retry průchod - upscalovaná [UPSCALE_FACTOR]x pod pixelovým stropem,
     * jinak původní (volající musí poznat podle identity, jestli má recyklovat).
     */
    fun retryBitmap(bitmap: Bitmap): Bitmap {
        // Totalní funkce - viz isColorfulPage: horká cesta dávky, nejhorší případ je
        // retry na původním měřítku (snížený práh pomáhá i bez upscale).
        return try {
            val pixels = (bitmap.width * UPSCALE_FACTOR) * (bitmap.height * UPSCALE_FACTOR)
            if (pixels > MAX_UPSCALED_PIXELS) return bitmap
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * UPSCALE_FACTOR).toInt(),
                (bitmap.height * UPSCALE_FACTOR).toInt(),
                true,
            )
        } catch (e: OutOfMemoryError) {
            // Upscale alokuje až ~48MB navíc - právě na vytíženém zařízení, kde OCR flaky
            // nejvíc, může alokace selhat. OOM je Error (projektový pattern OCR-2), bez
            // větve by uletěl z horké cesty dávky nahoru. Retry na původním měřítku je
            // vždy lepší než žádný.
            bitmap
        } catch (e: Exception) {
            bitmap
        }
    }
}
