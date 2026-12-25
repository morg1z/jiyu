package com.haise.jiyu.settings

/** Vzhled textu v novelové čtečce. [background] = pořadí palety v nabídce čtečky. */
data class NovelAppearance(
    val fontSize: Float = 16f,
    val lineSpacing: Float = 1.6f,
    val background: Int = 0,
)
