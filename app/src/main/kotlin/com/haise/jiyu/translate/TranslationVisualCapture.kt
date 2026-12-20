package com.haise.jiyu.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import com.haise.jiyu.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Vizualni capture prekladove pipeline - za behu uklada, co presne detekce/inpainting/render
 * s realnym obsahem delaji, aby se kvalita dala hodnotit z DUKAZU a ne z hadani:
 *
 *   translation-capture/<timestamp>-<hash>/
 *     overview.jpg      coarse stranka s anotovanymi boxy (barva = stav zaplaty)
 *     b<NN>_before.png  originalni vyrez bubliny (co inpainting dostal na vstupu)
 *     b<NN>_after.png   vysledna zaplata (co inpainting vyprodukoval)
 *     meta.json         per-bublina: stav, duvod zamitnuti recovery, bgUniform, rozmery,
 *                       orig/prepis textu, souvisejici pageUrl pro korelaci s JSONL diagnostikou
 *
 * Zapnute defaultne v debug buildu (uzivatel cte na nem - dukazy se sbiraji pri normalnim
 * cteni), vypnuti/prepnuti pres [enabled]. Zapis nikdy nesmi shodit preklad - vse runCatching.
 * Uloziste je omezene kruhove: po prekroceni [MAX_TOTAL_BYTES] se mazeji nejstarsi stranky.
 */
internal object TranslationVisualCapture {

    const val DIRECTORY_NAME = "translation-capture"
    private const val MAX_TOTAL_BYTES = 150L * 1024 * 1024
    private const val MAX_BUBBLES_PER_PAGE = 30

    @Volatile
    var enabled: Boolean = BuildConfig.DEBUG

