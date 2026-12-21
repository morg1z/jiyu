package com.haise.jiyu.util

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Čistá multi-page obsahová verifikace duplicit kapitol nad [RowSignature] profily (JIYU-36).
 *
 * Proč nestačí jediná stránka (cover/intro):
 * - Různé kapitoly téže série často sdílejí stejný titulní banner, scanlační úvod nebo credits.
 * - Naopak totožná kapitola v jiné edici může mít navíc cover/credits (posun indexu ±1..2)
 *   nebo jinak řezané webtoon pásy (jiná výška obrázků).
 *
 * Algoritmus:
 * 1. Z první kapitoly vybere více vnitřních kotevních stránek ([selectAnchorIndices]) – vždy
 *    vynechá první stránku (cover/intro) a u kapitol ≥ 4 stránek i poslední (outro/credits).
 * 2. Stránky porovnává celostránkově přes [RowProfileMatcher.pageSimilarity] a při odlišném
 *    poměru stran (jiné webtoon řezání) spadne na vnitřní strip-matching s kontrolou rozlišitelnosti
 *    proti vzdáleným offsetům (odmítá opakující se/jednolité vzory).
 * 3. Proti posunu indexů (±1..2 stránky navíc) porovnává každou kotvu vůči proporčnímu oknu
 *    v druhé kapitole a kontroluje monotónní pořadí shod (LNDS).
 * 4. Verdikt [ContentVerdict.VERIFIED_DUPLICATE] vyžaduje alespoň 2 monotónně konzistentní
 *    informativní shody a dvoutřetinovou většinu; [ContentVerdict.REFUTED] vyžaduje 0 shod
 *    alespoň ze 2 porovnaných informativních stránek; vše ostatní je [ContentVerdict.INCONCLUSIVE].
 *
 * Čistá JVM matematika – žádný Android runtime, síť ani databáze.
 */
object ChapterDuplicateMatcher {

    /** Výchozí počet vnitřních kotevních stránek vzorkovaných z první kapitoly. */
    const val DEFAULT_SAMPLE_COUNT = 4

    /** Minimální počet stránek kapitoly pro multi-page ověření (vynechává cover na indexu 0). */
    const val MIN_CHAPTER_PAGES = 3

    /** Minimální počet informativních vnitřních stránek pro vydání definitivního verdiktu. */
    const val MIN_INFORMATIVE_COMPARISONS = 2

    /** Tolerance posunu indexu v druhé kapitole kolem proporčně odhadnuté pozice (extra cover/intro/credits). */
    const val INDEX_SHIFT_TOLERANCE = 2

    /** Tvrdý strop počtu unikátních stránek stažených z druhé kapitoly při progresivním hledání posunu. */
    const val MAX_TARGET_PAGES_BUDGET = 14

    /** Minimální skóre vnitřního pásu při porovnání jinak řezaných webtoon stránek. */
    const val STRIP_MATCH_SCORE = 0.85f

    /** Vyšší práh skóre, když je seno příliš krátké na výpočet odstupu od vzdáleného offsetu. */
    const val STRIP_MATCH_SCORE_NO_DISTANT = 0.90f

    /** Minimální náskok nejlepšího offsetu nad nejlepším vzdáleným offsetem (|off - best| >= stripRows / 2). */
    const val STRIP_DISTANT_MARGIN = 0.10f

    /** Minimální výška pásu v řádcích profilu pro strip-matching (půlka kratší stránky, min 24 řádků). */
    const val MIN_STRIP_ROWS = 24

    /** Horní mez výšky vnitřního pásu – dost dlouhý proti falešným shodám (look-elsewhere), rychlý na MAD. */
    const val MAX_STRIP_ROWS = 64

    enum class MatchMode {
        FULL_PAGE,
        STRIP,
    }

    data class PageComparison(
        val anchorIndexA: Int,
        val matchedIndexB: Int?,
        val score: Float,
        val matched: Boolean,
        val informative: Boolean,
        val mode: MatchMode?,
    )

