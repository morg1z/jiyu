package com.haise.jiyu.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import com.haise.jiyu.util.findActivity

enum class AppWidthClass { COMPACT, MEDIUM, EXPANDED }

internal fun computeWidthClass(widthDp: Int): AppWidthClass = when {
    widthDp < 600 -> AppWidthClass.COMPACT
    widthDp < 840 -> AppWidthClass.MEDIUM
    else -> AppWidthClass.EXPANDED
}

data class FoldPosture(
    val isUnfoldedBook: Boolean = false,
    val hingeWidthDp: Int = 0,
    val isTabletop: Boolean = false,
)

internal fun computeFoldPosture(
    isSeparating: Boolean,
    isVerticalOrientation: Boolean,
    isBookOrFlatState: Boolean,
    boundsWidthPx: Int,
    density: Float,
): FoldPosture {
    val safeDensity = density.coerceAtLeast(1f)
    val hingeDp = (boundsWidthPx / safeDensity).toInt().coerceAtLeast(0)
    return FoldPosture(
        isUnfoldedBook = isVerticalOrientation && isBookOrFlatState,
        hingeWidthDp = if (isVerticalOrientation) hingeDp else 0,
        isTabletop = isSeparating && !isVerticalOrientation,
    )
}

internal fun shouldUseAutoDoublePage(
    userDoublePageSetting: Boolean,
    isLandscape: Boolean,
    foldPosture: FoldPosture,
    widthClass: AppWidthClass,
): Boolean {
    if (foldPosture.isUnfoldedBook) return true
    return userDoublePageSetting && (isLandscape || widthClass == AppWidthClass.EXPANDED)
}

data class AdaptiveLayoutState(
    val widthClass: AppWidthClass,
    val foldPosture: FoldPosture,
) {
    val useNavigationRail: Boolean get() = widthClass != AppWidthClass.COMPACT
    val useTwoPane: Boolean get() = widthClass == AppWidthClass.EXPANDED || foldPosture.isUnfoldedBook
}

val LocalAdaptiveLayout = staticCompositionLocalOf {
    AdaptiveLayoutState(AppWidthClass.COMPACT, FoldPosture())
}

@Composable
fun rememberAdaptiveLayoutState(): AdaptiveLayoutState {
    val widthDp = LocalConfiguration.current.screenWidthDp
    val density = LocalDensity.current.density
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    var foldPosture by remember { mutableStateOf(FoldPosture()) }

    LaunchedEffect(activity, density) {
        if (activity == null) {
            foldPosture = FoldPosture()
            return@LaunchedEffect
        }
        runCatching {
            WindowInfoTracker.getOrCreate(activity)
                .windowLayoutInfo(activity)
                .collect { layoutInfo ->
                    val folding = layoutInfo.displayFeatures
                        .filterIsInstance<FoldingFeature>()
                        .firstOrNull()
                    foldPosture = if (folding != null) {
                        computeFoldPosture(
                            isSeparating = folding.isSeparating,
                            isVerticalOrientation = folding.orientation == FoldingFeature.Orientation.VERTICAL,
                            isBookOrFlatState = folding.state == FoldingFeature.State.HALF_OPENED ||
                                folding.state == FoldingFeature.State.FLAT,
                            boundsWidthPx = folding.bounds.width(),
                            density = density,
                        )
                    } else {
                        FoldPosture()
                    }
                }
        }
    }

    val widthClass = computeWidthClass(widthDp)
    return remember(widthClass, foldPosture) {
        AdaptiveLayoutState(widthClass = widthClass, foldPosture = foldPosture)
    }
}
