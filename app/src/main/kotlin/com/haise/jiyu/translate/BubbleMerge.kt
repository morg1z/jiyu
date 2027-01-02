package com.haise.jiyu.translate

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * Slučování OCR řádků do bublinových bloků - extrahováno z [OcrEngine], aby šlo testovat čistě
 * (bez Bitmap/Androidu), stejný důvod jako [ReadingOrder]/[BubbleShapeAnalysis].
 *
 * Bez [hasWallBetween] vetovalo sloučení pouze geometrii ([shouldMerge]) - dvě GEOMETRICKY
 * blízké, ale VIZUÁLNĚ oddělené bubliny/captions (jiná bublina vedle, jiný barevný box na
 * stránce s reklamou) se tak sloučily do jednoho bloku: jeden zmizel beze zbytku (viz uživatelská
 * zpětná vazba - "HOW DID YOU MANAGE..." bublina úplně chyběla) a druhý na stránce s reklamou
 * na anime vznikl jako jedna přebujelá barevná placka přes půl stránky. [hasWallBetween] tomu
 * brání kontrolou pixelů MEZI kandidáty - přes jednu bublinu jde vždycky rovná čára stejné
 * barvy pozadí, mezi dvěma RŮZNÝMI bublinami/boxy je vždycky někde obrys nebo jiná barva.
 */

/**
 * Řádky stejné bubliny mívají mezeru mnohem menší než výška písma; mezi bublinami bývá mezera
 * srovnatelná s výškou písma nebo větší. Čistě geometrický odhad - žádná záruka, proto
 * [hasWallBetween] jako druhá, vizuální pojistka v [mergeNearbyLines].
 *
 * Svislý práh je záměrně shovívavý (2,6x prům. výšky, ne jen o málo přes 1x) - komiksový
 * lettering běžně sází PRVNÍ SLOVO repliky větším/tučným písmem kvůli důrazu ("WHY DON'T you
 * ask me anything?"), a zbytek věty normální velikostí o kus níž ve STEJNÉ bublině. Naměřeno
 * na nahlášené stránce (Vagabond kap. 2, str. 10): mezera mezi "WH" (0,54-0,548) a zbytkem věty
 * (0,571-0,60) byla 2,4x průměr obou výšek - původní práh (0,9x) ji odmítl, "WH" osamocené
 * navíc spustilo SFX heuristiku ([BubbleClassifier.detectSfx] - krátký text bez mezery na
 * nerovném pozadí), takže bublina vyšla napůl anglicky, napůl česky. Bezpečnost proti sloučení
 * doopravdy ROZDÍLNÝCH bublin drží [hasWallBetween], ne tenhle geometrický odhad - viz jeho
 * doc komentář.
 */
internal fun shouldMerge(a: RawTextBlock, b: RawTextBlock): Boolean {
    // Svisle sázená japonština je jiný svět: ML Kit vrací celý SLOUPEC jako jeden "řádek",
    // takže vodorovné pravidlo níž by porovnávalo mezeru mezi sloupci s výškou sloupce.
    // Naměřeno na zařízení (VerticalJapaneseOnDeviceTest): dvě bubliny 350 px od sebe se
    // slily do jednoho bloku, protože 1,8x výška sloupce je přes půl stránky. Sloupce mají
    // vlastní, zrcadlově otočené pravidlo.
    if (a.isVertical != b.isVertical) return false
    if (a.isVertical) return shouldMergeVerticalColumns(a, b)

    val avgHeight = ((a.bottomF - a.topF) + (b.bottomF - b.topF)) / 2f
    if (avgHeight <= 0f) return false

    val verticalGap = maxOf(0f, maxOf(a.topF, b.topF) - minOf(a.bottomF, b.bottomF))
    val horizontalOverlap = minOf(a.rightF, b.rightF) - maxOf(a.leftF, b.leftF)
    val horizontalGap = maxOf(0f, maxOf(a.leftF, b.leftF) - minOf(a.rightF, b.rightF))

    return verticalGap < avgHeight * VERTICAL_GAP_TOLERANCE &&
        (horizontalOverlap > 0f || horizontalGap < avgHeight * 1.8f)
}

/** Viz doc komentář [shouldMerge] - kryje i mezeru za tučným/zvětšeným zdůrazněným slovem. */
private const val VERTICAL_GAP_TOLERANCE = 2.6f

/**
 * Totéž co [shouldMerge], ale s prohozenými osami: u sloupce hraje roli měřítka jeho ŠÍŘKA,
 * ne výška, a sousední sloupce téže bubliny stojí vedle sebe místo pod sebou.
 *
 * Ověřeno proti naměřeným boxům (VerticalJapaneseOnDeviceTest, sloupce široké ~50 px):
 * sousední sloupce jedné bubliny měly mezeru 26-31 px a sloučí se; sloupce dvou různých
 * bublin měly 350 px a nesloučí se. Dřív se slily všechny čtyři do jednoho bloku.
 */
private fun shouldMergeVerticalColumns(a: RawTextBlock, b: RawTextBlock): Boolean {
    val avgWidth = ((a.rightF - a.leftF) + (b.rightF - b.leftF)) / 2f
    if (avgWidth <= 0f) return false

    val horizontalGap = maxOf(0f, maxOf(a.leftF, b.leftF) - minOf(a.rightF, b.rightF))
    val verticalOverlap = minOf(a.bottomF, b.bottomF) - maxOf(a.topF, b.topF)
    val verticalGap = maxOf(0f, maxOf(a.topF, b.topF) - minOf(a.bottomF, b.bottomF))

    return horizontalGap < avgWidth * 0.9f && (verticalOverlap > 0f || verticalGap < avgWidth * 1.8f)
}

/**
 * Nad touhle mezí poměru nejvyšší/nejnižší výšky řádku ve sloučené skupině už nejde o
 * běžné zvýraznění prvního slova věty, ale o vizuálně ODLIŠNÁ POLE - typicky herní/systémový
 * "stat box" (popisek/jméno/podtitul, např. "God's Legion Support" / "Lucian" / "L-Rank
 * Stellar-Commander"). Takové řádky se spojovaly MEZEROU do jedné prosaické věty, která pak
 * přetekla přes box a ztratila vizuální hierarchii (nahlášeno uživatelem).
 *
 * Poměr výšek SÁM O SOBĚ ale nestačí - viz [shouldMerge] dok. komentář (zvýraznění prvního
 * slova, "WH" vs zbytek věty) a [BubbleMergeTest]: tenhle konkrétní testovací blok "b" v
 * sobě slučuje dva reálné řádky ML Kit do jednoho ("YOU ASK ME ANY..."), takže jeho výška
 * v testu vychází 0,0292 - poměr proti "WH" (0,0083) je ~3,5x, tedy klidně nad libovolně
 * rozumnou mezí, přestože jde jen o zvýraznění v JEDNÉ větě. Proto se navíc vyžaduje aspoň
 * [STRUCTURED_FIELD_MIN_LINES] řádků ve skupině - zvýraznění prvního slova je vždy jen
 * DVOUDÍLNÝ vzor (důraz + zbytek věty), kdežto stat-box mívá 3+ oddělených polí. Kombinace
 * obou podmínek je proto mnohem bezpečnější než poměr výšek samotný.
 *
 * Přesná hranice NENÍ změřená na reálném zařízení (na rozdíl od [VERTICAL_GAP_TOLERANCE]) -
 * jen odhad s bezpečnou rezervou nad jediným změřeným datovým bodem (1,30x pro DVOUŘÁDKový
 * případ, který teď navíc podmínka [STRUCTURED_FIELD_MIN_LINES] sama vyloučí). `adb logcat -s
 * StructuredFieldMerge` při běžném čtení ukáže skutečné rozložení a hodnotu bude potřeba
 * podle dat doladit.
 */
