package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A2.4 - slovnikova konzistence latin OCR (REPAIR_PLAN 2.4). Kontrolovany mini-slovnik
 * pro logiku + realny asset slovnik pro evidenci validacnich pripadu.
 */
class LatinOcrNoiseTest {

    private val miniWords = setOf(
        "anything", "about", "you", "said", "the", "power", "of", "a", "cool",
        "hell", "what", "did", "say", "gets", "me", "yen", "month",
    )

    private fun isKnown(w: String) = miniWords.contains(w)

    @Test
    fun `clean latin text has zero misses`() {
        val score = LatinOcrNoise.score("WHAT DID YOU SAY?", ::isKnown)
        assertEquals(4, score.tokens)
        assertEquals(0, score.missed)
        assertEquals(0f, score.missRatio)
    }

    @Test
    fun `scrambled tokens are counted as misses`() {
        // Validacni evidence C6 - V/W zamena produkuje neslovni retezce.
        val score = LatinOcrNoise.score("THE LOWEC POWER OF ONENMELMING", ::isKnown)
        assertEquals(4, score.tokens)
        assertEquals(2, score.missed)
        assertTrue(score.missedSample.contains("lowec"))
        assertTrue(score.missedSample.contains("onenmelming"))
    }

    @Test
    fun `real-word substitution noise is NOT caught - documented limit`() {
        // Validacni evidence H3: ABOUT->ABUT je zamena produkujici skutecne slovo.
        // Slovnik konzistenci nechyti - metrika meri jen neexistujici slova.
        // (v mini slovniku "abut" neni - simulujeme pridanim do slovniku)
        val withAbut = { w: String -> miniWords.contains(w) || w == "abut" }
        val score = LatinOcrNoise.score("ANYTHING ABUT YOU SAID", withAbut)
        assertEquals(0, score.missed)
    }

    @Test
    fun `elongated legitimate lettering passes after collapse`() {
        // COOOL -> collapseElongations -> cool (ve slovniku). Bez kolapsu false miss.
        val score = LatinOcrNoise.score("THAT IS COOOL HELL", { w -> miniWords.contains(w) || w == "that" || w == "is" })
        assertEquals(0, score.missed)
    }

    @Test
    fun `digit inside letters is always suspicious`() {
        // AINT0HH2 styl - cislice uprostred pismen legitimni slovo nemiva.
        val score = LatinOcrNoise.score("THE AINT0HH POWER", ::isKnown)
        assertEquals(1, score.missed)
    }

    @Test
    fun `tokens shorter than 3 letters are skipped`() {
        val score = LatinOcrNoise.score("A IS OF ME", ::isKnown)
        // "A" (1) a "IS"/"OF"/"ME" (2) se nehodnoti - jen delsi tokeny.
        assertEquals(0, score.tokens)
    }

    @Test
    fun `cjk tokens are not evaluated against latin dictionary`() {
        // Jmena/kanji by metriku zahltily false misses - cjk tokeny se preskakuji.
        val score = LatinOcrNoise.score("聂离 POWER 烈焰", ::isKnown)
        assertEquals(1, score.tokens)
        assertEquals(0, score.missed)
    }

    @Test
    fun `collapseElongations shrinks runs of 3+ to pairs`() {
        assertEquals("cool", LatinOcrNoise.collapseElongations("cooool"))
        assertEquals("aah", LatinOcrNoise.collapseElongations("aaaah"))
        // Dvojice zustavaji - skutecna slova je potrebuji.
        assertEquals("hell", LatinOcrNoise.collapseElongations("hell"))
    }

    @Test
    fun `real wordlist evidence - validation noise cases score high`() {
        // Realny asset slovnik: legitimni comics lettering projde, OCR sum ne.
        val candidates = listOf(
            java.io.File("src/main/assets/en_wordlist_full.txt"),
            java.io.File("app/src/main/assets/en_wordlist_full.txt"),
            java.io.File("../app/src/main/assets/en_wordlist_full.txt"),
        )
        val stream = candidates.firstOrNull { it.exists() } ?: error("en_wordlist_full.txt nenalezen")
        val words = stream.readLines().mapTo(HashSet()) { it.trim() }
        val known = { w: String -> words.contains(w) }

        val clean = LatinOcrNoise.score("I'LL DO ANYTHING FOR YOU", known)
        assertEquals(0f, clean.missRatio)

        // LOWEC/ONENMELMING/AINTOHH2 jsou produkcni OCR sum - musi byt miss.
        val noisy = LatinOcrNoise.score("LOWEC ONENMELMING AINTOHH", known)
        assertTrue(noisy.missRatio >= 0.9f)
    }
}