    enum class ContentVerdict {
        /** Obsahová shoda potvrzena na více vnitřních stránkách v konzistentním pořadí. */
        VERIFIED_DUPLICATE,
        /** Obsahová duplicita vyvrácena – porovnané vnitřní stránky si neodpovídají. */
        REFUTED,
        /** Neprůkazné – málo informativních stránek nebo nejednoznačná částečná shoda. */
        INCONCLUSIVE,
    }

    data class Evaluation(
        val verdict: ContentVerdict,
        /** Počet informativních kotevních stránek A, které měly porovnatelnou stránku v B. */
        val comparedPages: Int,
        /** Počet monotónně konzistentních shodných kotevních stránek. */
        val matchedPages: Int,
        /** Průměrné skóre přes porovnané informativní stránky (0..1). */
        val averageScore: Float,
        val details: List<PageComparison>,
    )

    /**
     * Vybere indexy vnitřních kotevních stránek z kapitoly o délce [pageCount].
     *
     * Vždy vynechává index 0 (cover/intro/scanlační banner) a od 4 stránek výše
     * i poslední stránku (credits/outro). Při [pageCount] < [MIN_CHAPTER_PAGES]
     * vrací prázdný seznam – z jediné stránky nebo obálky se duplicita nerozhoduje.
     */
    fun selectAnchorIndices(
        pageCount: Int,
        maxSamples: Int = DEFAULT_SAMPLE_COUNT,
    ): List<Int> {
        if (pageCount < MIN_CHAPTER_PAGES || maxSamples <= 0) return emptyList()
        if (pageCount == 3) return listOf(1, 2).take(maxSamples)

        val firstInterior = 1
        val lastInterior = pageCount - 2
        val interiorCount = lastInterior - firstInterior + 1
        if (interiorCount <= maxSamples) {
            return (firstInterior..lastInterior).toList()
        }

        val lastIndex = (pageCount - 1).toDouble()
        val picked = LinkedHashSet<Int>(maxSamples)
        for (k in 0 until maxSamples) {
            val fraction = (k + 1).toDouble() / (maxSamples + 1).toDouble()
            val idx = (fraction * lastIndex).roundToInt().coerceIn(firstInterior, lastInterior)
            picked += idx
        }
        return picked.sorted()
    }

    /** Proporčně namapuje pozici stránky z kapitoly A do kapitoly B. */
    fun proportionalIndex(indexA: Int, pageCountA: Int, pageCountB: Int): Int {
        if (pageCountA <= 1 || pageCountB <= 1) return 0
        val ratio = indexA.toDouble() / (pageCountA - 1).toDouble()
        return (ratio * (pageCountB - 1).toDouble()).roundToInt().coerceIn(0, pageCountB - 1)
    }

    /**
     * Indexy kandidátských stránek v kapitole B pro kotvu [indexA], seřazené od
     * nejbližší proporční pozice až po `±shiftTolerance`.
     */
    fun targetWindowForAnchor(
        indexA: Int,
        pageCountA: Int,
        pageCountB: Int,
        shiftTolerance: Int = INDEX_SHIFT_TOLERANCE,
    ): List<Int> {
        if (pageCountB <= 0) return emptyList()
        val center = proportionalIndex(indexA, pageCountA, pageCountB)
        val result = ArrayList<Int>(shiftTolerance * 2 + 1)
        result += center
        for (delta in 1..shiftTolerance) {
            val lo = center - delta
            val hi = center + delta
            if (lo >= 0) result += lo
            if (hi < pageCountB) result += hi
        }
        return result.distinct()
    }