internal const val STRUCTURED_FIELD_HEIGHT_RATIO = 1.8f

/** Viz [STRUCTURED_FIELD_HEIGHT_RATIO] - zvýraznění prvního slova je vždy 2dílné, stat-box 3+. */
internal const val STRUCTURED_FIELD_MIN_LINES = 3

/**
 * Spojí OCR řádky, které leží blízko sebe (viz [shouldMerge]) A mezi kterými není vizuální
 * "zeď" (viz [noWallBetween], výchozí hodnota `{ _, _ -> true }` = stará čistě geometrická
 * logika, používaná v testech bez Bitmapy) do jednoho bloku - to bývá jedna bublina s víc
 * řádky. Union-Find nad dvojicovým testem: O(n²), ale n (řádků na stránku) bývá v řádu
 * jednotek až nízkých desítek, takže to není problém výkonu.
 */
internal fun mergeNearbyLines(
    lines: List<RawTextBlock>,
    noWallBetween: (RawTextBlock, RawTextBlock) -> Boolean = { _, _ -> true },
    onStructuredFieldMerge: (heightRatio: Float) -> Unit = {},
    pageAspectRatio: Float = 1f,
): List<RawTextBlock> {
    if (lines.isEmpty()) return emptyList()
    val safeAspect = if (pageAspectRatio > 0f && pageAspectRatio.isFinite()) pageAspectRatio else 1f
    val parent = IntArray(lines.size) { it }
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

    for (i in lines.indices) {
        for (j in i + 1 until lines.size) {
            if (shouldMerge(lines[i], lines[j]) && noWallBetween(lines[i], lines[j])) union(i, j)
        }
    }

    return lines.indices.groupBy { find(it) }.flatMap { (_, idxs) ->
        val members = idxs.map { lines[it] }
        val vertical = members.all { it.isVertical }
        // Roztrousene vykrky/captiony na dramaticke strance: tranzitivni union-find spoji
        // maly caption s velkym vykrilkem do jedne skupiny, protoze kazdy par zvlast je
        // geometricky blizko. Kdyz se vyskové clustery radku v Y PROPLATAJI (maly, velky,
        // maly - na rozdil od zdurazneneho prvniho slova vety, kde je jeden velky radek
        // navrchu a pak same male), nejde o jednu bublinu - rozdelit na clustery zvlast,
        // at kazdy preklad vstupuje jako souvisly text (Chainsaw Man ch.5 finale gulas).
        val subGroups = if (!vertical && members.size >= STRUCTURED_FIELD_MIN_LINES) {
            splitInterleavedHeightClusters(members)
        } else {
            listOf(members)
        }
        subGroups.map { sub -> buildMergedBlock(sub, vertical, onStructuredFieldMerge, safeAspect) }
    }
}

/**
 * Rozdeli radky skupiny podle vyskovych clusteru, POKUD se clustery v poradi osy Y
 * proplataji. Nerusime "blocky" rozlozeni - zduraznene prvni slovo vety (velky radek
 * navrchu, pod nim same male) nebo stat-box (pole pod sebou) zustanou jednim blokem.
 *
 * Clustering: razeni sestupne podle vysky, greedy - radek patri do clusteru, kdyz je
 * jeho vyska aspon [HEIGHT_CLUSTER_RATIO] nasobkem nejvetsiho v clusteru. Proplatanost:
 * seradit radky podle topF a spocitat prechody clusteru - "blocky" rozlozeni ma nejvys
 * (pocetClusteru - 1) prechodu, proplatene ma vyrazne vic.
 *
 * @return seznam podskupin - bud puvodni jedna skupina (nesplit), nebo clustery zvlast.
 */
private fun splitInterleavedHeightClusters(members: List<RawTextBlock>): List<List<RawTextBlock>> {
    val byHeight = members.sortedByDescending { it.bottomF - it.topF }
    val clusterOf = HashMap<RawTextBlock, Int>()
    val clusterMax = ArrayList<Float>()
    for (line in byHeight) {
        val h = line.bottomF - line.topF
        var assigned = -1
        for (c in clusterMax.indices) {
            if (h >= clusterMax[c] * HEIGHT_CLUSTER_RATIO) { assigned = c; break }
        }
        if (assigned < 0) {
            assigned = clusterMax.size
            clusterMax += h
        }
        clusterOf[line] = assigned
    }
    if (clusterMax.size < 2) return listOf(members)

    val clusters = members.groupBy { clusterOf.getValue(it) }.values
    // Split jen kdyz aspon DVA clustery maji 2+ radky - stat-box ("popisek/JMENO/podtitul")
    // ma vyskovy vzor maly-velky-maly, ale velky cluster je jednoradkovy a zduraznene prvni
    // slovo vety je take jeden velky radek; obojí ma zustat jednim blokem. Roztrousene
    // drama sazby (caption strip proti vice-radkovemu vykrku) maji vice radku v obou
    // populacich - a ty se v Y stridaji, takze by se text prolhl.
    if (clusters.count { it.size >= 2 } < 2) return listOf(members)

    val byY = members.sortedBy { it.topF }
    var transitions = 0
    for (i in 1 until byY.size) {
        if (clusterOf[byY[i]] != clusterOf[byY[i - 1]]) transitions++
    }
    // "Blocky" rozlozeni (vsechny radky jednoho clusteru pohromade v Y) je neškodne -
    // kazda veta zustava souvisla. Split jen pri alternaci (2+ prechodu).
    if (transitions < 2) return listOf(members)

    return clusters.toList()
}

/** Radek patri do vyskového clusteru, kdyz ma aspon tolikrat vysku nejvetsiho radku v nem. */
private const val HEIGHT_CLUSTER_RATIO = 0.62f

