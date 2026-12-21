package com.haise.jiyu.translate

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Testy výběru rozpoznávače pod zdrojovým jazykem "Auto".
 *
 * Proč zrovna tohle: "Auto" je v rozbalovátku zdrojového jazyka ve čtečce nabízené jako
 * první možnost, ale `recognizerFor` pro něj neměl větev a spadl do `else`, tedy na
 * LATINKOVÝ model. Kdo si vybral "Auto" a otevřel japonskou mangu, dostal z OCR nesmysl
 * nebo nic - autodetekce žádná nebyla, jen se tak appka tvářila.
 *
 * Rozpoznávání se sem předává jako lambda, takže se rozhodování dá otestovat úplně bez
 * ML Kitu i bez Bitmapy.
 */
class AutoLanguageDetectionTest {

    private fun blocks(text: String) = listOf(
        RawTextBlock(text = text, leftF = 0.1f, topF = 0.1f, rightF = 0.4f, bottomF = 0.2f),
    )

    /** Delší než AUTO_CONFIDENT_CHARS (20 nebílých znaků). */
    private val plentyOfText = "Tohle je opravdu dost dlouhy kus textu na strance"

    @Test
    fun `latin is used when the page really is latin`() = runTest {
        val (language, found) = resolveAutoLanguage { candidate ->
            if (candidate == "English") blocks(plentyOfText) else emptyList()
        }

        assertEquals("English", language)
        assertEquals(1, found.size)
    }

    @Test
    fun `a page the latin model cannot read falls through to japanese`() = runTest {
        // JÁDRO NÁLEZU: přesně tenhle případ dřív skončil u latinky a uživatel neviděl nic.
        val (language, found) = resolveAutoLanguage { candidate ->
            when (candidate) {
                "Japanese" -> blocks("これは日本語のテキストです、かなり長い行です")
                else -> emptyList()
            }
        }

        assertEquals("Japanese", language)
        assertTrue(found.isNotEmpty())
    }

    @Test
    fun `korean and chinese are reachable too, not just the first two`() = runTest {
        val korean = resolveAutoLanguage { c ->
            if (c == "Korean") blocks("이것은 한국어 텍스트입니다 상당히 긴 줄입니다") else emptyList()
        }
        val chinese = resolveAutoLanguage { c ->
            if (c == "Chinese") blocks("这是一段相当长的中文文本内容用于测试识别") else emptyList()
        }

        assertEquals("Korean", korean.first)
        assertEquals("Chinese", chinese.first)
    }

    @Test
    fun `a confident first hit stops the remaining passes`() = runTest {
        // Výkon: běžná (latinková) stránka nesmí platit čtyři průchody ML Kitem.
        val tried = mutableListOf<String>()
        resolveAutoLanguage { candidate ->
            tried += candidate
            if (candidate == "English") blocks(plentyOfText) else emptyList()
        }

        assertEquals("po jistém nálezu se další modely nemají spouštět", listOf("English"), tried)
    }

    @Test
    fun `a few garbage characters are not enough to stop the search`() = runTest {
        // Latinkový model puštěný na japonskou stránku typicky vrátí pár znaků nesmyslu.
        // Kdyby to stačilo, zůstalo by to na latince a zbytek stránky by se ztratil.
        val (language, _) = resolveAutoLanguage { candidate ->
            when (candidate) {
                "English" -> blocks("l'i.")
                "Japanese" -> blocks("これは日本語のテキストです、かなり長い行です")
                else -> emptyList()
            }
        }

        assertEquals("Japanese", language)
    }

    @Test
    fun `when nothing reads anything the result is empty instead of crashing`() = runTest {
        val (language, found) = resolveAutoLanguage { emptyList() }

        assertTrue(found.isEmpty())
        assertTrue("musí vrátit nějaký smysluplný jazyk", language in AUTO_CANDIDATE_LANGUAGES)
    }

    @Test
    fun `the model that found the most text wins when none is confident`() = runTest {
        // Skóre se počítá ve vlastním písmu modelu (viz scriptCharCount) - tady
        // proto reálné znaky, ne ASCII placeholdery.
        val (language, _) = resolveAutoLanguage { candidate ->
            when (candidate) {
                "English" -> blocks("ab")
                "Japanese" -> blocks("かな")
                "Korean" -> blocks("한국어한")
                else -> emptyList()
            }
        }

        assertEquals("Korean", language)
    }

