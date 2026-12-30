package com.haise.jiyu.ui.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect as AndroidRect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.haise.jiyu.util.PageSlicer
import com.haise.jiyu.util.ScrambledImageUrl
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

enum class ZoomContentScaleType { FIT_WIDTH, FIT_HEIGHT, FIT_SCREEN, STRETCH }

/** Pure pixel-region specification decoded by [SubsamplingZoomTile]. */
data class ZoomTileSpec(
    val srcLeft: Int,
    val srcTop: Int,
    val srcRight: Int,
    val srcBottom: Int,
    val inSampleSize: Int,
    val dstLeft: Float,
    val dstTop: Float,
    val dstRight: Float,
    val dstBottom: Float,
)

/**
 * Computes the visible source-image pixel rectangle and power-of-2 `inSampleSize`
 * for a zoomed page rendered inside a container centered with `scale`/`pan`.
 * Coordinates returned in `dst*` are in the **untransformed** container space so
 * placing the tile inside the parent's `graphicsLayer { scaleX/scaleY/translation }`
 * keeps it pixel-locked with `RetryableAsyncImage` and strictly underneath `BubbleOverlayLayer`.
 */
fun computeZoomSourceRegion(
    intrinsicWidth: Int,
    intrinsicHeight: Int,
    containerWidth: Float,
    containerHeight: Float,
    contentScaleType: ZoomContentScaleType,
    scale: Float,
    panX: Float,
    panY: Float,
    maxTileSidePx: Int = 2048,
): ZoomTileSpec? {
    if (intrinsicWidth <= 0 || intrinsicHeight <= 0 || containerWidth <= 0f || containerHeight <= 0f) return null
    if (scale <= 1.5f) return null

    // Base unzoomed fitted rectangle inside the container.
    val baseW: Float
    val baseH: Float
    when (contentScaleType) {
        ZoomContentScaleType.FIT_WIDTH -> {
            baseW = containerWidth
            baseH = containerWidth * intrinsicHeight.toFloat() / intrinsicWidth.toFloat()
        }
        ZoomContentScaleType.FIT_HEIGHT -> {
            baseH = containerHeight
            baseW = containerHeight * intrinsicWidth.toFloat() / intrinsicHeight.toFloat()
        }
        ZoomContentScaleType.FIT_SCREEN -> {
            val s = min(containerWidth / intrinsicWidth.toFloat(), containerHeight / intrinsicHeight.toFloat())
            baseW = intrinsicWidth * s
            baseH = intrinsicHeight * s
        }
        ZoomContentScaleType.STRETCH -> {
            baseW = containerWidth
            baseH = containerHeight
        }
    }
    val baseLeft = (containerWidth - baseW) / 2f
    val baseTop = (containerHeight - baseH) / 2f

    // Inverse of Compose's centered graphicsLayer transform:
    // screen = center + (local - center) * scale + pan
    // => local = center + (screen - pan - center) / scale
    val cx = containerWidth / 2f
    val cy = containerHeight / 2f
    val visLeft = (cx + (0f - panX - cx) / scale).coerceIn(baseLeft, baseLeft + baseW)
    val visTop = (cy + (0f - panY - cy) / scale).coerceIn(baseTop, baseTop + baseH)
    val visRight = (cx + (containerWidth - panX - cx) / scale).coerceIn(baseLeft, baseLeft + baseW)
    val visBottom = (cy + (containerHeight - panY - cy) / scale).coerceIn(baseTop, baseTop + baseH)
    if (visRight <= visLeft || visBottom <= visTop) return null

    val srcLeft = floor(((visLeft - baseLeft) / baseW) * intrinsicWidth).toInt().coerceIn(0, intrinsicWidth - 1)
    val srcTop = floor(((visTop - baseTop) / baseH) * intrinsicHeight).toInt().coerceIn(0, intrinsicHeight - 1)
    val srcRight = ceil(((visRight - baseLeft) / baseW) * intrinsicWidth).toInt().coerceIn(srcLeft + 1, intrinsicWidth)
    val srcBottom = ceil(((visBottom - baseTop) / baseH) * intrinsicHeight).toInt().coerceIn(srcTop + 1, intrinsicHeight)

    val regionW = srcRight - srcLeft
    val regionH = srcBottom - srcTop
    var sample = 1
    while (max(regionW / sample, regionH / sample) > maxTileSidePx) {
        sample *= 2
    }

    // Recompute exact dst bounds matching the snapped integer source rectangle.
    val dstLeft = baseLeft + (srcLeft.toFloat() / intrinsicWidth) * baseW
    val dstTop = baseTop + (srcTop.toFloat() / intrinsicHeight) * baseH
    val dstRight = baseLeft + (srcRight.toFloat() / intrinsicWidth) * baseW
    val dstBottom = baseTop + (srcBottom.toFloat() / intrinsicHeight) * baseH

    return ZoomTileSpec(
        srcLeft = srcLeft,
        srcTop = srcTop,
        srcRight = srcRight,
        srcBottom = srcBottom,
        inSampleSize = sample,
        dstLeft = dstLeft,
        dstTop = dstTop,
        dstRight = dstRight,
        dstBottom = dstBottom,
    )
}