/** Slozi finální RawTextBlock z radku jedne (pod)skupiny - text, box, metrika. */
private fun buildMergedBlock(
    members: List<RawTextBlock>,
    vertical: Boolean,
    onStructuredFieldMerge: (Float) -> Unit,
    pageAspectRatio: Float,
): RawTextBlock {
    // Svislé sloupce se řadí ZPRAVA DOLEVA (japonské pořadí čtení), vodorovné řádky
    // shora dolů jako dosud. Bez toho by se text bubliny složil pozpátku a model by
    // dostal větu s prohozenými částmi.
    val group = if (vertical) {
        members.sortedWith(compareByDescending<RawTextBlock> { it.rightF }.thenBy { it.topF })
    } else {
        orderHorizontalByLobes(members)
    }
    // Svisle sazenym sloupcum (japonstina) je "vyska" na jinou notu nez sirka - pomer
    // vysek by tam nedaval smysl. Struktura poli se navic tyka jen vodorovneho letteringu
    // (herni UI boxy), takze u sloupcu se poznamka o strukturovanych polich neresi vubec.
    val heights = if (vertical) emptyList() else group.map { it.bottomF - it.topF }
    val minHeight = heights.minOrNull() ?: 0f
    val maxHeight = heights.maxOrNull() ?: 0f
    val isStructuredFields = !vertical && group.size >= STRUCTURED_FIELD_MIN_LINES && minHeight > 0f &&
        (maxHeight / minHeight) >= STRUCTURED_FIELD_HEIGHT_RATIO
    if (isStructuredFields) onStructuredFieldMerge(maxHeight / minHeight)
    val joiner = if (isStructuredFields) "\n" else " "
    return RawTextBlock(
        text = group.joinToString(joiner) { it.text },
        leftF = group.minOf { it.leftF },
        topF = group.minOf { it.topF },
        rightF = group.maxOf { it.rightF },
        bottomF = group.maxOf { it.bottomF },
        lineCount = group.size,
        isVertical = vertical,
        // Prumer vysky JEDNOTLIVYCH puvodnich radku jako zlomek VÝŠKY stránky (H).
        // U svislého sloupce je protějškem výšky řádku jeho ŠÍŘKA v pixelech:
        // (rightF - leftF) * W, převedená na zlomek výšky stránky násobením (W / H)
        // = pageAspectRatio. Bez převodu by render na vysokých stránkách / webtoon
        // pruzích násobil šířkový zlomek výškou stránky a nafoukl písmo 1.5x-15x.
        nativeLineHeightF = if (vertical) {
            group.map { it.rightF - it.leftF }.average().toFloat() * pageAspectRatio
        } else {
            group.map { it.bottomF - it.topF }.average().toFloat()
        },
        // Provenance white-on-dark se dědí ze všech členů - i jediný invertovaný řádek
        // ve sloučenině znamená, že část textu ML Kit četl v režimu, kde halucinuje
        // i velké glyfy (viz RawTextBlock.fromInvertedPass).
        fromInvertedPass = group.any { it.fromInvertedPass },
    )
}

/**
 * Poradi vodorovne radky uvnitr sloucene bubliny. Ciste vertikalni razeni (topF, leftF)
 * prolne radky dvou VEDLEJSICH laloku dvoj-oblackove bubliny podle Y souradnice - model pak
 * dostane propleteny nesmysl ("MY RIGHT 300 EYE WAS... GRAND." misto
 * "MY RIGHT EYE WAS... 300 GRAND.", viz Chainsaw Man ch.1 str.3 a BubbleMergeTest).
 *
 * Laloky se v X temer neprekryvaji, kdezto radky jednoho sloupce lettering se prekryvaji
 * vzdy aspon castecne (centrovany uzsi radek je cely uvnitr sirsi radky). Razeni proto:
 *  1) shluknout radky union-findem podle x-prekryvu (pomer vuci UZSI radce >= [LOBE_X_OVERLAP_RATIO]),
 *  2) jeden shluk = bezne vertikalni razeni jako driv - zadna zmena chovani,
 *  3) vice shluku: seradit sloupce ZPRAVA DOLEVA (manga poradi ct, anglicke scanlace
 *     double-bubble lettering drzi poradi originalu) a uvnitr kazdeho sloupce shora dolu.
 *
 * Siroka radka prekryvajici oba laloky je union-find spoji do jednoho shluku - konzervativni,
 * degeneruje na puvodni chovani misto riskantniho rozdeleni.
 */
private fun orderHorizontalByLobes(members: List<RawTextBlock>): List<RawTextBlock> {
    if (members.size < 2) return members
    val parent = IntArray(members.size) { it }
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
    fun xOverlapRatio(a: RawTextBlock, b: RawTextBlock): Float {
        val overlap = minOf(a.rightF, b.rightF) - maxOf(a.leftF, b.leftF)
        if (overlap <= 0f) return 0f
        val narrower = minOf(a.rightF - a.leftF, b.rightF - b.leftF)
        return if (narrower > 0f) overlap / narrower else 0f
    }
    for (i in members.indices) {
        for (j in i + 1 until members.size) {
            if (xOverlapRatio(members[i], members[j]) >= LOBE_X_OVERLAP_RATIO) union(i, j)
        }
    }
    val columns = members.indices.groupBy { find(it) }.values
    if (columns.size == 1) {
        return members.sortedWith(compareBy({ it.topF }, { it.leftF }))
    }
    // Razeni sloupcu podle prave hrany zprava doleva (manga poradi); uvnitr sloupce
    // vertikalne jako driv.
    return columns
        .map { col -> col.map { members[it] }.sortedWith(compareBy({ it.topF }, { it.leftF })) }
        .sortedByDescending { col -> col.maxOf { it.rightF } }
        .flatten()
}

private const val LOBE_X_OVERLAP_RATIO = 0.3f

private fun colorDistance(a: Int, b: Int): Double {
    val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
    val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
    val db = (a and 0xFF) - (b and 0xFF)
    return Math.sqrt((dr * dr + dg * dg + db * db).toDouble())
}

/** Průměrná barva prstence bodů kolem bloku (viz [ringSeeds]) - "co je vlastní pozadí tohohle řádku". */
private fun ringColor(source: PixelSource, width: Int, height: Int, block: RawTextBlock): Int {
    val seeds = ringSeeds(block.leftF, block.topF, block.rightF, block.bottomF, width, height)
        .filter { (x, y) -> x in 0 until width && y in 0 until height }
    if (seeds.isEmpty()) return source.colorAt((width / 2).coerceIn(0, width - 1), (height / 2).coerceIn(0, height - 1))
    val colors = seeds.map { (x, y) -> source.colorAt(x, y) }
    val r = colors.sumOf { (it shr 16) and 0xFF } / colors.size
    val g = colors.sumOf { (it shr 8) and 0xFF } / colors.size
    val b = colors.sumOf { it and 0xFF } / colors.size
    return (r shl 16) or (g shl 8) or b
}

/**
 * True, když cesta mezi [a] a [b] (vzorkovaná uprostřed skutečné mezery mezi nimi, mimo dosah
 * samotného textu na obou koncích) protíná barvu, která neodpovídá pozadí ANI jednoho z bloků -
 * to je skutečná hranice (obrys bubliny, jiný barevný box, kus kresby mezi nimi), ne pokračování
 * téže bubliny. Volající (viz [mergeNearbyLines]) tohle bere jako veto proti sloučení, i když
 * geometrie ([shouldMerge]) sloučení jinak dovoluje.
 *
 * Cesta se vede StřED PŘEKRYVU (vodorovného, nebo když ten není, svislého) mezi bloky, NE mezi
 * jejich úplnými středy. U kaskádové/"dvouhrbé" bubliny (dva odstavce, druhý vykreslený vodorovně
 * posunutý oproti prvnímu - běžné u ručně sázeného komiksového letteringu) úsečka mezi ÚPLNÝMI
 * středy jde šikmo a u úzkého hrdla mezi výdutěmi snadno mine skutečnou bílou výplň a narazí na
 * pozadí vedle ní - vyhodnoceno jako "zeď", i když jde o jednu bublinu (viz uživatelská zpětná
 * vazba - bublina "IF I'D KNOWN...IN THE FIRST PLACE." se v překladu objevila jen jako
 * "THE FIRST PLACE.", protože se takhle rozdělila na dvě). Střed PŘEKRYVU je tam, kde spojující
 * výplň nejspíš leží, ať jsou bloky sesazené sebevíc stranou.
 *
 * @param onWallCheck pozorovací hák (stejný vzor jako [BubbleShapeDetector.detectShape]'s
 *   `onRatioMeasured`) - zavolá se vždy s naměřeným počtem zásahů a výsledkem. Slouží k
 * nasbírání reálné distribuce z běžného čtení (volající zaloguje). Rozhodnutí je záměrně
 * založené na SOUHLASU paralelních linek, ne na prostém podílu zasažených bodů: tenký
 * vodoznak v mezeře nesmí spustit "zeď" (zasáhne typicky jen jednu sondu), ale tenký
 * OBRYS dvou vizuálně samostatných bublin ji najít musí (panelová čára/obrys protne
 * všechny paralelní sondy). Bez reálných dat ze zařízení nejde bezpečně rozhodnout,
 * kterým směrem práh doladit, aniž by se vrátila jedna z dřívějších chyb.
 */
