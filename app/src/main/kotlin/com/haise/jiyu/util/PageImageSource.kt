package com.haise.jiyu.util

import android.content.Context
import android.graphics.BitmapRegionDecoder
import android.net.Uri
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import com.haise.jiyu.di.ImageHttpClient
import com.haise.jiyu.source.interceptor.ImageProxyConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Zdrojové BAJTY stránky jako soubor - sdílený stroj pro všechny cesty, které potřebují
 * číst pixely přímo ze souboru mimo Coil dekódování (PageSlicer řezy, PageRegionSource
 * záplaty). Vytaženo z PageSlicer, aby se neduplikovala resoluce:
 *
 * - `file://` / absolutní cesta → přímo `File` (offline kapitoly),
 * - http(s) → Coil disk cache snapshot (stejné bajty jako display cesta, prefetch je
 *   tam stejně uloží), případně vlastní soubor `tall_page_src/<md5>.bin` (vznikne, když
 *   je Coil editor obsazený souběžným zápisem),
 * - cache miss → plný download do Coil cache pod stejným klíčem jako display (žádný
 *   druhý download navíc; bez proxy bajty sdílí i normální zobrazení).
 *
 * S úsporným režimem obrázků se používá separátní `#original` klíč - pod holým pageUrl
 * leží degradovaná WebP kopie od wsrv.nl, originál se žádá hlavičkou
 * [com.haise.jiyu.source.interceptor.ImageProxyInterceptor.HEADER_ORIGINAL] (stejná
 * konvence jako `PageBitmapLoader`, viz [diskKeyFor]).
 */