internal fun ContentScale.toZoomScaleType(): ZoomContentScaleType = when (this) {
    ContentScale.FillWidth -> ZoomContentScaleType.FIT_WIDTH
    ContentScale.FillHeight -> ZoomContentScaleType.FIT_HEIGHT
    ContentScale.FillBounds -> ZoomContentScaleType.STRETCH
    else -> ZoomContentScaleType.FIT_SCREEN
}

/**
 * Debounced 4K region-decode overlay rendered above `RetryableAsyncImage` and strictly
 * underneath `BubbleOverlayLayer` when zoomed beyond 1.5x.
 */
@Composable
internal fun SubsamplingZoomTile(
    url: String,
    intrinsicSize: Size?,
    containerSize: Size,
    contentScale: ContentScale,
    scale: Float,
    panOffset: androidx.compose.ui.geometry.Offset,
    referer: String?,
    colorFilter: ColorFilter?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val active = enabled &&
        scale > 1.5f &&
        intrinsicSize != null &&
        containerSize.width > 0f &&
        containerSize.height > 0f &&
        ScrambledImageUrl.parse(url) == null

    val context = LocalContext.current.applicationContext
    var tileState by remember(url) { mutableStateOf<Pair<Bitmap, ZoomTileSpec>?>(null) }

    DisposableEffect(url) {
        onDispose {
            tileState?.first?.let { if (!it.isRecycled) it.recycle() }
            tileState = null
        }
    }

    LaunchedEffect(active, url, intrinsicSize, containerSize, contentScale, scale, panOffset, referer) {
        if (!active) {
            tileState?.first?.let { if (!it.isRecycled) it.recycle() }
            tileState = null
            return@LaunchedEffect
        }
        val size = intrinsicSize ?: return@LaunchedEffect
        delay(120L)
        val spec = computeZoomSourceRegion(
            intrinsicWidth = size.width.toInt(),
            intrinsicHeight = size.height.toInt(),
            containerWidth = containerSize.width,
            containerHeight = containerSize.height,
            contentScaleType = contentScale.toZoomScaleType(),
            scale = scale,
            panX = panOffset.x,
            panY = panOffset.y,
        ) ?: return@LaunchedEffect

        val decoded = withContext(Dispatchers.IO) {
            val imageSource = runCatching {
                EntryPointAccessors.fromApplication(context, PageSliceEntryPoint::class.java).pageImageSource()
            }.getOrNull() ?: return@withContext null
            val pinned = imageSource.openPinnedFile(url, referer = referer) ?: return@withContext null
            pinned.use { p ->
                val decoder = imageSource.openRegionDecoder(p.file) ?: return@use null
                try {
                    val header = ByteArray(16)
                    val read = runCatching {
                        p.file.inputStream().use { it.read(header) }
                    }.getOrDefault(0)
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = spec.inSampleSize
                        inPreferredConfig = PageSlicer.preferredDecodeConfig(
                            if (read > 0) header.copyOf(read) else ByteArray(0),
                        )
                    }
                    val rect = AndroidRect(spec.srcLeft, spec.srcTop, spec.srcRight, spec.srcBottom)
                    decoder.decodeRegion(rect, opts)
                } finally {
                    decoder.recycle()
                }
            }
        }
        if (decoded != null) {
            val previous = tileState?.first
            tileState = decoded to spec
            if (previous != null && previous !== decoded && !previous.isRecycled) {
                previous.recycle()
            }
        }
    }

    val current = tileState
    if (active && current != null && !current.first.isRecycled) {
        val (bitmap, spec) = current
        val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
        Canvas(modifier = modifier.fillMaxSize()) {
            drawImage(
                image = imageBitmap,
                dstOffset = IntOffset(spec.dstLeft.toInt(), spec.dstTop.toInt()),
                dstSize = IntSize(
                    (spec.dstRight - spec.dstLeft).toInt().coerceAtLeast(1),
                    (spec.dstBottom - spec.dstTop).toInt().coerceAtLeast(1),
                ),
                colorFilter = colorFilter,
            )
        }
    }
}