fun hasWallBetween(
    source: PixelSource,
    width: Int,
    height: Int,
    a: RawTextBlock,
    b: RawTextBlock,
    colorDistanceThreshold: Int = 40,
    onWallCheck: (wallHits: Int, totalSamples: Int, hasWall: Boolean) -> Unit = { _, _, _ -> },
): Boolean {
    if (width <= 0 || height <= 0) return false

    val aColor = ringColor(source, width, height, a)
    val bColor = ringColor(source, width, height, b)

    val hOverlapLeft = maxOf(a.leftF, b.leftF)
    val hOverlapRight = minOf(a.rightF, b.rightF)
    val vOverlapTop = maxOf(a.topF, b.topF)
    val vOverlapBottom = minOf(a.bottomF, b.bottomF)

    val probeLines: List<FloatArray> = if (hOverlapRight > hOverlapLeft) {
        // Svislá mezera (dva řádky pod sebou): vedeme 3 paralelní přímky napříč
        // vodorovným překryvem (pokud má aspoň 6 px), jinak jednu středem. Souvislá
        // panelová čára nebo obrys bubliny protne VŠECHNY paralelní přímky, zatímco
        // úzké hrdlo dvouhrbé bubliny nebo lokální vodoznak nechá aspoň jednu volnou.
        val overlapPx = (hOverlapRight - hOverlapLeft) * width
        val (top, bottom) = if (a.topF <= b.topF) a to b else b to a
        val y1 = top.bottomF * height
        val y2 = bottom.topF * height
        val fracs = if (overlapPx >= PARALLEL_WALL_MIN_OVERLAP_PX) PARALLEL_WALL_FRACTIONS else SINGLE_WALL_FRACTION
        fracs.map { f ->
            val x = (hOverlapLeft + (hOverlapRight - hOverlapLeft) * f) * width
            floatArrayOf(x, y1, x, y2)
        }
    } else if (vOverlapBottom > vOverlapTop) {
        // Vodorovná mezera (bloky vedle sebe) - analogicky napříč svislým překryvem.
        val overlapPx = (vOverlapBottom - vOverlapTop) * height
        val (left, right) = if (a.leftF <= b.leftF) a to b else b to a
        val x1 = left.rightF * width
        val x2 = right.leftF * width
        val fracs = if (overlapPx >= PARALLEL_WALL_MIN_OVERLAP_PX) PARALLEL_WALL_FRACTIONS else SINGLE_WALL_FRACTION
        fracs.map { f ->
            val y = (vOverlapTop + (vOverlapBottom - vOverlapTop) * f) * height
            floatArrayOf(x1, y, x2, y)
        }
    } else {
        // Bez jakéhokoli překryvu (diagonální sousedství) - střed-střed.
        listOf(
            floatArrayOf(
                (a.leftF + a.rightF) / 2f * width,
                (a.topF + a.bottomF) / 2f * height,
                (b.leftF + b.rightF) / 2f * width,
                (b.topF + b.bottomF) / 2f * height,
            ),
        )
    }

    // Husté vzorkování v prostředních 70 % mezery (t=0.15..0.85) s krokem ~1.5 px
    // (nejméně 16 vzorků na přímku), aby tenká 2-6 px panelová linka nebo obrys bubliny
    // neproklouzla mezi body (dřív jen 5 pevných bodů, které přeskočily 4 px čáru).
    var totalHits = 0
    var totalSamples = 0
    var linesWithWall = 0
    var maxConsecutiveOnAnyLine = 0
    for (seg in probeLines) {
        val p1x = seg[0]
        val p1y = seg[1]
        val p2x = seg[2]
        val p2y = seg[3]
        val segLenPx = hypot((p2x - p1x).toDouble(), (p2y - p1y).toDouble()).toFloat() * (WALL_T_END - WALL_T_START)
        val samples = maxOf(
            MIN_WALL_SAMPLES_PER_LINE,
            ceil(segLenPx / WALL_SAMPLE_STEP_PX).toInt(),
        ).coerceAtMost(MAX_WALL_SAMPLES_PER_LINE)
        var lineHits = 0
        var run = 0
        var maxRun = 0
        for (i in 0 until samples) {
            val frac = if (samples > 1) i.toFloat() / (samples - 1) else 0.5f
            val t = WALL_T_START + (WALL_T_END - WALL_T_START) * frac
            val x = (p1x + (p2x - p1x) * t).toInt().coerceIn(0, width - 1)
            val y = (p1y + (p2y - p1y) * t).toInt().coerceIn(0, height - 1)
            val c = source.colorAt(x, y)
            val distA = colorDistance(c, aColor)
            val distB = colorDistance(c, bColor)
            if (distA >= colorDistanceThreshold && distB >= colorDistanceThreshold) {
                lineHits++
                run++
                if (run > maxRun) maxRun = run
            } else {
                run = 0
            }
        }
        totalHits += lineHits
        totalSamples += samples
        if (maxRun > maxConsecutiveOnAnyLine) maxConsecutiveOnAnyLine = maxRun
        if (lineHits > 0) linesWithWall++
    }
    // U 3 paralelních přímek je skutečná zeď bariéra napříč CELÝM překryvem (zasáhne
    // všechny 3 přímky). Úzké hrdlo dvouhrbé bubliny nebo lokální vodoznak nechají
    // aspoň jednu přímku čistou. U jediné přímky vyžadujeme souvislý zásah >= 2 bodů.
    val hasWall = if (probeLines.size >= 3) {
        linesWithWall == probeLines.size
    } else {
        maxConsecutiveOnAnyLine >= 2 || totalHits > totalSamples / 2
    }
    onWallCheck(totalHits, totalSamples, hasWall)
    return hasWall
}

private const val WALL_T_START = 0.15f
private const val WALL_T_END = 0.85f
private const val WALL_SAMPLE_STEP_PX = 1.5f
private const val MIN_WALL_SAMPLES_PER_LINE = 16
private const val MAX_WALL_SAMPLES_PER_LINE = 256
private const val PARALLEL_WALL_MIN_OVERLAP_PX = 6f
private val PARALLEL_WALL_FRACTIONS = floatArrayOf(0.30f, 0.50f, 0.70f)
private val SINGLE_WALL_FRACTION = floatArrayOf(0.50f)