    /**
     * Progresivní dávky indexů v kapitole B minimalizující počet stažených obrázků:
     * - dávka 0: přímé proporční cíle (`shift = 0`, max ~4 stránky),
     * - dávka 1: posun `±1` (pokrývá 1 cover/credits stránku navíc),
     * - dávka 2: posun `±2` (pokrývá 2–3 extra intro/outro stránky).
     *
     * Celkový součet unikátních indexů napříč dávkami nepřekročí [maxBudget].
     */
    fun progressiveTargetBatches(
        anchorsA: List<Int>,
        pageCountA: Int,
        pageCountB: Int,
        shiftTolerance: Int = INDEX_SHIFT_TOLERANCE,
        maxBudget: Int = MAX_TARGET_PAGES_BUDGET,
    ): List<List<Int>> {
        if (anchorsA.isEmpty() || pageCountB <= 0 || maxBudget <= 0) return emptyList()
        val seen = LinkedHashSet<Int>()
        val batches = mutableListOf<List<Int>>()
        val centers = anchorsA.map { proportionalIndex(it, pageCountA, pageCountB) }

        fun addBatch(candidates: List<Int>) {
            val batch = mutableListOf<Int>()
            for (idx in candidates) {
                if (idx !in 0 until pageCountB) continue
                if (seen.size >= maxBudget) break
                if (seen.add(idx)) batch += idx
            }
            if (batch.isNotEmpty()) batches += batch
        }

        addBatch(centers)
        for (delta in 1..shiftTolerance) {
            val shifted = mutableListOf<Int>()
            for (c in centers) {
                shifted += (c - delta)
                shifted += (c + delta)
            }
            addBatch(shifted)
        }
        return batches
    }

    /**
     * Porovná dva [RowSignature] profily stránek.
     *
     * @return
     * - `null`, pokud jsou OBĚ stránky neinformativní/holé (žádný důkaz ani pro, ani proti),
     * - `Pair(score, MatchMode.FULL_PAGE)` při celostránkové shodě nad [RowProfileMatcher.MIN_PAGE_SIMILARITY],
     * - `Pair(score, MatchMode.STRIP)` při odlišném poměru stran a potvrzené shodě vnitřního pásu
     *   (jinak řezané webtoon stránky),
     * - `Pair(score, null)` při prokázané neshodě (včetně holá vs obsahová stránka -> `0f to null`).
     */
    fun compareSignatures(a: RowSignature, b: RowSignature): Pair<Float, MatchMode?>? {
        if (a.rows < 8 || b.rows < 8) return null
        val aInfo = a.isInformative(0, a.rows)
        val bInfo = b.isInformative(0, b.rows)
        if (!aInfo && !bInfo) return null
        if (!aInfo || !bInfo) return 0f to null

        val ratio = min(a.rows, b.rows).toFloat() / max(a.rows, b.rows).toFloat()
        if (ratio >= RowProfileMatcher.MIN_PAGE_ROW_RATIO) {
            val score = RowProfileMatcher.pageSimilarity(a, b) ?: return null
            val mode = if (score >= RowProfileMatcher.MIN_PAGE_SIMILARITY) MatchMode.FULL_PAGE else null
            return score to mode
        }

        // Rozdílný poměr stran (typicky různé řezání webtoon pásů): zkusíme vyhledat
        // reprezentativní vnitřní pásy kratší stránky uvnitř delší stránky.
        val shorter = if (a.rows <= b.rows) a else b
        val taller = if (a.rows <= b.rows) b else a
        return compareByInteriorStrips(shorter, taller)
    }

