package com.haise.jiyu.translate

import android.util.Log
import com.haise.jiyu.di.TranslateProxyHttpClient
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray

/**
 * Překlad přes keyless webový endpoint Google Translate
 * (`translate.googleapis.com/translate_a/single?client=gtx`) - ten samý, který používá
 * webová verze Google Translate a řada open-source projektů. Nezadává se žádný API klíč,
 * služba je zdarma - sedí do pevného pravidla projektu "vše zdarma".
 *
 * Proč tahle vrstva existuje: Supabase proxy projekt (celá chytrá LLM řetězcová cesta
 * s manga promptem) může být nedostupný - smazaný/pozastavený projekt, nebo nevyplněné
 * `local.properties` u čerstvého checkoutu. Jediná zbývající záloha byl on-device ML Kit,
 * který překládá strojově doslovně bez jakéhokoli kontextu: "grand" (slang pro tisíc
 * dolarů) nechává nepřeložené, idiomy kalkuje ("the other day" -> "druhý den"), anglická
 * slova protékají do češtiny. Google Translate je stejně zdarma, ale kvalita je o třídu
 * výš - změřeno na reálných Chainsaw Man bublinách (2026-12):
 *
 *   "'S 60 GRAND A MONTH!"  ML Kit: "Je 60 Grand Měsíc!"     GT: "je 60 tisíc měsíčně!"
 *   "ONLY 70 GRAND LEFT..." ML Kit: "Pouze 70 Grand Left …"  GT: "zbývá jen 70 tisíc..."
 *
 * Dvě empirické zkušenosti z měření, které tahle implementace respektuje:
 *
 * 1) VSTUP VE VERSÁLKÁCH výrazně zhoršuje kvalitu GT ("60 TISKOVÝCH MĚSÍCŮ!" místo
 *    "tisíc") - manga lettering je skoro vždy all-caps, proto se před odesláním
 *    normalizuje na lowercase (viz [normalizeCasing]).
 * 2) Endpoint zachovává strukturu řádků dostatečně spolehlivě pro newline-batching
 *    (stejný trik jako [OnDeviceTranslator]); při neshodě počtu řádků se chunk
 *    přeloží znovu po jednom.
 *
 * Slim cesta v řetězci providerů: za posledním cloudovým pokusem, PŘED on-device ML Kit
 * (který zůstává finální offline záchrana). Narozdíl od LLM cesty tu neběží žádný manga
 * prompt, glosář se aplikuje přes placeholdery stejně jako u ML Kit.
 *
 * Poznámka k fair-use: endpoint je neveřejný/nesmluvní, ale jde o běžně používaný
 * read-only dotaz stejné povahy jako webový klient; appka nepoužívá scraping obcházející
 * ochranu, neposílá žádná osobní data a frekvenci dotazů drží nízko - celkový počet
 * requestů je invariantní vůči paralelizaci (ta zkracuje jen wall time), souběžnost
 * je semaforem capovaná na 3 a mezi dávkami zůstává zdvořilostní prodleva
 * v TranslateRepository.
 */