/**
 * Druhý, nezávislý zdroj pravdy o hranicích bublin PRO NE-JAPONSKÉ stránky - [BubbleBoxDetector]
 * (YOLO, viz assets/models/NOTICE.md) už se pro japonštinu používal (celobublinový crop pro
 * manga-ocr), teď se stejný výsledek recykluje i tady jako DALŠÍ veto proti [mergeNearbyLines]
 * vedle [hasWallBetween] - žádný nový model.
 *
 * Na rozdíl od plánovaného "sluč a pak rozřízni zpátky" jde tahle korekce PREVENTIVNĚ: místo
 * aby se dva řádky nejdřív spojily do jednoho textového bloku (kde by šlo jen HÁDAT, kde přesně
 * text rozdělit zpátky, protože [mergeNearbyLines] spojený text nedrží rozdělený po
 * jednotlivých řádcích) a pak se řezalo podle YOLO boxů, se sloučení dvou řádků padajících do
 * DVOU RŮZNÝCH YOLO boxů rovnou ZAKÁŽE ve stejném union-find průchodu, kde [hasWallBetween] už
 * dnes zakazuje sloučení přes vizuální "zeď". Výsledek je matematicky stejný (dvě různé bubliny
 * zůstanou dva bloky), ale bez nutnosti dodatečně rozřezávat už spojený řetězec.
 */
internal fun yoloBoxIndexContaining(line: RawTextBlock, boxes: List<DetectedBubbleBox>): Int? {
    val centerX = (line.leftF + line.rightF) / 2f
    val centerY = (line.topF + line.bottomF) / 2f
    for (index in boxes.indices) {
        val box = boxes[index]
        if (centerX in box.leftF..box.rightF && centerY in box.topF..box.bottomF) return index
    }
    return null
}

/**
 * True, když středy [a] a [b] padnou do DVOU RŮZNÝCH YOLO boxů z [boxes] - viz doc komentář
 * [yoloBoxIndexContaining]. Když aspoň jeden z řádků nepadne do ŽÁDNÉHO boxu (YOLO na něj
 * nenašel jistou shodu), nic se nevetuje - výchozí chování zůstává jako dřív (jen
 * [hasWallBetween] rozhoduje), aby nejistý/chybějící YOLO signál nezpůsobil ZBYTEČNÉ rozdělení
 * jinak správně sloučené bubliny.
 */
internal fun linesInDifferentYoloBoxes(a: RawTextBlock, b: RawTextBlock, boxes: List<DetectedBubbleBox>): Boolean {
    if (boxes.isEmpty()) return false
    val boxA = yoloBoxIndexContaining(a, boxes) ?: return false
    val boxB = yoloBoxIndexContaining(b, boxes) ?: return false
    return boxA != boxB
}

/**
 * Sloučení výsledků INVERTOVANÉHO OCR průchodu (bílé písmo na tmavé kresbě) s normálním
 * průchodem. Invertované řádky se přidávají jen tam, kde normální průchod nic použitelného
 * nenašel - doposud to znamenalo potlačit kandidáta KDYKOLIV se překrýval (>= 50% menšího
 * boxu) s jakoukoliv normální řádkou.
 *
 * Produkční díra (F3, audit yaoshenji ch.2): bílý text na tmavém panelu ML Kit v normální
 * polaritě občas přečte jako tečkově-interpunkční šum (`(t.`, `|..`) - hrany tahů vidí,
 * glyfy ne. Taková degenerovaná řádka pak invertovaného kandidáta potlačila, i když ten
 * četl čistě. Nově degenerovaný protějšek nepotlačí a sám ustoupí (z výstupu zmizí).
 * Částečně přečtená CJK řádka (písmena dominují) invertovaného kandidáta potlačit smí -
 * swap by riskoval korupci dobrého čtení; tyhle případy řeší rescue/eskalace, ne dedup.
 *
 * Všechny přidané invertované řádky nesou [RawTextBlock.fromInvertedPass] - provenance
 * se propaguje přes merge chainu a řídí rescue polaritu + vision eskalační trigger.
 */
internal fun mergeInvertedPassLines(
    normal: List<RawTextBlock>,
    inverted: List<RawTextBlock>,
): List<RawTextBlock> {
    if (inverted.isEmpty()) return normal
    val droppedNormals = mutableSetOf<Int>()
    val keptInverted = mutableListOf<RawTextBlock>()
    for (cand in inverted) {
        val tagged = cand.copy(fromInvertedPass = true)
        var bestIdx = -1
        var bestOverlap = 0f
        for (i in normal.indices) {
            if (i in droppedNormals) continue
            val ov = invertedPassOverlap(cand, normal[i])
            if (ov > bestOverlap) {
                bestOverlap = ov
                bestIdx = i
            }
        }
        when {
            bestOverlap < INVERTED_DEDUP_OVERLAP -> keptInverted += tagged
            isDegenerateOcrOutput(normal[bestIdx].text) -> {
                droppedNormals += bestIdx
                keptInverted += tagged
            }
            // jinak: kvalitní normální čtení má přednost, kandidát se potlačí
        }
    }
    return normal.filterIndexed { i, _ -> i !in droppedNormals } + keptInverted
}

/** Prah překryvu pro dedup invertovaných kandidátů - viz [mergeInvertedPassLines]. */
private const val INVERTED_DEDUP_OVERLAP = 0.5f

/** Containment-overlap dvou řádkových boxů (podíl MENŠÍHO boxu pokrytý druhým). */
private fun invertedPassOverlap(a: RawTextBlock, b: RawTextBlock): Float {
    val interW = minOf(a.rightF, b.rightF) - maxOf(a.leftF, b.leftF)
    val interH = minOf(a.bottomF, b.bottomF) - maxOf(a.topF, b.topF)
    if (interW <= 0f || interH <= 0f) return 0f
    val inter = interW * interH
    val areaA = (a.rightF - a.leftF) * (a.bottomF - a.topF)
    val areaB = (b.rightF - b.leftF) * (b.bottomF - b.topF)
    return inter / minOf(areaA, areaB).coerceAtLeast(0.000001f)
}

/**
 * Sloučí bloky, jejichž střed padá do STEJNÉHO detekovaného YOLO boxu - tedy do jedné
 * fyzicky rozpoznané bubliny (viz [yoloBoxIndexContaining]). [mergeNearbyLines] jim
 * sloučení mohlo odmítnout už na geometrii (vertikální mezera nad tolerancí,
 * horizontálně mimo řádek) nebo na [hasWallBetween] (tenká kreslená linie uvnitř jedné
 * bubliny); sdílený YOLO box je pro "jedna bublina" silnější důkaz než obě kontroly
 * dohromady. Bez tohohle se dva bloky pod jedním obrysem překládají separátně - jeden
 * skončí UNTRANSLATED a bublina vyjde napůl anglicky, napůl česky (audit Vagabondu:
 * "MATA-HACHI'S BEEN" + přeložená druhá půlka ve stejné bublině).
 *
 * Bloky, jejichž střed nepadá do ŽÁDNÉHO boxu (YOLO je jistě nenašel), zůstávají
 * netknuté - stejná politika jako u [linesInDifferentYoloBoxes]: chybějící signál
 * nesmí nic rozbít.
 */
