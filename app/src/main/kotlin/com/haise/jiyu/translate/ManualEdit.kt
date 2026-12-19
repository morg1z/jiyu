package com.haise.jiyu.translate

/**
 * Identita ručně opravené bubliny napříč přepočty překladu.
 *
 * Ne pořadí bloku - OCR může příště najít jiný počet bublin a indexy se posunou, takže by se
 * oprava naparovala na cizí text. Identitou je PŮVODNÍ text bubliny: vzniká rozpoznáním pořád
 * stejného obrázku, takže je ze všeho dostupného nejstabilnější.
 *
 * Text se před porovnáním normalizuje - OCR mezi běhy kolísá v mezerách a zalomení řádků
 * (dvouřádková bublina se přečte jednou jako "AB\nCD", podruhé jako "AB CD"), což je rozdíl,
 * který o jinou bublinu nejde. Velikost písmen se ZACHOVÁVÁ: "NE." a "ne." můžou být dvě
 * různé bubliny na téže stránce.
 *
 * Součástí identity je i CÍLOVÝ jazyk překladu (audit TR-5): česká oprava nesmí
 * překrýt anglický přepočet téže bubliny - "HELLO"->"Ahoj" by se jinak aplikovalo
 * i na EN stránku, kde měl zůstat strojový překlad.
 */
fun manualEditId(chapterId: String, pageIndex: Int, targetLanguage: String, originalText: String): String =
    "$chapterId::$pageIndex::$targetLanguage::${normalizeOriginal(originalText)}"

/**
 * Geometry/ordinal-aware varianta [manualEditId] (JIYU-06). Dve bubliny se stejnym textem
 * na jedne strance by bez diskriminatoru produkovaly stejny primary key a druha oprava by
 * prepisala prvni - proto pozice/ordinal jako suffix id. Skutecna data pro parovani nesou
 * sloupce entity (centerX/centerY/occurrenceOrdinal), suffix je tu jen pro unikatnost klice;
 * kvantizace na 0.001 stranky - dve ruzne bubliny se nikdy nepriblizi na 0.1 % stranky,
 * takze kolize z kvantizace nehrozi. Pozice se NEzasifrovava pred text - zustava suffix,
 * aby relinkChapter prefix-strip fungoval stejne jako u legacy formatu.
 */
fun manualEditIdAware(
    chapterId: String,
    pageIndex: Int,
    targetLanguage: String,
    originalText: String,
    centerX: Float?,
    centerY: Float?,
    occurrenceOrdinal: Int?,
): String {
    val base = manualEditId(chapterId, pageIndex, targetLanguage, originalText)
    return when {
        centerX != null && centerY != null ->
            "$base::g${(centerX * 1000).toInt()}x${(centerY * 1000).toInt()}"
        occurrenceOrdinal != null -> "$base::o$occurrenceOrdinal"
        else -> base
    }
}

/** Sjednotí mezery a zalomení - viz [manualEditId]. */
internal fun normalizeOriginal(text: String): String =
    text.trim().replace(Regex("\\s+"), " ")


// ── Geometry/ordinal-aware párování (JIYU-06) ─────────────────────────────────

/**
 * Jeden uložený ruční edit tak, jak je potřeba pro párování - pozice bubliny
 * (relativní střed 0..1) u manga bublin, occurrence ordinal u novel odstavců.
 *
 * centerX/centerY null = LEGACY záznam z doby před geometrickou identitou. Ten se
 * naparuje JEN když je jeho text na stránce unikátní - u duplicit by se nechal jen
 * hádat, kterou bublinu uživatel myslel, a migrace nesmí potichu přiřadit opravu
 * špatné replice (akceptační kritérium JIYU-06).
 */
data class ManualEditMatch(
    val originalText: String,
    val text: String,
    val centerX: Float? = null,
    val centerY: Float? = null,
    val occurrenceOrdinal: Int? = null,
    val offsetXDp: Float? = null,
    val offsetYDp: Float? = null,
)

/** Maximální vzdálenost středů (v relativních souřadnicích stránky), při které se
 *  uložená pozice ještě páruje s kandidátem. OCR mezi verzemi pipeline u stejného
 *  obrázku driftuje typicky v jednotkách procent; 0.15 pokryje i velké driftění,
 *  ale dvě Sousední bubliny se stejným textem (typicky 0.2+ stránky od sebe)
 *  nespojí. */
