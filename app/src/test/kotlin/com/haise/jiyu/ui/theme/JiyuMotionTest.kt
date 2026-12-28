package com.haise.jiyu.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class JiyuMotionTest {

    @Test
    fun `zero and non-finite velocities return identity deformation`() {
        assertEquals(LiquidDeform(1f, 1f), JiyuMotion.liquidDeform(0f))
        assertEquals(LiquidDeform(1f, 1f), JiyuMotion.liquidDeform(-0f))
        assertEquals(LiquidDeform(1f, 1f), JiyuMotion.liquidDeform(Float.NaN))
        assertEquals(LiquidDeform(1f, 1f), JiyuMotion.liquidDeform(Float.POSITIVE_INFINITY))
        assertEquals(LiquidDeform(1f, 1f), JiyuMotion.liquidDeform(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun `deformation is symmetric for negative velocity`() {
        val pos = JiyuMotion.liquidDeform(12f)
        val neg = JiyuMotion.liquidDeform(-12f)
        assertEquals(pos.scaleX, neg.scaleX, 1e-6f)
        assertEquals(pos.scaleY, neg.scaleY, 1e-6f)
    }

    @Test
    fun `deformation increases smoothly from neighbor tab jump to full dock sweep without hard clipping`() {
        val slow = JiyuMotion.liquidDeform(1f)
        val oneTab = JiyuMotion.liquidDeform(6.5f)
        val twoTabs = JiyuMotion.liquidDeform(13f)
        val fourTabs = JiyuMotion.liquidDeform(26f)
        val extreme = JiyuMotion.liquidDeform(500f)

        assertTrue("1-tab jump must stretch more than slow settle", oneTab.scaleX > slow.scaleX)
        assertTrue("2-tab jump must stretch more than 1-tab jump", twoTabs.scaleX > oneTab.scaleX)
        assertTrue("4-tab sweep must stretch more than 2-tab jump", fourTabs.scaleX > twoTabs.scaleX)
        assertTrue("extreme velocity must stay strictly bounded by maxStretch", extreme.scaleX <= 1f + JiyuMotion.liquidMaxStretch)
        // Verify 1-tab jump stays refined and never slams into the ceiling like the legacy linear clamp.
        assertTrue("1-tab jump should sit well below maxStretch", oneTab.scaleX < 1f + JiyuMotion.liquidMaxStretch * 0.65f)
    }

    @Test
    fun `vertical squeeze preserves area ratio via inverse square root`() {
        for (v in listOf(2f, 6.5f, 15f, 40f)) {
            val deform = JiyuMotion.liquidDeform(v)
            assertTrue("scaleX > 1 when moving", deform.scaleX > 1f)
            assertTrue("scaleY < 1 when moving", deform.scaleY < 1f)
            assertEquals(1f / sqrt(deform.scaleX), deform.scaleY, 1e-5f)
        }
    }
}