    private fun compareByInteriorStrips(shorter: RowSignature, taller: RowSignature): Pair<Float, MatchMode?> {
        if (shorter.rows < MIN_STRIP_ROWS || taller.rows < shorter.rows) return 0f to null
        // Půlka kratší stránky (24..64 řádků): dost dlouhá proti falešné shodě přes více
        // kandidátských stránek, ale stále se celá vejde do jedné delší stránky i tehdy,
        // když řez v delším vydání prochází prostředkem kratší stránky (horní/dolní půlka).
        val stripRows = (shorter.rows / 2)
            .coerceIn(MIN_STRIP_ROWS, MAX_STRIP_ROWS)
            .coerceAtMost(shorter.rows)
        val maxFrom = shorter.rows - stripRows
        val starts = listOf(
            0,
            maxFrom / 2,
            maxFrom,
        ).distinct()

        var bestRawScore = 0f
        var bestMatchedScore = -1f

        for (from in starts) {
            if (!shorter.isInformative(from, stripRows)) continue
            val needle = sliceSignature(shorter, from, stripRows)
            val result = findStripWithDistantMargin(needle, taller) ?: continue
            if (result.bestScore > bestRawScore) bestRawScore = result.bestScore
            val accepted = if (result.distantMargin != null) {
                result.bestScore >= STRIP_MATCH_SCORE && result.distantMargin >= STRIP_DISTANT_MARGIN
            } else {
                result.bestScore >= STRIP_MATCH_SCORE_NO_DISTANT
            }
            if (accepted && result.bestScore > bestMatchedScore) {
                bestMatchedScore = result.bestScore
            }
        }

        return if (bestMatchedScore >= 0f) {
            bestMatchedScore to MatchMode.STRIP
        } else {
            bestRawScore to null
        }
    }

    private data class StripPeak(
        val bestRow: Int,
        val bestScore: Float,
        /** Rozdíl vůči nejlepšímu vzdálenému offsetu (null, když žádný vzdálený offset neexistuje). */
        val distantMargin: Float?,
    )

    /**
     * Najde nejlepší offset [needle] v [haystack] a spočítá náskok vůči nejlepšímu
     * VZDÁLENÉMU offsetu (`|off - best| >= needle.rows / 2`).
     *
     * Na hladké kresbě mají sousední offsety `best ± 1` přirozeně podobné skóre a naivní
     * `best - secondBest` by bylo malé i u dokonalé shody; srovnání se vzdálenými offsety
     * spolehlivě odliší skutečný unikátní panel od opakujícího se nebo plochého vzoru.
     */
    private fun findStripWithDistantMargin(needle: RowSignature, haystack: RowSignature): StripPeak? {
        val n = needle.rows
        val h = haystack.rows
        if (n == 0 || h < n) return null
        val offsets = h - n + 1
        val scores = FloatArray(offsets)
        var bestRow = -1
        var bestScore = -1f
        for (off in 0 until offsets) {
            var mad = 0f
            for (r in 0 until n) {
                for (c in 0 until 3) {
                    mad += abs(needle.feature(r, c) - haystack.feature(off + r, c))
                }
            }
            mad /= (n * 3)
            val score = max(0f, 1f - mad / 96f)
            scores[off] = score
            if (score > bestScore) {
                bestScore = score
                bestRow = off
            }
        }
        if (bestRow < 0) return null

        val minSeparation = max(4, n / 2)
        var bestDistant = -1f
        for (off in 0 until offsets) {
            if (abs(off - bestRow) >= minSeparation && scores[off] > bestDistant) {
                bestDistant = scores[off]
            }
        }
        val margin = if (bestDistant < 0f) null else bestScore - bestDistant
        return StripPeak(bestRow, bestScore, margin)
    }

    private fun sliceSignature(sig: RowSignature, from: Int, rows: Int): RowSignature {
        val out = FloatArray(rows * 3)
        System.arraycopy(sig.data, from * 3, out, 0, rows * 3)
        return RowSignature(rows, out)
    }

