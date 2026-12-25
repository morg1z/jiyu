package com.haise.jiyu.translate

import android.content.Context
import com.haise.jiyu.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Lokální diagnostický výpis překladu: co OCR přečetlo, jak se bubliny klasifikovaly, který provider
 * odpověděl a co z toho vyšlo. Release build nevypisuje nic do logcatu, takže bez tohohle nešlo dohledat,
 * PROČ je bublina nepřeložená, rozseknutá nebo přeložená slabým modelem (viz uživatelské snímky Vagabonda).
 *
 * Soubor je v `getExternalFilesDir("translation-diagnostics")` (jde stáhnout `adb pull`), zůstává jen v telefonu
 * a je omezený: po překročení [MAX_FILE_BYTES] se starý soubor smaže a začne nový. Zápis nikdy nesmí shodit
 * překlad - každý vstup je obalený v `runCatching`.
 *
 * V release buildu se neukládá nic, z čeho by šlo poznat, co uživatel četl: texty, překlady, kapitola ani adresa
 * stránky (viz [withoutReadingContent]). Záznam vzniká i v anonymním režimu, který po sobě stopy nechávat nemá.
 */
internal object TranslationDiagnostics {

    const val DIRECTORY_NAME = "translation-diagnostics"
    /** Release píše jinam než dřív - starý soubor plný textů se při prvním zápisu smaže. */
    private const val LEGACY_FILE_NAME = "translation.jsonl"
    private val FILE_NAME = if (BuildConfig.DEBUG) LEGACY_FILE_NAME else "translation-metrics.jsonl"
    private const val MAX_FILE_BYTES = 3L * 1024 * 1024

    private val lock = Any()

    /**
     * Který provider (a s jakým výsledkem) odpověděl na jednu dávku bublin.
     * @param model upstream model, který doopravdy odpověděl (proxy ho hlásí v poli "model") -
     *   pozná se tak degradace na záložní model; null u staré proxy nebo on-device cesty.
     */
    fun recordProvider(context: Context, provider: String, total: Int, untranslated: Int, targetLanguage: String, model: String? = null) {
        write(context, JSONObject().apply {
            put("kind", "provider")
            put("provider", provider)
            put("bubbles", total)
            put("untranslated", untranslated)
            put("target", targetLanguage)
            if (model != null) put("model", model)
        })
    }

