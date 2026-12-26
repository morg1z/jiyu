package com.haise.jiyu.translate

import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import com.haise.jiyu.util.report
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

// Klíče a (de)serializace cache přeložených stránek - vytaženo z TranslateRepository (bez změny chování).

/**
 * Klíč cache stránky - obsahuje [TranslateRepository.PIPELINE_VERSION], viz komentář tam.
 *
 * [includeSfx] = `true` (uživatelské režimy [SfxTranslationMode.TRANSLATE] / [SfxTranslationMode.ANNOTATE],
 * JIYU-94) odděluje cache prostor s přeloženými SFX od výchozího bez SFX (`includeSfx = false`
 * zachovává beze změny původní klíč, takže existující cache při upgradu zůstane platná).
 * Přepínání mezi `ANNOTATE` a `TRANSLATE` sdílí stejný `::sfx` klíč bez nového API volání.
 */
internal fun pageCacheKey(
    chapterId: String,
    pageIndex: Int,
    targetLanguage: String,
    sourceLanguage: String,
    includeSfx: Boolean = false,
): String {
    val base = "$chapterId::$pageIndex::$sourceLanguage::$targetLanguage::v${TranslateRepository.PIPELINE_VERSION}"
    val sfxPart = if (includeSfx) "$base::sfx" else base
    // A/B validacni salt (F): GT arm a produkcni chain musi v cache koexistovat,
    // jinak by se vysledky armu zamichaly a mereni bylo k nicemu. Ve vychozim stavu
    // je klic bitove stejny jako driv - zadny produkcni dopad, PIPELINE_VERSION netreba.
    return if (TranslationLaneOverride.gtOnly) "$sfxPart::gt" else sfxPart
}

/**
 * Klíč cache přeložených novel. [PIPELINE_VERSION] tu dřív CHYBĚL, i když ho klíč
 * stránek má odjakživa - překlady novel se proto po opravě promptu nikdy nepřepočítaly
 * a uživatel viděl starou, rozbitou verzi navždycky. Přesně tomu mělo verzování zabránit.
 */
internal fun novelCacheKey(chapterId: String, sourceLanguage: String, targetLanguage: String): String {
    val base = "$chapterId::$sourceLanguage::$targetLanguage::v${TranslateRepository.PIPELINE_VERSION}"
    // A/B validacni salt (F) - viz pageCacheKey.
    return if (TranslationLaneOverride.gtOnly) "$base::gt" else base
}

/**
 * Kanonický otisk glosáře (16 hex znaků SHA-256; prázdný řetězec pro prázdný glosář).
 * Nezávisí na pořadí vložení do mapy (audit OCR-14).
 */
