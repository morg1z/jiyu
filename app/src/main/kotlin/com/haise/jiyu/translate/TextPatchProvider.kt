package com.haise.jiyu.translate

import android.graphics.Bitmap
import android.util.Log
import android.util.LruCache
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.ui.reader.CropFractions
import com.haise.jiyu.util.report
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Co si render připravil pro jednu bublinu nad rámec dat z překladu:
 *
 * - [patch] = záplata pozadí pro text ležící přímo na kresbě (viz [buildTextPatch]),
 * - [textArgb] = jádrová barva původního písma v záplatě (viz meanTextArgbOut u
 *   [buildTextPatch]) - překlad se jí kreslí místo volby černá/bílá podle pozadí, takže
 *   lettering drží styl originálu,
 * - [recovered] = obrys bubliny znovunalezený při vykreslení (viz [recoverBubble]) pro bloky,
 *   kde detekce tvaru při OCR selhala - typicky proto, že navzorkovaný prstenec kolem OCR
 *   boxu ležel mimo bublinu.
 *
 * Vše se počítá až při zobrazení stránky z pixelů, které [TextPatchProvider] pro záplaty
 * stejně načítá, a výsledek se ukládá JEN do paměti - do Room nic nepřibývá a nemusí se
 * zvedat `PIPELINE_VERSION`, takže se opraví i už dřív přeložené stránky.
 */
data class BubbleOverlayFix(
    val patch: Bitmap? = null,
    val textArgb: Int? = null,
    val recovered: RecoveredBubble? = null,
    /** Jak dopadla výroba záplaty pro tuhle bublinu (viz [PatchState]) - diagnostika. */
    val patchState: PatchState = PatchState.NOT_PLANNED,
    /** Rozměry vykrojeného obdélníku v pixelech zmenšené bitmapy (0 = záplata se nestavěla). */
    val patchWidthPx: Int = 0,
    val patchHeightPx: Int = 0,
    /** Jak dopadla render-time obnova obrysu (viz [RecoveryState]) - diagnostika. */
    val recoveryState: RecoveryState = RecoveryState.NOT_CANDIDATE,
    /** Konkrétní důvod zamítnutí recovery (viz onReject v [recoverBubble]). */
    val recoveryReject: String? = null,
)

/** Výsledek výroby záplaty pro jednu bublinu - viz recordRender v TranslationDiagnostics. */
enum class PatchState {
    /** Bublina záplatu nikdy nechtěla (jednolité pozadí / SFX / nepřeložená / art-text). */
    NOT_PLANNED,
    /** Záplata se postavila a kreslí se. */
    BUILT,
    /** Bitmapa stránky se nenačetla - žádná záplata ani recovery neexistuje. */
    NO_BITMAP,
    /** Výpočet záplat vyhodil výjimku - bubliny se vykreslují fallback cestou. */
    FAILED,
    /** Render box přesáhl MAX_PATCH_PIXELS - záplata by sama byla placka. */
    TOO_BIG,
    /** buildTextPatch vrátil prázdno (krajový/degenerovaný výřez). */
    EMPTY,
    /** Celá oblast padla do masky textu - záplata by byla jednolitá = placka. */
    DEGENERATE_UNIFORM,
    /** Záplata se spočítala, ale bitmapa z ní nesestavila (0 řádků po ořezu). */
    BAD_BITMAP,
    /**
     * Obrys se podařilo znovunajít a pozadí je jednolité - kreslí se oříznutá výplň,
     * která je uvnitř známé kontury čistší než záplata (žádné inpaint artefakty)
     * a nemá bitmapovou cenu. Záplata se vůbec nestavěla.
     */
    SKIPPED_RECOVERED_FILL,
}

/** Výsledek render-time obnovy obrysu bubliny - viz recordRender v TranslationDiagnostics. */
enum class RecoveryState {
    /** Blok obnovu nepotřebuje (má obrys z OCR / nepřekládaný / art-text / SFX). */
    NOT_CANDIDATE,
    /** Obrys se znovunašel - blok se kreslí jako skutečná bublina. */
    RECOVERED,
    /** Recovery se pokusila a zamítla - důvod je v [BubbleOverlayFix.recoveryReject]. */
    REJECTED,
    /** Bitmapa stránky se nenačetla - recovery se vůbec nepokusila. */
    NO_BITMAP,
    /** Výpočet vyhodil výjimku před doběhnutím recovery. */
    FAILED,
}