internal const val MANUAL_EDIT_MATCH_THRESHOLD = 0.15f

/**
 * Geometry/ordinal-aware náhrada [applyManualEdits] (JIYU-06).
 *
 * Původní párování čistě podle textu přepsalo opravou VŠECHNY bloky se stejným
 * originálním textem na stránce - u duplicitních replik ("...", "Eh?", sfx), které
 * jsou v manze běžné, tak edit jedné bubliny přepsal i ty ostatní a dvě nezávislé
 * opravy vůbec nešly uložit (kolize primárního klíče).
 *
 * Algoritmus:
 * 1. Edity s pozicí se naparují na nejbližší nepřiřazený blok se stejným textem
 *    v okruhu [matchThreshold] - geometrie je stabilní napříč OCR přepočty (stejný
 *    obrázek -> stejné boxy s drobným driftem), na rozdíl od indexu/ordinálu, který
 *    se rozbije při změně detekce.
 * 2. Edity s occurrence ordinálem (novely - pozice neexistuje, ale zdrojový text je
 *    deterministický) se naparují na N-tý výskyt téhož textu.
 * 3. Legacy edity bez pozice i ordinálu se naparují JEN při unikátním textu na
 *    stránce - u duplicit zůstávají dormannti, nikdy se nepřiřadí naslepo.
 * 4. Přiřazení je 1:1 - jeden blok nikdy nedostane dvě opravy a jedna oprava
 *    nikdy nepřepíše dva bloky.
 *
 * @return bloky s aplikovanými opravami textu i ručních posunů (jeden průchod).
 */
fun applyManualEditsAware(
    blocks: List<TranslatedBlock>,
    edits: List<ManualEditMatch>,
    matchThreshold: Float = MANUAL_EDIT_MATCH_THRESHOLD,
): List<TranslatedBlock> {
    if (edits.isEmpty()) return blocks

    // Kandidati: normalizovany text -> indexy bloku (v poradi stranky).
    val candidatesByText = mutableMapOf<String, MutableList<Int>>()
    blocks.forEachIndexed { i, block ->
        candidatesByText.getOrPut(normalizeOriginal(block.originalText)) { mutableListOf() }.add(i)
    }
    val claimed = BooleanArray(blocks.size)
    // Vysledne prirazeni: index bloku -> edit
    val assignment = mutableMapOf<Int, ManualEditMatch>()

    // 1) pozicni edity - nejblizsi nepřiřazeny kandidat v okruhu
    edits.filter { it.centerX != null && it.centerY != null }.forEach { edit ->
        val candidates = candidatesByText[normalizeOriginal(edit.originalText)] ?: return@forEach
        var bestIdx = -1
        var bestDist = Float.MAX_VALUE
        for (idx in candidates) {
            if (claimed[idx]) continue
            val block = blocks[idx]
            val bx = (block.leftF + block.rightF) / 2f
            val by = (block.topF + block.bottomF) / 2f
            val dx = bx - edit.centerX!!
            val dy = by - edit.centerY!!
            val dist = dx * dx + dy * dy
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = idx
            }
        }
        if (bestIdx >= 0 && bestDist <= matchThreshold * matchThreshold) {
            claimed[bestIdx] = true
            assignment[bestIdx] = edit
        }
    }

    // 2) ordinalni edity - Nty vyskyt tehoz textu v PLNE sekvenci (viz novel varianta -
    // ordinal je absolutni pozice, ne index mezi neobsazenymi)
    edits.filter { it.centerX == null && it.occurrenceOrdinal != null }.forEach { edit ->
        val candidates = candidatesByText[normalizeOriginal(edit.originalText)] ?: return@forEach
        val target = candidates.getOrNull(edit.occurrenceOrdinal!!) ?: return@forEach
        if (claimed[target]) return@forEach
        claimed[target] = true
        assignment[target] = edit
    }

    // 3) legacy edity - jen unikatni text na strance (migracni bezpeci)
    edits.filter { it.centerX == null && it.occurrenceOrdinal == null }.forEach { edit ->
        val candidates = candidatesByText[normalizeOriginal(edit.originalText)] ?: return@forEach
        if (candidates.size != 1) return@forEach
        val idx = candidates[0]
        if (claimed[idx]) return@forEach
        claimed[idx] = true
        assignment[idx] = edit
    }

    if (assignment.isEmpty()) return blocks
    return blocks.mapIndexed { i, block ->
        val edit = assignment[i] ?: return@mapIndexed block
        block.copy(
            translatedText = edit.text,
            displayText = edit.text,
            isUntranslated = false,
            offsetXDp = edit.offsetXDp ?: block.offsetXDp,
            offsetYDp = edit.offsetYDp ?: block.offsetYDp,
        )
    }
}

