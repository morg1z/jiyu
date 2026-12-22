package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hangul OCR unit fixtures (C4) - korejska cesta prekladu napric cistymi gates pipeline.
 * S pridanim Naver Webtoon zdroje (prvni KR raw katalog v appce) cteme realny hangul
 * obsah; tyhle testy dokumentuji a zamykaji, jak se korejske texty chovaji v gates,
 * ktere byly kalibrovane primarne na cinstine/japonstine:
 *
 * 1. ML Kit Korean recognizer je wired (OcrEngine) a auto-detekce Korean existuje
 *    (pokryto v AutoLanguageDetectionTest).
 * 2. RapidOCR rescue je ZAMERNE jen pro cinstinu - unified slovnik PP-OCRv6 hangul nema,
 *    takze korejske male radky rescue nedostanou (gate v rapidOcrRescueLines je privatni;
 *    tady se testuji verejne geometricke/textove signaly, ktere by hangul rescue musely
 *    respektovat, pokud by se nekdy zapojilo).
 * 3. Jediny rescue path pro korejsky text je proto VISION eskalace - a ta funguje, protoze
 *    cjkRatio pocita hangul syllables (AC00-D7AF). Testy dokazuji, ze male hangul glyfy
 *    escaluji stejne jako cinske.
 * 4. Korejske interjekce (앗, 헉, ㅋㅋㅋ) jsou sfx - v defaultnim KEEP_ORIGINAL rezimu se
 *    nikdy neposilaji do prekladu (A1.8), zatimco obsahove korejske repliky prochazi.
 */
class KoreanOcrPipelineTest {

    // ── cjkRatio: hangul syllables pocitane jako CJK ────────────────────────

    @Test
    fun `cjkRatio counts hangul syllables as cjk`() {
        assertEquals(1f, VisionOcrEscalation.cjkRatio("이것은한국어"), 0.001f)
    }

    @Test
    fun `cjkRatio mixed hangul latin`() {
        // 4 hangul slabiky + 4 latin znaky z 8 pismen = 0.5
        assertEquals(0.5f, VisionOcrEscalation.cjkRatio("한국어이abcd"), 0.001f)
    }

    @Test
    fun `cjkRatio latin only is zero`() {
        assertEquals(0f, VisionOcrEscalation.cjkRatio("Hello world"), 0.001f)
    }

    // ── Vision eskalace = jediny rescue path pro hangul ─────────────────────

    @Test
    fun `small hangul glyphs escalate to vision ocr - korean rescue path`() {
        // Stejna halucinacni zona jako cinske glyfy - 3 radky v 45px = 15px/radek.
        // Hangul bloky (2-4 tahy na slabiku) jsou pri malych pixelech jeste citlivejsi
        // nez hanzi - ML Kit je slepuje do podobnych slabik.
        assertTrue(
            VisionOcrEscalation.shouldEscalate(
                text = "이것은한국어텍스트",
                blockHeightPx = 45f,
                lineCount = 3,
                isVertical = false,
            ),
        )
    }

