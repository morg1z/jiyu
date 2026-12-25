package com.haise.jiyu.source

import android.graphics.BitmapFactory
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.disk.DiskCache
import coil.fetch.SourceResult
import coil.request.Options
import com.haise.jiyu.util.report
import okio.Buffer

/**
 * Disková cache pro vlastní Coil fetchery. Coil 2 ukládá na disk jen to, co stáhne jeho
 * `HttpUriFetcher`; stránky přes [LazyPageFetcher] a MangaPlusImageFetcher se proto po každém
 * vypadnutí z paměti stahovaly znovu, i když je přednačítání už jednou stáhlo.
 */
@OptIn(ExperimentalCoilApi::class)
class PageDiskCache(
    imageLoader: ImageLoader,
    private val options: Options,
    url: String,
) {
    private val cache: DiskCache? = imageLoader.diskCache

    // Vlastní přípona: pod holou adresou může ležet zašifrovaná kopie od PageSliceru.
    private val key = (options.diskCacheKey ?: url) + "#page"

    fun read(): SourceResult? {
        if (!options.diskCachePolicy.readEnabled) return null
        val snapshot = runCatching { cache?.openSnapshot(key) }.getOrNull() ?: return null
        return fromSnapshot(snapshot, DataSource.DISK)
    }

    /** Uloží stažený obrázek a vrátí ho jako výsledek. Co není obrázek, se neukládá. */
    fun store(bytes: ByteArray, mimeType: String?, cacheable: Boolean = true): SourceResult {
        val snapshot = if (cacheable && options.diskCachePolicy.writeEnabled && isImage(bytes)) write(bytes) else null
        return snapshot?.let { fromSnapshot(it, DataSource.NETWORK) }
            ?: SourceResult(ImageSource(Buffer().apply { write(bytes) }, options.context), mimeType, DataSource.NETWORK)
    }

    private fun write(bytes: ByteArray): DiskCache.Snapshot? {
        // null = stejnou stránku právě zapisuje nebo čte jiný požadavek
        val editor = runCatching { cache?.openEditor(key) }.getOrNull() ?: return null
        return try {
            cache?.fileSystem?.write(editor.data) { write(bytes) }
            editor.commitAndOpenSnapshot()
        } catch (e: java.io.IOException) {
            // Plný disk nesmí zabránit zobrazení stránky, která už je v paměti.
            e.report("source:pageDiskCache:write")
            runCatching { editor.abort() }
            null
        }
    }

    private fun fromSnapshot(snapshot: DiskCache.Snapshot, source: DataSource): SourceResult? {
        val fileSystem = cache?.fileSystem ?: return null
        return SourceResult(ImageSource(snapshot.data, fileSystem, key, snapshot), mimeType = null, dataSource = source)
    }

    private fun isImage(bytes: ByteArray): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outWidth > 0 && bounds.outHeight > 0
    }
}