    @Test
    fun `chinese hallucination on latin page does not steal the win`() = runTest {
        // Vagabond ch.6: čínský model na anglické stránce načte reálnou latinku
        // PLUS Han šum ze šrafury ("::新::.:這鲜重") - se skórem přes všechny znaky
        // by vyhrál a šum se propašoval do překladu. Písmo-specifické skóre:
        // English ~11 latinek, Chinese ~4 Han -> zůstane English.
        val (language, _) = resolveAutoLanguage { candidate ->
            when (candidate) {
                "English" -> blocks("IM A VAGABOND.")
                "Chinese" -> blocks("::新::.:這鲜重\nIM A VAGABOND.")
                else -> emptyList()
            }
        }

        assertEquals("English", language)
    }

    @Test
    fun `kanji-heavy japanese is not stolen by chinese`() = runTest {
        // Seinen manga má hodně kanji - čínský model přečte všechna Han znaménka,
        // zatímco japonský přidá ještě kanu. Japonština musí vyhrát i bez
        // početní výhody v samotných Han znacích.
        val (language, _) = resolveAutoLanguage { candidate ->
            when (candidate) {
                "Japanese" -> blocks("私は剣士だこれは勝負です") // kana + kanji
                "Chinese" -> blocks("私剣士勝負") // jen Han znaky, jak je čte cinsky
                else -> emptyList()
            }
        }

        assertEquals("Japanese", language)
    }

    @Test
    fun `pure han page without kana goes to chinese`() = runTest {
        // Čistý Han text bez kany je čínština - japonské skóre je nula i když
        // japonský model ty znaky přečetl, jinak by vyhrál pořadím v seznamu.
        val (language, _) = resolveAutoLanguage { candidate ->
            when (candidate) {
                "Japanese" -> blocks("这是一个测试")
                "Chinese" -> blocks("这是一个测试")
                else -> emptyList()
            }
        }

        assertEquals("Chinese", language)
    }

    @Test
    fun `sparse hallucinated kana does not unlock han for japanese`() = runTest {
        // ZMĚŘENO na zařízení (CjkRecognizerProbeTest, Twmanga yaoshenji str. 4):
        // japonský model čte čínskou stránku jako 157 Han + JEDINOU halucinovanou
        // katakanu - a ta jediná pod starým pravidlem "kana > 0 odemyká Han" odemkla
        // všech 157, takže japonština skórovala skoro jako čínština a díky pořadí
        // v seznamu vyhrála. Reálná japonština má kanu jako gramatické spojky -
        // typicky 20-60% z (han+kana); halucinace je řádově pod tím.
        val (language, _) = resolveAutoLanguage { candidate ->
            when (candidate) {
                // japonský model: 28 han + 1 halucinovaná kana
                "Japanese" -> blocks("新者卵是神室世家今白銀妖神子世家光輝之城的三大前峰世家阿カ")
                // čínský model: čte správně, o něco víc han
                "Chinese" -> blocks("学院。是初亚。听说这新老师是神圣世家的还是个白银妖灵师呢神圣世家光辉之城的三大巅峰")
                else -> emptyList()
            }
        }

        assertEquals("Chinese", language)
    }

    @Test
    fun `chinese is evaluated even though japanese runs first`() = runTest {
        // ZMĚŘENO: čínská stránka dává japonskému modelu skóre hluboko pod prahem
        // (brána kany), takže se čínština vždy dojde - předtím japonský early-break
        // (158 >= 20) znemožnil čínský model vůbec spustit.
        val tried = mutableListOf<String>()
        resolveAutoLanguage { candidate ->
            tried += candidate
            when (candidate) {
                "Japanese" -> blocks("新者卵是神室世家カ")
                "Chinese" -> blocks("学院。是初亚。听说这新老师是神圣世家的还是个白银妖灵师呢")
                else -> emptyList()
            }
        }

        assertTrue("čínský model se musí spustit", "Chinese" in tried)
    }

    @Test
    fun `real japanese with rich kana still wins fast`() = runTest {
        // Regresní stráž: skutečná japonská stránka má kanu jako gramatiku - brána
        // ji pustí celou a early-break šetří čínský i korejský průchod jako dřív.
        val tried = mutableListOf<String>()
        val (language, _) = resolveAutoLanguage { candidate ->
            tried += candidate
            when (candidate) {
                "Japanese" -> blocks("私は学校に行きます。これはとても長い文章です")
                else -> emptyList()
            }
        }

        assertEquals("Japanese", language)
        assertEquals("jistá japonština nesmí platit další průchody", listOf("English", "Japanese"), tried)
    }

    @Test
    fun `korean manhwa still resolves to korean`() = runTest {
        val (language, _) = resolveAutoLanguage { candidate ->
            when (candidate) {
                "Japanese" -> blocks("戦士勇者")
                "Chinese" -> blocks("戦士勇者")
                "Korean" -> blocks("이것은 한국어 텍스트입니다 정말 깁니다")
                else -> emptyList()
            }
        }

        assertEquals("Korean", language)
    }
}
