package com.haise.jiyu.util

import android.content.Context
import android.net.Uri
import coil.ImageLoader
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.Options
import com.haise.jiyu.local.InPlaceCbzReader
import okio.Buffer
import java.io.IOException

/**
 * Coil Fetcher that decodes `cbzpage://entry?archive=<enc>&name=<enc>` directly from
 * a user's CBZ/ZIP archive without extracting the entire archive to internal storage.
 */
class CbzPageFetcher(
    private val context: Context,
    private val rawUri: String,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        val (archiveUriStr, entryName) = InPlaceCbzReader.parseCbzPageUri(rawUri)
            ?: throw IOException("Invalid cbzpage URI")
        val bytes = InPlaceCbzReader.readArchiveEntryBytes(context, Uri.parse(archiveUriStr), entryName)
            ?: throw IOException("Archive entry not readable: $entryName")
        val buffer = Buffer().write(bytes)
        val mime = when (entryName.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            else -> "image/jpeg"
        }
        return SourceResult(
            source = ImageSource(source = buffer, context = context),
            mimeType = mime,
            dataSource = DataSource.DISK,
        )
    }

    class Factory(private val context: Context) : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (data.scheme != InPlaceCbzReader.CBZ_PAGE_SCHEME) return null
            return CbzPageFetcher(context.applicationContext, data.toString())
        }
    }

    class StringFactory(private val context: Context) : Fetcher.Factory<String> {
        override fun create(data: String, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (!data.startsWith("${InPlaceCbzReader.CBZ_PAGE_SCHEME}://")) return null
            return CbzPageFetcher(context.applicationContext, data)
        }
    }
}
