package com.haise.jiyu.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role

/**
 * Klepnutí bez vlnky. Na rozdíl od `pointerInput { detectTapGestures }` ho umí spustit i TalkBack, ovládání
 * přepínači a klávesnice (audit UI-08).
 */
internal fun Modifier.plainClickable(onClick: () -> Unit): Modifier =
    clickable(interactionSource = null, indication = null, role = Role.Button, onClick = onClick)

/** [plainClickable] pro karty, které reagují na stisk (přes [interactionSource]) nebo na dlouhé podržení. */
internal fun Modifier.plainCombinedClickable(
    interactionSource: MutableInteractionSource? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
): Modifier = combinedClickable(
    interactionSource = interactionSource,
    indication = null,
    role = Role.Button,
    onLongClick = onLongClick,
    onClick = onClick,
)
