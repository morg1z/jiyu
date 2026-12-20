package com.haise.jiyu.translate

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.di.LlmHttpClient
import com.haise.jiyu.di.TranslateProxyHttpClient
import com.haise.jiyu.util.executeCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Prompt pro vision OCR eskalaci - čistý přepis textu z výřezu bubliny/regionu.
 *
 * Záměrně žádný překlad, žádný markdown, žádný komentář - výstup jde přímo do překladové
 * fronty jako náhrada rozpoznaného textu, takže jakýkoli balast ("The text says…") by se
 * překládal s ním. Vertikální sazba je v mangě běžná a vision modely ji bez instrukce občas
 * přepíšou v špatném pořadí sloupců; roztroušená drama sazba (ONENMELMING) zase potřebuje
 * výslovné svolení číst písmena v přirozeném pořadí, ne slepit podle pozic.
 */
internal const val VISION_OCR_PROMPT =
    "Transcribe ALL text visible in this manga/comic image exactly as written, in reading order. " +
        "Rules: output ONLY the raw text - no commentary, no translation, no markdown, no explanations. " +
        "Preserve line breaks where lines are visually separate. " +
        "For vertical text (Japanese/Chinese columns), read columns top-to-bottom, right-to-left. " +
        "For scattered or stylized dramatic lettering, transcribe the letters in natural reading order. " +
        "If the image contains no text, output nothing."

/**
 * Eskalační verdikt pro jeden rozpoznaný blok - čistá funkce (bez Bitmap, bez sítě),
 * testovatelná přímo (viz VisionOcrEscalationTest).
 *
 * Důvod existence: ML Kit/manga-ocr selhávají dvěma odlišnými režimy. Ten první - "nic
 * nerozpoznali" - pokrývá starý blank-fallback. Ten druhý je horší: vrací sebevědomě
 * ŠPATNÝ text a blank-fallback se na něj nikdy nespustí. Změřené signály (analýza
 * 2026-12-19, yaoshenji produkční cropy):
 *
 *  - glyfy ~15px jsou zkorumpované už ve zdrojovém JPEG a ML Kit v nich halucinuje znaky
 *    v každém měřítku (烈焰→烈炮, 捕捉→výmysly); 20px+ čte skoro bezchybně. Hranice
 *    eskalace je proto [SMALL_GLYPH_PX] - pod ní recognizeru nevěříme ANI KDYŽ něco vrátil.
 *    POZOR: kalibrace platí jen pro uniformní bubliny - white-on-dark art text halucinuje
 *    i při 35-50px (viz fromInvertedPass větev, F3 produkce yaoshenji ch.2).
 *  - roztroušená drama sazba dává neopravitelný OCR šum (ONENMELMING, AINTOHH2) - pozná se
 *    jako dlouhý versálkový latin token bez vokálů, viz [looksLikeScrambledLatin].
 *  - hustá CJK sazba v malých glyfech = kombinace obou problémů najednou.
 *  - F3 (v68): dva nové signály nezávislé na velikosti - white-on-dark provenance z
 *    invertovaného průchodu (ML Kit tam selhává i při velkých glyfech) a kana v nejaponském
 *    textu (přímý důkaz halucinace - legitimní čínština/korejština kanu nemá).
 */
internal object VisionOcrEscalation {

    /** Průměrná výška glyfu v px, pod kterou ML Kit u CJK halucinuje (změřeno ~15px zkorumpováno, 20px+ čisté). */
    internal const val SMALL_GLYPH_PX = 19f

