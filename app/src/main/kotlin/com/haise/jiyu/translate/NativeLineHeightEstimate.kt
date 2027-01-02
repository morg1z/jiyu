package com.haise.jiyu.translate

/**
 * Odhad výšky/rozestupu JEDNOHO řádku originálního japonského písma pro celobublinovou
 * manga-ocr cestu.
 *
 * Manga-ocr vrací text celého laloku najednou, takže na rozdíl od ML-Kit line-merge cesty
 * nemá žádnou vlastní řádkovou geometrii. Bez tohoto odhadu zůstávalo
 * [RawTextBlock.nativeLineHeightF] nulové a renderer si velikost překladu odvozoval jen
 * z velikosti bubliny - krátká replika ve velkém laloku pak vyšla zbytečně obří.
 *
 * Primární vodítko jsou ML-Kit řádky, jejichž střed padá do YOLO boxu bubliny: u svislé
 * sazby je modul řádku jejich šířka převedená do jednotek výšky stránky, u vodorodné jejich
 * výška. Když ML Kit nic nenašel, použije se konzervativní geometrický fallback z rámečku
 * písma uvnitř bubliny: menší z rozměrů otisku (po přepočtu šířky do výškových jednotek)
 * dělená počtem řádek/sloupců.
 */
internal fun estimateMangaNativeLineHeightF(
    mlKitLines: List<RawTextBlock>,
    box: DetectedBubbleBox,
    textLeftF: Float,
    textTopF: Float,
    textRightF: Float,
    textBottomF: Float,
    lineCount: Int,
    pageAspectRatio: Float,
): Float {
    val aspect = if (pageAspectRatio.isFinite() && pageAspectRatio > 0f) pageAspectRatio else 1f
    val inside = mlKitLines.filter { line ->
        val centerX = (line.leftF + line.rightF) / 2f
        val centerY = (line.topF + line.bottomF) / 2f
        centerX in box.leftF..box.rightF && centerY in box.topF..box.bottomF
    }
    if (inside.isNotEmpty()) {
        val vertical = inside.count { it.isVertical } * 2 >= inside.size
        val modules = inside.mapNotNull { line ->
            val raw = if (vertical) {
                (line.rightF - line.leftF) * aspect
            } else {
                line.bottomF - line.topF
            }
            raw.takeIf { it.isFinite() && it > 0f }
        }.sorted()
        if (modules.isNotEmpty()) return modules[modules.size / 2]
    }

    val widthInHeightUnits = (textRightF - textLeftF) * aspect
    val height = textBottomF - textTopF
    if (!widthInHeightUnits.isFinite() || !height.isFinite() || widthInHeightUnits <= 0f || height <= 0f) return 0f
    val lines = lineCount.coerceAtLeast(1)
    // Svislý otisk je fyzicky vyšší než širší; modul sloupce je šířka. Vodorodná sazba je
    // širší než vyšší; modul řádku je výška. U čtvercového jednoznakového otisku je volba
    // prakticky stejná, protože lineCount bývá 1.
    val moduleSpan = if (height >= widthInHeightUnits) widthInHeightUnits else height
    return moduleSpan / lines
}
