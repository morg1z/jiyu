package com.haise.jiyu.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM testy render-validace (JIYU-96) na syntetickych pixelech - zadny Bitmap neni treba,
 * [RenderValidation] je zamerne cista matematika nad IntArray (viz doc tridy).
 *
 * Kalibrace prahu: cisty uniformni/gradientni interier musi drzet nizko (desitky az jednotky
 * promile), zbytkove tahy vysoko (procenta a vice) - s rezervou, at realny JPEG sum
 * nepremeti cistou zaplatu pres 0.35 logovaci prah.
 */
class RenderValidationTest {

    private fun gray(v: Int): Int = (0xFF shl 24) or (v shl 16) or (v shl 8) or v

    /** Uniformni pozadi, optionalne s "tahy" - viz drawStrokes. */
    private fun makePatch(w: Int, h: Int, bg: (x: Int, y: Int) -> Int): IntArray =
        IntArray(w * h) { i -> bg(i % w, i / w) }

    /**
     * Nakresli "tahy pisma" v realisticke hustote textu - mereno na produkcnich cropech
     * (probe testy): husta sazba ma high-frequency podil ~0.15-0.25 interieru. Ridge
     * vzor 4px tah / 2px mezera, tri rady pres sirsi pas - zridka (puvodni 3px tahy
     * kazdych 12px) text nesimuluje verne a ratio padlo pod realistickou uroven.
     */
    private fun addStrokes(px: IntArray, w: Int, h: Int, strokeValue: Int = 20) {
        for (row in listOf((h * 0.28).toInt(), (h * 0.47).toInt(), (h * 0.66).toInt())) {
            for (x in w / 5 until 4 * w / 5) {
                if (x % 6 < 4) {
                    for (dy in 0..3) {
                        val y = row + dy
                        if (y in 0 until h) px[y * w + x] = gray(strokeValue)
                    }
                }
            }
        }
    }

    @Test
    fun `clean uniform patch has near-zero deviation`() {
        val px = makePatch(120, 90) { _, _ -> gray(245) }
        val ratio = RenderValidation.interiorDeviationRatio(px, 120, 90)
        assertTrue("uniform must read near-zero, got $ratio", ratio < 0.005)
    }

    @Test
    fun `clean gradient patch (parchment simulation) stays low`() {
        // kremovy gradient - horizontalni prechod 60 luma jednotek pres celou vysku:
        // simulace pergamenu, ktery by globalni dominantni-barva test falsoval.
        val px = makePatch(120, 90) { _, y -> gray(238 - (y * 60 / 90)) }
        val ratio = RenderValidation.interiorDeviationRatio(px, 120, 90)
        assertTrue("gradient background must not false-positive, got $ratio", ratio < 0.03)
    }

    @Test
    fun `residual strokes on uniform read high`() {
        val px = makePatch(120, 90) { _, _ -> gray(245) }
        addStrokes(px, 120, 90)
        val ratio = RenderValidation.interiorDeviationRatio(px, 120, 90)
        assertTrue("residual strokes must read clearly high, got $ratio", ratio > 0.05)
    }

    @Test
    fun `residual strokes on gradient still read high`() {
        val px = makePatch(120, 90) { _, y -> gray(238 - (y * 60 / 90)) }
        addStrokes(px, 120, 90)
        val ratio = RenderValidation.interiorDeviationRatio(px, 120, 90)
        assertTrue("strokes must win over gradient, got $ratio", ratio > 0.05)
    }

    @Test
    fun `residualRatio compares before and after`() {
        // before: husty text ~0.15, after cisty 0.005 -> ratio ~0.03 (cisto)
        assertEquals(0.033, RenderValidation.residualRatio(0.15, 0.005), 0.005)
        // before 0.15, after 0.10 -> ratio 0.67 (zbytek!)
        assertEquals(0.667, RenderValidation.residualRatio(0.15, 0.10), 0.005)
        // before bez inkoustu -> 0 bez deleni nulou
        assertEquals(0.0, RenderValidation.residualRatio(0.001, 0.05), 0.001)
    }

    @Test
    fun `end to end clean repair drops ratio to floor`() {
        // Simulace celeho pribehu: before = pozadi+tahy (husty text), after = cista zaplata.
        val before = makePatch(120, 90) { _, _ -> gray(245) }
        addStrokes(before, 120, 90)
        val after = makePatch(120, 90) { _, _ -> gray(245) }
        val rb = RenderValidation.interiorDeviationRatio(before, 120, 90)
        val ra = RenderValidation.interiorDeviationRatio(after, 120, 90)
        val rr = RenderValidation.residualRatio(rb, ra)
        assertTrue("clean repair must end near zero, got $rr (before=$rb after=$ra)", rr < 0.1)
    }

    @Test
    fun `end to end failed repair keeps ratio high`() {
        val before = makePatch(120, 90) { _, _ -> gray(245) }
        addStrokes(before, 120, 90)
        // "zaplata", ktera zakryla jen pulku tahu - zbytek prosvita
        val after = makePatch(120, 90) { _, _ -> gray(245) }
        addStrokes(after, 120, 90)
        // zakryjeme dve ze tri radu car - jedna zustane
        for (row in listOf((90 * 0.28).toInt(), (90 * 0.47).toInt())) {
            for (x in 0 until 120) for (dy in 0..2) {
                val y = row + dy
                if (y in 0 until 90) after[y * 120 + x] = gray(245)
            }
        }
        val rb = RenderValidation.interiorDeviationRatio(before, 120, 90)
        val ra = RenderValidation.interiorDeviationRatio(after, 120, 90)
        val rr = RenderValidation.residualRatio(rb, ra)
        assertTrue("failed repair must stay above the 0.35 log threshold, got $rr", rr >= 0.2)
    }

    @Test
    fun `overlapping pairs detects real overlap ignores touches`() {
        // dva boxy bez pruniku
        val noOverlap = listOf(
            floatArrayOf(0.1f, 0.1f, 0.3f, 0.2f),
            floatArrayOf(0.35f, 0.1f, 0.55f, 0.2f),
        )
        assertEquals(0, RenderValidation.overlappingPairs(noOverlap).first)

        // jeden box 30% zasunuty do druheho = pres 8% prah
        val overlap = listOf(
            floatArrayOf(0.1f, 0.1f, 0.3f, 0.2f),
            floatArrayOf(0.2f, 0.1f, 0.4f, 0.2f),
        )
        val (count, worst) = RenderValidation.overlappingPairs(overlap)
        assertEquals(1, count)
        assertEquals(0 to 1, worst)
    }

    @Test
    fun `empty and tiny inputs are safe`() {
        assertEquals(0.0, RenderValidation.interiorDeviationRatio(IntArray(0), 0, 0), 0.0)
        assertEquals(0.0, RenderValidation.interiorDeviationRatio(IntArray(16), 4, 4), 0.0)
        assertEquals(0, RenderValidation.overlappingPairs(emptyList()).first)
    }
}