    /**
     * @param blockHeightPx výška boxu bloku v pixelech stránky
     * @param lineCount počet řádků bloku (viz [RawTextBlock.lineCount])
     * @param text rozpoznaný text (už po merge) - prázdný = blank případ, ten řeší stará cesta
     * @param isVertical zda je blok sázený svisle (viz [RawTextBlock.isVertical])
     * @param isKnownLatinWord slovníkový dotaz pro latin tokeny (lowercase) - výchozí "všechno
     *   známé" vypíná slovníkový trigger; produkce předává en_wordlist_full z assets
     *   (viz [OcrEngine.enOcrWordlist]).
     */
    fun shouldEscalate(
        text: String,
        blockHeightPx: Float,
        lineCount: Int,
        isVertical: Boolean,
        isKnownLatinWord: (String) -> Boolean = { true },
        fromInvertedPass: Boolean = false,
        kanaExpected: Boolean = false,
    ): Boolean {
        if (text.isBlank()) return false
        val glyphPx = if (isVertical) {
            // U svislé sazby je "výška glyfu" šířka sloupce - tu z boxu nepoznáme, takže
            // svislé bloky hodnotíme jen přes textové signály níž.
            Float.MAX_VALUE
        } else {
            blockHeightPx / lineCount.coerceAtLeast(1)
        }
        val cjkHeavy = cjkRatio(text) >= 0.5f
        // Malé CJK glyfy - změřená halucinační zóna. Latin text ve stejné velikosti ML Kit
        // zvládá líp (jednodušší tvary), proto gate na cjkHeavy.
        if (cjkHeavy && glyphPx < SMALL_GLYPH_PX) return true
        // F3: white-on-dark provenance (invertovaný průchod). Kalibrace "20px+ čte bezchybně"
        // byla změřená na UNIFORMNÍCH bublinách; bílý text na tmavém art panelu ML Kit
        // halucinuje i při glyfech 35-50px (produkce yaoshenji ch.2 str.7: pitch 43-50px,
        // výstupy typu "军之城成破灭 前2很多族…(迷跑、"). Eskalace do [INVERTED_GLYPH_PX].
        if (cjkHeavy && fromInvertedPass && glyphPx < INVERTED_GLYPH_PX) return true
        // F3: kana v nejaponském textu je přímý důkaz halucinace - legitimní čínština/
        // korejština/latinka kanu nikdy neobsahuje (produkce: "赋凭借一己之カ成 师。").
        // U japonštiny je kana+kanji normální stav, tam trigger stát nesmí.
        if (!kanaExpected && hasKana(text)) return true
        // Zkomolená drama sazba - versálkový token mimo slovník (ONENMELMING, AINTOHH2).
        // False positive tu stojí jen jedno vision volání, které přečte správně - precision
        // triggeru je proto skoro nepodstatná, recall je ta cenná část.
        if (looksLikeScrambledLatin(text, isKnownLatinWord)) return true
        return false
    }

    /**
     * Hiragana/katakana v textu - viz [shouldEscalate]. Unicode bloky: hiragana 3040-309F,
     * katakana 30A0-30FF (včetně halfwidth není - halfwidth kana se v mangě nepíše).
     */
    internal fun hasKana(text: String): Boolean = text.any { it.code in 0x3040..0x30FF }

    /**
     * Horní hranice glyph pitch pro eskalaci white-on-dark bloků - viz [shouldEscalate].
     * Produkční maximum z garbled evidence yaoshenji ch.2: 50px pitch (6řádkový blok na
     * tmavém panelu), rezerva nad ním. Větší display lettering už ML Kit i na artu zvládá.
     */
    internal const val INVERTED_GLYPH_PX = 55f

    /** Podíl CJK znaků (Han + kana + hangul) z písmen textu - čínská/japonská/korejská sazba. */
    internal fun cjkRatio(text: String): Float {
        var letters = 0
        var cjk = 0
        for (ch in text) {
            if (ch.isLetter()) {
                letters++
                val cp = ch.code
                if (cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x3040..0x30FF || cp in 0xAC00..0xD7AF) cjk++
            }
        }
        return if (letters == 0) 0f else cjk.toFloat() / letters
    }

    /**
     * Versálkový latin token, který není slovníkové slovo - signatura roztroušené drama
     * sazby, kde ML Kit slepí tahy do neexistujícího "slova" (ONENMELMING, AINTOHH2).
     * Legitimní caps-lock lettering mangy ("WHAT DID YOU SAY?") slovníkem projde - jsou
     * to normální slova, jen velká. Tokens s číslicí (AINTOHH2) jsou podezřelé dvojnásob:
     * skutečná versálková slova číslice na konci nemívají.
     */
    internal fun looksLikeScrambledLatin(text: String, isKnownLatinWord: (String) -> Boolean): Boolean {
        for (token in text.split(Regex("\\s+"))) {
            val letters = token.filter { it.isLetter() }
            if (letters.length < 6) continue
            if (letters != letters.uppercase()) continue
            if (letters.any { it.code > 0x2000 }) continue // jen latin - CJK "versálky" neexistují
            val hasDigit = token.any { it.isDigit() }
            if (!isKnownLatinWord(letters.lowercase()) || hasDigit) return true
        }
        return false
    }
}

