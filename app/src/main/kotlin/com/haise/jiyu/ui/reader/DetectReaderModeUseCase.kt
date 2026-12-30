package com.haise.jiyu.ui.reader

enum class DetectedReadingMode {
    WEBTOON,
    MANGA,
    UNKNOWN,
}

/**
 * Pure heuristic classifying a chapter's image aspect ratios (`height / width`)
 * for `ReadingMode.AUTO`.
 */
object DetectReaderModeUseCase {
    private const val TALL_STRIP_RATIO = 3.0f
    private const val WEBTOON_PAGE_RATIO = 2.2f
    private const val MANGA_MAX_MEDIAN_RATIO = 1.85f

    fun detect(pageDimensions: List<Pair<Int, Int>>): DetectedReadingMode {
        val ratios = pageDimensions
            .filter { (w, h) -> w > 0 && h > 0 }
            .map { (w, h) -> h.toFloat() / w.toFloat() }
        if (ratios.isEmpty()) return DetectedReadingMode.UNKNOWN

        if (ratios.any { it >= TALL_STRIP_RATIO }) return DetectedReadingMode.WEBTOON
        if (ratios.size < 2) return DetectedReadingMode.UNKNOWN

        val tallCount = ratios.count { it >= WEBTOON_PAGE_RATIO }
        if (tallCount * 2 >= ratios.size) return DetectedReadingMode.WEBTOON

        val sorted = ratios.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2f
        return if (median < MANGA_MAX_MEDIAN_RATIO) DetectedReadingMode.MANGA else DetectedReadingMode.UNKNOWN
    }
}
