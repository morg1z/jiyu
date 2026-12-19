package com.haise.jiyu.translate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresní test pro latinkové omezení bgUniform SFX pravidla. Audit manhuy
 * (Twmanga 妖神記, diagnostika na zařízení): pravidlo "krátký text bez samohlásky
 * nad kresbou = zvuk" nemělo latinkový scope, takže spolklo VEŠKERÝ krátký CJK
 * dialog (<=6 znaků - pro CJK celá věta!) vysázený nad artem: '这是哪儿', '最后力战而亡',
 * '好厉害' se nikdy nepřeložily, protože SFX se do překladu vůbec neposílá.
 */
class CjkSfxClassificationTest {

    private fun classify(text: String, bgUniform: Boolean): ClassifiedBubble {
        val raw = RawTextBlock(text = text, leftF = .1f, topF = .1f, rightF = .3f, bottomF = .2f, bgUniform = bgUniform)
        return BubbleClassifier.classify(raw, 1, emptySet())
    }

    @Test
    fun `short cjk dialogue over art is not sfx`() {
        // Presna evidence z diagnostiky twmanga/yaoshenji.
        listOf("哇", "好厉害", "这是哪儿", "最后力战而亡", "回到了圣景", "学院。是初亚").forEach { text ->
            assertFalse("'$text' nad kresbou je dialog, ne zvuk", classify(text, bgUniform = false).isSfx)
        }
    }

    @Test
    fun `cjk dialogue in clean bubble stays non-sfx`() {
        assertFalse(classify("这是哪儿", bgUniform = true).isSfx)
    }

    @Test
    fun `latin sfx over art stays sfx`() {
        // puvodni ucel pravidla - vymysleny latinkovy zvuk pres kresbu
        assertTrue(classify("KRRR", bgUniform = false).isSfx)
        assertTrue(classify("SHNK", bgUniform = false).isSfx)
    }

    @Test
    fun `repeating cjk sfx pattern stays sfx`() {
        // ドドド styl chyta repeating-pattern pravidlo nezavisle na bgUniform vetvi
        assertTrue(classify("ドドド", bgUniform = false).isSfx)
    }
}
