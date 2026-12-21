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
        // Presna evidence z diagnostiky twmanga/yaoshenji. Pozor: 哇 tu uz zamerne NENI -
        // cisty krik se po rozhodnuti A1.8 rezim (a) klasifikuje jako sfx, viz testy niz.
        // Tahle mnozina jsou skutecne vety a zustanou chranene navzdy.
        listOf("好厉害", "这是哪儿", "最后力战而亡", "回到了圣景", "学院。是初亚").forEach { text ->
            assertFalse("'$text' nad kresbou je dialog, ne zvuk", classify(text, bgUniform = false).isSfx)
        }
    }

    @Test
    fun `cjk pure scream interjection is sfx - A1 8 mode keep original`() {
        // A1.8: uzivatel zvolil rezim "SFX se neprekladaji vubec" a validace v68 ukazala
        // nekonzistenci - 哈哈 (reduplikace, uz chycena) zustala cinsky, ale 哇 se prelozilo
        // na "WOW". Ciste vokalizace bez dialogove homonymie se nove klasifikuji jako sfx
        // a v defaultnim rezimu KEEP_ORIGINAL se nikdy neposlou do prekladu.
        listOf("哇", "啊", "呀", "哎呀", "啊呀", "呃", "唉").forEach { text ->
            assertTrue("'$text' je cisty krik, ne dialog", classify(text, bgUniform = true).isSfx)
            assertTrue("'$text' je cisty krik i nad kresbou", classify(text, bgUniform = false).isSfx)
        }
    }

    @Test
    fun `cjk laughter is sfx including non periodic mixed forms`() {
        // Reduplikacni pravidlo uz chyta 哈哈/ふふ/ドドド; nove se chytaji i nemiechanicke
        // formy mimo periodu a delku 6 - うふふ/あはは nejsou periodicke, dlouhy smich
        // はははははははは presahuje limit 6 znaku repeat pravidla.
        listOf("哈哈", "呵呵", "嘿嘿", "ふふ", "うふふ", "あはは", "はははははははは", "ヒヒヒ", "ㅋㅋㅋ", "ㅋㅎㅋ").forEach { text ->
            assertTrue("'$text' je smich", classify(text, bgUniform = true).isSfx)
        }
    }

    @Test
    fun `japanese and korean scream lexicon is sfx`() {
        listOf("あっ", "うわっ", "きゃっ", "わー", "うわ", "あ", "んっ", "앗", "헉", "꺅").forEach { text ->
            assertTrue("'$text' je krik", classify(text, bgUniform = true).isSfx)
        }
    }

    @Test
    fun `short cjk dialogue with semantic content is never sfx`() {
        // Kriticka FP brana: kratke interjekcne-pusobici REPLIKY se semantikou se prekladat
        // musi - うん/ええ jsou ano, そうか je "az na to", なに je "co". Zadna neni cista
        // vokalizace ze smichove/krikove mnoziny.
        // Pozor: だめだめ/好好好/ええ tu zamerne NEJSOU - periodicka reduplikace je uz od
        // drivnejska chyti existujici repeat pravidlo, i kdyz jde o obsahove repliky
        // (ええ = "ano"!). To je zname PRE-EXISTUJICI napeti repeat pravidla, ktere A1.8
        // neresi - rezim (a) ho de facto posiluje, takze se zdokumentuje jako residual.
        listOf("うん", "そうか", "なに", "はい", "行こう", "不走", "不知道", "为什么", "喂").forEach { text ->
            assertFalse("'$text' je obsahova replika", classify(text, bgUniform = true).isSfx)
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