    /**
     * Vyhodnotí multi-page obsahovou shodu mezi kapitolou A ([pageCountA] stránek,
     * kotevní profily v [signaturesA]) a kapitolou B ([pageCountB] stránek, kandidátské
     * profily v [signaturesB]).
     */
    fun evaluate(
        anchorsA: List<Int>,
        pageCountA: Int,
        pageCountB: Int,
        signaturesA: Map<Int, RowSignature>,
        signaturesB: Map<Int, RowSignature>,
        shiftTolerance: Int = INDEX_SHIFT_TOLERANCE,
    ): Evaluation {
        val details = mutableListOf<PageComparison>()

        for (idxA in anchorsA.sorted()) {
            val sigA = signaturesA[idxA] ?: continue
            if (!sigA.isInformative(0, sigA.rows)) {
                details += PageComparison(
                    anchorIndexA = idxA,
                    matchedIndexB = null,
                    score = 0f,
                    matched = false,
                    informative = false,
                    mode = null,
                )
                continue
            }

            val window = targetWindowForAnchor(idxA, pageCountA, pageCountB, shiftTolerance)
            val availableB = window.filter { it in signaturesB }
            if (availableB.isEmpty()) continue

            val center = proportionalIndex(idxA, pageCountA, pageCountB)
            var bestMatchIdx: Int? = null
            var bestMatchScore = -1f
            var bestMatchMode: MatchMode? = null
            var bestRawScore = -1f
            var anyComparable = false

            for (idxB in availableB) {
                val sigB = signaturesB.getValue(idxB)
                val cmp = compareSignatures(sigA, sigB) ?: continue
                anyComparable = true
                val (score, mode) = cmp
                if (score > bestRawScore) bestRawScore = score
                if (mode != null) {
                    val better = score > bestMatchScore + 0.001f ||
                        (abs(score - bestMatchScore) <= 0.001f &&
                            (bestMatchIdx == null || abs(idxB - center) < abs(bestMatchIdx - center)))
                    if (better) {
                        bestMatchIdx = idxB
                        bestMatchScore = score
                        bestMatchMode = mode
                    }
                }
            }

            if (!anyComparable) continue

            if (bestMatchMode != null) {
                details += PageComparison(
                    anchorIndexA = idxA,
                    matchedIndexB = bestMatchIdx,
                    score = bestMatchScore,
                    matched = true,
                    informative = true,
                    mode = bestMatchMode,
                )
            } else {
                details += PageComparison(
                    anchorIndexA = idxA,
                    matchedIndexB = null,
                    score = bestRawScore.coerceAtLeast(0f),
                    matched = false,
                    informative = true,
                    mode = null,
                )
            }
        }

        val informative = details.filter { it.informative }
        val comparedPages = informative.size
        val matchedItems = informative.filter { it.matched && it.matchedIndexB != null }
        val consistentMatches = longestNonDecreasingLength(matchedItems.map { it.matchedIndexB!! })
        val averageScore = if (comparedPages == 0) {
            0f
        } else {
            informative.sumOf { it.score.toDouble() }.toFloat() / comparedPages
        }

        val verdict = when {
            comparedPages < MIN_INFORMATIVE_COMPARISONS -> ContentVerdict.INCONCLUSIVE
            consistentMatches >= MIN_INFORMATIVE_COMPARISONS &&
                consistentMatches * 3 >= comparedPages * 2 -> ContentVerdict.VERIFIED_DUPLICATE
            matchedItems.isEmpty() -> ContentVerdict.REFUTED
            else -> ContentVerdict.INCONCLUSIVE
        }

        return Evaluation(
            verdict = verdict,
            comparedPages = comparedPages,
            matchedPages = consistentMatches,
            averageScore = averageScore,
            details = details,
        )
    }

    /** Délka nejdelší neklesající podposloupnosti (povoluje rovnost, když 2 kratší stránky padnou do 1 dlouhého pásu). */
    internal fun longestNonDecreasingLength(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val dp = IntArray(values.size) { 1 }
        var best = 1
        for (i in 1 until values.size) {
            for (j in 0 until i) {
                if (values[j] <= values[i] && dp[j] + 1 > dp[i]) {
                    dp[i] = dp[j] + 1
                }
            }
            if (dp[i] > best) best = dp[i]
        }
        return best
    }
}