internal fun mergeBlocksInSameYoloBox(
    blocks: List<RawTextBlock>,
    boxes: List<DetectedBubbleBox>,
    pageAspectRatio: Float = 1f,
): List<RawTextBlock> {
    if (blocks.size < 2 || boxes.isEmpty()) return blocks
    val safeAspect = if (pageAspectRatio > 0f && pageAspectRatio.isFinite()) pageAspectRatio else 1f
    val boxIndex = blocks.map { yoloBoxIndexContaining(it, boxes) }
    if (boxIndex.all { it == null }) return blocks

    val parent = IntArray(blocks.size) { it }
    fun find(x: Int): Int {
        var r = x
        while (parent[r] != r) r = parent[r]
        var c = x
        while (parent[c] != r) { val next = parent[c]; parent[c] = r; c = next }
        return r
    }
    for (i in blocks.indices) {
        val bi = boxIndex[i] ?: continue
        for (j in i + 1 until blocks.size) {
            if (boxIndex[j] == bi && find(i) != find(j)) parent[find(i)] = find(j)
        }
    }

    return blocks.indices.groupBy { find(it) }.map { (_, idxs) ->
        if (idxs.size == 1) blocks[idxs[0]] else mergeBubbleGroup(idxs.map { blocks[it] }, safeAspect)
    }
}

/**
 * Sloučí ŘÁDKY caption letteringu ležícího přímo na kresbě (mimo všechny YOLO boxy)
 * do jednoho bloku. Typeset captiony ("FOR THE FIRST TIME IN" / "MY LIFE" / "I KILLED
 * SOMEONE") sází každý díl věty jako samostatný řádek pod sebou; když se každý přeloží
 * zvlášť, věta na stránce vychází napůl anglicky, napůl česky (audit Vagabond ch.6:
 * "FOR THE FIRST TIME IN" + "I KILLED SOMEONE" EN vedle "MŮJ ŽIVOT" CS), a navíc
 * izolovaný fragment ("FOR THE") dostane nesmyslný překlad ("v").
 *
 * Bezpečnost: slučují se jen bloky, jejichž střed neleží v ŽÁDNÉM YOLO boxu - text
 * uvnitř bublin už pokryl [mergeBlocksInSameYoloBox] a řádkový merge. Geometrické
 * podmínky jsou konzervativní: vertikálně těsně nad sebou (mezera menší než výška
 * řádků - caption řádky jdou těsně za sebou), zhruba vycentrované na stejnou osu a
 * podobné výšky písma (stejný typeset font). Životní případ "DVĚ cizí repliky
 * náhodou pod sebou" je zde prakticky vyloučený - všechno v bublině je v YOLO boxu
 * a tohle pravidlo se na něj nevztahuje.
 */
internal fun mergeArtCaptionBlocks(
    blocks: List<RawTextBlock>,
    boxes: List<DetectedBubbleBox>,
    noWallBetween: (RawTextBlock, RawTextBlock) -> Boolean = { _, _ -> true },
    pageAspectRatio: Float = 1f,
): List<RawTextBlock> {
    if (blocks.size < 2) return blocks
    val safeAspect = if (pageAspectRatio > 0f && pageAspectRatio.isFinite()) pageAspectRatio else 1f
    val orphans = blocks.withIndex().filter { (_, b) ->
        !b.isVertical && yoloBoxIndexContaining(b, boxes) == null
    }
    if (orphans.size < 2) return blocks

    val parent = IntArray(blocks.size) { it }
    fun find(x: Int): Int {
        var r = x
        while (parent[r] != r) r = parent[r]
        var c = x
        while (parent[c] != r) { val next = parent[c]; parent[c] = r; c = next }
        return r
    }

    for (i in orphans.indices) {
        for (j in i + 1 until orphans.size) {
            val a = orphans[i].value
            val b = orphans[j].value
            val heightA = a.bottomF - a.topF
            val heightB = b.bottomF - b.topF
            val avgHeight = (heightA + heightB) / 2f
            if (avgHeight <= 0f) continue
            // Jiná velikost písma = jiný typeset prvek (nadpis + caption, kredit + text).
            // Poměr menší:vetší výšky - nadpis s 3x větším písmem než caption pod ním
            // se nesmí sloučit jen proto, že sedí na stejné ose.
            if (maxOf(heightA, heightB) > minOf(heightA, heightB) * CAPTION_HEIGHT_RATIO) continue
            val verticalGap = maxOf(0f, maxOf(a.topF, b.topF) - minOf(a.bottomF, b.bottomF))
            if (verticalGap > avgHeight * CAPTION_MAX_GAP_LINES) continue
            // Stejná typeset osa: středy blíž než čtvrtina širšího bloku - captiony
            // se centrovaně sází na osu, dva cizí nápisy se středy skoro nikdy
            // nesetkají. Případ podbarveného caption pruhu (stejné leftF/rightF)
            // kryje i slabý překryv.
            val centerA = (a.leftF + a.rightF) / 2f
            val centerB = (b.leftF + b.rightF) / 2f
            val wider = maxOf(a.rightF - a.leftF, b.rightF - b.leftF)
            val overlap = minOf(a.rightF, b.rightF) - maxOf(a.leftF, b.leftF)
            if (abs(centerA - centerB) > wider * 0.25f && overlap < wider * 0.3f) continue
            // Cerna panelova cara mezi boxy = zed: tri samostatne naracni boxy ve
            // vertikalnim sloupci panelu se bez teto kontroly sloucily do jednoho
            // vysokeho pasu a preklad se vysazel jako sloupec jednoslovnych radku
            // (Chainsaw Man ch.1, strip 273x652). Geometrie osy sama nerozlisi
            // "radky tehoz captionu" od "sousednich boxu v panelovem sloupci".
            if (!noWallBetween(a, b)) continue
            // Vykricnik/otaznik na konci HORNIHO fragmentu = samostatna replika, ne
            // radek captionu - typeset strip ma terminalni interpunkci az na poslednim
            // radku. Roztrousene vykriky na double-spreadu sedi obcas ve volnem sloupci
            // a bez veta se slouci do jednoho obriho bloku: preklad pak vychazi jako
            // gulas napul cesky/napul anglicky v jedne zaplate (Chainsaw Man ch.5 finale:
            // "FUCKIN' RESOLUTION, MURDER THAT IMPURE YET GENUINE! DEVIL! CHAINSAWMAN").
            // Caption strip s bang uprostred radku je vzacny a i kdyby se rozdelil,
            // obe casti se prelozi cele - skoda neumerne mensi nez gulas.
            val upper = if (a.topF <= b.topF) a else b
            if (upper.text.trimEnd().endsWithTerminalBang()) continue
            val ri = find(orphans[i].index)
            val rj = find(orphans[j].index)
            if (ri != rj) parent[ri] = rj
        }
    }

    return blocks.indices.groupBy { find(it) }.map { (_, idxs) ->
        if (idxs.size == 1) blocks[idxs[0]] else mergeBubbleGroup(idxs.map { blocks[it] }, safeAspect)
    }
}


/** Terminalni vykricna interpunkce repliky - toleruje zaverecne uvozovky/zavorky. */
private fun String.endsWithTerminalBang(): Boolean {
    val t = trimEnd()
    for (ch in t.reversed()) {
        when (ch) {
            '!', '?', '‼', '⁉' -> return true
            '"', '\'', ')', ']', '”', '’', '…', '.' -> continue
            else -> return false
        }
    }
    return false
}

