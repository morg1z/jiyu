package com.haise.jiyu.translate

/**
 * Abstrakce nad zdrojem pixelů - viz spec docs/superpowers/specs/2026-07-24-bubble-shape-and-font-design.md.
 * Odděluje algoritmus od android.graphics.Bitmap, aby šel testovat čistým JVM testem.
 */
fun interface PixelSource {
    /** ARGB pixel na (x, y); mimo hranice smí vrátit cokoliv, volající si hranice hlídá sám. */
    fun colorAt(x: Int, y: Int): Int
}

/** Jeden vzorkovaný bod obrysu bubliny - normalizované (0..1) souřadnice jako zbytek kódu (leftF/topF). */
data class BubbleShapePoint(val yF: Float, val leftF: Float, val rightF: Float)

/**
 * Najde skutečný obrys bubliny flood-fillem od bodů na jejím pozadí (NE od středu OCR
 * textu - ten často padne na tmavý pixel písma, ne na pozadí; volající by měl posílat
 * body, o kterých už ví, že leží na pozadí - viz OcrEngine.ringSeeds).
 */
object BubbleShapeDetector {

    private const val SAMPLE_COUNT = 24

    /**
     * Strop velikosti stránky, na které se detekce vůbec pokusí běžet (v pixelech).
     * Nad ním se rovnou vrátí null a použije se heuristický obdélník - u takhle obřích
     * obrázků (nekonečné webtoon pásy) nemá smysl alokovat ani bitovou mapu.
     */
    private const val MAX_PAGE_PIXELS = 64L * 1024 * 1024

    /** Počáteční kapacita fronty - roste zdvojnásobením, drží jen aktuální "čelo" vlny. */
    private const val INITIAL_QUEUE_CAPACITY = 4096

    /**
     * Kolikrát smí být obalový obdélník nalezeného obrysu větší než OCR box textu uvnitř.
     *
     * Plošný limit [detectShape] parametru `maxAreaFraction` je vztažený ke CELÉ STRÁNCE, a to
     * je u vysokých stránek obrovská rezerva: čtvrtina stránky 1440x3120 je přes milion pixelů.
     * Flood-fill, který unikl z bubliny do tmavé kresby, se do ní pohodlně vejde - a výplň pak
     * přemaluje půl panelu jednou barvou. Nahlášeno u vodoznaku skenlační skupiny na tmavém
     * pruhu: text zabíral kousek rohu, ale plocha kolem něj byla souvisle tmavá, takže se
     * vylitím spojila přes celý panel.
     *
     * Změřeno na nahlášené stránce (ML Kit na zařízení, obalový obdélník obrysu proti OCR boxu):
     *   "MOUNTAIN BEASTS..."        2,7x
     *   "GOOD HEAVENS, IT'S A TRAP!" 4,3x
     *   "DAMN..." (jedno slovo v kulaté bublině) 16,1x
     *   vodoznak "SIRENSCANS.COM"   54x až 216x podle rozlišení
     * Skutečné hladké bubliny tedy končí u 16x, uniklé vylití začíná nad 54x. Práh 18x leží
     * těsně nad změřeným maximem - rezerva směrem k leakům je záměrně malá, protože právě
     * otevřené/borderless výlivy byly zdrojem přetékajících plack. Když se překročí, vrátí se
     * null a použije se heuristický
     * obdélník - horší odhad tvaru, ale nikdy ne placka přes kresbu.
     */
    const val MAX_SHAPE_TO_TEXT_AREA_RATIO = 18L

    /**
     * Přísnější strop pro záložní osový obdélník v [edgeAwareShape], pokud omezený
     * flood-fill nenašel uzavřený obrys. Bez uzavřené kontury nesmí paprskový fallback
     * vyrobit velkou placku přes panel.
     */
    private const val MAX_EDGE_FALLBACK_AREA_RATIO = 8L