    /**
     * Konečný stav jedné stránky po celém řetězci providerů a dopřeložení.
     * @param note poznámka pro stránky bez bublin - "ocr_timeout"/"ocr_bitmap_failed"/
     *   "ocr_no_text"/"ocr_empty" (viz [TranslateRepository]); bez ní se prázdná stránka
     *   od chybějícího záznamu (crash) nepozná.
     * @param ocrRawCount kolik textových regionů OCR celkem nahlásilo PŘED čištěním -
     *   "OCR text našel, ale výstup z něj žádný" (audit Vagabondu: vynechané bubliny
     *   jako "THAT'S…"/"STOP.") se jinak od stránky bez textu nepoznaly. Výchozí =
     *   `classified.size` (čištění řádků nemění počet, viz withCleanedOcrText).
     */
    fun recordPage(
        context: Context,
        chapterId: String,
        pageIndex: Int,
        targetLanguage: String,
        classified: List<ClassifiedBubble>,
        blocks: List<TranslatedBlock>,
        note: String? = null,
        ocrRawCount: Int = classified.size,
    ) {
        write(context, JSONObject().apply {
            put("kind", "page")
            put("chapterId", chapterId)
            put("pageIndex", pageIndex)
            put("target", targetLanguage)
            if (note != null) put("note", note)
            // Souhrn pokrytí stránky - odpoví na "kolik z nalezeného textu se doopravdy
            // přeložilo a proč zbytek ne", bez luštění jednotlivých bublin níž.
            put("coverage", JSONObject().apply {
                put("ocrRaw", ocrRawCount)
                put("detected", classified.size)
                put("output", blocks.size)
                put("translated", blocks.count { it.countsTowardTranslationStats() && !it.isArtText && !it.isUntranslated })
                put("sfx", blocks.count { it.isSfx })
                put("sfxTranslated", blocks.count { it.isSfx && it.sfxTranslated && !it.isUntranslated })
                put("artText", blocks.count { it.isArtText })
                put("untranslated", blocks.count { it.countsTowardTranslationStats() && it.isUntranslated })
                put("noLetters", blocks.count { it.countsTowardTranslationStats() && !it.isArtText && !it.isUntranslated && !hasTranslatableLetters(it.displayText) })
                // OCR regiony, ze kterých vubec zadny blok nevysel (dropnuto pred
                // klasifikaci / slouceno bez zbytku) - hlavni "ztraceny obsah" metrika.
                put("dropped", (ocrRawCount - blocks.size).coerceAtLeast(0))
            })
            put("bubbles", JSONArray().apply {
                blocks.forEachIndexed { i, block ->
                    val c = classified.getOrNull(i).takeIf { classified.size == blocks.size }
                    put(JSONObject().apply {
                        put("original", block.originalText)
                        put("translated", block.translatedText)
                        put("untranslated", block.isUntranslated)
                        put("sfx", block.isSfx)
                        if (block.sfxTranslated) put("sfxTranslated", true)
                        // Proc se bublina nevykresli (sfx/untranslated/no_letters) - stejny
                        // predikat jako BubbleOverlayLayer, takze "chybejici bublina" se z
                        // logu pozna rovnou bez dohadovani (viz audit - vynechane repliky).
                        // art_lettering aproximace: render ještě zkusí recovery obrysu
                        // (viz recoverBubble) a záplatu pozadí - blok se vykreslí, když
                        // jedno z nich vyjde; skip znamená jen "bez obou je mimo hru".
                        // Tenhle záznam je o statických flag bloku, ne o výsledku recovery.
                        bubbleSkipReason(block.isPreservedSfx(), block.isUntranslated, hasTranslatableLetters(block.displayText), block.isArtText, artLettering = block.shape == null && !block.bgUniform)
                            ?.let { put("skip", it) }
                        put("box", JSONArray(listOf(block.leftF, block.topF, block.rightF, block.bottomF)))
                        put("hasShape", block.shape != null)
                        // Geometrie detekovaného tvaru (minL/minY/maxR/maxY + počet řádků)
                        // - v kombinaci s textovým boxem umí offline replay přesně rozhodnout,
                        // který degenerate-check v dropDegenerateShape měl/neměl střelit
                        // (audit yaoshenji ch.2 str.6: strip 0.28x0.99 se dostal do renderu
                        // přes všechny pojistky a mechanismus byl bez geometrie nezjistitelný).
                        block.shape?.let { shape ->
                            put("shapeBox", JSONArray(listOf(
                                shape.minOf { it.leftF }, shape.minOf { it.yF },
                                shape.maxOf { it.rightF }, shape.maxOf { it.yF },
                            )))
                            put("shapeRows", shape.size)
                        }
                        // Forenzní stopa překladu (viz TranslatedBlock.translationSource a spol.) -
                        // bez ní se z produkce nedá poznat, který lane přeložil a proč je blok
                        // nepřeložený (lint/review/marker), což blokuje opravy lintu a chainy.
                        block.translationSource?.let { put("src", it) }
                        block.untranslatedReason?.let { put("untransReason", it) }
                        block.lintFlaggedTokens?.let { put("lintTokens", it) }
                        if (block.repairAttempts > 0) put("repair", block.repairAttempts)
                        put("bgUniform", block.bgUniform)
                        // Barva pozadí, kterou renderer pod bublinu maluje - pro dohledání
                        // černě vyplněných výbuchů a bílých titulků na černém panelu.
                        put("bgArgb", block.bgColorArgb)
                        put("bgArgbBottom", block.bgColorBottomArgb)
                        put("lineCount", block.lineCount)
                        put("nativeLineHeightF", block.nativeLineHeightF.toDouble())
                        if (c != null) {
                            put("sizeTag", c.sizeTag.name)
                            put("type", c.bubbleType.name)
                        }
                    })
                }
            })
        })
    }