/**
 * Novel varianta s occurrence ordinály (JIYU-06). Odstavce nemaji geometrii, ale
 * zdrojovy text novel je deterministicky (parser, ne OCR), takze ordinal vyskytu
 * tehoz textu je stabilni identita - na rozdil od manga bublin.
 *
 * Pravidla: ordinalni edit se naparuje na Nty vyskyt tehoz textu; legacy edit
 * (bez ordinálu) jen pri unikátním textu; pri nesouladu poctu odstavcu se nic
 * nemení (stejny princip jako driv - indexy uz bezpecne neodpovidaji).
 */
fun applyManualEditsToNovelParagraphsAware(
    translatedParagraphs: List<String>,
    originalParagraphs: List<String>,
    edits: List<ManualEditMatch>,
): List<String> {
    if (edits.isEmpty() || translatedParagraphs.size != originalParagraphs.size) return translatedParagraphs

    // indexy odstavcu podle normalizovaneho textu
    val candidatesByText = mutableMapOf<String, MutableList<Int>>()
    originalParagraphs.forEachIndexed { i, orig ->
        candidatesByText.getOrPut(normalizeOriginal(orig)) { mutableListOf() }.add(i)
    }
    val claimed = BooleanArray(originalParagraphs.size)
    val assignment = mutableMapOf<Int, String>()

    edits.filter { it.occurrenceOrdinal != null }.forEach { edit ->
        val candidates = candidatesByText[normalizeOriginal(edit.originalText)] ?: return@forEach
        // Ordinal je ABSOLUTNI pozice v poradi dokumentu, ne index mezi neobsazenymi -
        // dvojice editu tehoz textu ma z PK unikatni ordinaly, takze se o cil nikdy
        // neperou a filtrovani obsazenych by jen zavedlo zavislost na poradi editu
        // (ordinal-1 pred ordinal-2 by posunul vysledek = flaky chyba podle DB poradi).
        val target = candidates.getOrNull(edit.occurrenceOrdinal!!) ?: return@forEach
        claimed[target] = true
        assignment[target] = edit.text
    }
    edits.filter { it.occurrenceOrdinal == null }.forEach { edit ->
        val candidates = candidatesByText[normalizeOriginal(edit.originalText)] ?: return@forEach
        if (candidates.size != 1) return@forEach
        val idx = candidates[0]
        if (claimed[idx]) return@forEach
        claimed[idx] = true
        assignment[idx] = edit.text
    }

    if (assignment.isEmpty()) return translatedParagraphs
    return translatedParagraphs.mapIndexed { i, translated -> assignment[i] ?: translated }
}

/**
 * Spocita occurrence ordinal daneho textu v seznamu - kolikaty vyskyt tehoz
 * (normalizovaneho) textu [target] je, pocitano od 0. -1 kdyz v seznamu neni.
 * Pouziva se pri ukladani novel editu (viz ReaderViewModel).
 */
fun occurrenceOrdinalOf(paragraphs: List<String>, targetIndex: Int): Int {
    if (targetIndex !in paragraphs.indices) return -1
    val target = normalizeOriginal(paragraphs[targetIndex])
    var ordinal = -1
    var seen = -1
    for (i in paragraphs.indices) {
        if (normalizeOriginal(paragraphs[i]) == target) {
            seen++
            if (i == targetIndex) {
                ordinal = seen
                break
            }
        }
    }
    return ordinal
}
