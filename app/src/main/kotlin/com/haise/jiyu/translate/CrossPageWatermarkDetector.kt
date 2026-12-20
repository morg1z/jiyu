package com.haise.jiyu.translate

/**
 * Cross-page detekce rohových watermarků zdrojového webu (audit yaoshenji ch.2,
 * twmanga/baozimh 2026-12-21).
 *
 * Watermark typu `最新免费漫画 www.baozimh.com` je vypálený přímo do pixelů stránky
 * v rohu - OCR ho čte pokaždé jinak zkomolený (`長画台`, `|浸画`, `漫画`,
 * `學最新免费漫画令 「ww.ba0ZImh.co`) a jeho osud byla loterie náhodných skipů:
 * na str. 4 se přeložil jako "DLOUHÝ KRESLÍCÍ STŮL" a vysázel na stránku, na str. 10
 * jako "KOMIKSY". Existující pojistky ho nechytají:
 *  - [BubbleClassifier.looksLikeWatermark] - glyfy jsou VELKÉ (ne rohový mikrotext)
 *    a čitelná doména přežije jen občas,
 *  - [BubbleClassifier.detectTiledWatermarkIndices] - watermark je JEDEN za stránku,
 *    dlaždicové shlukování uvnitř stránky nemá s čím pracovat.
 *
 * Poznávací znamení je až napříč KAPITOLOU: výskyty přilepené na okraj stránky v dolním
 * pásmu s textovou podobností i přes OCR zkomoleniny. Obsah takhle nevypadá -
 * dialog/narrace se po stránkách přesouvá a neopakuje se přilepený na kraji.
 *
 * Bezpečnostní úvaha: označení bloku jako šum znamená, že se nikdy nepřeloží - proto
 * se shlukují jen bloky současně (a) přilepené na vodorovný okraj stránky, (b) v dolním
 * pásmu a (c) textově podobné výskytu na aspoň 2 dalších stránkách. Opakovaný krátký
 * dialog u kraje (是啊 na třech stránkách) pozici splnit může, ale pozice se u obsahu
 * po stránkách mění a identický text přilepený na okraj se opakuje právě u watermarků.
 * Obrys bubliny záměrně NENÍ diskriminátor - watermark na bílém okraji tvar dostane
 * (produkce: 4 ze 5 výskytů), cross-page podobnost je nosný signál.
 *
 * @return pageIndex → indexy bloků, které se mají označit jako [SfxKind.DECORATIVE_NOISE]
 */
internal fun detectCrossPageCornerWatermarks(
    bubblesByPage: Map<Int, List<ClassifiedBubble>>,
): Map<Int, Set<Int>> {
    data class Candidate(
        val page: Int,
        val index: Int,
        val normalized: String,
    )

    val candidates = mutableListOf<Candidate>()
    for ((page, bubbles) in bubblesByPage) {
        bubbles.forEachIndexed { index, bubble ->
            val raw = bubble.raw
            // POZOR žádný shape filtr: watermark sedí často na bílém okraji stránky, kde
            // flood-fill uniformní pozadí NAJDE - v produkci yaoshenji ch.2 měly 4 z 5
            // výskytů tvar detekovaný. Absence tvaru tedy nic nerozlišuje; bezpečnost nese
            // cross-page textová podobnost, ne geometrie jednoho bloku.
            val centerY = (raw.topF + raw.bottomF) / 2f
            if (centerY < WATERMARK_BOTTOM_BAND_F) return@forEachIndexed
            val hugsEdge = raw.leftF <= WATERMARK_EDGE_HUG_F || raw.rightF >= 1f - WATERMARK_EDGE_HUG_F
            if (!hugsEdge) return@forEachIndexed
            val normalized = normalizeForCrossPageMatch(raw.text)
            if (normalized.length !in 2..WATERMARK_MAX_NORMALIZED_LEN) return@forEachIndexed
            candidates += Candidate(page, index, normalized)
        }
    }
    if (candidates.size < WATERMARK_MIN_CLUSTER_PAGES) return emptyMap()

    // Union-find nad kandidáty - hrana mezi dvěma výskyty na RŮZNÝCH stránkách, jejichž
    // normalizované texty sdílí aspoň polovinu znaků kratšího z nich (OCR zkomoleniny
    // jsou substituce/vypuštění - sdílená polovina znamená dvě čtení téhož nápisu,
    // zatímco nesouvisející krátké texty se v jednom znaku trefí jen výjimečně).
    val parent = IntArray(candidates.size) { it }
    fun find(x: Int): Int {
        var r = x
        while (parent[r] != r) r = parent[r]
        var c = x
        while (parent[c] != r) { val next = parent[c]; parent[c] = r; c = next }
        return r
    }
    fun union(a: Int, b: Int) {
        val ra = find(a); val rb = find(b)
        if (ra != rb) parent[ra] = rb
    }

    for (i in candidates.indices) {
        for (j in i + 1 until candidates.size) {
            val a = candidates[i]
            val b = candidates[j]
            if (a.page == b.page) continue
            if (crossPageTextOverlap(a.normalized, b.normalized) >= WATERMARK_MIN_CHAR_OVERLAP) {
                union(i, j)
            }
        }
    }

    val result = mutableMapOf<Int, MutableSet<Int>>()
    for (members in candidates.indices.groupBy { find(it) }.values) {
        val distinctPages = members.map { candidates[it].page }.toSet()
        if (distinctPages.size < WATERMARK_MIN_CLUSTER_PAGES) continue
        for (m in members) {
            val c = candidates[m]
            result.getOrPut(c.page) { mutableSetOf() } += c.index
        }
    }
    return result
}

/** Podíl sdílených znaků vůči délce kratšího textu (množinově, bez ohledu na pořadí). */
private fun crossPageTextOverlap(a: String, b: String): Float {
    val setA = a.toSet()
    val setB = b.toSet()
    val shared = setA.intersect(setB).size
    return shared.toFloat() / minOf(setA.size, setB.size).coerceAtLeast(1)
}

/**
 * Normalizace pro cross-page porovnání - jen písmena/číslice, velká písmena, běžné OCR
 * záměny číslice→písmeno srovnané na společný tvar (stejný princip jako
 * [BubbleClassifier] normalizeForWatermarkMatch, ale zachovává CJK znaky - rohové
 * watermarky agregátorů jsou často čistě CJK, viz 漫画台).
 */
private fun normalizeForCrossPageMatch(text: String): String {
    val ocrConfusions = mapOf('0' to 'O', '1' to 'I', '4' to 'A', '5' to 'S', '8' to 'B', '3' to 'E')
    return text.uppercase()
        .filter { it.isLetterOrDigit() }
        .map { ocrConfusions[it] ?: it }
        .joinToString("")
}

/** Spodní pásmo stránky, kde rohové watermarky agregátorů žijí (střed bloku). */
private const val WATERMARK_BOTTOM_BAND_F = 0.84f

/** Jak blízko vodorovnému okraji musí blok sahat, aby byl kandidát ("přilepený na roh"). */
private const val WATERMARK_EDGE_HUG_F = 0.05f

/** Strop délky normalizovaného textu kandidáta - delší bloky jsou obsah, ne nálepka. */
private const val WATERMARK_MAX_NORMALIZED_LEN = 30

/** Minimální počet různých stran, na kterých se shluk musí objevit. */
private const val WATERMARK_MIN_CLUSTER_PAGES = 3

/** Práh textové podobnosti dvou výskytů - viz union-find v [detectCrossPageCornerWatermarks]. */
private const val WATERMARK_MIN_CHAR_OVERLAP = 0.5f
