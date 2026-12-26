package com.haise.jiyu.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.transform.Transformation
import com.haise.jiyu.ui.reader.TileDescrambleTransformation
import com.haise.jiyu.util.ScrambledImageUrl
import com.haise.jiyu.util.report
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stahuje a dekóduje bitmapu stránky pro OCR - přes Coil (stejná cache jako UI zobrazení
 * v RetryableAsyncImage, takže se stránka typicky nestahuje dvakrát) a se stejnou
 * [TileDescrambleTransformation] jako tam.
 *
 * Dřív [OcrEngine] stahovala bitmapu sama přes syrový OkHttp bez jakékoli transformace -
 * u zdrojů s dlaždicovým scramblingem (anti-scraping ochrana, viz [ScrambledImageUrl]) tak
 * OCR běžel na poskládané/nesmyslné bitmapě a tiše vracel prázdný výsledek. Přesunutím
 * načítání sem (mimo OcrEngine, který je čistě on-device ML Kit a s HTTP nemá co dělat) se
 * tenhle bug opravuje jako vedlejší efekt sjednocení s cestou, kterou appka používá pro
 * zobrazení.
 */
@Singleton
class PageBitmapLoader @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val imageProxyConfig: com.haise.jiyu.source.interceptor.ImageProxyConfig,
) {
    /**
     * @param maxDimension když je zadané, Coil stránku zmenší tak, aby se vešla do čtverce téhle
     *   velikosti. Používá to [TextPatchProvider]: dekódovat 15 000 px vysokou stránku webtoonu
     *   v plném rozlišení kvůli záplatě několika bublin je spolehlivá cesta k OOM.
     *
     *   OCR cesta parametr NEPŘEDÁVÁ a pracuje s plným rozlišením jako dosud - jinak by se
     *   změnilo, co OCR přečte, a tím i obsah cache překladů.
     */
    suspend fun load(url: String, maxDimension: Int? = null): Bitmap? = withContext(Dispatchers.IO) {
        try {
            if (url.startsWith("/") || url.startsWith("file://")) {
                val path = url.removePrefix("file://")
                if (maxDimension != null) {
                    // Na rozdíl od Coil větve níž (viz `.size(it)`) tahle cesta dřív `maxDimension`
                    // úplně ignorovala - lokálně stažená (file://) 15000px webtoon stránka se tak
                    // pořád dekódovala v plném rozlišení, přesně ten OOM, kterému `maxDimension`
                    // u TextPatchProvider měl zabránit.
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(path, bounds)
                    val sampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
                    BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sampleSize })
                } else {
                    BitmapFactory.decodeFile(path)
                }
            } else {
                val scramble = ScrambledImageUrl.parse(url)
                val transforms = buildList<Transformation> {
                    scramble?.let { add(TileDescrambleTransformation(it.grid, it.seed)) }
                }
                // Fragment sejmeme JEN když to není jiyu_lazy marker - donor stránky
                // gap-fillu (a lazy zdroje obecně) bez něj fetcher nerozpozná a Coil by
                // stáhl virtuální URL přímo. Ostatní fragmenty (#mplus_key= apod.)
                // jdou pryč jako dřív.
                val dataUrl = if (com.haise.jiyu.util.LazyPageUrl.isMarked(url)) url else url.substringBeforeLast("#")
                val request = ImageRequest.Builder(context)
                    .data(dataUrl) // strip #mplus_key= fragment
                    .apply { if (transforms.isNotEmpty()) transformations(transforms) }
                    // Coil na API 26+ defaultně dekóduje do Config.HARDWARE (bitmapa žije v GPU
                    // paměti) - výsledek je pro zobrazení skvělý, ale bitmap.getPixel() na ní
                    // tvrdě spadne s IllegalStateException. Tahle bitmapa jde rovnou do OCR
                    // (BubbleShapeDetector, hasWallBetween/ringColor), které čtou pixely jeden
                    // po druhém - proto to appka spolehlivě shazovalo hned po startu hromadného
                    // překladu (viz uživatelská zpětná vazba "u překladu appka spadne").
                    .allowHardware(false)
                    // OCR a překlad potřebují ORIGINÁL - mimo úsporný režim obrázků (viz ImageProxyInterceptor).
                    // Když je režim zapnutý, čtečka si pod stejnou URL uložila zmenšený WebP, proto OCR dostane
                    // vlastní klíče cache, ať z ní nečte horší kopii (ani ji nepřepíše).
                    .addHeader(com.haise.jiyu.source.interceptor.ImageProxyInterceptor.HEADER_ORIGINAL, "1")
                    .apply {
                        if (imageProxyConfig.enabled) {
                            val originalKey = dataUrl.substringBeforeLast("#") + "#original"
                            diskCacheKey(originalKey)
                            memoryCacheKey(originalKey)
                        }
                    }
                    .apply {
                        maxDimension?.let { size(it) }
                        // Plnorozlišená stránka pro OCR (bez maxDimension) by jinak skončila ve sdílené
                        // Coil paměťové cache a vytlačila z ní obrázky, které čtečka právě zobrazuje.
                        // Disková cache zůstává.
                        if (maxDimension == null) memoryCachePolicy(CachePolicy.DISABLED)
                    }
                    .build()
                val result = Coil.imageLoader(context).execute(request)
                (result as? SuccessResult)?.drawable?.let { (it as? BitmapDrawable)?.bitmap }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            // Dekódování 15 000 px stránky v plném rozlišení může vyčerpat paměť - Error, ne Exception,
            // takže by se jinak chytil až výš a shodil celý překlad místo jedné stránky.
            e.report("translate:bitmap:load:oom")
            null
        } catch (e: Exception) {
            // Nenačtená stránka = nepřeložená stránka. Bez hlášení se to navenek projeví jen
            // tím, že překlad "některé stránky přeskočil", bez jakékoli stopy proč.
            e.report("translate:bitmap:load")
            null
        }
    }

    /**
     * Lehký obsahový otisk lokálně dostupné stránky (stažený soubor `file://` nebo Coil disk
     * cache snapshot) — nulové síťové požadavky, nulová alokace bitmapy (audit OCR-14).
     * Vrací `null`, pokud obrázek zatím není lokálně na disku.
     */
    @OptIn(ExperimentalCoilApi::class)
    suspend fun contentFingerprintIfLocal(url: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            if (url.startsWith("/") || url.startsWith("file://")) {
                return@runCatching fileContentFingerprint(File(url.removePrefix("file://")))
            }
            val diskCache = Coil.imageLoader(context).diskCache ?: return@runCatching null
            val dataUrl = if (com.haise.jiyu.util.LazyPageUrl.isMarked(url)) url else url.substringBeforeLast("#")
            val candidateKeys = buildList {
                if (imageProxyConfig.enabled) add(dataUrl.substringBeforeLast("#") + "#original")
                add(dataUrl)
            }
            for (key in candidateKeys) {
                diskCache.openSnapshot(key)?.use { snap ->
                    return@runCatching fileContentFingerprint(snap.data.toFile())
                }
            }
            null
        }.getOrNull()
    }

    /** Standardní Android vzor - největší mocnina 2, po které se obě strany pořád vejdou do [maxDimension]. */
    private fun calculateInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
        var sampleSize = 1
        while (width / (sampleSize * 2) >= maxDimension || height / (sampleSize * 2) >= maxDimension) {
            sampleSize *= 2
        }
        return sampleSize
    }

    companion object {
        private const val FINGERPRINT_SAMPLE_BYTES = 16 * 1024

        /**
         * Rychlý SHA-256 otisk (16 hex znaků) z délky souboru + prvních 16 KiB + posledních 16 KiB.
         * U souborů ≤ 32 KiB hashuje celý obsah; u větších webtoonů přečte max 32 KiB (<0,3 ms).
         */
        internal fun fileContentFingerprint(file: File): String? {
            if (!file.isFile) return null
            val len = file.length()
            if (len <= 0L) return null
            val md = MessageDigest.getInstance("SHA-256")
            md.update("v1:$len:".toByteArray(Charsets.UTF_8))
            RandomAccessFile(file, "r").use { raf ->
                val headLen = minOf(len, FINGERPRINT_SAMPLE_BYTES.toLong()).toInt()
                val buf = ByteArray(headLen)
                raf.readFully(buf)
                md.update(buf)
                if (len > FINGERPRINT_SAMPLE_BYTES) {
                    val tailStart = maxOf(FINGERPRINT_SAMPLE_BYTES.toLong(), len - FINGERPRINT_SAMPLE_BYTES)
                    val tailLen = (len - tailStart).toInt()
                    val tailBuf = ByteArray(tailLen)
                    raf.seek(tailStart)
                    raf.readFully(tailBuf)
                    md.update(tailBuf)
                }
            }
            return md.digest().take(8).joinToString("") { "%02x".format(it) }
        }

        internal fun bytesContentFingerprint(bytes: ByteArray): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update("v1:${bytes.size}:".toByteArray(Charsets.UTF_8))
            val headLen = minOf(bytes.size, FINGERPRINT_SAMPLE_BYTES)
            md.update(bytes, 0, headLen)
            if (bytes.size > FINGERPRINT_SAMPLE_BYTES) {
                val tailStart = maxOf(FINGERPRINT_SAMPLE_BYTES, bytes.size - FINGERPRINT_SAMPLE_BYTES)
                md.update(bytes, tailStart, bytes.size - tailStart)
            }
            return md.digest().take(8).joinToString("") { "%02x".format(it) }
        }
    }
}