/**
 * Vyrábí a drží záplaty pozadí pro bubliny, které leží přímo na kresbě (viz [buildTextPatch]),
 * a zároveň znovunachází obrysy bublin, kde selhala OCR-time detekce (viz [recoverBubble]).
 *
 * Počítá se to až při zobrazení stránky, ne při překladu, a výsledek se ukládá JEN do paměti.
 * Díky tomu do Room nic nepřibývá a nemusí se zvedat `PIPELINE_VERSION` - cache hotových
 * překladů tuhle změnu přežije.
 *
 * ## Proč tolik opatrnosti kolem paměti
 * Stránky webtoonů bývají extrémně vysoké (u některých zdrojů přes 15 000 px). Dekódovat
 * takovou stránku v plném rozlišení kvůli záplatě několika bublin je spolehlivý způsob, jak
 * appku shodit na OOM. Proto:
 *  - bitmapa se vůbec nenačítá, když na stránce žádná bublina záplatu ani obnovu nepotřebuje
 *    (všechny bloky mají svůj obrys už z OCR),
 *  - načítá se zmenšená na [PATCH_SOURCE_MAX_DIMENSION] (v záplatě se ztratí trochu ostrosti,
 *    ale nahrazuje se tím jednolitá barevná placka, takže je to výhodný obchod),
 *  - reference na ni se pouští hned po spočítání záplat, v paměti zůstávají jen ty malé výřezy,
 *  - a i ty drží [LruCache] se stropem v bajtech, ne v počtu položek.
 */