/** Viz [mergeArtCaptionBlocks] - caption řádky stejného fontu mají téměř stejnou výšku. */
private const val CAPTION_HEIGHT_RATIO = 1.6f

/** Viz [mergeArtCaptionBlocks] - řádky jednoho captionu jdou těsně za sebou. */
private const val CAPTION_MAX_GAP_LINES = 0.7f

/**
 * Sestaví jeden blok z členů téže bubliny - stejné zásady jako skupinový merge v
 * [mergeNearbyLines] (pořadí řádků, svislé sloupce zprava doleva, průměr výšky řádku),
 * jen členové jsou už SLUČENÉ bloky: lineCount se SČÍTÁ přes členy a nativeLineHeightF
 * je průměr vážený počtem řádků každého člena, ne prostý průměr výšek bloků.
 */
private fun mergeBubbleGroup(members: List<RawTextBlock>, pageAspectRatio: Float = 1f): RawTextBlock {
    val vertical = members.all { it.isVertical }
    val group = if (vertical) {
        members.sortedWith(compareByDescending<RawTextBlock> { it.rightF }.thenBy { it.topF })
    } else {
        members.sortedWith(compareBy({ it.topF }, { it.leftF }))
    }
    val totalLines = group.sumOf { it.lineCount.coerceAtLeast(1) }
    return RawTextBlock(
        text = group.joinToString(" ") { it.text },
        leftF = group.minOf { it.leftF },
        topF = group.minOf { it.topF },
        rightF = group.maxOf { it.rightF },
        bottomF = group.maxOf { it.bottomF },
        lineCount = totalLines,
        isVertical = vertical,
        // nativeLineHeightF == 0f znamená "neznámé" (starý záznam) - do průměru se tehdy
        // dosadí odhad z vlastních boundů člena místo nuly, která by průměr zkreslila dolů.
        nativeLineHeightF = group.fold(0f) { acc, b ->
            val lines = b.lineCount.coerceAtLeast(1)
            val height = when {
                b.nativeLineHeightF > 0f -> b.nativeLineHeightF
                vertical -> (b.rightF - b.leftF) / lines * pageAspectRatio
                else -> (b.bottomF - b.topF) / lines
            }
            acc + height * lines
        } / totalLines,
        fromInvertedPass = group.any { it.fromInvertedPass },
    )
}

/**
 * Pásové okraje (zlomek výšky stránky), kde se hledají přešité webtoon duplicity - viz
 * [dropSliceBoundaryDuplicates]. MUSÍ být aspoň tak široké jako [EDGE_TOUCH_FRACTION]
 * u [findCrossPageMerges]: merger spáruje fragmenty v pásu 5% a oběma zapíše stejný
 * mergedText - kdyby dedup hledal jen v užším pásmu (dřív 3%), fragment v zóně 3-5%
 * měl identický text, ale se sourozencem se nespároval a vykreslil duplicitu (audit
 * TR-1). Dedup pásmo širší než merge je neškodné - stejný text + sloupcový překryv
 * ([SLICE_DUP_MIN_H_OVERLAP]) u opačných okrajů znamená tentýž přeříznutý řádek.
 */
private const val SLICE_EDGE_BAND = EDGE_TOUCH_FRACTION

/** Minimální vodorovný překryv fragmentů na řezu - pod pojistkou proti legálně opakovanému textu u okraje. */
private const val SLICE_DUP_MIN_H_OVERLAP = 0.3f

/**
 * Výsledek [dropSliceBoundaryDuplicates]: bloky aktuální stránky po deduplikaci
 * (poražené fragmenty se NEmažou - označí se [TranslatedBlock.seamCover], aby render
 * přes ně položil záplatu a originální lettering nepřesvítal vedle překladu) +
 * indexy bloků předchozí stránky, které se mají v jejím cache záznamu přepnout na
 * seamCover.
 */
internal data class SliceBoundaryDedup(
    val kept: List<TranslatedBlock>,
    val coveredFromCurrent: List<TranslatedBlock>,
    val coverOnPrevious: Set<Int>,
    /**
     * index bloku předchozí stránky -> sjednocený horizontální dosah dedup-páru
     * (min levého / max pravého okraje obou fragmentů + rezerva). Sedí na VŠECH
     * spárované bloky předchozí stránky - poražené i vítězné - protože krycí
     * výplň obou má pokrýt celý přeříznutý řádek, ne jen vlastní OCR výřez
     * (OCR boxy útržků bývají užší než řádek a kraje písmen pak vykukují).
     */
    val spanOnPrevious: Map<Int, Pair<Float, Float>>,
)

/**
 * Webtoon řezy: bublina protnutá hranicí dvou po sobě jdoucích obrázků se OCR pozná
 * DVAKRÁT - fragment na spodním okraji stránky N a na horním okraji stránky N+1.
 * Každý dostane vlastní překlad a vykreslí se, takže na přešití čtenář vidí tentýž
 * text dvakrát (audit RWS ch.215: "YOU LIKE THE MANS YOU...?" se vykreslilo jako
 * "LÍBÍ SE TI MANS, TY…?" v bublině i znovu přes kresbu pod ní; stejně se zdvojilo
 * "DOSTANOU MALINKATÉ…" přes dvě zvlhlé půlky jedné bubliny).
 *
 * Duplicitu poznáme takto: blok ležící na HORNÍM okraji aktuální stránky
 * (topF < [SLICE_EDGE_BAND]) má na PŘEDCHOZÍ stránce blok na SPODNÍM okraji
 * (bottomF > 1 - SLICE_EDGE_BAND) se stejným normalizovaným originálem A slušným
 * vodorovným překryvem ([SLICE_DUP_MIN_H_OVERLAP] - stejná bublina zůstává ve stejném
 * sloupci; pojistka proti legálně opakovanému textu, co se náhodou trefil do okraje).
 * Chytá i dvojice z [findCrossPageMerges] - applyCrossPageMerges přepíše oběma
 * fragmentům raw.text na stejný spojený, takže se do TranslatedBlock.originalText
 * propíše identický text a tady se spárují znovu, tentokrát na zahození duplicitního
 * VYKRESLENÍ (merger řešil jen kvalitu překladu - oba fragmenty se stejným překladem
 * se vykreslily dvakrát do téže přešité bubliny).
 *
 * Ze dvojice přežije VĚTŠÍ fragment (vyšší box = víc bubliny vidět = přesnější
 * tvar/sazba) a nese překlad; menší dostane seamCover - jeho kopie stejného textu
 * (řezové slicy se v obraze překrývají, textový region existuje na OBou) by jinak
 * ukazovala nepokrytý originál. Když víc fragmentů na hranici sedí na jeden
 * předchozí, vezme se první shoda.
 *
 * Bezpečné pro stránkovaný režim: tam řez bublinu neprotíná a i kdyby blok náhodou
 * seděl u okraje, stejný originál na protějším okraji sousední stránky se v paged
 * komiksu prakticky neobjevuje.
 */