@Singleton
@OptIn(ExperimentalCoilApi::class) // openSnapshot/openEditor - stabilní v praxi, Coil 2.x je takto označuje
class PageImageSource internal constructor(
    private val cacheDirProvider: () -> File,
    private val diskCacheProvider: () -> DiskCache?,
    private val httpClient: OkHttpClient,
    private val imageProxyConfig: ImageProxyConfig,
    private val contextProvider: (() -> Context)? = null,
) {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        @ImageHttpClient httpClient: OkHttpClient,
        imageProxyConfig: ImageProxyConfig,
    ) : this(
        cacheDirProvider = { context.cacheDir },
        diskCacheProvider = { Coil.imageLoader(context).diskCache },
        httpClient = httpClient,
        imageProxyConfig = imageProxyConfig,
        contextProvider = { context.applicationContext },
    )

    private val downloadLocks = Array(LOCK_STRIPES) { Mutex() }

    /**
     * Koordinuje souběžné síťové stahování téže [pageUrl] mezi [PageImageSource],
     * [PageSlicer] a přednačítáním v `ReaderViewModel` (READER-03): jen jeden volající
     * táhne bajty ze sítě a zapíše je do Coil disk cache, druhý po uvolnění zámku čte
     * přímo z disku bez duplicitního downloadu a bez kolize Coil editoru.
     *
     * Pozor: `Mutex` není reentrantní — blok uvnitř nesmí znovu volat `withUrlLock` pro
     * stejnou URL. Pořadí zámků je vždy `PageSlicer.planLocks -> PageImageSource.downloadLocks`.
     */
    suspend fun <T> withUrlLock(pageUrl: String, block: suspend () -> T): T =
        downloadLocks[(pageUrl.hashCode() and Int.MAX_VALUE) % LOCK_STRIPES].withLock { block() }

    /**
     * Spustí OkHttp [call] s okamžitou propagací zrušení korutiny (např. opuštění čtečky
     * nebo `withTimeoutOrNull`): při čekání na hlavičky přes `suspendCancellableCoroutine`
     * i při čtení těla odpovědi okamžitě zavolá `call.cancel()` a uvolní vlákno (READER-03).
     */
    internal suspend fun <T> executeCancellable(
        call: Call,
        block: (Response) -> T,
    ): T {
        val response = suspendCancellableCoroutine<Response> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response) { _, res, _ ->
                            res.close()
                            call.cancel()
                        }
                    } else {
                        response.close()
                    }
                }
            })
        }
        // Rozsah use musí zahrnout i přepnutí dispatcheru. Při zrušení mezi
        // převzetím hlaviček a spuštěním IO bloku by se jinak tělo nezavřelo.
        return response.use {
            coroutineScope {
                val finished = AtomicBoolean(false)
                val cancelWatcher = launch(Dispatchers.Unconfined) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!finished.get()) call.cancel()
                    }
                }
                try {
                    withContext(Dispatchers.IO) { block(response) }
                } catch (e: IOException) {
                    ensureActive()
                    throw e
                } finally {
                    finished.set(true)
                    cancelWatcher.cancel()
                }
            }
        }
    }

    /**
     * Otevře zdrojový soubor stránky a zavolá [block] dokud je přístup platný (u Coil
     * snapshotu drží pin po dobu bloku). `null` výsledek = zdroj nedostupný.
     * Skládá se z [withExistingFile] + [withDownloadedFile] - viz ty.
     */
    suspend fun <T> withFile(pageUrl: String, referer: String?, block: (File) -> T): T? =
        withExistingFile(pageUrl, block = block) ?: withDownloadedFile(pageUrl, referer, block)

    /**
     * Zdroj jen z už EXISTUJÍCÍCH bajtů - žádná síť:
     * - `file://` / absolutní cesta → přímo `File` (offline kapitoly).
     * - http(s) → Coil disk cache snapshot, případně vlastní soubor `tall_page_src/<md5>.bin`
     *   (vznikl, když při plánování byl Coil editor obsazený jiným zápisem - bez kontroly
     *   existence by se STRÁNKA STÁHLA ZNOVU u každého řezu, 15 řezů = 15 stejných downloadů).
     */
    suspend fun <T> withExistingFile(pageUrl: String, diskKey: String? = null, block: (File) -> T): T? =
        withContext(Dispatchers.IO) {
            if (pageUrl.startsWith("file://")) return@withContext runCatching { block(File(pageUrl.removePrefix("file://"))) }.getOrNull()
            if (pageUrl.startsWith("/")) return@withContext runCatching { block(File(pageUrl)) }.getOrNull()
            if (pageUrl.startsWith("${com.haise.jiyu.local.InPlaceCbzReader.CBZ_PAGE_SCHEME}://") || pageUrl.startsWith("content://")) {
                val cached = materializeLocalUriToCache(pageUrl) ?: return@withContext null
                return@withContext runCatching { block(cached) }.getOrNull()
            }
            if (!pageUrl.startsWith("http://") && !pageUrl.startsWith("https://")) return@withContext null

            val diskCache = diskCacheProvider() ?: return@withContext null
            diskCache.openSnapshot(diskKey ?: diskKeyFor(pageUrl, imageProxyConfig.enabled))?.use {
                return@withContext runCatching { block(it.data.toFile()) }.getOrNull()
            }
            val own = ownSliceSourceFile(pageUrl)
            if (own.isFile && own.length() > 0) {
                return@withContext runCatching { block(own) }.getOrNull()
            }
            null
        }

    /**
     * Zdroj po stažení ze sítě do Coil cache / vlastního souboru. `null` = download
     * nedostupný/selhal. POZOR: downloadToCache přes rethrowIfControl přehazuje 429 i
     * cancellation - bez catch by 429 probublala do Compose LaunchedEffect = crash na
     * main vlákně (reálně zaznamenáno). "Zdroj nedostupný" = volající spadne na jinou cestu.
     *
     * Pod zámkem [withUrlLock] nejdřív znovu zkontroluje disk (jiný souběžný volající
     * nebo prefetch mohl soubor mezitím uložit do cache) — tím eliminuje duplicitní
     * stahování téže stránky (READER-03).
     */
    suspend fun <T> withDownloadedFile(pageUrl: String, referer: String?, block: (File) -> T): T? {
        if (!pageUrl.startsWith("http://") && !pageUrl.startsWith("https://")) return null
        val diskKey = diskKeyFor(pageUrl, imageProxyConfig.enabled)
        return withUrlLock(pageUrl) {
            withExistingFile(pageUrl, diskKey = diskKey, block = block)?.let { return@withUrlLock it }
            val diskCache = diskCacheProvider() ?: return@withUrlLock null
            val file = try {
                downloadToCache(pageUrl, diskKey, referer, diskCache)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withUrlLock null
            } ?: return@withUrlLock null
            withContext(Dispatchers.IO) { runCatching { block(file) }.getOrNull() }
        }
    }

    /**
     * Otevře zdrojový soubor stránky a vrátí ho spolu s případným Coil snapshot pinem,
     * aby mohl poolovaný `BitmapRegionDecoder` v [PageSlicer] držet soubor otevřený
     * napříč více řezy bez opakovaného parsování hlavičky. Volající MUSÍ zavřít `close()`
     * při vyřazení z LRU poolu.
     */
    internal class PinnedPageFile(val file: File, private val closer: java.io.Closeable?) : java.io.Closeable {
        override fun close() {
            closer?.close()
        }
    }

    internal suspend fun openPinnedFile(pageUrl: String, referer: String?): PinnedPageFile? {
        openExistingPinnedFile(pageUrl)?.let { return it }
        if (!pageUrl.startsWith("http://") && !pageUrl.startsWith("https://")) return null
        val diskKey = diskKeyFor(pageUrl, imageProxyConfig.enabled)
        return withUrlLock(pageUrl) {
            openExistingPinnedFile(pageUrl, diskKey)?.let { return@withUrlLock it }
            val diskCache = diskCacheProvider() ?: return@withUrlLock null
            try {
                downloadToCache(pageUrl, diskKey, referer, diskCache)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withUrlLock null
            } ?: return@withUrlLock null
            openExistingPinnedFile(pageUrl, diskKey)
        }
    }

    private suspend fun openExistingPinnedFile(pageUrl: String, diskKey: String? = null): PinnedPageFile? =
        withContext(Dispatchers.IO) {
            if (pageUrl.startsWith("file://")) {
                val f = File(pageUrl.removePrefix("file://"))
                return@withContext if (f.isFile && f.length() > 0) PinnedPageFile(f, null) else null
            }
            if (pageUrl.startsWith("/")) {
                val f = File(pageUrl)
                return@withContext if (f.isFile && f.length() > 0) PinnedPageFile(f, null) else null
            }
            if (pageUrl.startsWith("${com.haise.jiyu.local.InPlaceCbzReader.CBZ_PAGE_SCHEME}://") || pageUrl.startsWith("content://")) {
                val cached = materializeLocalUriToCache(pageUrl) ?: return@withContext null
                return@withContext PinnedPageFile(cached, null)
            }
            if (!pageUrl.startsWith("http://") && !pageUrl.startsWith("https://")) return@withContext null
            val diskCache = diskCacheProvider() ?: return@withContext null
            val snapshot = diskCache.openSnapshot(diskKey ?: diskKeyFor(pageUrl, imageProxyConfig.enabled))
            if (snapshot != null) {
                return@withContext PinnedPageFile(snapshot.data.toFile(), snapshot)
            }
            val own = ownSliceSourceFile(pageUrl)
            if (own.isFile && own.length() > 0) PinnedPageFile(own, null) else null
        }

    /** `BitmapRegionDecoder` nad souborem; null = soubor nečitelný/nejde dekódovat. */
    fun openRegionDecoder(file: File): BitmapRegionDecoder? = try {
        if (file.isFile && file.length() > 0) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(file.absolutePath)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(file.absolutePath, false)
            }
        } else {
            null
        }
    } catch (e: Exception) {
        e.rethrowIfControl()
        null
    }

    /** Lazy URL (MangaHome, FanFox, EHentai...) se resolvují až přes `getImageUrl` -
     *  pro ně region-decode nevyrábíme (bajty v cache leží pod jiným klíčem). */
    fun isLazyUrl(pageUrl: String): Boolean =
        LazyPageUrl.decodeFragment(runCatching { Uri.parse(pageUrl) }.getOrNull()?.fragment) != null

    private suspend fun downloadToCache(pageUrl: String, diskKey: String, referer: String?, diskCache: DiskCache): File? {
        val request = Request.Builder().url(pageUrl).apply {
            if (!referer.isNullOrBlank()) header("Referer", referer)
            // Originální bajty vždy - přes proxy by se stáhla degradovaná kopie
            // (hlavičku interceptor před odesláním odstraní, viz ImageProxyInterceptor).
            header(com.haise.jiyu.source.interceptor.ImageProxyInterceptor.HEADER_ORIGINAL, "1")
            // Interaktivní cesta (display) - viz PageSlicer.probeRemotePlan.
            header(com.haise.jiyu.source.interceptor.SlowdownInterceptor.HEADER_PRIORITY, "1")
        }.build()
        return try {
            executeCancellable(httpClient.newCall(request)) { resp ->
                if (!resp.isSuccessful) return@executeCancellable null
                val body = resp.body ?: return@executeCancellable null
                persistBodyToCache(pageUrl, body, diskKey, diskCache)
            }
        } catch (e: Exception) {
            e.rethrowIfControl()
            null
        }
    }

    /**
     * Zapíše tělo odpovědi jako zdroj stránky: preferovaně do Coil disk cache (bajty pak
     * slouží i normální cestě), při obsazeném editoru (souběžný zápis, např. právě
     * probíhající prefetch request) do vlastního souboru `tall_page_src/<md5>.bin`.
     * Sdílené mezi [downloadToCache] a `PageSlicer.probeRemotePlan` (odpověď 200 = celý
     * soubor); proto internal.
     */
    internal fun persistBodyToCache(pageUrl: String, body: okhttp3.ResponseBody, diskKey: String, diskCache: DiskCache): File? {
        val editor = diskCache.openEditor(diskKey)
        if (editor != null) {
            try {
                diskCache.fileSystem.write(editor.data) { body.source().readAll(this) }
                editor.commitAndOpenSnapshot()?.use { return it.data.toFile() }
                return null // commit selhal - snapshot zůstal null
            } catch (e: Exception) {
                editor.abort()
                throw e
            }
        }
        val file = ownSliceSourceFile(pageUrl)
        // Unikátní tmp jméno - dva souběžné downloady (plán + řez) nesmí psát
        // do stejného souboru, jinak se bajty propletou a výsledek je torzo.
        val tmp = File(file.parentFile, "${file.name}.${System.nanoTime()}.tmp")
        tmp.outputStream().use { out -> body.byteStream().use { it.copyTo(out) } }
        if (!tmp.renameTo(file)) { tmp.delete(); return null }
        pruneOwnSliceDir()
        return file
    }

    /** Vlastní soubor mimo Coil cache - jen když je disk-cache entry obsazená souběžným editem. */
    private fun ownSliceSourceFile(pageUrl: String): File {
        val dir = File(cacheDirProvider(), OWN_SLICE_DIR).apply { mkdirs() }
        val md5 = MessageDigest.getInstance("MD5").digest(pageUrl.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$md5.bin")
    }

    private fun pruneOwnSliceDir() {
        val dir = File(cacheDirProvider(), OWN_SLICE_DIR)
        val files = dir.listFiles() ?: return
        // Siřelé .tmp (crash/zrušení uprostřed zápisu) - bez úklidu by se hromadily
        // navždy, protože se do počtu souborů nezapočítávají.
        val staleCutoff = System.currentTimeMillis() - 10 * 60 * 1000L
        files.filter { it.isFile && it.name.endsWith(".tmp") && it.lastModified() < staleCutoff }
            .forEach { it.delete() }
        val done = files.filter { it.isFile && !it.name.endsWith(".tmp") }
        if (done.size <= OWN_SLICE_MAX_FILES) return
        done.sortedBy { it.lastModified() }
            .take(done.size - OWN_SLICE_MAX_FILES)
            .forEach { it.delete() }
    }

    /**
     * Materializes a single `cbzpage://` or `content://` page URI into a bounded 64 MB
     * cache directory so OCR, translation, PageSlicer, and 4K subsampling zoom work
     * identically on in-place CBZ archives and SAF local folders.
     */
    private fun materializeLocalUriToCache(pageUrl: String): File? {
        val ctx = contextProvider?.invoke() ?: return null
        val dir = File(cacheDirProvider(), CBZ_PAGE_CACHE_DIR).apply { mkdirs() }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(pageUrl.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val target = File(dir, "$hash.img")
        if (target.isFile && target.length() > 0L) {
            target.setLastModified(System.currentTimeMillis())
            return target
        }
        val tmp = File(dir, "$hash.${System.nanoTime()}.tmp")
        return try {
            val wrote = if (pageUrl.startsWith("${com.haise.jiyu.local.InPlaceCbzReader.CBZ_PAGE_SCHEME}://")) {
                val (archiveStr, entryName) = com.haise.jiyu.local.InPlaceCbzReader.parseCbzPageUri(pageUrl) ?: return null
                val bytes = com.haise.jiyu.local.InPlaceCbzReader.readArchiveEntryBytes(ctx, Uri.parse(archiveStr), entryName) ?: return null
                tmp.writeBytes(bytes)
                bytes.isNotEmpty()
            } else {
                val input = ctx.contentResolver.openInputStream(Uri.parse(pageUrl)) ?: return null
                input.use { stream ->
                    tmp.outputStream().use { out ->
                        val copied = stream.copyTo(out)
                        copied > 0L
                    }
                }
            }
            if (!wrote || !tmp.renameTo(target)) {
                tmp.delete()
                null
            } else {
                pruneCbzPageCacheDir(dir)
                target
            }
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    private fun pruneCbzPageCacheDir(dir: File) {
        val files = dir.listFiles() ?: return
        val done = files.filter { it.isFile && !it.name.endsWith(".tmp") }
        var totalBytes = done.sumOf { it.length() }
        if (totalBytes <= CBZ_PAGE_CACHE_MAX_BYTES) return
        done.sortedBy { it.lastModified() }.forEach { f ->
            if (totalBytes <= CBZ_PAGE_CACHE_MAX_BYTES) return
            val len = f.length()
            if (f.delete()) totalBytes -= len
        }
    }

    companion object {
        private const val LOCK_STRIPES = 64
        private const val OWN_SLICE_DIR = "tall_page_src"
        private const val OWN_SLICE_MAX_FILES = 48
        private const val CBZ_PAGE_CACHE_DIR = "cbz_page_cache"
        private const val CBZ_PAGE_CACHE_MAX_BYTES = 64L * 1024 * 1024

        /**
         * Klíč do Coil disk cache pro zdrojové bajty stránky. Bez proxy je to holá URL
         * (sdílí entry s normálním zobrazením); se zapnutým úsporným režimem leží pod
         * `pageUrl` degradovaná WebP kopie, proto separátní `#original` klíč - stejná
         * konvence jako `PageBitmapLoader` (čistá funkce kvůli JVM testům).
         */
        internal fun diskKeyFor(pageUrl: String, proxyEnabled: Boolean): String =
            if (proxyEnabled) pageUrl.substringBeforeLast("#") + "#original" else pageUrl
    }
}
