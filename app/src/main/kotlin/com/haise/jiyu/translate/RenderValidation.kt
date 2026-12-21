package com.haise.jiyu.translate

import kotlin.math.abs

/**
 * Vizuální validace výstupu pipeline (JIYU-96) - automatická kontrola, jestli zaplata
 * skutečně odstranila původní inkoust, nebo jestli záplatou/za záplatou prosvítá
 * zbytek originálního textu. Čistě měřicí vrstva (observabilita, stejný vzor jako
 * VerbatimCopy/DroppedSentence logy): žádná automatická oprava, výsledky se zapisují
 * do meta.json vizuálního capture a sumarizují do logcatu pod tagem RenderValidation.
 *
 * ## Proč high-frequency analýza a ne odchylka od dominantní barvy
 * Pergamenové bubliny (yaoshenji str.8 b3) mají krémový GRADIENT - odchylka od jediné
 * dominantní barvy by tam hlásila "zbytkový inkoust" všude, i po dokonalé záplatě.
 * Zbytkové tahy písma jsou ale vysokofrekvenční signál (ostrá hrana na pár pixelech),
 * zatímco pozadí - i gradientní nebo jemně zrnité - je nízkofrekvenční. Odchylka pixelu
 * od silně rozmazané verze téže záplaty (lokální odhad pozadí) proto separuje inkoust
 * od pozadí bez ohledu na jeho globální rozložení.
 *
 * Omezení (v1, zdokumentované): na saturující textuře (crosshatch stripy) tento signál
 * není interpretovatelný - textura sama generuje vysoké frekvence. Proto se počítá jen
 * u bgUniform bublin, u texturovaných se zapisuje null a analýza se přeskočí (ty řeší
 * scale-aware diskriminator v masce, viz AGENTS.md - jiný mechanismus).
 */
internal object RenderValidation {

    /**
     * Podíl interiérových pixelů záplaty, které se výrazně liší od svého lokálního
     * (rozmažem odhadnutého) pozadí = kandidáti zbytkového inkoustu / prosvítajícího
     * originálu. Čistá uniformní záplata má hodnotu řádově 0,001-0,01; záplata se
     * zbytkovým textem řádově 0,05-0,4 (kalibrováno na syntetice, viz unit testy).
     *
     * @param px ARGB pixely záplaty, row-major
     * @param erosionFrac zmenšení interiéru z každé strany - obrys bubliny (černý rámeček)
     *   zůstává po inpaintingu ZÁMĚRNĚ a nesmí se počítat jako zbytek
     * @param blurRadius poloměr box-bluru pro odhad lokálního pozadí (v pixelech; měl by
     *   být větší než tloušťka tahu písma ~2-4px, menší než glyf)
     * @param lumaThreshold práh odchylky luma (0-255), nad kterým se pixel počítá
     */
    fun interiorDeviationRatio(
        px: IntArray,
        w: Int,
        h: Int,
        erosionFrac: Float = 0.10f,
        blurRadius: Int = 5,
        lumaThreshold: Int = 42,
    ): Double {
        if (w < 8 || h < 8 || px.size < w * h) return 0.0
        val ex = (w * erosionFrac).toInt().coerceAtLeast(1)
        val ey = (h * erosionFrac).toInt().coerceAtLeast(1)
        val x0 = ex; val x1 = w - ex
        val y0 = ey; val y1 = h - ey
        if (x1 <= x0 || y1 <= y0) return 0.0

        // Luma plane.
        val luma = IntArray(w * h) { i ->
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            (r * 299 + g * 587 + b * 114) / 1000
        }
        // Box blur pres integralni obraz (long, at se velke zaplaty nepretecou).
        val iw = w + 1
        val integral = LongArray(iw * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0L
            val rowBase = y * w
            val intBase = (y + 1) * iw
            val intPrev = y * iw
            for (x in 0 until w) {
                rowSum += luma[rowBase + x]
                integral[intBase + x + 1] = integral[intPrev + x + 1] + rowSum
            }
        }
        fun boxSum(xa: Int, ya: Int, xb: Int, yb: Int): Long {
            // [xa,xb) x [ya,yb), clampovane - integral je 1-indexovany.
            val ax = xa.coerceIn(0, w); val ay = ya.coerceIn(0, h)
            val bx = xb.coerceIn(0, w); val by = yb.coerceIn(0, h)
            if (bx <= ax || by <= ay) return 0L
            return integral[by * iw + bx] - integral[ay * iw + bx] -
                integral[by * iw + ax] + integral[ay * iw + ax]
        }

        var deviant = 0
        var total = 0
        for (y in y0 until y1) {
            val rowBase = y * w
            for (x in x0 until x1) {
                total++
                val area = boxSum(x - blurRadius, y - blurRadius, x + blurRadius + 1, y + blurRadius + 1)
                val count = ((minOf(x + blurRadius + 1, w) - maxOf(x - blurRadius, 0)) *
                    (minOf(y + blurRadius + 1, h) - maxOf(y - blurRadius, 0))).coerceAtLeast(1)
                val localBg = area / count
                if (abs(luma[rowBase + x] - localBg) > lumaThreshold) deviant++
            }
        }
        return if (total == 0) 0.0 else deviant.toDouble() / total
    }

    /**
     * Podíl vysokofrekvenčních pixelů v PŘED snímku (referenční hustota inkoustu) - dvojice
     * s [interiorDeviationRatio] na after záplatě dává kontext: before 0.15/after 0.01 =
     * čisto, before 0.15/after 0.10 = zbytek. Poměr after/before je derivovaná metrika
     * [residualRatio] - robustnější než absolutní after číslo u řídkého textu.
     */
    fun residualRatio(beforeRatio: Double, afterRatio: Double): Double =
        if (beforeRatio < 0.005) 0.0 else (afterRatio / beforeRatio).coerceIn(0.0, 1.0)

    /**
     * Stránkové překryvy bublin: dvojice boxů s výrazným průnikem. Mírné dotyky hran
     * jsou normální (expanze layoutu sahá k sousedovi), počítá se až průnik přes
     * [minOverlapFrac] menšího z boxů.
     *
     * @param rects normalizované [left, top, right, bottom] kvartety (prostora stránky)
     * @return počet překrývajících se dvojic a indexy nejhorší dvojice (pro log)
     */
    fun overlappingPairs(rects: List<FloatArray>, minOverlapFrac: Float = 0.08f): Pair<Int, Pair<Int, Int>?> {
        var count = 0
        var worst: Pair<Int, Int>? = null
        var worstArea = 0f
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                val a = rects[i]; val b = rects[j]
                val ox = minOf(a[2], b[2]) - maxOf(a[0], b[0])
                val oy = minOf(a[3], b[3]) - maxOf(a[1], b[1])
                if (ox <= 0f || oy <= 0f) continue
                val inter = ox * oy
                val areaA = (a[2] - a[0]) * (a[3] - a[1])
                val areaB = (b[2] - b[0]) * (b[3] - b[1])
                val smaller = minOf(areaA, areaB)
                if (smaller > 0f && inter / smaller >= minOverlapFrac) {
                    count++
                    if (inter / smaller > worstArea) {
                        worstArea = inter / smaller
                        worst = i to j
                    }
                }
            }
        }
        return count to worst
    }
}
