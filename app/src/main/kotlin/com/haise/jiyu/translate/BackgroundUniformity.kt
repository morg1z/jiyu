package com.haise.jiyu.translate

import kotlin.math.abs

/**
 * Je navzorkované okolí textu JEDNOLITÉ pozadí (skutečná nakreslená bublina), nebo pestrá
 * kresba (text vysázený přímo do obrázku)?
 *
 * Rozhoduje to o tom, čím se originál zakryje: jednolité pozadí dostane plnou výplň, která
 * text spolehlivě přemaluje, kdežto pestré dostane ZÁPLATU, která zakrývá jen tahy písmen a
 * zbytek kresby nechává prosvítat (viz [buildTextPatch] a [patchPlan]).
 *
 * Extrahováno z [OcrEngine] do čisté funkce, aby to šlo testovat bez Bitmapy a Androidu -
 * stejný důvod jako u [mergeNearbyLines] nebo [ReadingOrder].
 *
 * ## Rozhoduje NEJVĚTŠÍ odchylka - a odlehlé vzorky se ZÁMĚRNĚ neignorují
 * Tohle už jednou ustoupilo percentilu a byla to chyba, kterou je potřeba mít zapsanou, aby
 * ji nikdo neudělal podruhé.
 *
 * Motiv byl rozumný: prstenec se vzorkuje jen pár pixelů od OCR boxu (viz [OcrEngine]) a ten
 * box občas kraj písmene ořízne, takže vzorek padne rovnou na tah písma. Změřeno na zařízení
 * (PunctuationBlockProbeTest): replika "SURVIVOR..." uprostřed čistě BÍLÉ bubliny vyšla jako
 * `bgUniform=false` a dostala záplatu, která z principu nedočistí všechno - odtud hlášené
 * zbytky originálu pod přeloženým textem. Podmínka proto začala brát 85. percentil odchylek,
 * aby hrst vzorků na písmenu verdikt nepřehodila.
 *
 * Rozbilo to přesně to, kvůli čemu celá záplata vznikla. Vodovková bitevní scéna z Vagabonda
 * je barevně DOCELA jednotná: většina prstence padne do tolerance a mimo ni je jen menšina
 * (kmen stromu, tmavý terén pod popiskem). S percentilem tedy prošla jako "jednolité pozadí",
 * dostala plnou výplň - a přes kresbu se rozlila placka. Uživatel to hlásil okamžitě a
 * doslova: původní vykreslení bylo o dost lepší.
 *
 * Podstatné je, PROČ to nejde doladit jinou mezí: z pouhých vzorků je "pár odlehlých tmavých
 * hodnot" **nerozlišitelné** mezi tahem písmene a tmavým detailem kresby. Percentil tedy
 * nemůže být ten mechanismus, ať dostane jakýkoliv práh. Kdo bude chtít zbytky originálu
 * v bublině dořešit, musí sáhnout jinam - typicky na to, KDE se prstenec vzorkuje, aby na
 * písmeno nesahal vůbec (OCR box je jen aproximace otisku, viz [buildTextPatch]) - a musí to
 * změřit na skutečné stránce, ne na syntetické replice.
 *
 * Cena, kterou tahle přísnost stojí, je známá a vědomě přijatá: v bublině může pod překladem
 * zůstat drobný zbytek originálu. Placka přes kresbu je horší.
 */
internal fun isBackgroundUniform(
    samples: List<IntArray>,
    threshold: Int = UNIFORM_COLOR_THRESHOLD,
    maxGradientDelta: Int = GRADIENT_LUMINANCE_DELTA_THRESHOLD,
): Boolean {
    if (samples.size < 2) return true

    val avgR = samples.sumOf { it[0] } / samples.size
    val avgG = samples.sumOf { it[1] } / samples.size
    val avgB = samples.sumOf { it[2] } / samples.size

    // Stačí JEDINÝ vzorek mimo toleranci - viz komentář výše k tomu, proč se odlehlé hodnoty
    // nesmí odfiltrovat.
    val withinTolerance = samples.all { s ->
        maxOf(abs(s[0] - avgR), abs(s[1] - avgG), abs(s[2] - avgB)) <= threshold
    }
    if (!withinTolerance) return false

    // Hladký monotónní gradient (např. tmavý->bílý přechod přes panel v Solo Leveling)
    // se vejde do ±30 odchylky od celkového průměru, ale vykreslený jako jednolitá placka
    // vytvoří ostrý šedý pruh. Porovnání průměrného jasu první a druhé poloviny vzorků
    // (top vs bottom prstence) ho spolehlivě odmítne a pošle na inpainting.
    if (samples.size >= 4) {
        val mid = samples.size / 2
        val firstHalf = samples.subList(0, mid)
        val secondHalf = samples.subList(mid, samples.size)
        if (hasDirectionalGradient(firstHalf, secondHalf, maxGradientDelta)) return false
    }
    return true
}

