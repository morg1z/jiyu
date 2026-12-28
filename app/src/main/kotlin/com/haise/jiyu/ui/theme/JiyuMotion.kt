package com.haise.jiyu.ui.theme

import android.animation.ValueAnimator
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.IntOffset
import kotlin.math.sqrt

/**
 * Výsledek deformace liquid kapky pro jeden snímek animace - aplikuje se čistě v
 * GPU draw-fázi (`graphicsLayer`) bez rekompozice a bez relayoutu.
 */
internal data class LiquidDeform(val scaleX: Float, val scaleY: Float)

internal object JiyuMotion {
    // ── Sdílené křivky (Material 3 Expressive / fluidní dojezd) ──────────────
    val emphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1.0f)
    val emphasizedAccelerate = CubicBezierEasing(0.3f, 0.0f, 0.8f, 0.15f)
    val standardEasing       = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)

    val feedback  = tween<Float>(180, easing = emphasizedDecelerate)
    val selection = tween<Float>(220, easing = standardEasing)
    val colorSpec = tween<Color>(200, easing = standardEasing)

    // ── Globální přechody obrazovek a záložek ────────────────────────────────
    const val SCREEN_ENTER_MS = 260
    const val SCREEN_EXIT_MS  = 220
    const val TAB_FADE_MS     = 200

    val screenEnterFloat  = tween<Float>(SCREEN_ENTER_MS, easing = emphasizedDecelerate)
    val screenExitFloat   = tween<Float>(SCREEN_EXIT_MS, easing = emphasizedAccelerate)
    val screenEnterOffset = tween<IntOffset>(SCREEN_ENTER_MS, easing = emphasizedDecelerate)
    val screenExitOffset  = tween<IntOffset>(SCREEN_EXIT_MS, easing = emphasizedDecelerate)
    val tabFadeSpec       = tween<Float>(TAB_FADE_MS, easing = standardEasing)

    // ── Liquid kapka (dock highlight, segmentované přepínače) ────────────────
    // Pružina naladěná na organický, čitelný a přitom pohotový tok: stiffness 240
    // dá ~380ms dojezd s jediným jemným došlápnutím (damping 0.76 bez gumového
    // překmitávání), visibilityThreshold 0.0005 odstraní mikro-doskok na konci letu.
    const val liquidStiffness = 240f
    const val liquidDamping = 0.76f
    const val liquidVisibilityThreshold = 0.0005f
    const val liquidVelocityKnee = 8.5f
    const val liquidMaxStretch = 0.24f

    fun liquidSpring(): SpringSpec<Float> = spring(
        dampingRatio = liquidDamping,
        stiffness = liquidStiffness,
        visibilityThreshold = liquidVisibilityThreshold,
    )

    /** Hladká pružina bez překmitu pro klasický dock, ikony, chipy a stisk. */
    fun smoothSpring(): SpringSpec<Float> = spring(
        dampingRatio = 0.88f,
        stiffness = 360f,
        visibilityThreshold = liquidVisibilityThreshold,
    )

    /** Pružina pro plynulé rozbalování/sbalování karet (animateContentSize). */
    fun <T> sizeSpec(): SpringSpec<T> = spring(
        dampingRatio = 0.86f,
        stiffness = 380f,
    )

    /** Pružina pro plynulé přeskládání položek v Lazy seznamech (animateItem). */
    fun <T> listItemSpring(): SpringSpec<T> = spring(
        dampingRatio = 0.84f,
        stiffness = 380f,
    )

    /**
     * Organická C∞ deformace liquid kapky z okamžité rychlosti pružiny.
     *
     * Kvadratický Lorentzian `v² / (v² + knee²)` má oproti lineárnímu ořezu dvě
     * zásadní výhody:
     * 1. Nulová první derivace ve `v = 0` - při otočení rychlosti v dojezdu pružiny
     *    nevzniká ostré zaškubnutí (cusp).
     * 2. Hladká asymptotická saturace - skok o 1 tab kapku jemně protáhne (~9 %),
     *    zatímco přelet přes celý dock (4 taby) ji plynule natáhne až k ~22 % bez
     *    nárazu do tvrdého stropu.
     * Výška se stlačuje plochu-zachovávající odmocninou `1 / sqrt(scaleX)`.
     */
    fun liquidDeform(velocity: Float, maxStretch: Float = liquidMaxStretch): LiquidDeform {
        if (!velocity.isFinite() || velocity == 0f || maxStretch <= 0f) {
            return LiquidDeform(1f, 1f)
        }
        val v2 = velocity * velocity
        val knee2 = liquidVelocityKnee * liquidVelocityKnee
        val stretch = 1f + maxStretch * (v2 / (v2 + knee2))
        val squeeze = 1f / sqrt(stretch)
        return LiquidDeform(scaleX = stretch, scaleY = squeeze)
    }

    // Compose follows Android's animator duration scale. Also omit the *pressed*
    // transform itself when motion is off, not just the interpolation to it.
    @Composable
    fun allowMovement(): Boolean =
        LocalInputModeManager.current.inputMode == InputMode.Touch && ValueAnimator.areAnimatorsEnabled()
}

private val pressSpring = spring<Float>(
    dampingRatio = 0.72f,
    stiffness = 560f,
    visibilityThreshold = 0.001f,
)

@Composable
internal fun Modifier.pressFeedback(source: MutableInteractionSource): Modifier {
    val pressed by source.collectIsPressedAsState()
    val move = JiyuMotion.allowMovement()
    val scale = animateFloatAsState(
        if (pressed && move) 0.965f else 1f,
        animationSpec = pressSpring,
        label = "press",
    )
    return graphicsLayer {
        scaleX = scale.value
        scaleY = scale.value
        alpha = if (pressed && !move) 0.8f else 1f
    }
}