    /**
     * Vyšší strop pro obrysy, které [isJaggedShape] označí jako trsovité/hvězdicovité (typicky
     * "shout" výbuchy) - hroty obalový obdélník nafouknou víc než u hladké bubliny stejné
     * fyzické velikosti. Změřeno na syntetickém kompaktním 4cípém hrotu (viz
     * `BubbleShapeDetectorTest`, "a compact jagged shout burst..."): 48x, nad plochým [MAX_SHAPE_TO_TEXT_AREA_RATIO]
     * (18x), ale pořád pod/near hranicí uniklého vylití (~54x+, viz komentář tam). Vodoznaky/
     * uniklé výlevy hrotovitý profil nemívají, takže je [isJaggedShape] gate samo o sobě
     * neprojpustí sem.
     */
    const val MAX_JAGGED_SHAPE_TO_TEXT_AREA_RATIO = 50L

    /** Stejná kontrola jako uvnitř [detectShape]/[edgeAwareShape], ale zpřístupněná i pro
     * [BubbleMaskSegmenter.matchShape] - ten svůj výsledek (YOLO segmentační maska) dřív
     * vůbec neporovnával s velikostí OCR textu, takže mohl vrátit libovolně velkou plochu
     * (nahlášeno v auditu). @param textAreaPx <= 0 kontrolu vypne (vrátí false). */
    fun exceedsAreaRatio(boundsAreaPx: Long, textAreaPx: Long, jagged: Boolean = false): Boolean {
        val cap = if (jagged) MAX_JAGGED_SHAPE_TO_TEXT_AREA_RATIO else MAX_SHAPE_TO_TEXT_AREA_RATIO
        return textAreaPx > 0 && boundsAreaPx > textAreaPx * cap
    }