@Singleton
class TextPatchProvider @Inject constructor(
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
    private val pageBitmapLoader: PageBitmapLoader,
    private val pageRegionSource: PageRegionSource,
) {
    private val cache = object : LruCache<String, Map<Int, BubbleOverlayFix>>(CACHE_BYTES) {
        override fun sizeOf(key: String, value: Map<Int, BubbleOverlayFix>): Int =
            value.values.sumOf { (it.patch?.byteCount ?: 0) + SHAPE_ENTRY_BYTES }.coerceAtLeast(1)
    }

    init {
        activeInstance = java.lang.ref.WeakReference(this)
    }

    /** Uvolní držené bitmapy záplat při tlaku na paměť (volá `JiyuApp.onTrimMemory`). */
    fun clearCache() {
        cache.evictAll()
    }

    /**
     * @param positioned bloky i s obdélníkem, přes který se doopravdy vykreslí - záplata se
     *   počítá přesně přes něj (viz [patchPlan]), ne přes OCR box textu. POZOR: musí to být
     *   TENTÝŽ seznam, který render používá pro pozicování boxů (v prostoru zobrazeného -
     *   případně oříznutého - obrázku), jinak by se obdélník záplaty a vykreslení mohl
     *   rozejít, když [layoutTranslationBlocks] na ořezaných frakcích rozšíří box jinak.
     * @param crop ořez okrajů zobrazené stránky (viz CropBordersTransformation.cropFractionsFor)
     *   - normalizované souřadnice v [positioned] jsou v prostoru OŘÍZNUTÉHO obrázku, ale
     *   [PageBitmapLoader] vrací vždy PŮVODNÍ bitmapu, takže se před řezem pixelů všechny
     *   souřadnice inverzně přemapují zpět na originál. Bez toho by se při zapnutém cropu
     *   záplata vyřízla z posunutého místa.
     * @return fixy klíčované pozicí v [positioned]; prázdná mapa, když není co záplatovat ani
     *   obnovovat, nebo se stránku nepodařilo načíst (volající pak jen nakreslí výplň jako
     *   dosud).
     */
    suspend fun patchesFor(
        pageUrl: String,
        positioned: List<PositionedTranslationBlock>,
        crop: CropFractions? = null,
        sfxMode: SfxTranslationMode = SfxTranslationMode.DEFAULT,
        artTextMode: ArtTextTranslationMode = ArtTextTranslationMode.DEFAULT,
    ): Map<Int, BubbleOverlayFix> {
        val plan = patchPlan(positioned, sfxMode, artTextMode)
        // Kandidáti na obnovu obrysu: bloky, které se vykreslí a tvar nemají - u nich hrozí
        // heuristický box přetékající přes okraj bubliny (viz [recoverBubble]). Bloky s
        // obrysem z OCR i ponechané/anotované SFX / nepřeložené / dekorativní art-text se
        // přeskočí. Text-na-kresbě (bgUniform=false) u ne-SFX se sem nevyřazuje ani v
        // režimech KEEP_ORIGINAL/ANNOTATE: recovery je právě ten mechanismus, který odliší
        // skutečnou bublinu (obrys se najde -> běžná bublina) od skutečného nápisu v kresbě
        // (obrys null -> řídí se `artTextMode`).
        val recoverable = positioned.withIndex()
            .filter { (_, pos) ->
                val b = pos.block
                b.shape == null && !b.isUntranslated && !b.isArtText &&
                    (!b.isSfx || (sfxMode == SfxTranslationMode.TRANSLATE && b.sfxTranslated))
            }
            .map { it.index }
        if (plan.isEmpty() && recoverable.isEmpty()) {
            if (BuildConfig.DEBUG) Log.d("PatchCapture", "skip: plan+recoverable empty url=${pageUrl.takeLast(40)}")
            return emptyMap()
        }
        if (BuildConfig.DEBUG) Log.d("PatchCapture", "plan=${plan.size} recoverable=${recoverable.size} url=${pageUrl.takeLast(40)}")

        // Klíč pokrývá VŠECHNY bloky i aktivní režimy (JIYU-94) - obrys souseda (přes
        // clampShapeToOwnLobe), heuristické boxy i volba záplat ovlivňují výsledek, takže
        // změna libovolného z nich musí cache zneplatnit.
        // crop je součást klíče: fixy se počítají nad souřadnicemi zobrazeného obrázku
        // (viz parametr crop), takže po přepnutí ořezu nesmí sedět stará položka.
        val key = "$pageUrl#sfx=${sfxMode.key}#art=${artTextMode.key}#crop=${crop?.let { "${it.leftF},${it.topF},${it.rightF},${it.bottomF}" } ?: "none"}#" +
            positioned.withIndex().joinToString(",") { (i, pos) ->
                val b = pos.block
                "$i:${pos.leftF},${pos.minTopF},${pos.rightF},${pos.maxBottomF},${b.leftF},${b.topF},${b.rightF},${b.bottomF}"
            }
        cache.get(key)?.let { return it }

        return withContext(Dispatchers.Default) {
            // Coarse base bitmapa (zmenšená na PATCH_SOURCE_MAX_DIMENSION) se načítá POŘÁD,
            // i když záplaty jedou nativně - potřebuje ji [recoverBubble] jako celostránkový
            // PixelSource (flood-fill se umí protáhnout přes čtvrtinu stránky, což region-
            // decode nepokryje rozumnou cenou) a slouží jako fallback, když region-decode
            // není dostupný (lazy URL, zdroj mimo disk cache, nedekódovatelný soubor).
            val bitmap = pageBitmapLoader.load(pageUrl, PATCH_SOURCE_MAX_DIMENSION)
            val result = when {
                bitmap == null -> diagOnlyMap(plan.keys, recoverable, PatchState.NO_BITMAP, RecoveryState.NO_BITMAP)
                else -> runCatching { buildFixes(bitmap, pageUrl, positioned, plan, recoverable, crop) }
                    .onFailure { it.report("translate:patch:build") }
                    .getOrElse { diagOnlyMap(plan.keys, recoverable, PatchState.FAILED, RecoveryState.FAILED) }
            }
            // Diag-only mapy (NO_BITMAP/FAILED) se necachují - přechodné selhání by jinak
            // přežilo do konce session a stránka by se o záplatu už nikdy nepokusila.
            if (result.values.any { it.patch != null || it.recovered != null }) cache.put(key, result)
            result
        }
    }

    /**
     * Mapa čistě pro diagnostiku, když se záplaty/recovery vůbec nespočítaly - každý dotčený
     * blok dostane fix se stavem, aby recordRender věděl, že se o něj pokoušelo (a čím to
     * skončilo), místo aby hádal ze statických flagů bloku.
     */
    private fun diagOnlyMap(
        planned: Set<Int>,
        recoverable: List<Int>,
        patchState: PatchState,
        recoveryState: RecoveryState,
    ): Map<Int, BubbleOverlayFix> =
        (planned + recoverable).associateWith { i ->
            BubbleOverlayFix(
                patchState = if (i in planned) patchState else PatchState.NOT_PLANNED,
                recoveryState = if (i in recoverable) recoveryState else RecoveryState.NOT_CANDIDATE,
            )
        }

    private suspend fun buildFixes(
        bitmap: Bitmap,
        pageUrl: String,
        positioned: List<PositionedTranslationBlock>,
        plan: Map<Int, PatchRect>,
        recoverable: List<Int>,
        crop: CropFractions?,
    ): Map<Int, BubbleOverlayFix> {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return emptyMap()
        val source = PixelSource { x, y -> bitmap.getPixel(x, y) }
        // Souřadnice v `positioned` jsou v prostoru ZOBRAZENÉHO (případně oříznutého)
        // obrázku - bitmapa je ale vždy původní, takže před řezem pixelů inverzní
        // mapování crop->originál (viz cropsFractionsFor/remapForCrop v TranslationLayer).
        val origX: (Float) -> Float = { f -> cropToOriginalX(f, crop) }
        val origY: (Float) -> Float = { f -> cropToOriginalY(f, crop) }

        // 1) Obnova obrysů z interiéru OCR boxů (viz [recoverBubble]). Běží před záplatami,
        //    protože nalezený obrys mění i obdélník, přes který se záplata počítá - u
        //    přetékající bubliny je výřez obrysu menší a správně umístěný oproti
        //    heuristickému boxu.
        val allRaw = positioned.map {
            RawTextBlock(
                text = it.block.originalText,
                leftF = origX(it.block.leftF),
                topF = origY(it.block.topF),
                rightF = origX(it.block.rightF),
                bottomF = origY(it.block.bottomF),
            )
        }
        val recovered = HashMap<Int, RecoveredBubble>()
        val recoveryRejects = HashMap<Int, String>()
        var rejected = 0
        for (i in recoverable) {
            val own = allRaw[i]
            var rejectReason: String? = null
            val r = recoverBubble(
                source = source,
                width = w,
                height = h,
                leftF = own.leftF,
                topF = own.topF,
                rightF = own.rightF,
                bottomF = own.bottomF,
                own = own,
                others = allRaw.filterIndexed { j, _ -> j != i },
                onReject = { rejectReason = it },
            )
            // Stejná pojistka jako dropDegenerateShape při OCR: flood-fill může uniknout
            // z bubliny do kresby i tady (tmavá scéna s dominantním kbelíkem projde
            // "no_dominant_color" brankou a poměrový strop 60x je moc povolný pro obrys
            // ~6x větší než text). Bez kontroly by se zahozený leak vrátil přes
            // recoveredShape a zakryl půlku stránky (audit RWS ch.215 p77).
            // Porovnáváme ve shodném (původním neoříznutém) souřadném prostoru jako `r.shape`.
            if (r != null && !isDegenerateShapeForText(r.shape, blockInOriginalSpace(positioned[i].block, crop))) {
                recovered[i] = r
            } else {
                rejected++
                recoveryRejects[i] = if (r == null) rejectReason ?: "unknown" else "shape_leaked"
            }
        }
        // Observabilita stejného stylu jako ShapeCoverage v OcrEngine: kolik shapeless
        // bublin se při vykreslení podařilo zachránit (`adb logcat -s BubbleRecovery`).
        if (BuildConfig.DEBUG && recoverable.isNotEmpty()) {
            Log.d("BubbleRecovery", "recovered=${recovered.size} rejected=$rejected of=${recoverable.size}")
        }

        // 2) Záplaty - přes obnovený obrys, když existuje (interiér bubliny, žádný okraj
        //    stránky v řezu), jinak přes heuristický box jako dosud.
        //
        //    Nativní rozlišení: každý obdélník se dekóduje přímo ze zdrojového souboru
        //    přes [PageRegionSource] (viz třída) - záplata má pak plné rozlišení stránky
        //    místo výřezu z ~1600px kopie. Recovery výš běží na coarse `bitmap` (flood
        //    fill potřebuje celostránkový PixelSource); když session není k dispozici
        //    (lazy URL, zdroj mimo disk cache) nebo dekód jednoho řezu selže, řez
        //    spadne na base cestu přesně jako dosud.
        val patches = HashMap<Int, Pair<Bitmap, Int?>>()
        val patchDiag = HashMap<Int, PatchState>()
        val patchDims = HashMap<Int, Pair<Int, Int>>()
        // Diagnostické masky (jen pro visual capture) - finální maska písma před fill kaskádou.
        val patchMasks = HashMap<Int, Pair<BooleanArray, Pair<Int, Int>>>()

        // Neurální tier zakreslení pro texturu/kresbu pod textem (viz NeuralInpaint) -
        // jen když je model dostupný; jinak null a běží čistě klasická kaskáda.
        val neuralFill: ((IntArray, BooleanArray, Int, Int) -> IntArray?)? =
            if (NeuralInpaint.isAvailable()) { px, mask, pw, ph ->
                NeuralInpaint.inpaint(appContext, px, mask, pw, ph)
            } else null

        fun runPatchLoop(session: PageRegionSource.Session?) {
            for ((index, rect) in plan) {
                val b = positioned[index].block
                val shape = recovered[index]?.shape
                // Polygon pro flat-fill a bránu masky v [buildTextPatch]: obnovený obrys má
                // přednost (je přesnější, recovery běžela nad plnou bitmapou), ale hlavní
                // zdroj je OCR-time detekce tvaru v bloku - bez ní polygon chyběl u všech
                // bublin, kde recovery neběžela (= skoro všechny), a maska/expanze se
                // mohla utrhnout do pozadí mimo bublinu (audit taxuedongman str.10 b1:
                // ink-flood přemaloval tmavé pozadí na bílé pruhy). Souřadný systém je
                // stejný (normované zlomky stránky), takže fallback je přímý.
                // POZOR: na rozdíl od recovery shape se OCR shape NIKDY neúčastní effRect
                // větve - render pozice už tvar zohlednila v layoutu.
                //
                // OCR shape je v normovaných souřadnicích ZOBRAZENÉHO (případně cropnutého)
                // prostoru - rasterizeShape ale čeká prostor původní bitmapy stejně jako
                // recovery shape, takže se body přemapují přes origX/origY (bez cropu
                // identita).
                val fillPolygonShape = shape ?: positioned[index].block.shape?.map { p ->
                    BubbleShapePoint(yF = origY(p.yF), leftF = origX(p.leftF), rightF = origX(p.rightF))
                }
                // Obnovený obrys + jednolitý interiér: záplata nemá co zlepšit - oříznutá
                // výplň sedí na konturu přesně a nenese inpaint artefakty. Navíc bitmapa
                // by zbytečně stála místo v cache (viz CACHE_BYTES).
                if (shape != null && b.bgUniform) {
                    patchDiag[index] = PatchState.SKIPPED_RECOVERED_FILL
                    continue
                }
                // Obnovený obrys: render přepne pozici bloku na jeho bbox (viz effPos v
                // TranslationLayer), takže záplata se musí počítat přes TEN obdélník,
                // ne přes původní heuristický box - jinak se roztáhne a maskované tahy
                // dopadnou mimo písmena (= zbylý originál + rozmazané okolí).
                val effRect = computeEffectivePatchRect(rect, shape, crop)
                // Guard ve zmenšeném (base) prostoru - velikost boxu vzhledem ke stránce je
                // rozlišení-invariantní, takže "záplata přes půl stránky" se chytá stejně.
                val left = (effRect.leftF * w).toInt()
                val top = (effRect.topF * h).toInt()
                val right = (effRect.rightF * w).toInt()
                val bottom = (effRect.bottomF * h).toInt()
                val boxW = (right - left).coerceAtMost(w)
                val boxH = (bottom - top).coerceAtMost(h)
                if (boxW <= 0 || boxH <= 0) {
                    patchDiag[index] = PatchState.EMPTY
                    continue
                }
                // Absurdně velký box (chybná OCR souřadnice) by znamenal záplatu přes půl
                // stránky - to už není oprava, to je nová placka. Radši původní výplň.
                if (boxW.toLong() * boxH > MAX_PATCH_PIXELS) {
                    patchDiag[index] = PatchState.TOO_BIG
                    patchDims[index] = boxW to boxH
                    continue
                }
                // Záchranná barva (kdyby záplata neměla z čeho dopočítat) - pro obnovenou
                // bublinu je nejlepší důkaz barva jejího interiéru, ne znečištěný prstenec.
                val bgArgb = recovered[index]?.interiorArgb ?: b.bgColorArgb
                val textArgbOut = IntArray(1)

                // -- Nativní řez přes region-decode (viz [PageRegionSource]) ---------------
                // buildTextPatch běží v souřadnicích SAMOTNÉHO řezu (0..tileW), textový
                // region se do nich přepočte: nativní px → − levý okraj řezu → / sample.
                var argb: IntArray? = null
                var argbW = 0
                if (session != null) {
                    val nLeft = (effRect.leftF * session.width).toInt()
                    val nTop = (effRect.topF * session.height).toInt()
                    val nRight = (effRect.rightF * session.width).toInt()
                    val nBottom = (effRect.bottomF * session.height).toInt()
                    val nBoxW = nRight - nLeft
                    val nBoxH = nBottom - nTop
                    if (nBoxW > 0 && nBoxH > 0) {
                        val contextCrop = computePatchContextCrop(
                            nLeft, nTop, nRight, nBottom,
                            imageWidth = session.width,
                            imageHeight = session.height,
                        )
                        val contextW = contextCrop.sourceWidth
                        val contextH = contextCrop.sourceHeight
                        if (contextW > 0 && contextH > 0) {
                            val sample = computeNativePatchSample(contextW, contextH, NATIVE_PATCH_PIXEL_CAP)
                            // Počátek řezu pro přepočet souřadnic je CLIPNUTÝ levý horní roh
                            // KONTEXTOVÉHO boxu - session.decode ořízne rect na stránku,
                            // takže tile px = (native - clipOrigin) / sample.
                            val cLeft = contextCrop.sourceLeft
                            val cTop = contextCrop.sourceTop
                            val tileTextRect = mapTextBoxToNativeTile(b, crop, session.width, session.height, cLeft, cTop, sample)
                            val tile = session.decode(
                                android.graphics.Rect(
                                    contextCrop.sourceLeft,
                                    contextCrop.sourceTop,
                                    contextCrop.sourceRight,
                                    contextCrop.sourceBottom,
                                ),
                                sample,
                            )
                            if (tile != null) {
                                val tileW = tile.width
                                val tileH = tile.height
                                val extendedMask = BooleanArray(tileW * tileH)
                                val out = buildTextPatch(
                                    source = PixelSource { x, y -> tile.getPixel(x, y) },
                                    imageWidth = tileW,
                                    imageHeight = tileH,
                                    left = 0,
                                    top = 0,
                                    right = tileW,
                                    bottom = tileH,
                                    bgArgb = bgArgb,
                                    textLeft = tileTextRect.left,
                                    textTop = tileTextRect.top,
                                    textRight = tileTextRect.right,
                                    textBottom = tileTextRect.bottom,
                                    meanTextArgbOut = textArgbOut,
                                    // Flat-fill interiéru jen uvnitř obnoveného obrysu
                                    // (prokázaná bublina) - kresbu mimo něj to nepřejme.
                                    insidePolygon = rasterizeShape(
                                        fillPolygonShape, tileW, tileH,
                                        toX = { ((it * session.width - cLeft) / sample).toInt() },
                                        toY = { ((it * session.height - cTop) / sample).toInt() },
                                    ),
                                    neuralFill = neuralFill,
                                    maskOut = extendedMask,
                                )
                                tile.recycle()
                                if (out.isNotEmpty()) {
                                    val outputX = contextCrop.outputX / sample
                                    val outputY = contextCrop.outputY / sample
                                    val outputW = (contextCrop.outputWidth / sample).coerceAtLeast(1)
                                    val outputH = (contextCrop.outputHeight / sample).coerceAtLeast(1)
                                    val cropped = cropArgbRegionReplicatingEdges(
                                        out, tileW, tileH,
                                        x = outputX,
                                        y = outputY,
                                        width = outputW,
                                        height = outputH,
                                    )
                                    val croppedMask = cropMaskRegion(
                                        extendedMask, tileW, tileH,
                                        x = outputX,
                                        y = outputY,
                                        width = outputW,
                                        height = outputH,
                                    )
                                    if (cropped.isNotEmpty() && croppedMask.isNotEmpty()) {
                                        patchMasks[index] = croppedMask to (outputW to outputH)
                                        argb = cropped
                                        argbW = outputW
                                    }
                                }
                            }
                        }
                    }
                }

                // -- Base fallback (downscale cesta jako dosud) ----------------------------
                if (argb == null) {
                    val contextCrop = computePatchContextCrop(
                        left, top, right, bottom,
                        imageWidth = w,
                        imageHeight = h,
                    )
                    val px0 = contextCrop.sourceLeft
                    val py0 = contextCrop.sourceTop
                    val contextW = contextCrop.sourceWidth
                    val contextH = contextCrop.sourceHeight
                    val extendedMask = if (contextW > 0 && contextH > 0) BooleanArray(contextW * contextH) else null
                    val extended = buildTextPatch(
                        source = source,
                        imageWidth = w,
                        imageHeight = h,
                        left = contextCrop.sourceLeft,
                        top = contextCrop.sourceTop,
                        right = contextCrop.sourceRight,
                        bottom = contextCrop.sourceBottom,
                        bgArgb = bgArgb,
                        // Písmo se hledá jen tam, kde ho OCR opravdu našlo - zbytek boxu je
                        // kresba, kterou nemá smysl prahovat ani dopočítávat.
                        textLeft = (origX(b.leftF) * w).toInt(),
                        textTop = (origY(b.topF) * h).toInt(),
                        textRight = (origX(b.rightF) * w).toInt(),
                        textBottom = (origY(b.bottomF) * h).toInt(),
                        meanTextArgbOut = textArgbOut,
                        insidePolygon = rasterizeShape(
                            fillPolygonShape,
                            contextW,
                            contextH,
                            toX = { (it * w).toInt() - px0 },
                            toY = { (it * h).toInt() - py0 },
                        ),
                        neuralFill = neuralFill,
                        maskOut = extendedMask,
                    )
                    if (extended.isNotEmpty() && extendedMask != null) {
                        argb = cropArgbRegionReplicatingEdges(
                            extended, contextW, contextH,
                            x = contextCrop.outputX,
                            y = contextCrop.outputY,
                            width = contextCrop.outputWidth,
                            height = contextCrop.outputHeight,
                        )
                        val croppedMask = cropMaskRegion(
                            extendedMask, contextW, contextH,
                            x = contextCrop.outputX,
                            y = contextCrop.outputY,
                            width = contextCrop.outputWidth,
                            height = contextCrop.outputHeight,
                        )
                        if (croppedMask.isNotEmpty()) {
                            patchMasks[index] = croppedMask to (contextCrop.outputWidth to contextCrop.outputHeight)
                        }
                    }
                    argbW = contextCrop.outputWidth
                }
                val patchArgb = argb
                if (patchArgb == null || patchArgb.isEmpty() || argbW <= 0) {
                    patchDiag[index] = PatchState.EMPTY
                    patchDims[index] = boxW to boxH
                    continue
                }
                // Degenerovaná záplata: celá oblast padla do masky písma a dopočítat se
                // nedalo (viz buildTextPatch - vrátí jednolitou barvu). U bubliny s obrysem
                // je jednolitý výsledek neškodný (ořízne se konturou a splývá s výplní),
                // ale u lettering-na-kresbě je to přesně ta placka přes malbu, kvůli které
                // záplata vznikla - takový blok se má radši přeskočit, ne překrýt barvou.
                // Jednolitá záplata u bloku s JEDNOLITÝM pozadím (bgUniform) naopak vadit
                // nemůže: znamená, že celý render box sedí uvnitř jednobarevné oblasti
                // (interiér bubliny) - vykreslený výřez je od plochy k nerozeznání a navíc
                // drží skutečně naměřenou barvu místo prstence, který mohl znečistit okraj.
                if (b.shape == null && shape == null && patchArgb.isUniform() && !b.bgUniform) {
                    patchDiag[index] = PatchState.DEGENERATE_UNIFORM
                    patchDims[index] = boxW to boxH
                    continue
                }
                // SIRKA bitmapy MUSI odpovidat skutecne sirce ARGB pole (nativni řez:
                // tile.width; base: orezany box - viz minuly fix radkoveho preindexovani).
                val rows = patchArgb.size / argbW
                if (rows <= 0 || rows * argbW != patchArgb.size) {
                    patchDiag[index] = PatchState.BAD_BITMAP
                    patchDims[index] = boxW to boxH
                    continue
                }
                // Jádrová barva písma (0 = nepodařilo se určit - render pak volí černou/bílou
                // podle pozadí jako dosud).
                val textArgb = textArgbOut[0].takeIf { it ushr 24 != 0 }
                patches[index] = Bitmap.createBitmap(patchArgb, argbW, rows, Bitmap.Config.ARGB_8888) to textArgb
                patchDiag[index] = PatchState.BUILT
                patchDims[index] = boxW to boxH
            }
        }

        pageRegionSource.withSession(pageUrl) { session -> runPatchLoop(session) }
            ?: runPatchLoop(null)

        // Vizualni capture pro evaluaci kvality (debug; viz TranslationVisualCapture) - cte
        // jen vysledne stavy, na pipeline nic nemeni a nikdy nesmi shodit preklad.
        if (BuildConfig.DEBUG) Log.d("PatchCapture", "buildFixes done patches=${patches.size} enabled=${TranslationVisualCapture.enabled}")
        if (TranslationVisualCapture.enabled) runCatching {
            val keys = (patches.keys + recovered.keys + patchDiag.keys + recoverable).toSet()
            val captureBubbles = keys.mapNotNull { i ->
                val blk = positioned.getOrNull(i)?.block ?: return@mapNotNull null
                val rect = when {
                    recovered[i]?.shape != null -> {
                        val s = recovered[i]!!.shape!!
                        floatArrayOf(s.minOf { it.leftF }, s.first().yF, s.maxOf { it.rightF }, s.last().yF)
                    }
                    plan[i] != null -> {
                        val pr = plan[i]!!
                        floatArrayOf(origX(pr.leftF), origY(pr.topF), origX(pr.rightF), origY(pr.bottomF))
                    }
                    else -> floatArrayOf(origX(blk.leftF), origY(blk.topF), origX(blk.rightF), origY(blk.bottomF))
                }
                TranslationVisualCapture.BubbleCapture(
                    index = i,
                    state = patchDiag[i]?.name ?: if (recovered.containsKey(i)) "RECOVERED_FILL" else "NOT_PLANNED",
                    rectNorm = rect,
                    shapeRecovered = recovered.containsKey(i),
                    bgUniform = blk.bgUniform,
                    kind = when {
                        blk.isSfx -> "sfx"
                        blk.isArtText -> "art_text"
                        blk.isUntranslated -> "untranslated"
                        else -> "normal"
                    },
                    rejectReason = recoveryRejects[i],
                    patchNative = patches[i]?.first?.let { it.width > patchDims[i]?.first ?: 0 } ?: false,
                    patchWidth = patchDims[i]?.first ?: 0,
                    patchHeight = patchDims[i]?.second ?: 0,
                    originalText = blk.originalText,
                    translatedText = blk.translatedText,
                )
            }
            TranslationVisualCapture.capture(
                context = appContext,
                pageUrl = pageUrl,
                pageBitmap = bitmap,
                bubbles = captureBubbles,
                patches = patches.mapValues { it.value.first },
                masks = patchMasks.mapValues { (_, v) -> Triple(v.first, v.second.first, v.second.second) },
            )
        }

        return (patches.keys + recovered.keys + patchDiag.keys + recoverable).associateWith { i ->
            BubbleOverlayFix(
                patch = patches[i]?.first,
                textArgb = patches[i]?.second,
                recovered = recovered[i],
                patchState = patchDiag[i] ?: PatchState.NOT_PLANNED,
                patchWidthPx = patchDims[i]?.first ?: 0,
                patchHeightPx = patchDims[i]?.second ?: 0,
                recoveryState = when {
                    recovered.containsKey(i) -> RecoveryState.RECOVERED
                    i in recoverable -> RecoveryState.REJECTED
                    else -> RecoveryState.NOT_CANDIDATE
                },
                recoveryReject = recoveryRejects[i],
            )
        }
    }

    /** Celá záplata jednou barvou = nepodařený after-all masking (viz [buildTextPatch]). */
    private fun IntArray.isUniform(): Boolean {
        if (isEmpty()) return true
        val first = this[0]
        for (i in 1 until size) if (this[i] != first) return false
        return true
    }

    companion object {
        /** Zmenšení zdrojové stránky pro účely záplaty - viz komentář u třídy. */
        private const val PATCH_SOURCE_MAX_DIMENSION = 1600

        /**
         * Strop plochy jedné záplaty (~2,4 MB jako ARGB). Zvednuto z 300 000 spolu s přechodem
         * na obdélník celého boxu (viz [patchPlan]): ten je u textu na kresbě znatelně větší
         * než OCR box, ze kterého se počítalo dřív, a při starém stropu by řada bloků spadla
         * zpátky na jednolitou výplň - tedy přesně na tu placku, kvůli které záplata vznikla.
         */
        private const val MAX_PATCH_PIXELS = 600_000L

        /**
         * Strop pixelů NATIVNĚ dekódovaného řezu záplaty (před `inSampleSize`) - ~4 MP
         * = ~16 MB dočasné ARGB bitmapy. Větší řez se dekóduje vzorkovaně; pořád
         * kvalitnější než původní ~1600px base cesta.
         */
        internal const val NATIVE_PATCH_PIXEL_CAP = 4L * 1024 * 1024

        /** Strop celé vyrovnávací paměti záplat. */
        private const val CACHE_BYTES = 12 * 1024 * 1024

        /** Nominální cena obnoveného obrysu v cache (24 bodů x 3 floaty - zanedbatelné vedle bitmapy). */
        private const val SHAPE_ENTRY_BYTES = 512

        @Volatile
        private var activeInstance: java.lang.ref.WeakReference<TextPatchProvider>? = null

        /** Vyčistí bitmapovou cache záplat, pokud už byl provider vytvořen (jinak no-op). */
        internal fun clearActiveCache() {
            activeInstance?.get()?.clearCache()
        }
    }
}

