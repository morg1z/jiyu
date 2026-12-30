package com.haise.jiyu.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class DetectReaderModeUseCaseTest {

    @Test
    fun `empty or invalid dimensions return UNKNOWN`() {
        assertEquals(DetectedReadingMode.UNKNOWN, DetectReaderModeUseCase.detect(emptyList()))
        assertEquals(DetectedReadingMode.UNKNOWN, DetectReaderModeUseCase.detect(listOf(0 to 1000, 800 to 0)))
    }

    @Test
    fun `single ultra-tall strip detects WEBTOON immediately`() {
        assertEquals(DetectedReadingMode.WEBTOON, DetectReaderModeUseCase.detect(listOf(800 to 2600)))
    }

    @Test
    fun `majority tall pages detect WEBTOON`() {
        val dims = listOf(800 to 1800, 800 to 1900, 800 to 1200)
        assertEquals(DetectedReadingMode.WEBTOON, DetectReaderModeUseCase.detect(dims))
    }

    @Test
    fun `standard manga aspect ratios detect MANGA`() {
        val dims = listOf(1000 to 1450, 1000 to 1500, 1200 to 1600, 2000 to 1400)
        assertEquals(DetectedReadingMode.MANGA, DetectReaderModeUseCase.detect(dims))
    }

    @Test
    fun `single regular page or ambiguous ratios return UNKNOWN`() {
        assertEquals(DetectedReadingMode.UNKNOWN, DetectReaderModeUseCase.detect(listOf(1000 to 1400)))
        assertEquals(DetectedReadingMode.UNKNOWN, DetectReaderModeUseCase.detect(listOf(1000 to 2000, 1000 to 2050)))
    }
}