    /**
     * Jednovlakovy writer - capture NESMI zpomalovat preklad stranky (bezi jeste pred
     * prvnim vykreslenim). Bitmapy jsou bezpecne: zaplaty ziji v LruCache a bitmapa stranky
     * v loader cache, nic se nerecycluje. Kdyz writer nestiha (cteni rychle listuje),
     * capture se pro danou stranku zahodi - dukazu je i tak dost, zpomalovat cteni se nesmi.
     */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "visual-capture").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    @Volatile private var queued = 0
    private const val MAX_QUEUED_PAGES = 3

    data class BubbleCapture(
        val index: Int,
        val state: String,
        val rectNorm: FloatArray,   // left, top, right, bottom - v prostoru ORIGINALNI bitmapy
        val shapeRecovered: Boolean,
        val bgUniform: Boolean,
        val kind: String,           // sfx / art_text / untranslated / normal
        val rejectReason: String?,
        val patchNative: Boolean,
        val patchWidth: Int,
        val patchHeight: Int,
        val originalText: String,
        val translatedText: String,
    )

    /** Barvy prehledu podle stavu - sdilene s legendou v meta.json. */
    private const val COLOR_PATCHED = 0xFF3DDC84.toInt()     // zelena - zaplata v poradku
    private const val COLOR_RECOVERED = 0xFF64B5F6.toInt()   // modra - obrys obnoven, flat-fill
    private const val COLOR_REJECTED = 0xFFFF5252.toInt()    // cervena - recovery zamitnuto/prazdne
    private const val COLOR_OTHER = 0xFFFFD54F.toInt()       // zluta - ostatni stavy

    fun capture(
        context: Context,
        pageUrl: String,
        pageBitmap: Bitmap,
        bubbles: List<BubbleCapture>,
        patches: Map<Int, Bitmap>,
        masks: Map<Int, Triple<BooleanArray, Int, Int>> = emptyMap(),
    ) {
        if (!enabled || bubbles.isEmpty()) return
        if (queued >= MAX_QUEUED_PAGES) return
        queued++
        writer.execute {
            try {
                writeCapture(context, pageUrl, pageBitmap, bubbles, patches, masks)
            } finally {
                queued--
            }
        }
    }

    private fun writeCapture(
        context: Context,
        pageUrl: String,
        pageBitmap: Bitmap,
        bubbles: List<BubbleCapture>,
        patches: Map<Int, Bitmap>,
        masks: Map<Int, Triple<BooleanArray, Int, Int>>,
    ) {
        runCatching {
            val root = File(context.getExternalFilesDir(null), DIRECTORY_NAME) ?: return
            val stamp = "${System.currentTimeMillis()}-${pageUrl.hashCode().toString(16)}"
            val dir = File(root, stamp)
            dir.mkdirs()

            // -- prehled: coarse bitmapa + boxy -----------------------------------------
            val overview = pageBitmap.copy(Bitmap.Config.ARGB_8888, true)
            if (overview != null) {
                val canvas = Canvas(overview)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = (overview.width / 400f).coerceAtLeast(1.5f)
                }
                val w = overview.width
                val h = overview.height
                for (b in bubbles) {
                    paint.color = when {
                        b.state == "PATCHED" -> COLOR_PATCHED
                        b.shapeRecovered -> COLOR_RECOVERED
                        b.rejectReason != null || b.state == "EMPTY" -> COLOR_REJECTED
                        else -> COLOR_OTHER
                    }
                    canvas.drawRect(
                        RectF(b.rectNorm[0] * w, b.rectNorm[1] * h, b.rectNorm[2] * w, b.rectNorm[3] * h),
                        paint,
                    )
                }
                File(dir, "overview.jpg").outputStream().use {
                    overview.compress(Bitmap.CompressFormat.JPEG, 82, it)
                }
                overview.recycle()
            }

            // -- per-bublina before/after ------------------------------------------------
            // Render-validace: index bubliny -> high-frequency hustota (viz RenderValidation).
            val validationBefore = mutableMapOf<Int, Double>()
            val validationAfter = mutableMapOf<Int, Double>()
            val captured = bubbles.take(MAX_BUBBLES_PER_PAGE)
            for (b in captured) {
                val l = (b.rectNorm[0] * pageBitmap.width).toInt().coerceIn(0, pageBitmap.width - 1)
                val t = (b.rectNorm[1] * pageBitmap.height).toInt().coerceIn(0, pageBitmap.height - 1)
                val r = (b.rectNorm[2] * pageBitmap.width).toInt().coerceIn(l + 1, pageBitmap.width)
                val bt = (b.rectNorm[3] * pageBitmap.height).toInt().coerceIn(t + 1, pageBitmap.height)
                val patch = patches[b.index]
                runCatching {
                    val crop = Bitmap.createBitmap(pageBitmap, l, t, r - l, bt - t)
                    File(dir, "b%02d_before.png".format(b.index)).outputStream().use {
                        crop.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    // Render-validace (JIYU-96): high-frequency hustota inkoustu v before vs
                    // after - viz RenderValidation. Pocita se jen kdyz existuje zaplata
                    // (u flat-fill recovery neni co hodnotit) a je zamerne NEZAVISLA na
                    // bgUniform - u textury cislo neni interpretovatelne jako zbytek, ale
                    // surova data se hodi pro offline analyzu (meta nese bgUniform vedle).
                    if (patch != null) {
                        val bx = IntArray(crop.width * crop.height)
                        crop.getPixels(bx, 0, crop.width, 0, 0, crop.width, crop.height)
                        val ax = IntArray(patch.width * patch.height)
                        patch.getPixels(ax, 0, patch.width, 0, 0, patch.width, patch.height)
                        // Poznamka k meritku: blurRadius 5px je v pixelech KAZDEHO snimku -
                        // crop a zaplata maji typicky podobne rozliseni (zaplata zije v
                        // rozliseni bubble regionu), takze pomer zustava srovnatelny.
                        validationBefore[b.index] = RenderValidation.interiorDeviationRatio(bx, crop.width, crop.height)
                        validationAfter[b.index] = RenderValidation.interiorDeviationRatio(ax, patch.width, patch.height)
                    }
                    crop.recycle()
                }
                if (patch != null) {
                    runCatching {
                        File(dir, "b%02d_after.png".format(b.index)).outputStream().use {
                            patch.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                    }
                }
                // Finalni maska pisma v rozliseni zaplaty - klicovy diagnosticky dukaz,
                // co presne se maskovalo (maskovane = bile).
                val maskTriple = masks[b.index]
                if (maskTriple != null) {
                    runCatching {
                        val (mask, mw, mh) = maskTriple
                        val px = IntArray(mw * mh) { i -> if (mask[i]) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
                        val maskBmp = Bitmap.createBitmap(px, mw, mh, Bitmap.Config.ARGB_8888)
                        File(dir, "b%02d_mask.png".format(b.index)).outputStream().use {
                            maskBmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                        maskBmp.recycle()
                    }
                }
            }
            // -- metadata -----------------------------------------------------------------
            val meta = JSONObject()
            meta.put("pageUrl", pageUrl)
            meta.put("capturedAt", System.currentTimeMillis())
            meta.put("pageWidth", pageBitmap.width)
            meta.put("pageHeight", pageBitmap.height)
            meta.put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            meta.put("legend", JSONObject().apply {
                put("green", "patched ok"); put("blue", "recovered shape flat-fill")
                put("red", "rejected/empty"); put("yellow", "other")
            })
            val arr = JSONArray()
            for (b in bubbles) {
                arr.put(JSONObject().apply {
                    put("index", b.index)
                    put("state", b.state)
                    put("rect", JSONArray(listOf(b.rectNorm[0], b.rectNorm[1], b.rectNorm[2], b.rectNorm[3])))
                    put("shapeRecovered", b.shapeRecovered)
                    put("bgUniform", b.bgUniform)
                    put("kind", b.kind)
                    if (b.rejectReason != null) put("rejectReason", b.rejectReason)
                    put("patchNative", b.patchNative)
                    put("patchSize", "${b.patchWidth}x${b.patchHeight}")
                    put("original", b.originalText.take(120))
                    put("translated", b.translatedText.take(160))
                    val vb = validationBefore[b.index]
                    val va = validationAfter[b.index]
                    if (vb != null && va != null) {
                        put("inkHfBefore", "%.4f".format(vb))
                        put("inkHfAfter", "%.4f".format(va))
                        put("residualInkRatio", "%.3f".format(RenderValidation.residualRatio(vb, va)))
                    }
                })
            }
            meta.put("bubbles", arr)
            // Strankove prekryvy boxu - ciste geometricky signal z rectNorm, viz
            // RenderValidation.overlappingPairs. Mirne dotyky jsou normalni (expanze
            // layoutu), pocita se az prunik pres 8% mensiho boxu.
            val (overlapCount, worstPair) = RenderValidation.overlappingPairs(bubbles.map { it.rectNorm })
            meta.put("overlapPairs", overlapCount)
            if (worstPair != null) meta.put("overlapWorst", "${worstPair.first}/${worstPair.second}")
            File(dir, "meta.json").writeText(meta.toString(2))

            // Observabilita: adb logcat -s RenderValidation - podezrele stranky/bubliny
            // pri beznem cteni, aniz by se musel otevirat capture adresar.
            if (BuildConfig.DEBUG) {
                val suspects = validationAfter.keys.mapNotNull { idx ->
                    val rr = RenderValidation.residualRatio(validationBefore[idx] ?: 0.0, validationAfter[idx] ?: 0.0)
                    if (rr >= 0.35) idx to rr else null
                }
                if (suspects.isNotEmpty() || overlapCount > 0) {
                    android.util.Log.d(
                        "RenderValidation",
                        "page ${pageUrl.takeLast(40)}: residualSuspects=${suspects.joinToString(",") { "b${it.first}(${"%.2f".format(it.second)})" }} overlapPairs=$overlapCount",
                    )
                }
            }

            trimStorage(root)
        }
    }

    /** Kruhovy limit uloziste - maze nejstarsi strankove adresare. */
    private fun trimStorage(root: File) {
        runCatching {
            val dirs = root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name } ?: return
            var total = dirs.sumOf { it.walkTopDown().filter { f -> f.isFile }.sumOf { f -> f.length() } }
            val it = dirs.iterator()
            while (total > MAX_TOTAL_BYTES && it.hasNext()) {
                val victim = it.next()
                val size = victim.walkTopDown().filter { f -> f.isFile }.sumOf { f -> f.length() }
                victim.deleteRecursively()
                total -= size
            }
        }
    }
}