@Singleton
class GoogleWebTranslateClient @Inject constructor(
    @TranslateProxyHttpClient baseHttpClient: OkHttpClient,
) {

    /**
     * Odvozený klient s TĚSNÝMI timeouty - sdílí connection pool se základním, ale
     * nezdědí jeho 120s readTimeout laděný na pomalé LLM odpovědi proxy. Keyless GT
     * endpoint při throttlingu umí spojení přijmout a nikdy neodpovědět - se zděděným
     * timeoutem by jediný chunk visel 2x150s na dávku a překlad kapitoly se tvářil
     * mrtvě. Zdravá odpověď gtx je řádově stovky ms (změřeno 0.74s z telefonu i s
     * režií), takže 20s strop je velkorysý a přitom odsekne mrtvá spojení.
     */
    private val httpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    internal var clockMs: () -> Long = { System.currentTimeMillis() }
    private val rateLimitedUntilMs = AtomicLong(0L)

    internal fun resetRateLimitForTest() {
        rateLimitedUntilMs.set(0L)
    }

    private fun isRateLimited(): Boolean = clockMs() < rateLimitedUntilMs.get()

    /**
     * Přeloží sadu textů. Vrací seznam stejné délky jako vstup (null = konkrétní řetězec
     * se nepřeložil), nebo null celé při globálním selhání (síť, opakované 429) - aby
     * řetězec providerů pokračoval další zálohou.
     */
    suspend fun translate(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: Map<String, String> = emptyMap(),
    ): List<String?>? = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        if (isRateLimited()) return@withContext null
        val targetCode = toGoogleCode(targetLanguage) ?: return@withContext null
        val sourceCode = if (sourceLanguage.isBlank() || sourceLanguage == "Auto") {
            "auto"
        } else {
            toGoogleCode(sourceLanguage) ?: "auto"
        }

        val normalized = texts.map { normalizeCasing(it.replace(NEWLINE, " ").replace(CR, "").trim()) }
        // Cenzurované tokeny ("B****") rozloží GT překlad celé věty (validace v68:
        // "THAT SLIMY SON OF A B****" -> "TEN ŠTÍHLÝ SYN" - zbytek věty zahozen).
        // Sloučí se do glosářové mapy jako identity záznamy a projdou infrastrukturou
        // placeholderů - věta přežije intaktní a hvězdičková forma se po překladu vrátí.
        // Identity target znamená nulový vlastní restore kód (viz [CensorTokens]).
        val censorTokens = CensorTokens.extractAll(normalized)
        val effectiveGlossary = if (censorTokens.isEmpty()) {
            glossary
        } else {
            censorTokens.associateWith { it } + glossary
        }
        val glossaryEntries = prepareGlossary(effectiveGlossary)
        val prepared = normalized.map { applyGlossaryPlaceholders(it, glossaryEntries) }

        val chunks = chunkTexts(prepared)
        // B4 paralelizace (produkční měření v68: google_web hit median 8,3s/dávku -
        // 4 chunky po 8 bublinách sériově, každý ~0,74s latence z telefonu, navíc
        // per-item fallback storm při mismatchi oddělovače). Chunky v rámci jedné
        // dávky jsou nezávislé (kontext recentLines je per-dávka vstup, ne per-chunk
        // výstup), takže je nic nebrání spustit souběžně - wall time dávky z sumy
        // chunků klesne na nejpomalejší chunk. Souběžnost skutečných requestů
        // omezuje sdílený semafor (bursty per-item fallbacku z více chunků najednou
        // by jinak mohly vypadat jako útok na keyless endpoint). Zdvořilost vůči GT
        // drží stále 800ms prodleva mezi dávkami v TranslateRepository.
        val requestPermits = kotlinx.coroutines.sync.Semaphore(GT_MAX_PARALLEL_REQUESTS)
        val chunkResults = coroutineScope {
            chunks.map { chunk ->
                async {
                    translateChunk(chunk, sourceCode, targetCode, glossaryEntries, requestPermits)
                }
            }.awaitAll()
        }
        // Celý chunk se nepodařil ani po retry - sitě vypadly / throttling.
        // Návrat null pro CELOU stránku (ne jen chunk), aby další provider
        // v řetězci dostal šanci na kompletní výsledek místo polovičního.
        if (chunkResults.any { it == null }) return@withContext null
        val result = chunkResults.filterNotNull().flatten()
        if (result.size != texts.size) return@withContext null
        result
    }

    /**
     * Versálkový manga lettering převede na lowercase - GT pak pozná slang a idiomy
     * (viz komentář třídy). Prah: aspoň 70 % písmen uppercase a aspoň 4 písmena,
     * jinak se text nechává jak je (normální casing nesmíme rozbít - jména).
     */
    internal fun normalizeCasing(text: String): String {
        val letters = text.filter { it.isLetter() }
        if (letters.length < 4) return text
        val upper = letters.count { it.isUpperCase() }
        return if (upper * 100 / letters.length >= 70) text.lowercase() else text
    }

    private suspend fun translateChunk(
        chunk: List<String>,
        sourceCode: String,
        targetCode: String,
        entries: List<MtGlossaryPlaceholders.Entry>,
        requestPermits: kotlinx.coroutines.sync.Semaphore,
    ): List<String?>? {
        val joined = chunk.joinToString(ITEM_SEPARATOR)
        for (attempt in 0..1) {
            if (isRateLimited()) return null
            val translated = requestPermits.withPermit {
                requestTranslate(joined, sourceCode, targetCode)
            }
            if (translated == null) {
                if (isRateLimited()) return null
                if (attempt == 0) delay(RETRY_DELAY_MS) else return null
                continue
            }
            val parts = translated.replace(CR, "").split(ITEM_SEPARATOR).map { it.trim() }
            if (parts.size == chunk.size) {
                return parts.map { restoreGlossary(it, entries) }
            }
            if (isRateLimited()) return null
            // GT nespočítal oddělovače - přeložit znovu po jednom (v rámci stejné dávky).
            // Per-item fallback paralelně (semaforem omezeno) - seriová varianta
            // stála na dávce 25 bublin ~8s wall time (produkce v68), paralelní
            // běh zkrátí fallback storm na zlomek bez zvýšení celkového počtu
            // requestů. Pořadí výsledků drží indexace async úloh.
            val perItemResults = coroutineScope {
                chunk.map { item ->
                    async {
                        if (isRateLimited()) return@async null
                        requestPermits.withPermit {
                            requestTranslate(item, sourceCode, targetCode)
                        }?.let { restoreGlossary(it.trim(), entries) }
                    }
                }.awaitAll()
            }
            val anyNull = perItemResults.any { it == null }
            // Když se nepodařil ani jeden jednotlivý dotaz, je to globální výpadek.
            return if (anyNull && perItemResults.all { it == null }) null else perItemResults
        }
        return null
    }

    /**
     * Jeden HTTP dotaz na gtx endpoint. Odpověď je JSON pole: první prvek je pole
     * segmentů [přeloženýText, zdrojovýText, ...], které se spojí. null při chybě.
     */
    private fun requestTranslate(text: String, sourceCode: String, targetCode: String): String? {
        if (text.isBlank() || isRateLimited()) return null
        val url = buildString {
            append("https://translate.googleapis.com/translate_a/single?client=gtx&sl=")
            append(sourceCode)
            append("&tl=")
            append(targetCode)
            append("&dt=t&q=")
            append(java.net.URLEncoder.encode(text, "UTF-8"))
        }
        return try {
            val request = Request.Builder()
                .url(url)
                // Webový klient se hlásí prohlížečovým UA - bez něj endpoint občas
                // odpovídá 403 (změřeno v jiných OSS projektech používajících gtx).
                .header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 429) {
                        val retrySec = response.header("Retry-After")?.trim()?.toLongOrNull()
                            ?.coerceIn(MIN_RATE_LIMIT_COOLDOWN_SEC, MAX_RATE_LIMIT_COOLDOWN_SEC)
                            ?: DEFAULT_RATE_LIMIT_COOLDOWN_SEC
                        rateLimitedUntilMs.set(clockMs() + retrySec * 1000L)
                        Log.w(TAG, "gtx HTTP 429 (cooldown ${retrySec}s)")
                    } else {
                        Log.w(TAG, "gtx HTTP ${response.code}")
                    }
                    return null
                }
                val body = response.body?.string() ?: return null
                val root = JSONArray(body)
                val segments = root.optJSONArray(0) ?: return null
                buildString {
                    for (i in 0 until segments.length()) {
                        val seg = segments.optJSONArray(i) ?: continue
                        append(seg.optString(0, ""))
                    }
                }.takeIf { it.isNotBlank() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "gtx request failed", e)
            null
        }
    }

    private fun chunkTexts(texts: List<String>): List<List<String>> {
        if (texts.isEmpty()) return emptyList()
        val chunks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentLen = 0
        for (text in texts) {
            if (current.isNotEmpty() && (currentLen + text.length > BATCH_CHAR_LIMIT || current.size >= BATCH_MAX_ITEMS)) {
                chunks += current
                current = mutableListOf()
                currentLen = 0
            }
            current += text
            currentLen += text.length
        }
        if (current.isNotEmpty()) chunks += current
        return chunks
    }

    // Substituce/obnova glosářových pojmů je od 2026-12-21 sdílená s ML Kit lanem
    // v [MtGlossaryPlaceholders] - obě lanes měly stejný bug (case-sensitive shoda
    // nechala all-caps lettering bez ochrany → produkční POPOCHITA/BOCHITĚ/DEDENJI,
    // validace v68 U1) a fix se nesmí znovu rozejít.
    private fun prepareGlossary(glossary: Map<String, String>) = MtGlossaryPlaceholders.prepare(glossary)

    private fun applyGlossaryPlaceholders(text: String, entries: List<MtGlossaryPlaceholders.Entry>) =
        MtGlossaryPlaceholders.substitute(text, entries)

    private fun restoreGlossary(text: String, entries: List<MtGlossaryPlaceholders.Entry>): String? {
        if (text.isBlank()) return null
        return MtGlossaryPlaceholders.restore(text, entries).takeIf { it.isNotBlank() }
    }

    companion object {
        private const val TAG = "GoogleWebTranslate"
        private const val BATCH_CHAR_LIMIT = 1500
        private const val BATCH_MAX_ITEMS = 8
        private const val RETRY_DELAY_MS = 1200L
        private const val MIN_RATE_LIMIT_COOLDOWN_SEC = 60L
        private const val DEFAULT_RATE_LIMIT_COOLDOWN_SEC = 120L
        private const val MAX_RATE_LIMIT_COOLDOWN_SEC = 300L

        /**
         * Semafor skutečných GT requestů v rámci jedné dávky (chunky + per-item
         * fallbacky) - keyless endpoint zvládne malou souběžnost běžně (weboví
         * klienti ji dělají nativně), ale burst 8 items x 4 chunky najednou už
         * by mohl vypadat jako throttlingová výzva. 3 je konzervativní střed.
         */
        private const val GT_MAX_PARALLEL_REQUESTS = 3
        private const val NEWLINE = "\n"
        private const val CR = "\r"
        private const val ITEM_SEPARATOR = "\n"

        /**
         * Jazykové kódy pro GT - shodné s ISO 639-1, výjimka čínština (GT rozlišuje
         * zjednodušenou/tradiční). Zdrojové názvy jsou display names z [LanguageMap].
         */
        internal fun toGoogleCode(languageName: String): String? = when (languageName) {
            "Czech" -> "cs"
            "English" -> "en"
            "Japanese" -> "ja"
            "Korean" -> "ko"
            "Chinese" -> "zh-CN"
            "Chinese (Traditional)" -> "zh-TW"
            "German" -> "de"
            "French" -> "fr"
            "Spanish" -> "es"
            "Russian" -> "ru"
            "Portuguese" -> "pt"
            "Italian" -> "it"
            "Polish" -> "pl"
            "Turkish" -> "tr"
            "Dutch" -> "nl"
            "Arabic" -> "ar"
            "Hindi" -> "hi"
            "Thai" -> "th"
            "Vietnamese" -> "vi"
            "Indonesian" -> "id"
            else -> null
        }
    }
}
