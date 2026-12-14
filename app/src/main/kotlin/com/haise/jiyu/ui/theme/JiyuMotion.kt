package com.haise.jiyu.ui.theme

import android.animation.ValueAnimator
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager

internal object JiyuMotion {
    val feedback = tween<Float>(160, easing = CubicBezierEasing(0.23f, 1f, 0.32f, 1f))
    val selection = tween<Float>(200, easing = CubicBezierEasing(0.77f, 0f, 0.175f, 1f))

    // Compose follows Android's animator duration scale. Also omit the *pressed*
    // transform itself when motion is off, not just the interpolation to it.
    @Composable
    fun allowMovement(): Boolean =
        LocalInputModeManager.current.inputMode == InputMode.Touch && ValueAnimator.areAnimatorsEnabled()
}

@Composable
internal fun Modifier.pressFeedback(source: MutableInteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val move = JiyuMotion.allowMovement()
    val scale = animateFloatAsState(
        if (pressed && move) 0.97f else 1f,
        animationSpec = JiyuMotion.feedback,
        label = "press",
    )
    return graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
        alpha = if (pressed && !move) 0.8f else 1f
    }
}