/**
 * Vision-LLM OCR eskalační klient - free chaina nad proxy mode "ocr":
 *
 *  1. **ovh** - OVHcloud AI Endpoints volá appka PŘÍMO (ne přes proxy): endpoint je
 *     anonymní veřejné API (žádný klíč, 2 req/min per IP per model), takže není co
 *     schovávat a limit per-IP se tím vztahuje na zařízení uživatele místo sdílené
 *     egress IP edge funkce. Qwen2.5-VL-72B-Instruct je na něm uznávaný strop čínského
 *     OCR (produkčně ověřeno 2026-12-19: přečetl yaoshenji crop, kde ML Kit halucinoval).
 *     POZOR: volá se přes [LlmHttpClient], NIKDY přes proxy klienta - ten nese
 *     TranslateAuthInterceptor s uživatelovým JWT a posílat ho cizímu hostu by bylo
 *     vyzrazení session tokenu.
 *  2. **gemini** - proxy lane, gemini-3.5-flash-lite (500 req/den free tier).
 *  3. **groq** - proxy lane, qwen/qwen3.8-27b vision (sdílí denní kvótu s textovým Groq).
 *  4. **openrouter** - proxy lane, nvidia/nemotron-3.5-super-vl:free.
 *
 * Chaina se řídí stejně jako textový překlad přes [ProviderHealth] - lane v prodlevě se
 * přeskakuje bez requestu. Klíče zdraví jsou per-lane ("ovh", "gemini", "groq",
 * "openrouter"); proxy lanes sdílejí zdraví s textovým překladem záměrně - je to tentýž
 * upstream účet s tou samou kvótou.
 */
