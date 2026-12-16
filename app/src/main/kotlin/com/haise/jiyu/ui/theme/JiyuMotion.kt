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

    // Liquid kapka (dock highlight, segmentovane prepinace): stiffness 150 je zamerne
    // pod Spring.StiffnessLow (200) - uzivatel nahlasil, ze vychozi StiffnessMediumLow
    // (400) preliva prilis rychle a teceni neni citit. Damping 0.7 nechava mirny
    // overshoot, ktery kapce dava "vodovy" doskoceni. Nizsi stiffness znamena nizsi
    // rychlost letu, takze squash-and-stretch koeficient je kompenzovan vys (0.18
    // misto 0.12), aby natazeni zustalo stejne citelne.
    const val liquidStiffness = 150f
    const val liquidDamping = 0.7f
    const val liquidStretchPerVelocity = 0.18f
    const val liquidMaxStretch = 0.22f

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
