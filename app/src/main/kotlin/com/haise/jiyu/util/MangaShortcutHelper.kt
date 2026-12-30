package com.haise.jiyu.util

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.haise.jiyu.MainActivity
import com.haise.jiyu.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Helper for creating pinned home-screen shortcuts pointing straight to a manga detail
 * screen via explicit `jiyu://manga?mangaId=...` intent.
 */
object MangaShortcutHelper {

    fun isPinShortcutSupported(context: Context): Boolean =
        ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    suspend fun pinMangaShortcut(
        context: Context,
        mangaId: String,
        title: String,
        coverUrl: String?,
        referer: String? = null,
    ): Boolean {
        if (!isPinShortcutSupported(context)) return false
        val safeTitle = title.trim().ifBlank { context.getString(R.string.app_name) }.take(64)
        val icon = loadShortcutIcon(context, coverUrl, referer)
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("jiyu://manga?mangaId=${Uri.encode(mangaId)}"),
            context,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val info = ShortcutInfoCompat.Builder(context, "manga_${mangaId.hashCode()}")
            .setShortLabel(safeTitle)
            .setLongLabel(safeTitle)
            .setIcon(icon)
            .setIntent(intent)
            .build()
        return withContext(Dispatchers.Main) {
            runCatching { ShortcutManagerCompat.requestPinShortcut(context, info, null) }.getOrDefault(false)
        }
    }

    private suspend fun loadShortcutIcon(
        context: Context,
        coverUrl: String?,
        referer: String?,
    ): IconCompat = withContext(Dispatchers.IO) {
        if (coverUrl.isNullOrBlank()) {
            return@withContext IconCompat.createWithResource(context, R.mipmap.ic_launcher)
        }
        val bmp = runCatching {
            val req = ImageRequest.Builder(context)
                .data(coverUrl)
                .apply { if (!referer.isNullOrBlank()) addHeader("Referer", referer) }
                .size(192, 192)
                .allowHardware(false)
                .build()
            val result = context.imageLoader.execute(req)
            val raw = (result as? SuccessResult)?.drawable as? BitmapDrawable
            raw?.bitmap?.let { centerCropSquare(it, 192) }
        }.getOrNull()
        if (bmp != null) IconCompat.createWithAdaptiveBitmap(bmp)
        else IconCompat.createWithResource(context, R.mipmap.ic_launcher)
    }

    private fun centerCropSquare(src: Bitmap, sizePx: Int): Bitmap {
        val side = minOf(src.width, src.height)
        if (side <= 0) return src
        val x = (src.width - side) / 2
        val y = (src.height - side) / 2
        val cropped = Bitmap.createBitmap(src, x, y, side, side)
        return if (cropped.width == sizePx && cropped.height == sizePx) cropped
        else Bitmap.createScaledBitmap(cropped, sizePx, sizePx, true)
    }
}