internal fun glossaryCacheFingerprint(glossary: Map<String, String>): String {
    if (glossary.isEmpty()) return ""
    val md = MessageDigest.getInstance("SHA-256")
    glossary.entries
        .map { it.key.trim().lowercase() to it.value.trim() }
        .sortedWith(compareBy({ it.first }, { it.second }))
        .forEach { (src, tgt) ->
            md.update(src.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(tgt.toByteArray(Charsets.UTF_8))
            md.update('\n'.code.toByte())
        }
    return md.digest().take(8).joinToString("") { "%02x".format(it) }
}

/**
 * Ověří, zda uložený záznam cache pořád odpovídá aktuálnímu obsahu stránky (a případně glosáři).
 * Starší záznamy s prázdným otiskem (`""`) zůstávají platné (politika důvěry + backfill jako
 * u novel v JIYU-12), neshoda neprázdných otisků znamená cache miss (audit OCR-14).
 */
internal fun isPageCacheValid(
    entity: TranslatedPageEntity,
    currentContentHash: String?,
    currentGlossaryHash: String? = null,
): Boolean {
    if (currentContentHash != null && entity.contentHash.isNotEmpty() && entity.contentHash != currentContentHash) {
        return false
    }
    if (currentGlossaryHash != null && entity.glossaryHash.isNotEmpty() && entity.glossaryHash != currentGlossaryHash) {
        return false
    }
    return true
}

internal fun List<TranslatedBlock>.toCacheJson(): String = JSONArray().also { arr ->
    forEach { b ->
        arr.put(JSONObject().apply {
            put("orig", b.originalText)
            put("trans", b.translatedText)
            put("disp", b.displayText)
            put("bg", b.bgColorArgb)
            put("bgBottom", b.bgColorBottomArgb)
            put("sfx", b.isSfx)
            if (b.sfxTranslated) put("sfxTrans", true)
            put("artText", b.isArtText)
            put("lc", b.lineCount)
            put("type", b.bubbleType.name)
            put("untrans", b.isUntranslated)
            put("degraded", b.degraded)
            put("seamCover", b.seamCover)
            b.seamSpanLF?.let { put("spanL", it.toDouble()) }
            b.seamSpanRF?.let { put("spanR", it.toDouble()) }
            put("bgUniform", b.bgUniform)
            put("nlh", b.nativeLineHeightF.toDouble())
            b.shape?.let { shape ->
                put("shape", JSONArray().apply {
                    shape.forEach { p ->
                        put(JSONArray().apply { put(p.yF.toDouble()); put(p.leftF.toDouble()); put(p.rightF.toDouble()) })
                    }
                })
            }
            // put(String, float) na Android org.json.JSONObject neexistuje (jen desktopová
            // verze knihovny) -> NoSuchMethodError za běhu. Double overload existuje vždy.
            put("l", b.leftF.toDouble())
            put("t", b.topF.toDouble())
            put("r", b.rightF.toDouble())
            put("b", b.bottomF.toDouble())
        })
    }
}.toString()

/**
 * Deserializace uložených bloků. `null` = poškozený/nečitelný záznam - volající ho
 * má brát jako cache MISS (stránka se přeloží znovu a řádek se přepíše). Dřív se
 * vracel `emptyList()`, což [TranslateRepository.getCachedPage] hlásil jako platný
 * cache hit - rozbitý řádek pak znamenal trvale prázdnou stránku, která se nikdy
 * nepřepočítala (audit TR-4).
 * disp/bg/sfx/lc/shape/type chybí ve starších cache záznamech - optXxx s výchozí
 * hodnotou stejnou jako [TranslatedBlock] defaults, ať se nic nerozbije.
 */
internal fun TranslatedPageEntity.toBlocks(): List<TranslatedBlock>? = try {
    val arr = JSONArray(blocksJson)
    List(arr.length()) { i ->
        val o = arr.getJSONObject(i)
        val translated = o.getString("trans")
        val shapeArr = o.optJSONArray("shape")
        val shape = if (shapeArr != null) {
            List(shapeArr.length()) { j ->
                val p = shapeArr.getJSONArray(j)
                BubbleShapePoint(yF = p.getDouble(0).toFloat(), leftF = p.getDouble(1).toFloat(), rightF = p.getDouble(2).toFloat())
            }
        } else null
        TranslatedBlock(
            originalText = o.getString("orig"),
            translatedText = translated,
            leftF = o.getDouble("l").toFloat(),
            topF = o.getDouble("t").toFloat(),
            rightF = o.getDouble("r").toFloat(),
            bottomF = o.getDouble("b").toFloat(),
            displayText = o.optString("disp", translated),
            bgColorArgb = if (o.has("bg")) o.getInt("bg") else DEFAULT_BUBBLE_BG_ARGB,
            // Starší cache záznamy nemají "bgBottom" - fallback na horní barvu (stejné
            // chování jako TranslatedBlock default), takže degradují na plnou barvu bez
            // gradientu místo pádu, dokud se stránka znovu nepřeloží.
            bgColorBottomArgb = o.optInt("bgBottom", if (o.has("bg")) o.getInt("bg") else DEFAULT_BUBBLE_BG_ARGB),
            isSfx = o.optBoolean("sfx", false),
            // Starší cache záznamy nemají "sfxTrans" - default false (záměrně nepřeložené SFX).
            sfxTranslated = o.optBoolean("sfxTrans", false),
            // Starší cache záznamy nemají "artText" - default false (žádná bublina se
            // nikdy neoznačila za art-text), takže se vykreslují jako dosud.
            isArtText = o.optBoolean("artText", false),
            lineCount = o.optInt("lc", 1),
            shape = shape,
            bubbleType = try { BubbleType.valueOf(o.optString("type", "SPEECH")) } catch (e: Exception) { BubbleType.SPEECH },
            isUntranslated = o.optBoolean("untrans", false),
            // Starší cache záznamy nemají "bgUniform" - default true (rovnoměrné pozadí)
            // odpovídá chování PŘED touhle změnou (heuristika roztahovala box stejně
            // štědře pro všechny bloky bez tvaru), takže staré záznamy vypadají stejně,
            // dokud se stránka znovu nepřeloží.
            bgUniform = o.optBoolean("bgUniform", true),
            // Starší cache záznamy nemají "nlh" - default 0f (neznámá nativní velikost)
            // znamená, že fitter spadne na dřívější chování (hledej rovnou největší
            // velikost, co se vejde), dokud se stránka znovu nepřeloží.
            nativeLineHeightF = o.optDouble("nlh", 0.0).toFloat(),
            // Starší cache záznamy nemají "seamCover" - default false (žádný blok se nikdy
            // neoznačil za krycí fragment), takže se vykreslují jako dosud.
            seamCover = o.optBoolean("seamCover", false),
            // Starší cache záznamy nemají "degraded" - default false (nevíme, že
            // stránka jela přes záložní model), chování stejné jako dosud.
            degraded = o.optBoolean("degraded", false),
            // Starší cache záznamy nemají "spanL"/"spanR" - null = blok není řezový pár
            // nebo pochází z dedupu bez spanu, krytí drží vlastní OCR rozsah jako dosud.
            seamSpanLF = if (o.has("spanL")) o.getDouble("spanL").toFloat() else null,
            seamSpanRF = if (o.has("spanR")) o.getDouble("spanR").toFloat() else null,
        )
    }
} catch (e: Exception) {
    // Poškozený/nečitelný cache záznam - null = cache miss, viz docstring výše.
    e.report("translate:cache:deserialize")
    null
}