    @Test
    fun `large hangul glyphs do not escalate`() {
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "이것은한국어텍스트",
                blockHeightPx = 60f,
                lineCount = 2,
                isVertical = false,
            ),
        )
    }

    @Test
    fun `kana inside korean text escalates - direct hallucination proof`() {
        // Korejstina kanu nikdy neobsahuje - kana fragment v hangul cteni je primo dukaz
        // ML Kit halucinace (stejny princip jako cinska produkce "赋凭借一己之カ成 师。").
        assertTrue(
            VisionOcrEscalation.shouldEscalate(
                text = "이것은カ텍스트입니다",
                blockHeightPx = 100f,
                lineCount = 2,
                isVertical = false,
                kanaExpected = false,
            ),
        )
    }

    @Test
    fun `kana inside korean text does not escalate when kana expected`() {
        // Kontrolni scenar: japanese vetev (kanaExpected=true) trigger vypnuty - dokumentace,
        // ze trigger zavisi na jazykovem kontextu, ne na textu samotnem.
        assertFalse(
            VisionOcrEscalation.shouldEscalate(
                text = "これは日本語です",
                blockHeightPx = 100f,
                lineCount = 2,
                isVertical = false,
                kanaExpected = true,
            ),
        )
    }

    // ── Degenerate output gate: hangul pismena jsou pismena ─────────────────

    @Test
    fun `correct hangul read is not degenerate - letters dense by definition`() {
        assertFalse(isDegenerateOcrOutput("이것은 한국어 텍스트입니다"))
    }

    @Test
    fun `short hangul interjection read is not degenerate`() {
        assertFalse(isDegenerateOcrOutput("앗"))
        assertFalse(isDegenerateOcrOutput("헉"))
    }

    @Test
    fun `punctuation garbage over korean line is degenerate - rescue gate opens`() {
        // Stejna signatura jako produkcni cinsky pripad "(t." - halucinovany vystup
        // nad malou korejskou radkou.
        assertTrue(isDegenerateOcrOutput("|.."))
        assertTrue(isDegenerateOcrOutput("(t."))
    }

    // ── Rescue geometrie pro hangul (jazykovy gate je upstream, viz KDoc) ────

    @Test
    fun `rescue gate geometry accepts small horizontal hangul line`() {
        // shouldAttemptRapidOcrRescue je jazykove neutralni - hangul-heavy vystup s cjkRatio
        // >= 0.5 gate projde. Produkcne se na korejske kapitoly nespusti (Chinese-only
        // jazykovy gate v rapidOcrRescueLines - PP-OCRv6 unified slovnik hangul nema),
        // ale pokud by se nekdy zapojilo hangul-capable rescce, geometrie uz sedi.
        assertTrue(
            shouldAttemptRapidOcrRescue(
                lineWidthPx = 200f,
                lineHeightPx = 20f,
                text = "이것은한국어",
            ),
        )
    }

    @Test
    fun `vertical hangul line never rescued - rec model cannot rotate`() {
        // Korejske webtoony jsou prevazne horizontalni (webtoon format), ale embedded
        // vertikalni sloupce existuji - rotace je mimo scope rec modelu.
        assertFalse(
            shouldAttemptRapidOcrRescue(
                lineWidthPx = 18f,
                lineHeightPx = 20f,
                text = "한국어",
            ),
        )
    }

    // ── Korejske interjekce jako sfx (A1.8 default KEEP_ORIGINAL) ────────────

    private fun isSfx(text: String): Boolean {
        val raw = RawTextBlock(text = text, leftF = .1f, topF = .1f, rightF = .3f, bottomF = .2f, bgUniform = true)
        return BubbleClassifier.classify(raw, 1, emptySet()).isSfx
    }

    @Test
    fun `korean scream lexicon is sfx - never sent to translation in default mode`() {
        assertTrue(isSfx("앗"))
        assertTrue(isSfx("헉"))
        assertTrue(isSfx("꺅"))
        assertTrue(isSfx("으앗"))
    }

    @Test
    fun `korean laughter jamo sequence is sfx`() {
        // ㅋㅋㅋ / ㅎㅎ - korejsky smich v jamo glyfech, strukturalni pravidlo
        // (laughter glyphs 2+ sekvence), ne lexikon.
        assertTrue(isSfx("ㅋㅋㅋ"))
        assertTrue(isSfx("ㅎㅎ"))
    }

    @Test
    fun `korean content replies are NOT sfx - structural fp gate`() {
        // 응 (ano), 그래 (jo/souhlas), 뭐 (co?) - obsahove repliky, ktere musi protekt
        // prekladem. Zadny jejich glyf neni v interjekcnich mnozinach, takze je sfx
        // vetev matchnout nemuze konstrukcne (stejna FP brana jako u cinstiny).
        assertFalse(isSfx("응"))
        assertFalse(isSfx("그래"))
        assertFalse(isSfx("뭐"))
    }

    @Test
    fun `korean dialogue sentence is not sfx`() {
        assertFalse(isSfx("이게 무슨 일이야"))
    }
}