internal data class NativeTileTextRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/** Inverzní mapování X ze souřadnic zobrazeného (oříznutého) obrázku zpět do originálu (OCR-16). */
internal fun cropToOriginalX(f: Float, crop: CropFractions?): Float {
    val span = crop?.let { (1f - it.leftF - it.rightF).coerceAtLeast(0.01f) } ?: 1f
    return (crop?.leftF ?: 0f) + f * span
}

/** Inverzní mapování Y ze souřadnic zobrazeného (oříznutého) obrázku zpět do originálu (OCR-16). */
internal fun cropToOriginalY(f: Float, crop: CropFractions?): Float {
    val span = crop?.let { (1f - it.topF - it.bottomF).coerceAtLeast(0.01f) } ?: 1f
    return (crop?.topF ?: 0f) + f * span
}

/**
 * Přemapuje textový box bloku ze souřadnic zobrazeného (případně oříznutého) obrázku zpět
 * do prostoru původní bitmapy, aby validace [isDegenerateShapeForText] proti [recoverBubble]
 * obrysu srovnávala oba tvary ve stejném souřadném prostoru.
 */
internal fun blockInOriginalSpace(block: TranslatedBlock, crop: CropFractions?): TranslatedBlock =
    if (crop == null) block else block.copy(
        leftF = cropToOriginalX(block.leftF, crop),
        topF = cropToOriginalY(block.topF, crop),
        rightF = cropToOriginalX(block.rightF, crop),
        bottomF = cropToOriginalY(block.bottomF, crop),
    )