    /**
     * BFS flood-fill (fronta, ne rekurze - kvůli velkým bublinám a JVM stack limitu).
     *
     * Navštívené pixely drží BITOVÁ MAPA (jeden bit na pixel) a fronta je primitivní IntArray
     * se zabalenou souřadnicí `y * width + x`. Původní `HashSet<Long>` + `ArrayDeque<Pair<Int, Int>>`
     * znamenaly na každý navštívený pixel zabalený `Long` a k němu uzel hashovací tabulky -
     * tedy zhruba padesát bajtů na pixel místo jednoho bitu.
     *
     * Změřeno na syntetické stránce bez uzavřeného obrysu (flood-fill běží až do plošného
     * limitu): 1440x3120 spotřebovalo 169 MB, 1440x9000 dokonce 245 MB - a to na JEDINOU
     * bublinu, přičemž stránky se zpracovávají po třech souběžně (viz OCR_PARALLELISM) a na
     * stránce je bublin víc. Na telefonu to appku spolehlivě položilo, a tiše: OutOfMemoryError
     * v tomhle režimu končí zabitím procesu systémem, ne hláškou (viz uživatelská zpětná vazba
     * "u překladu se appka normálně vypne"). Plošný limit [maxAreaFraction] přitom fungoval
     * správně - jen se kontroloval AŽ potom, co se všechna ta paměť naalokovala.
     *
     * @param textAreaPx plocha OCR boxu textu v pixelech; > 0 zapne kontrolu
     *   [MAX_SHAPE_TO_TEXT_AREA_RATIO] (viz tam), 0 ji vypne
     * @param onRatioMeasured pozorovací hák: zavolá se právě jednou, KDYŽ [textAreaPx] > 0
     *   a nalezený obrys má platný obalový obdélník - s reálným poměrem tvar/text a tím, jestli
     *   prošel [MAX_SHAPE_TO_TEXT_AREA_RATIO]. Slouží k nasbírání reálné distribuce poměru z
     *   běžného čtení (volající zaloguje), aby šel práh 18x časem doladit na datech, ne na
     *   dalším odhadu - viz komentář u [MAX_SHAPE_TO_TEXT_AREA_RATIO]. Nic v návratové hodnotě
     *   nemění, čistě observabilita.
     * @return null když detekce selhala/vypadá nedůvěryhodně (žádný platný seed,
     *   navštívená plocha přesáhla [maxAreaFraction] celé stránky - typicky text přímo
     *   na kresbě/SFX bez uzavřeného pozadí - nebo je nalezený obrys nesmyslně velký proti
     *   textu uvnitř) - volající pak použije starý heuristický obdélník.
     */
    fun detectShape(
        source: PixelSource,
        width: Int,
        height: Int,
        seeds: List<Pair<Int, Int>>,
        bgColorArgb: Int,
        colorDistanceThreshold: Int = 40,
        maxAreaFraction: Float = 0.25f,
        textAreaPx: Long = 0,
        onRatioMeasured: (ratio: Double, accepted: Boolean) -> Unit = { _, _ -> },
    ): List<BubbleShapePoint>? {
        if (width <= 0 || height <= 0) return null
        val totalPixels = width.toLong() * height.toLong()
        if (totalPixels > MAX_PAGE_PIXELS) return null
        val maxArea = (totalPixels * maxAreaFraction).toLong()

        val validSeeds = seeds.filter { (x, y) ->
            x in 0 until width && y in 0 until height &&
                colorDistance(source.colorAt(x, y), bgColorArgb) < colorDistanceThreshold
        }
        if (validSeeds.isEmpty()) return null

        // Jeden bit na pixel: u 1440x3120 je to 549 kB místo 169 MB.
        val visited = LongArray(((totalPixels + 63) / 64).toInt())
        var queue = IntArray(INITIAL_QUEUE_CAPACITY)
        var head = 0
        var tail = 0

        // Min/max x pro každý řádek v IntArray místo HashMap<Int, IntArray> - žádné boxování klíčů.
        val rowMin = IntArray(height) { Int.MAX_VALUE }
        val rowMax = IntArray(height) { Int.MIN_VALUE }

        for ((sx, sy) in validSeeds) {
            val index = sy * width + sx
            val word = index ushr 6
            val bit = 1L shl (index and 63)
            if (visited[word] and bit == 0L) {
                visited[word] = visited[word] or bit
                if (tail == queue.size) queue = queue.copyOf(queue.size * 2)
                queue[tail++] = index
            }
        }

        var area = 0L
        var topY = Int.MAX_VALUE
        var bottomY = Int.MIN_VALUE

        while (head < tail) {
            val index = queue[head++]
            val y = index / width
            val x = index - y * width
            area++
            if (area > maxArea) return null

            if (x < rowMin[y]) rowMin[y] = x
            if (x > rowMax[y]) rowMax[y] = x
            if (y < topY) topY = y
            if (y > bottomY) bottomY = y

            // Sousedé rozepsaní natvrdo - pole dvojic offsetů by na každý pixel alokovalo
            // destrukturované Pair objekty, což je přesně ta zbytečná zátěž, kvůli které
            // se tenhle algoritmus přepisoval.
            if (x > 0) {
                val n = index - 1
                if (visit(source, visited, x - 1, y, n, bgColorArgb, colorDistanceThreshold)) {
                    if (tail == queue.size) queue = queue.copyOf(queue.size * 2)
                    queue[tail++] = n
                }
            }
            if (x < width - 1) {
                val n = index + 1
                if (visit(source, visited, x + 1, y, n, bgColorArgb, colorDistanceThreshold)) {
                    if (tail == queue.size) queue = queue.copyOf(queue.size * 2)
                    queue[tail++] = n
                }
            }
            if (y > 0) {
                val n = index - width
                if (visit(source, visited, x, y - 1, n, bgColorArgb, colorDistanceThreshold)) {
                    if (tail == queue.size) queue = queue.copyOf(queue.size * 2)
                    queue[tail++] = n
                }
            }
            if (y < height - 1) {
                val n = index + width
                if (visit(source, visited, x, y + 1, n, bgColorArgb, colorDistanceThreshold)) {
                    if (tail == queue.size) queue = queue.copyOf(queue.size * 2)
                    queue[tail++] = n
                }
            }

            // Už zpracovaný začátek fronty se zahodí, jakmile je ho víc než polovina - bez
            // toho by pole rostlo podle CELKOVÉHO počtu vložených pixelů, ne podle čela vlny.
            if (head > INITIAL_QUEUE_CAPACITY && head * 2 > tail) {
                queue.copyInto(queue, 0, head, tail)
                tail -= head
                head = 0
            }
        }

        if (topY == Int.MAX_VALUE || bottomY <= topY) return null

        val sortedRows = ArrayList<Int>()
        for (y in topY..bottomY) if (rowMin[y] != Int.MAX_VALUE) sortedRows.add(y)
        if (sortedRows.isEmpty()) return null

        // Vzorky se musi spocitat PRED kontrolou pomeru - isJaggedShape (viz nize) pracuje
        // primo s nima, ne se syrovymi rowMin/rowMax poli.
        val sampled = (0 until SAMPLE_COUNT).map { i ->
            val frac = i / (SAMPLE_COUNT - 1).toFloat()
            val targetY = (topY + frac * (bottomY - topY)).toInt().coerceIn(topY, bottomY)
            val nearestY = nearestRowWithData(sortedRows, targetY)
            BubbleShapePoint(
                yF = nearestY / height.toFloat(),
                leftF = rowMin[nearestY] / width.toFloat(),
                rightF = rowMax[nearestY] / width.toFloat(),
            )
        }

        // Obrys nesmyslně velký proti textu, který má obepínat - viz [MAX_SHAPE_TO_TEXT_AREA_RATIO].
        if (textAreaPx > 0) {
            var minX = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            for (y in sortedRows) {
                if (rowMin[y] < minX) minX = rowMin[y]
                if (rowMax[y] > maxX) maxX = rowMax[y]
            }
            val boundsArea = (maxX - minX + 1).toLong() * (bottomY - topY + 1).toLong()
            // Hranaty/hvezdicovity ("shout") obrys ma hroty, ktere obalovy obdelnik nafouknou
            // vic nez u hladke bubliny stejne fyzicke velikosti (zmereno - BubbleShapeDetectorTest,
            // "a compact jagged shout burst..." - kompaktni ctyrcipy hrot vysel na 48x, nad
            // plochym stropem 18x kalibrovanym jen na hladke bubliny). Vyssi strop platí jen pro
            // tvary, ktere isJaggedShape opravdu oznaci - unikle vylevy (vodoznaky, tmave pruhy)
            // hrotovity profil nemivaji, takze zustavaji chranene plochym 18x stropem.
            val ratioCap = if (isJaggedShape(sampled)) MAX_JAGGED_SHAPE_TO_TEXT_AREA_RATIO else MAX_SHAPE_TO_TEXT_AREA_RATIO
            val accepted = boundsArea <= textAreaPx * ratioCap
            onRatioMeasured(boundsArea.toDouble() / textAreaPx, accepted)
            if (!accepted) return null
        }

        return sampled
    }