    /**
     * Autoritativní záznam, jak se stránka DOOPRAVDY vykreslila (kind="render_page") -
     * psaný až po dořešení záplat a obnovy obrysů při zobrazení, takže na rozdíl od
     * "page" záznamu zná skutečný výsledek každé bubliny, ne statickou aproximaci.
     *
     * Vzniklo kvůli nahlášeným bílým plackám přes kresbu ("THE BATTLE OF SEKIGAHARA"):
     * ze statických flagů (`shape == null && !bgUniform`) nešlo poznat, jestli lettering
     * nakonec dostal záplatu, obnovený obrys, nebo se přeskočil - a proč (záplata může
     * chybět kvůli nenačtené bitmapě, obřímu boxu, degenerované masce...). Tady je každý
     * blok s přesným módem vykreslení a stavem patch/recovery včetně důvodů zamítnutí.
     *
     * Duplicitní záznamy (scroll tam-zpět po stejné stránce se stejným obsahem) se
     * vynechávají - klíč = pageUrl + obsah bloků.
     */
    fun recordRender(
        context: Context,
        pageUrl: String,
        pageIndex: Int,
        positioned: List<PositionedTranslationBlock>,
        fixes: Map<Int, BubbleOverlayFix>,
        sfxMode: SfxTranslationMode = SfxTranslationMode.DEFAULT,
        artTextMode: ArtTextTranslationMode = ArtTextTranslationMode.DEFAULT,
    ) {
        // Klíč = URL + režimy + obsah bloků. String.hashCode() tady NE - dvě různé bubliny
        // se stejným hashem by se sloučily a druhá stránka by se do logu
        // nedostala (není to hypotetické - dedupe key má jen ~32 bitů entropie).
        val dedupeKey = "$pageUrl#${sfxMode.key}:${artTextMode.key}#" + positioned.joinToString("|") {
            "${it.block.originalText}:${it.block.bgUniform}:${it.block.shape != null}:${it.block.sfxTranslated}"
        }
        synchronized(lock) {
            if (!recentRenderKeys.add(dedupeKey)) return
            while (recentRenderKeys.size > 64) recentRenderKeys.remove(recentRenderKeys.first())
        }
        val decisions = positioned.indices.map { i ->
            renderDecision(positioned[i].block, fixes[i], sfxMode, artTextMode)
        }
        write(context, JSONObject().apply {
            put("kind", "render_page")
            put("pageIndex", pageIndex)
            put("pageUrl", pageUrl)
            put("sfxMode", sfxMode.key)
            put("artTextMode", artTextMode.key)
            put("coverage", JSONObject().apply {
                put("rendered", decisions.count { it !is BlockRenderDecision.Skip })
                put("annotated", decisions.count { it is BlockRenderDecision.RenderAnnotation })
                put("skipped", decisions.count { it is BlockRenderDecision.Skip })
                put("patchesBuilt", fixes.values.count { it.patchState == PatchState.BUILT })
                put("patchesPlanned", fixes.values.count { it.patchState != PatchState.NOT_PLANNED })
                put("recoveryAttempted", fixes.values.count { it.recoveryState != RecoveryState.NOT_CANDIDATE })
                put("recovered", fixes.values.count { it.recoveryState == RecoveryState.RECOVERED })
            })
            put("bubbles", JSONArray().apply {
                positioned.forEachIndexed { i, pos ->
                    val b = pos.block
                    val fix = fixes[i]
                    val decision = decisions[i]
                    put(JSONObject().apply {
                        put("i", i)
                        put("original", b.originalText)
                        put("display", b.displayText)
                        when (decision) {
                            is BlockRenderDecision.Skip -> put("skip", decision.reason)
                            BlockRenderDecision.SeamCover -> put("mode", "seam_cover")
                            BlockRenderDecision.RenderAnnotation -> put("mode", "annotation")
                            BlockRenderDecision.RenderInPlace -> put(
                                "mode",
                                bubbleRenderMode(
                                    hasShape = b.shape != null,
                                    bgUniform = b.bgUniform,
                                    hasPatch = fix?.patch != null,
                                    hasRecoveredShape = fix?.recovered != null,
                                    recoveredPatch = fix?.patch != null,
                                ),
                            )
                        }
                        put("hasShape", b.shape != null)
                        // Post-drop geometrie tvaru při renderu - porovnání se shapeBox z
                        // kind="page" záznamu (OCR-time) prozradí, jestli dropDegenerateShape
                        // tvar zahodil, případně jestli se geometrie mezi stagemi změnila.
                        b.shape?.let { shape ->
                            put("shapeBox", JSONArray(listOf(
                                shape.minOf { it.leftF }, shape.minOf { it.yF },
                                shape.maxOf { it.rightF }, shape.maxOf { it.yF },
                            )))
                            put("shapeRows", shape.size)
                        }
                        put("bgUniform", b.bgUniform)
                        if (fix != null) {
                            put("patchState", fix.patchState.name)
                            if (fix.patchWidthPx > 0) put("patchPx", "${fix.patchWidthPx}x${fix.patchHeightPx}")
                            if (fix.textArgb != null) put("textArgb", fix.textArgb)
                            if (fix.recoveryState != RecoveryState.NOT_CANDIDATE) put("recovery", fix.recoveryState.name)
                            if (fix.recoveryReject != null) put("recoveryReject", fix.recoveryReject)
                        }
                        put("box", JSONArray(listOf(pos.leftF, pos.minTopF, pos.rightF, pos.maxBottomF)))
                    })
                }
            })
        })
    }