/**
 * Výsledný obdélník záplaty v prostoru původní bitmapy: obnovený obrys už v původním prostoru je,
 * heuristický [planRect] se přemapuje z oříznutého prostoru (audit OCR-16).
 */
internal fun computeEffectivePatchRect(
    planRect: PatchRect,
    recoveredShape: List<BubbleShapePoint>?,
    crop: CropFractions?,
): PatchRect = if (recoveredShape != null && recoveredShape.isNotEmpty()) {
    PatchRect(
        leftF = recoveredShape.minOf { it.leftF },
        topF = recoveredShape.first().yF,
        rightF = recoveredShape.maxOf { it.rightF },
        bottomF = recoveredShape.last().yF,
    )
} else {
    PatchRect(
        leftF = cropToOriginalX(planRect.leftF, crop),
        topF = cropToOriginalY(planRect.topF, crop),
        rightF = cropToOriginalX(planRect.rightF, crop),
        bottomF = cropToOriginalY(planRect.bottomF, crop),
    )
}

/** Nejmenší mocnina dvou (1..16), aby plocha nativního řezu nepřesáhla [pixelCap] (audit OCR-16). */
internal fun computeNativePatchSample(
    boxWidth: Int,
    boxHeight: Int,
    pixelCap: Long = TextPatchProvider.NATIVE_PATCH_PIXEL_CAP,
): Int {
    var sample = 1
    while (sample < 16 && boxWidth.toLong() * boxHeight / (sample.toLong() * sample) > pixelCap) {
        sample *= 2
    }
    return sample
}

/** Přepočet OCR boxu bubliny do souřadnic nativně dekódovaného dlaždicového výřezu (audit OCR-16). */
internal fun mapTextBoxToNativeTile(
    block: TranslatedBlock,
    crop: CropFractions?,
    sessionWidth: Int,
    sessionHeight: Int,
    clipLeft: Int,
    clipTop: Int,
    sample: Int,
): NativeTileTextRect = NativeTileTextRect(
    left = ((cropToOriginalX(block.leftF, crop) * sessionWidth - clipLeft) / sample).toInt(),
    top = ((cropToOriginalY(block.topF, crop) * sessionHeight - clipTop) / sample).toInt(),
    right = ((cropToOriginalX(block.rightF, crop) * sessionWidth - clipLeft) / sample).toInt(),
    bottom = ((cropToOriginalY(block.bottomF, crop) * sessionHeight - clipTop) / sample).toInt(),
)
