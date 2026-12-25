package com.haise.jiyu.translate

import kotlin.math.abs

/**
 * Zúží rámeček CELÉ bubliny (viz [BubbleBoxDetector]) na rámeček samotného písma uvnitř.
 *
 * Všechno za OCR (barva pozadí z prstence, hledání obrysu, maska písma v [buildTextPatch])
 * počítá s tím, že `leftF..bottomF` bloku obepíná text - tak to vrací ML Kit. Japonská cesta
 * čte celou bublinu najednou a řádky nemá, takže by do bloku dala rámeček bubliny i s kresbou
 * v rozích. Barva pozadí se pak měřila v kresbě kolem bubliny, obrys se nenašel a místo písmen
 * se zamaskoval a domaloval celý vnitřek.
 *
 * Postup: papír = převládající jas ve středu okna; vnitřek bubliny = jeho největší souvislá
 * plocha ve středu; písmo = to, co je tímhle vnitřkem ze všech stran obklopené (z okraje okna se
 * k tomu bez překročení papíru nedá dojít - obrys bubliny a kresba za ním ano).
 *
 * @return rámeček písma, nebo `null`, když to z pixelů nejde spolehlivě poznat (text přímo na
 *   kresbě, prázdná bublina) - volající si pak nechá původní rámeček.
 */
internal fun textBoxInsideBubble(
    source: PixelSource,
    width: Int,
    height: Int,
    box: DetectedBubbleBox,
): PatchRect? {
    // Okno o kousek větší než rámeček: písmeno na hraně těsného rámečku by jinak vypadalo jako
    // připojené k okolí a vypadlo by.
    val marginX = (box.rightF - box.leftF) * width * WINDOW_MARGIN
    val marginY = (box.bottomF - box.topF) * height * WINDOW_MARGIN
    val left = (box.leftF * width - marginX).toInt().coerceIn(0, width)
    val top = (box.topF * height - marginY).toInt().coerceIn(0, height)
    val w = (box.rightF * width + marginX).toInt().coerceIn(left, width) - left
    val h = (box.bottomF * height + marginY).toInt().coerceIn(top, height) - top
    if (w < MIN_WINDOW_PX || h < MIN_WINDOW_PX || w.toLong() * h > MAX_WINDOW_PIXELS) return null

    val lum = IntArray(w * h) { luminanceOf(source.colorAt(left + it % w, top + it / w)) }
    val centerX = w / 4 until w - w / 4
    val centerY = h / 4 until h - h / 4

    val paperLum = dominantLuminance(lum, w, centerX, centerY) ?: return null
    val paper = BooleanArray(w * h) { abs(lum[it] - paperLum) <= PAPER_TOLERANCE }

    val queue = IntArray(w * h)
    val interior = largestCentralArea(paper, w, h, centerX, centerY, queue) ?: return null

    // Co je dosažitelné z okraje okna bez překročení vnitřku, je obrys a kresba za ním.
    val outside = BooleanArray(w * h)
    var tail = 0
    fun reach(i: Int) {
        if (!interior[i] && !outside[i]) {
            outside[i] = true
            queue[tail++] = i
        }
    }
    for (x in 0 until w) { reach(x); reach((h - 1) * w + x) }
    for (y in 0 until h) { reach(y * w); reach(y * w + w - 1) }
    var head = 0
    while (head < tail) forEachNeighbour(queue[head++], w, h, diagonal = true, ::reach)

    // Pojistka proti textu na kresbě: ve středu skutečné bubliny není nic než písmo.
    var centralInk = 0
    var centralText = 0
    for (y in centerY) for (x in centerX) {
        val i = y * w + x
        if (paper[i]) continue
        centralInk++
        if (!outside[i]) centralText++
    }
    if (centralInk == 0 || centralText < centralInk * MIN_CENTRAL_TEXT_SHARE) return null

    var minX = w
    var minY = h
    var maxX = -1
    var maxY = -1
    val seen = BooleanArray(w * h) { interior[it] || outside[it] }
    for (start in seen.indices) {
        if (seen[start]) continue
        head = 0
        tail = 0
        seen[start] = true
        queue[tail++] = start
        while (head < tail) {
            forEachNeighbour(queue[head++], w, h, diagonal = true) { n ->
                if (!seen[n]) {
                    seen[n] = true
                    queue[tail++] = n
                }
            }
        }
        if (tail < MIN_STROKE_PIXELS) continue
        for (k in 0 until tail) {
            val x = queue[k] % w
            val y = queue[k] / w
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }
    }
    if (maxX - minX < MIN_TEXT_PX && maxY - minY < MIN_TEXT_PX) return null

    return PatchRect(
        leftF = (left + minX) / width.toFloat(),
        topF = (top + minY) / height.toFloat(),
        rightF = (left + maxX + 1) / width.toFloat(),
        bottomF = (top + maxY + 1) / height.toFloat(),
    )
}