    /** true = pixel je nový (dosud nenavštívený) A barevně patří k pozadí bubliny, takže se má zařadit do fronty. */
    private fun visit(
        source: PixelSource,
        visited: LongArray,
        x: Int,
        y: Int,
        index: Int,
        bgColorArgb: Int,
        colorDistanceThreshold: Int,
    ): Boolean {
        val word = index ushr 6
        val bit = 1L shl (index and 63)
        if (visited[word] and bit != 0L) return false
        // Označí se i pixel, který barvou neprojde - je to hranice bubliny a bez značky
        // by se na ni sahalo znovu z každého souseda.
        visited[word] = visited[word] or bit
        return colorDistance(source.colorAt(x, y), bgColorArgb) < colorDistanceThreshold
    }

    /** Binární hledání nejbližšího řádku s daty - flood-fill nemusí vyplnit úplně každý řádek u šikmých okrajů bubliny. */
    private fun nearestRowWithData(sortedRows: List<Int>, target: Int): Int {
        var lo = 0
        var hi = sortedRows.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (sortedRows[mid] < target) lo = mid + 1 else hi = mid
        }
        if (lo > 0 && Math.abs(sortedRows[lo - 1] - target) <= Math.abs(sortedRows[lo] - target)) return sortedRows[lo - 1]
        return sortedRows[lo]
    }

    /**
     * Záchranný tvar pro bubliny, u kterých selhal flood-fill ([detectShape]) - typicky kvůli
     * agresivnímu [MAX_SHAPE_TO_TEXT_AREA_RATIO] nebo uniklému výplňovému prahu.
     *
     * Místo toho, aby se fallbackem vrátil obyčejný obdélník 3× větší než text, vyšle ze
     * čtyř stran OCR boxu paprsky do vnějšku a zastaví je na první barevné změně
     * (obrys bubliny / pozadí stránky). Výsledek je konzervativní obdélník, který respektuje
     * viditelnou hranici bubliny a nepřetéká do okolní kresby.
     *
     * Používá se pouze pro [bgUniform] bubliny - u textu přímo v kresbě by nebylo pro paprsky
     * jasné, kde končí bublina a začíná pozadí.
     */
    fun edgeAwareShape(
        source: PixelSource,
        width: Int,
        height: Int,
        leftF: Float,
        topF: Float,
        rightF: Float,
        bottomF: Float,
        bgColorArgb: Int,
        colorDistanceThreshold: Int = 40,
        marginPx: Int = 4,
    ): List<BubbleShapePoint>? {
        if (width <= 0 || height <= 0) return null

        val left = (leftF * width).toInt()
        val top = (topF * height).toInt()
        val right = (rightF * width).toInt()
        val bottom = (bottomF * height).toInt()
        if (left >= right || top >= bottom) return null

        fun inside(x: Int, y: Int): Boolean {
            if (x !in 0 until width || y !in 0 until height) return false
            return colorDistance(source.colorAt(x, y), bgColorArgb) < colorDistanceThreshold
        }

        val ys = (top.coerceIn(0, height - 1)..bottom.coerceIn(0, height - 1)).toList()
        val xs = (left.coerceIn(0, width - 1)..right.coerceIn(0, width - 1)).toList()
        if (ys.isEmpty() || xs.isEmpty()) return null

        var boundLeft = Int.MAX_VALUE
        var boundRight = Int.MIN_VALUE
        val leftHits = ArrayList<Int>(ys.size)
        val rightHits = ArrayList<Int>(ys.size)
        var leftBorderHits = 0
        var rightBorderHits = 0
        for (y in ys) {
            val startX = (left - marginPx).coerceIn(0, width - 1)
            if (inside(startX, y)) {
                var x = startX
                while (x > 0 && inside(x - 1, y)) x--
                if (x < boundLeft) boundLeft = x
                leftHits.add(x)
                if (x == 0) leftBorderHits++
            }

            val endX = (right + marginPx).coerceIn(0, width - 1)
            if (inside(endX, y)) {
                var x = endX
                while (x < width - 1 && inside(x + 1, y)) x++
                if (x > boundRight) boundRight = x
                rightHits.add(x)
                if (x == width - 1) rightBorderHits++
            }
        }

        var boundTop = Int.MAX_VALUE
        var boundBottom = Int.MIN_VALUE
        val topHits = ArrayList<Int>(xs.size)
        val bottomHits = ArrayList<Int>(xs.size)
        var topBorderHits = 0
        var bottomBorderHits = 0
        for (x in xs) {
            val startY = (top - marginPx).coerceIn(0, height - 1)
            if (inside(x, startY)) {
                var y = startY
                while (y > 0 && inside(x, y - 1)) y--
                if (y < boundTop) boundTop = y
                topHits.add(y)
                if (y == 0) topBorderHits++
            }

            val endY = (bottom + marginPx).coerceIn(0, height - 1)
            if (inside(x, endY)) {
                var y = endY
                while (y < height - 1 && inside(x, y + 1)) y++
                if (y > boundBottom) boundBottom = y
                bottomHits.add(y)
                if (y == height - 1) bottomBorderHits++
            }
        }

        if (boundLeft == Int.MAX_VALUE || boundRight == Int.MIN_VALUE ||
            boundTop == Int.MAX_VALUE || boundBottom == Int.MIN_VALUE
        ) {
            return null
        }
        if (boundRight <= boundLeft || boundBottom <= boundTop) return null

        val roughArea = (boundRight - boundLeft + 1).toLong() * (boundBottom - boundTop + 1)
        val totalPixels = width.toLong() * height.toLong()
        val maxAreaFraction = (4 * roughArea).toFloat() / totalPixels
        val textAreaPx = textAreaPx(leftF, topF, rightF, bottomF, width, height)

        // Zkusíme ještě jednou flood-fill s omezenou plochou odhadnutou z rychlého
        // paprskového průzkumu. Když bublina není uzavřená a unikne, fallback níže
        // smí vrátit obdélník JEN když jsou všechny 4 strany skutečně ohraničené
        // (žádný paprsek neunikl na okraj obrázku ani nevystřelil skulinou do panelu).
        val contour = detectShape(
            source = source,
            width = width,
            height = height,
            seeds = ringSeeds(leftF, topF, rightF, bottomF, width, height, marginPx),
            bgColorArgb = bgColorArgb,
            colorDistanceThreshold = colorDistanceThreshold,
            maxAreaFraction = maxAreaFraction.coerceIn(0.001f, 0.25f),
            textAreaPx = textAreaPx,
            onRatioMeasured = { _, _ -> },
        )
        if (contour != null) return contour

        // Bez uzavřeného konturu z detectShape je osový obdélník bezpečný jen pro těsně
        // ohraničenou bublinu: jakmile kterýkoli paprsek narazil na okraj stránky (0 / w-1 / h-1),
        // nebo jednotlivý otevřený řádek/sloupec přestřelil medián směrem k okraji panelu,
        // jde o neuzavřené pozadí a musí se vrátit null (bezpečný heuristický/záplatový fallback).
        if (boundLeft == 0 || boundRight == width - 1 || boundTop == 0 || boundBottom == height - 1) {
            return null
        }
        if (leftHits.isEmpty() || rightHits.isEmpty() || topHits.isEmpty() || bottomHits.isEmpty()) {
            return null
        }
        if (leftBorderHits * 4 >= leftHits.size ||
            rightBorderHits * 4 >= rightHits.size ||
            topBorderHits * 4 >= topHits.size ||
            bottomBorderHits * 4 >= bottomHits.size
        ) {
            return null
        }
        fun medianOf(values: List<Int>): Int {
            val sorted = values.sorted()
            return sorted[sorted.size / 2]
        }
        val textW = (right - left).coerceAtLeast(1)
        val textH = (bottom - top).coerceAtLeast(1)
        val leakTolX = maxOf(textW / 2, 16)
        val leakTolY = maxOf(textH / 2, 16)
        if (medianOf(leftHits) - boundLeft > leakTolX ||
            boundRight - medianOf(rightHits) > leakTolX ||
            medianOf(topHits) - boundTop > leakTolY ||
            boundBottom - medianOf(bottomHits) > leakTolY
        ) {
            return null
        }

        // Přísnější poměrový strop pro neuzavřený paprskový obdélník (MAX_EDGE_FALLBACK_AREA_RATIO).
        if (textAreaPx > 0 && roughArea > textAreaPx * MAX_EDGE_FALLBACK_AREA_RATIO) return null

        return (0 until SAMPLE_COUNT).map { i ->
            val frac = i / (SAMPLE_COUNT - 1).toFloat()
            val y = boundTop + frac * (boundBottom - boundTop)
            BubbleShapePoint(
                yF = y / height,
                leftF = boundLeft / width.toFloat(),
                rightF = boundRight / width.toFloat(),
            )
        }
    }

    private fun colorDistance(a: Int, b: Int): Double {
        val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
        val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
        val db = (a and 0xFF) - (b and 0xFF)
        return Math.sqrt((dr * dr + dg * dg + db * db).toDouble())
    }
}