/**
 * Směrová kontrola jednolitosti prstence: vedle celkové odchylky hlídá jak svislý
 * (horní vs dolní strana), tak vodorovný (levá vs pravá strana) gradient. Hladké
 * přechody v kresbě tak padnou na inpainting místo jednolité placky.
 *
 * Kontrakt volajícího (viz [OcrEngine.sampleBackgroundColor]): top/bottom dohromady
 * tvoří disjunktní rozpad VŠECH vzorků prstence podle Y polohy; left/right jsou
 * překryvné pohledy na stejné vzorky podle X polohy. Proto celková kontrola nad
 * `top + bottom` žádný boční vzorek neztratí.
 */
internal fun isBackgroundUniformDirectional(
    topSamples: List<IntArray>,
    bottomSamples: List<IntArray>,
    leftSamples: List<IntArray>,
    rightSamples: List<IntArray>,
    threshold: Int = UNIFORM_COLOR_THRESHOLD,
    maxGradientDelta: Int = GRADIENT_LUMINANCE_DELTA_THRESHOLD,
): Boolean {
    val all = ArrayList<IntArray>(topSamples.size + bottomSamples.size)
    all.addAll(topSamples)
    all.addAll(bottomSamples)
    if (!isBackgroundUniform(all, threshold, maxGradientDelta)) return false
    if (topSamples.isNotEmpty() && bottomSamples.isNotEmpty() &&
        hasDirectionalGradient(topSamples, bottomSamples, maxGradientDelta)
    ) {
        return false
    }
    if (leftSamples.isNotEmpty() && rightSamples.isNotEmpty() &&
        hasDirectionalGradient(leftSamples, rightSamples, maxGradientDelta)
    ) {
        return false
    }
    return true
}

private fun hasDirectionalGradient(
    sideA: List<IntArray>,
    sideB: List<IntArray>,
    maxGradientDelta: Int,
): Boolean {
    val lumA = sideA.sumOf { s -> (299 * s[0] + 587 * s[1] + 114 * s[2]) / 1000.0 } / sideA.size
    val lumB = sideB.sumOf { s -> (299 * s[0] + 587 * s[1] + 114 * s[2]) / 1000.0 } / sideB.size
    if (abs(lumA - lumB) > maxGradientDelta) return true

    val rA = sideA.sumOf { it[0] } / sideA.size
    val gA = sideA.sumOf { it[1] } / sideA.size
    val bA = sideA.sumOf { it[2] } / sideA.size
    val rB = sideB.sumOf { it[0] } / sideB.size
    val gB = sideB.sumOf { it[1] } / sideB.size
    val bB = sideB.sumOf { it[2] } / sideB.size
    val channelCap = maxGradientDelta + GRADIENT_CHANNEL_EXTRA_MARGIN
    return maxOf(abs(rA - rB), abs(gA - gB), abs(bA - bB)) > channelCap
}

/**
 * Kolik smí být rozdíl mezi vzorkem a průměrem, aby ještě šlo o tutéž barvu pozadí.
 * ±30 je záměrný kompromis: papírové zrno/JPEG artefakty projdou, ale celkový 60úrovňový
 * rozptyl už nevznikne jednolitou plackou přes stínovaný panel (dřívějších ±45 pouštělo
 * až 90 úrovní).
 */
internal const val UNIFORM_COLOR_THRESHOLD = 30

/** Maximální rozdíl průměrného jasu mezi protilehlými stranami prstence (top/bottom, left/right). */
internal const val GRADIENT_LUMINANCE_DELTA_THRESHOLD = 22

private const val GRADIENT_CHANNEL_EXTRA_MARGIN = 6