/** Medián jasu v nejčastějším kbelíku středu okna; `null`, když žádný dost nepřevládá. */
private fun dominantLuminance(lum: IntArray, w: Int, xs: IntRange, ys: IntRange): Int? {
    val hist = IntArray(256)
    for (y in ys) for (x in xs) hist[lum[y * w + x]]++
    val total = hist.sum()
    val bucket = (0 until 256 step LUM_BUCKET).maxBy { from -> (from until from + LUM_BUCKET).sumOf { hist[it] } }
    val inBucket = (bucket until bucket + LUM_BUCKET).sumOf { hist[it] }
    if (inBucket == 0 || inBucket < total * MIN_PAPER_SHARE) return null
    var acc = 0
    return (bucket until bucket + LUM_BUCKET).first { acc += hist[it]; acc * 2 >= inBucket }
}

/** Souvislá plocha papíru, která zabírá nejvíc ze středu okna. */
private fun largestCentralArea(
    paper: BooleanArray,
    w: Int,
    h: Int,
    xs: IntRange,
    ys: IntRange,
    queue: IntArray,
): BooleanArray? {
    val label = IntArray(w * h)
    var labels = 0
    var best = 0
    var bestCentral = 0
    for (y in ys) for (x in xs) {
        val start = y * w + x
        if (!paper[start] || label[start] != 0) continue
        val id = ++labels
        var head = 0
        var tail = 0
        var central = 0
        label[start] = id
        queue[tail++] = start
        while (head < tail) {
            val i = queue[head++]
            if (i % w in xs && i / w in ys) central++
            forEachNeighbour(i, w, h, diagonal = false) { n ->
                if (paper[n] && label[n] == 0) {
                    label[n] = id
                    queue[tail++] = n
                }
            }
        }
        if (central > bestCentral) {
            bestCentral = central
            best = id
        }
    }
    if (best == 0) return null
    return BooleanArray(w * h) { label[it] == best }
}

private inline fun forEachNeighbour(i: Int, w: Int, h: Int, diagonal: Boolean, action: (Int) -> Unit) {
    val x = i % w
    val y = i / w
    for (dy in -1..1) for (dx in -1..1) {
        if (dx == 0 && dy == 0) continue
        if (!diagonal && dx != 0 && dy != 0) continue
        val nx = x + dx
        val ny = y + dy
        if (nx in 0 until w && ny in 0 until h) action(ny * w + nx)
    }
}

private const val WINDOW_MARGIN = 0.08f
private const val MIN_WINDOW_PX = 16
private const val MAX_WINDOW_PIXELS = 4_000_000L
private const val LUM_BUCKET = 32
private const val PAPER_TOLERANCE = 40
private const val MIN_PAPER_SHARE = 0.4f
private const val MIN_CENTRAL_TEXT_SHARE = 0.9f

/** Menší ostrůvky jsou zrno papíru nebo artefakt JPEG, ne tah. */
private const val MIN_STROKE_PIXELS = 6
private const val MIN_TEXT_PX = 8
