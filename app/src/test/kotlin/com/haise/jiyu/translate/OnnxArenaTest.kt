package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Test

class OnnxArenaTest {

    /** Ručně složený model musí projít načtením i během se zmenšením paměti ve skutečném ORT. */
    @Test
    fun `identity model runs in the real runtime with arena shrinkage`() {
        assertEquals(1f, OnnxArena.runIdentityWithShrink(), 0f)
    }
}