@Singleton
class VisionOcrClient @Inject constructor(
    @TranslateProxyHttpClient private val proxyHttpClient: OkHttpClient,
    @LlmHttpClient private val directHttpClient: OkHttpClient,
    private val providerHealth: ProviderHealth,
) {
    val isProxyConfigured: Boolean
        get() = BuildConfig.SUPABASE_URL.isNotBlank() && !BuildConfig.SUPABASE_URL.contains("placeholder")

    /**
     * Přečte text z výřezu přes vision chainu. Vrátí rozpoznaný text, nebo null když
     * všechny lanes selžou/odmítnou (volající pak nechává původní OCR výsledek).
     *
     * POŘADÍ lanes je záměrné: OVH první pro kvalitu (72B Qwen je měřený strop CJK OCR),
     * Gemini druhý pro objem (500 RPD), zbytek záloha. Lane se vynechává, když je
     * v prodlevě ([ProviderHealth]) - typicky OVH po vyčerpání 2 req/min, takže objemnější
     * eskalace přejedou na Gemini bez zdržení.
     */
    suspend fun readText(crop: Bitmap): String? = withContext(Dispatchers.IO) {
        val pngBytes = ByteArrayOutputStream().use { stream ->
            crop.compress(Bitmap.CompressFormat.PNG, 100, stream)
            stream.toByteArray()
        }
        val base64 = Base64.encodeToString(pngBytes, Base64.NO_WRAP)
        for (lane in LANES) {
            if (!providerHealth.isAvailable(lane.healthKey)) continue
            if (lane.ovhModel == null && !isProxyConfigured) continue
            val text = if (lane.ovhModel != null) {
                callOvh(lane, base64)
            } else {
                callProxyLane(lane, base64)
            }
            if (!text.isNullOrBlank()) {
                providerHealth.markHealthy(lane.healthKey)
                return@withContext text.cleanVisionOutput()
            }
        }
        return@withContext null
    }

    /** OVH direct - anonymní, bez Authorization headeru (viz komentář třídy). */
    private suspend fun callOvh(lane: Lane, base64Image: String): String? {
        val body = JSONObject().apply {
            put("model", lane.ovhModel)
            put("temperature", 0.1)
            put("max_tokens", 2048)
            put("messages", org.json.JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("content", org.json.JSONArray()
                    .put(JSONObject().apply {
                        put("type", "image_url")
                        put("image_url", JSONObject().apply { put("url", "data:image/png;base64,$base64Image") })
                    })
                    .put(JSONObject().apply {
                        put("type", "text")
                        put("text", VISION_OCR_PROMPT)
                    })
                )
            }))
        }.toString()
        val request = Request.Builder()
            .url(OVH_URL)
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return executeVisionCall(directHttpClient, request, lane)
    }

    /** Proxy lane - mode "ocr", provider lane v payloadu (viz translate-proxy handleVisionOcr). */
    private suspend fun callProxyLane(lane: Lane, base64Image: String): String? {
        val body = JSONObject().apply {
            put("mode", "ocr")
            put("provider", lane.proxyProvider)
            put("image", base64Image)
            put("mediaType", "image/png")
            put("prompt", VISION_OCR_PROMPT)
        }.toString()
        val request = Request.Builder()
            .url("${BuildConfig.SUPABASE_URL}/functions/v1/translate-proxy")
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return executeVisionCall(proxyHttpClient, request, lane)
    }

    /**
     * Společné vykonání vision volání: čte text z OpenAI/proxy odpovědi, zdraví lane
     * aktualizuje podle výsledku. Null = lane nedodal (zkusí se další).
     *
     * Chyby se NElogují jako fatální - eskalace je best-effort vylepšení, ne nutná
     * podmínka překladu; selhání chainy znamená jen "zůstane původní OCR".
     */
    private suspend fun executeVisionCall(client: OkHttpClient, request: Request, lane: Lane): String? {
        return try {
            client.newCall(request).executeCancellable { resp ->
                val bodyText = resp.body?.string().orEmpty()
                when {
                    resp.code == 429 -> {
                        if (BuildConfig.DEBUG) Log.d(TAG, "${lane.healthKey}: 429 rate limited")
                        providerHealth.markUnavailable(lane.healthKey, resp.header("Retry-After")?.toDoubleOrNull())
                        null
                    }
                    !resp.isSuccessful -> {
                        if (BuildConfig.DEBUG) Log.d(TAG, "${lane.healthKey}: HTTP ${resp.code} ${bodyText.take(200)}")
                        // 5xx = přechodný výpadek - krátká prodleva; 4xx (ne-429) spíš
                        // trvalejší stav (model offline, změna API) - oboje řeší backoff.
                        providerHealth.markUnavailable(lane.healthKey)
                        null
                    }
                    else -> {
                        val json = runCatching { JSONObject(bodyText) }.getOrNull() ?: return@executeCancellable null
                        // Proxy chybový stav (upstream_rate_limited apod.) - lane odstavit
                        // jako by odmítl upstream přímo.
                        val error = json.optString("error")
                        if (error.isNotEmpty()) {
                            if (BuildConfig.DEBUG) Log.d(TAG, "${lane.healthKey}: proxy error=$error")
                            if (error == "upstream_rate_limited" || error == "upstream_error") {
                                providerHealth.markUnavailable(lane.healthKey, json.optDouble("retryAfterSeconds").takeIf { it > 0 })
                            }
                            return@executeCancellable null
                        }
                        json.optString("text").takeIf { it.isNotBlank() }
                    }
                }
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            if (BuildConfig.DEBUG) Log.d(TAG, "${lane.healthKey}: call failed: ${e.message}")
            providerHealth.markUnavailable(lane.healthKey)
            null
        }
    }

    /** Odstraní balast, který vision modely i přes instrukce občas přilepí (markdown fence, úvodní fráze). */
    private fun String.cleanVisionOutput(): String {
        var out = trim()
        if (out.startsWith("```")) {
            out = out.removePrefix("```").removeSuffix("```").trim()
        }
        // Model občas odpoví "The text reads: …" - prefíx před prvním novým řádkem/CJK znakem zahodit.
        val cjkOrNewline = out.indexOfFirst { it == '\n' || it.code in 0x2E80..0x9FFF }
        if (cjkOrNewline > 0 && cjkOrNewline < 40 && out.substring(0, cjkOrNewline).all { it.code < 0x2000 }) {
            val prefix = out.substring(0, cjkOrNewline).trimEnd(':', ' ', '\n')
            if (prefix.any { it.isLetter() } && prefix.length < 35) {
                out = out.substring(cjkOrNewline).trimStart('\n', ' ')
            }
        }
        return out.trim()
    }

    private data class Lane(val healthKey: String, val proxyProvider: String?, val ovhModel: String?)

    companion object {
        private const val TAG = "VisionOcrClient"
        private const val OVH_URL = "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1/chat/completions"
        /**
         * OVH lanes - anonymní endpoint má limit 2 req/min PER MODEL (měřeno 2026-12),
         * takže rotace přes víc vision modelů násobí bezklíčovou kapacitu. Pořadí =
         * kvalita CJK OCR: 72B Qwen je měřený strop, qwen3-vl je menší ale stále Qwen
         * rodina; mistral-small/nemotron-omni jsou neověřené na CJK - proto až za proxy
         * Gemini, který má jistou kvalitu i objem (500 RPD).
         */
        private val LANE_OVH_QWEN72 = Lane("ovh-qwen72", null, "Qwen2.5-VL-72B-Instruct")
        private val LANE_OVH_QWEN3VL = Lane("ovh-qwen3vl", null, "qwen3-vl-30b-a3b")
        private val LANE_OVH_MISTRAL = Lane("ovh-mistral", null, "Mistral-Small-3.2-24B-Instruct-2506")
        private val LANE_OVH_NEMOTRON = Lane("ovh-nemotron", null, "nemotron3-omni-30b")
        private val LANES = listOf(
            LANE_OVH_QWEN72,
            LANE_OVH_QWEN3VL,
            Lane("gemini", "gemini", null),
            Lane("groq", "groq", null),
            LANE_OVH_MISTRAL,
            LANE_OVH_NEMOTRON,
            Lane("openrouter", "openrouter", null),
        )
    }
}