    /**
     * Skutečný render verdikt PŘI VYKRESLOVÁNÍ - sdílí jedinou politiku
     * [decideBlockPresentation] s `BubbleOverlayLayer`, takže logy a obrazovka
     * nemohou nikdy říkat dvě různé věci.
     */
    private fun renderDecision(
        block: TranslatedBlock,
        fix: BubbleOverlayFix?,
        sfxMode: SfxTranslationMode,
        artTextMode: ArtTextTranslationMode,
    ): BlockRenderDecision = decideBlockPresentation(
        block = block,
        sfxMode = sfxMode,
        artTextMode = artTextMode,
        hasRecoveredShape = fix?.recovered != null,
        hasPatch = fix?.patch != null,
        patchAttemptFailed = fix?.patchState?.isFailedPatchAttempt() == true,
        awaitingRecoveryCheck = false,
    )

    /** Klíče nedávno zaznamenaných render stránek - dedup scroll tam-zpět (viz recordRender). */
    private val recentRenderKeys = LinkedHashSet<String>()

    /**
     * Souhrn po dokonceni CELE kapitoly (viz TranslateRepository.translateChapter) -
     * jeden radek na kapitolu pro rychly "kolik procent textu se prelozilo" pohled,
     * misto sčítání po jednotlivých "page" záznamech.
     */
    fun recordChapter(
        context: Context,
        chapterId: String,
        targetLanguage: String,
        pages: Int,
        bubbles: Int,
        translated: Int,
        sfx: Int,
        untranslated: Int,
    ) {
        write(context, JSONObject().apply {
            put("kind", "chapter")
            put("chapterId", chapterId)
            put("target", targetLanguage)
            put("pages", pages)
            put("bubbles", bubbles)
            put("translated", translated)
            put("sfx", sfx)
            put("untranslated", untranslated)
        })
    }

    private fun write(context: Context, entry: JSONObject) {
        runCatching {
            val dir = context.getExternalFilesDir(DIRECTORY_NAME) ?: return
            val record = if (BuildConfig.DEBUG) entry else entry.withoutReadingContent()
            record.put("t", System.currentTimeMillis())
            synchronized(lock) {
                dir.mkdirs()
                if (!BuildConfig.DEBUG) File(dir, LEGACY_FILE_NAME).delete()
                val file = File(dir, FILE_NAME)
                if (file.length() > MAX_FILE_BYTES) file.delete()
                file.appendText(record.toString() + "\n")
            }
        }
    }
}

private val READING_CONTENT_KEYS = setOf("original", "translated", "display", "lintTokens", "chapterId", "pageUrl")

/** Kopie záznamu bez textů a bez údajů o tom, co se četlo - zůstanou jen počty, geometrie a důvody rozhodnutí. */
internal fun JSONObject.withoutReadingContent(): JSONObject {
    val copy = JSONObject()
    for (key in keys()) {
        // "translated" je v souhrnech počet - maže se jen text.
        val value = get(key)
        if (key in READING_CONTENT_KEYS && value !is Number) continue
        copy.put(key, scrub(value))
    }
    return copy
}

private fun scrub(value: Any): Any = when (value) {
    is JSONObject -> value.withoutReadingContent()
    is JSONArray -> JSONArray().apply { for (i in 0 until value.length()) put(scrub(value.get(i))) }
    else -> value
}