internal fun dropSliceBoundaryDuplicates(
    current: List<TranslatedBlock>,
    previous: List<TranslatedBlock>,
): SliceBoundaryDedup {
    if (current.isEmpty() || previous.isEmpty()) {
        return SliceBoundaryDedup(current, emptyList(), emptySet(), emptyMap())
    }
    val prevBottom = previous.mapIndexedNotNull { i, b ->
        if (!b.isSfx && !b.seamCover && b.bottomF > 1f - SLICE_EDGE_BAND) i to b else null
    }
    if (prevBottom.isEmpty()) return SliceBoundaryDedup(current, emptyList(), emptySet(), emptyMap())

    val coverCurrent = mutableListOf<TranslatedBlock>()
    val coverPrevIdx = mutableSetOf<Int>()
    val spanPrev = mutableMapOf<Int, Pair<Float, Float>>()
    val spanCurrent = mutableMapOf<TranslatedBlock, Pair<Float, Float>>()
    for (cur in current) {
        if (cur.isSfx || cur.seamCover || cur.topF >= SLICE_EDGE_BAND) continue
        if (seamKey(cur.originalText).isEmpty()) continue
        val match = prevBottom.firstOrNull { (i, p) ->
            i !in coverPrevIdx &&
                seamTextMatch(p.originalText, cur.originalText) &&
                horizontalOverlap(p, cur) >= SLICE_DUP_MIN_H_OVERLAP
        }
        if (match == null) {
            // TR-2: prev fragment sdílející text už PROHRÁL souboj o přežití se
            // sourozencem (sedí v coverPrevIdx) - ale pokud nese IDENTICKÝ seamKey,
            // jde o další continuation téže merge skupiny: applyCrossPageMerges
            // zapsal všem fragmentům stejný mergedText, takže bez pokrytí by se
            // tentýž překlad na téhle stránce vykreslil podruhé/navíc. Vyžaduje se
            // plná shoda klíče, ne jen prefix - prefixová shoda s poraženým (který
            // se sám nevykresluje) duplicitu neprokazuje a mohla by skrýt legit text.
            val consumed = prevBottom.firstOrNull { (i, p) ->
                i in coverPrevIdx &&
                    seamKey(p.originalText) == seamKey(cur.originalText) &&
                    horizontalOverlap(p, cur) >= SLICE_DUP_MIN_H_OVERLAP
            } ?: continue
            val span = (
                (minOf(consumed.second.leftF, cur.leftF) - SEAM_SPAN_MARGIN).coerceAtLeast(0f) to
                    (maxOf(consumed.second.rightF, cur.rightF) + SEAM_SPAN_MARGIN).coerceAtMost(1f)
                )
            spanCurrent[cur] = span
            coverCurrent += cur
            continue
        }
        val (pi, p) = match
        // Větší fragment vítězí - oříznutý kousek bubliny stejně sedí hůř. Poražený se
        // NEmaže: označí se seamCover a render přes něj položí jen záplatu (zakryje
        // duplicitní kopii originálního textu na tomhle řezu), text nekreslí.
        //
        // Oběma fragmentům se zapíše sjednocený dosah páru - OCR box útržku pokrývá
        // jen viditelný kousek přeříznutého řádku, takže kraje písmen by pod vlastním
        // boxem zůstaly nekryté (rezerva: písmo na řezu přesahuje OCR box o pár %).
        val span = (
            (minOf(p.leftF, cur.leftF) - SEAM_SPAN_MARGIN).coerceAtLeast(0f) to
                (maxOf(p.rightF, cur.rightF) + SEAM_SPAN_MARGIN).coerceAtMost(1f)
            )
        spanPrev[pi] = span
        spanCurrent[cur] = span
        if (p.bottomF - p.topF >= cur.bottomF - cur.topF) {
            coverCurrent += cur
        } else {
            coverPrevIdx += pi
        }
    }
    val coverSet = coverCurrent.toSet()
    return SliceBoundaryDedup(
        // displayText se čistí jako pojistka: i kdyby render cesta seamCover gate
        // minula, prázdný text se nemá čím vykreslit a prosvítá jen originál -
        // nikdy duplicitní překlad (viz gate hasTranslatableLetters v
        // BubbleOverlayLayer).
        kept = current.map {
            val span = spanCurrent[it]
            when {
                it in coverSet && span != null ->
                    it.copy(seamCover = true, displayText = "", seamSpanLF = span.first, seamSpanRF = span.second)
                it in coverSet -> it.copy(seamCover = true, displayText = "")
                span != null -> it.copy(seamSpanLF = span.first, seamSpanRF = span.second)
                // Stary seamCover z drivejsiho dedupu na cache zaznamu: tahle
                // dvojice se uz nespdruje, ale flag + vyprazdneny displayText by
                // bublinu prekryl navzdy (audit #32). Cistime - text se vraci
                // z translatedText.
                it.seamCover -> it.copy(seamCover = false, displayText = it.translatedText)
                else -> it
            }
        },
        coveredFromCurrent = coverCurrent,
        coverOnPrevious = coverPrevIdx,
        spanOnPrevious = spanPrev,
    )
}

/**
 * Bezpečnostní rezerva kolem sjednoceného dosahu dedup-páru - OCR boxy útržků
 * končí tesně u viditelných pixelů glyfů a antialias okraje + lehce mimo box
 * vyčnívající tahy by jinak zůstaly nekryté.
 */
private const val SEAM_SPAN_MARGIN = 0.06f

/**
 * Klíč pro párování fragmentů na řezu - jen písmena/číslice, malá písmena. OCR obou
 * půlek téže bubliny se liší v interpunkci ("..." vs "…" vs "..?"), mezerách,
 * apostrofech i velikosti písmen; přísná shoda přes [normalizeOriginal] by takovou
 * dvojici propustila a oba fragmenty by se vykreslily - přesně hlášená duplicita.
 */
private fun seamKey(text: String): String =
    text.lowercase().filter { it.isLetterOrDigit() }

/** Kolik znaků musí sdílet kratší klíč, aby prefixová shoda mohla za důkaz duplicity. */
private const val MIN_SEAM_PREFIX = 8

/**
 * Textová shoda fragmentů na řezu: identické klíče, NEBO kratší je prefix delšího -
 * oříznutý fragment přečte jen tu část věty, která na jeho slici zůstala vidět
 * (např. "AND NOW, EVEN THE RES" vs celé "AND NOW, EVEN THE RESIDUAL RECOIL OF...").
 * Bez prefixu by přesně tyhle řezové dvojice proklouzly. Práh [MIN_SEAM_PREFIX]
 * chrání před náhodnou shodou krátkých začátků ("IT WAS" vs "IT WASN'T").
 */
private fun seamTextMatch(a: String, b: String): Boolean {
    val ka = seamKey(a)
    val kb = seamKey(b)
    if (ka.isEmpty() || kb.isEmpty()) return false
    if (ka == kb) return true
    val (shorter, longer) = if (ka.length <= kb.length) ka to kb else kb to ka
    return shorter.length >= MIN_SEAM_PREFIX && longer.startsWith(shorter)
}

/** Vodorovný překryv dvou bloků (IoU jen na ose X) - pro [dropSliceBoundaryDuplicates]. */
private fun horizontalOverlap(a: TranslatedBlock, b: TranslatedBlock): Float {
    val inter = maxOf(0f, minOf(a.rightF, b.rightF) - maxOf(a.leftF, b.leftF))
    val union = maxOf(a.rightF, b.rightF) - minOf(a.leftF, b.leftF)
    return if (union <= 0f) 0f else inter / union
}
