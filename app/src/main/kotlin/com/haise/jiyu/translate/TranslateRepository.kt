package com.haise.jiyu.translate

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.TranslatedNovelDao
import com.haise.jiyu.data.db.ManualTranslationDao
import com.haise.jiyu.data.db.TranslatedPageDao
import com.haise.jiyu.data.db.entity.TranslatedNovelEntity
import com.haise.jiyu.data.db.entity.ManualTranslationEntity
import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import com.haise.jiyu.util.DeviceResourcePolicy
import com.haise.jiyu.util.report
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

@Singleton
class TranslateRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: okhttp3.OkHttpClient = okhttp3.OkHttpClient(),
    private val ocrEngine: OcrEngine,
    private val pageBitmapLoader: PageBitmapLoader,
    private val groqClient: GroqTranslateClient,
    private val geminiClient: GeminiTranslateClient,
    private val glossaryRepository: GlossaryRepository,
    // Nullable + default: testy konstruující repo ručně (14 souborů) nemusí nic měnit;
    // null = akumulace návrhů vypnutá. Hilt produkci naplní přes @Inject constructor repozitáře.
    private val glossarySuggestionRepository: GlossarySuggestionRepository? = null,
    private val providerHealth: ProviderHealth,
    private val mangaDao: MangaDao,
    private val dao: TranslatedPageDao,
    private val novelDao: TranslatedNovelDao,
    private val manualDao: ManualTranslationDao,
    private val byokClient: ByokTranslateClient,
    private val googleWebClient: GoogleWebTranslateClient,
    /**
     * Free vision OCR chaina (OVH direct -> proxy gemini/groq/openrouter) pro eskalaci
     * podezřelých bloků - viz [visionOcrFallbackFor]. Null výchozí jen kvůli JVM testům,
     * které repository konstruují napřímo bez Hiltu a eskalaci nepotřebují (v produkci
     * ho Hilt vždycky naplní).
     */
    private val visionOcrClient: VisionOcrClient? = null,
) {
    val isApiKeyConfigured: Boolean get() = groqClient.isConfigured

    /**
     * Fire-and-forget scope pro stahovani OCR modelu na pozadi - vazne na zivot singletonu,
     * SupervisorJob izoluje selhani stahovani od zbytku repozitare. Schvalne mimo strukturovanou
     * konkurenci prekladu: download ma preckat i zruseni jedne kapitoly (dalsi spusteni navaze
     * na dokonceny soubor, ne na napul stazeny .tmp).
     */
    private val rapidOcrDownloadScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /**
     * Spusti on-demand stazeni PP-OCRv6 rec modelu (21MB, pinovany sha256 - viz
     * [RapidOcrModelManager]) na pozadi, pokud jeste neni stazeny. Gate na cinstinu:
     * unified slovnik pokryva zh+ja+latin, ale hangul nema vubec a pro japanese cestu
     * cte manga-ocr - jediny jazyk, kde rescue realne pomaha, je cinstina (manhua).
     * "Auto" zahrnuto schvalne: jednorazova cena 21MB je mensi nez dve stranky manhua
     * a pro auto-detekovanou cinstinu je to jedina cesta, jak rescue vubec zapnout.
     */
    /**
     * Test seam (stejny vzor jako [ocrDispatcher]): JVM testy vypinaji prefetch, aby
     * kapitolove testy s Chinese/Auto nezahazovaly 21MB download do robolectric sandboxu.
     */
    internal var rapidOcrDownloadEnabled: Boolean = true

    /**
     * Test seamy pro první-kapitolu await (audit yaoshenji: OCR doběhlo za 14 s, download
     * modelu za 17 s - první kapitola rescue nikdy neměla). JVM testy podstrčí probe/runner,
     * aby await logiku ověřily bez reálného stahování 21MB do sandboxu.
     */
    internal var rapidOcrIsDownloadedProbe: () -> Boolean = { RapidOcrModelManager.isDownloaded(context) }
    internal var rapidOcrDownloadRunner: suspend () -> Boolean = {
        val ok = RapidOcrModelManager.ensureDownloaded(context, okHttpClient)
        if (ok) RapidOcrRecognizer.warmup(context)
        ok
    }

    /** Strop čekání na download modelu před startem OCR - viz [awaitRapidOcrModelIfUseful]. */
    internal var rapidOcrAwaitTimeoutMs: Long = 20_000L

    /**
     * Dedup in-flight downloadu: prefetch i await se napojují na TENTÝŽ deferred, takže
     * souběžné kapitoly nestahují 21MB dvakrát do stejného .tmp (korupce → integrity
     * mismatch → zbytečný re-download). Dokončený (i neúspěšný) job se při dalším volání
     * nahradí novým - retry semantika zůstává.
     */
    private val rapidOcrDownloadMutex = Mutex()
    private var rapidOcrDownloadJob: kotlinx.coroutines.Deferred<Boolean>? = null

    private fun rapidOcrRelevantLanguage(sourceLanguage: String): Boolean =
        sourceLanguage == "Chinese" || sourceLanguage == "Chinese (Traditional)" || sourceLanguage == "Auto"

    private suspend fun rapidOcrDownloadDeferred(): kotlinx.coroutines.Deferred<Boolean> {
        rapidOcrDownloadMutex.withLock {
            rapidOcrDownloadJob?.takeIf { it.isActive }?.let { return it }
            if (rapidOcrIsDownloadedProbe()) return kotlinx.coroutines.CompletableDeferred(true)
            val job = rapidOcrDownloadScope.async {
                try {
                    rapidOcrDownloadRunner()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.report("translate:rapidocr:download")
                    false
                }
            }
            rapidOcrDownloadJob = job
            return job
        }
    }

    internal fun prefetchRapidOcrModelIfUseful(sourceLanguage: String) {
        if (!rapidOcrDownloadEnabled) return
        if (!rapidOcrRelevantLanguage(sourceLanguage)) return
        if (rapidOcrIsDownloadedProbe()) return
        rapidOcrDownloadScope.launch { rapidOcrDownloadDeferred() }
    }

    /**
     * První-kapitola race fix (audit yaoshenji ch.2): OCR první kapitoly po instalaci
     * doběhlo za ~14 s, ale download rescue modelu trval ~17 s - rescue se nikdy
     * neaktivovalo a první kapitola měla systematicky horší OCR než všechny další.
     * Před startem OCR se na in-flight download počká s timeouts stropem: cena je
     * jednorázová (jen úplně první CJK kapitola po instalaci), zisk je rescue kvalita
     * napořád. Po timeoutu/failu pipeline pokračuje bez rescue jako dosud - čekání
     * nikdy neblokuje překlad natvrdo.
     */
    internal suspend fun awaitRapidOcrModelIfUseful(sourceLanguage: String) {
        if (!rapidOcrDownloadEnabled) return
        if (!rapidOcrRelevantLanguage(sourceLanguage)) return
        if (rapidOcrIsDownloadedProbe()) return
        val job = rapidOcrDownloadDeferred()
        if (job.isCompleted) return
        withTimeoutOrNull(rapidOcrAwaitTimeoutMs) { job.await() }
    }

    // ── On-demand delivery of the 6 core/JA ONNX translation models ──────────
    internal var coreOnnxDownloadEnabled: Boolean = true
    internal var coreOnnxIsReadyProbe: (Boolean) -> Boolean = { includeJa ->
        OnnxModelManager.areModelsReady(context, includeJapaneseOcr = includeJa)
    }
    internal var coreOnnxDownloadRunner: suspend (Boolean) -> Boolean = { includeJa ->
        OnnxModelManager.ensureModelsDownloaded(context, okHttpClient, includeJapaneseOcr = includeJa)
    }
    internal var coreOnnxAwaitTimeoutMs: Long = 180_000L

    private val coreOnnxDownloadMutex = Mutex()
    private var coreOnnxDownloadJob: kotlinx.coroutines.Deferred<Boolean>? = null
    private var coreOnnxDownloadIncludesJa: Boolean = false

    private fun needsJapaneseOcrModels(sourceLanguage: String): Boolean =
        sourceLanguage == "Japanese" || sourceLanguage == "Auto"

    internal suspend fun awaitCoreOnnxModelsIfNeeded(sourceLanguage: String) {
        if (!coreOnnxDownloadEnabled) return
        val includeJa = needsJapaneseOcrModels(sourceLanguage)
        if (coreOnnxIsReadyProbe(includeJa)) return
        val deadlineMs = System.currentTimeMillis() + coreOnnxAwaitTimeoutMs
        repeat(2) {
            if (coreOnnxIsReadyProbe(includeJa)) return
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L) return
            val (job, jobCoversRequest) = coreOnnxDownloadMutex.withLock {
                val active = coreOnnxDownloadJob?.takeIf { it.isActive }
                if (active != null) {
                    active to (!includeJa || coreOnnxDownloadIncludesJa)
                } else if (coreOnnxIsReadyProbe(includeJa)) {
                    null to true
                } else {
                    coreOnnxDownloadIncludesJa = includeJa
                    rapidOcrDownloadScope.async {
                        try {
                            coreOnnxDownloadRunner(includeJa)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            e.report("translate:onnx:download")
                            false
                        }
                    }.also { coreOnnxDownloadJob = it } to true
                }
            }
            if (job == null) return
            val result = withTimeoutOrNull(remainingMs) { job.await() }
            if (result != true || jobCoversRequest) return
        }
    }

    suspend fun downloadAllOnnxModels(): Boolean =
        OnnxModelManager.ensureModelsDownloaded(context, okHttpClient, includeJapaneseOcr = true, includeAll = true)

    fun deleteAllOnnxModels() {
        OnnxModelManager.deleteAllDownloadedModels(context)
    }

    /**
     * Dispatcher per-stránkových OCR korutin v [translateChapter] - testy ho přepnou na
     * virtuální [kotlinx.coroutines.test.TestDispatcher], aby stránkové/permit timeouty
     * neběžely reálným časem (stejný seam-vzor jako `nowMs` u resolverů). Produkce drží
     * [Dispatchers.IO]; měnit jen z JVM testů.
     */
    internal var ocrDispatcher: CoroutineDispatcher = Dispatchers.IO

    /** Viz [OnDeviceTranslator.supportsLanguage] - jestli offline ML Kit záloha umí daný jazyk. */
    /** Smaže uložené překlady stránek i novel (Nastavení -> smazat cache překladů). */
    suspend fun clearCache() {
        dao.deleteAll()
        novelDao.deleteAll()
    }

    /** Počet uložených překladů (stránky + novely). */
    suspend fun cacheEntryCount(): Int = dao.count() + novelDao.count()

    fun onDeviceSupportsLanguage(targetLanguage: String): Boolean = onDeviceTranslator.supportsLanguage(targetLanguage)

    // ML Kit translator is created lazily; in unit tests it cannot be instantiated
    // because it needs Android Google Play Services.
    private val onDeviceTranslator by lazy { OnDeviceTranslator() }
    internal var novelOnDeviceTranslate: suspend (List<String>, String, String, Map<String, String>) -> List<String?> = { texts, src, tgt, gl ->
        onDeviceTranslator.translate(texts, src, tgt, gl)
    }

    // Stejný duvod jako [onDeviceTranslator] - lazy, aby unit testy (viz NovelCacheKeyTest),
    // které TranslateRepository konstruují napřímo bez Hiltu, nepotřebovaly Play Services.
    // Sdíleno mezi translateWithGemini a translateNovelChapter (viz isWrongTargetLanguage).
    private val languageIdentifier by lazy { LanguageIdentification.getClient() }

    /** Suspend obal nad ML Kit `LanguageIdentification` - stejný vzor jako [OnDeviceTranslator.identifyLanguage]. */
    private suspend fun identifyLanguageCode(text: String): String? {
        // getClient() HODÍ výjimku na zařízení bez Play services (degooglované ROMy) i v
        // JVM unit testech - bez runCatching by samotná inicializace klienta shodila celou
        // jazykovou pojistku i s překladovou dávkou, kterou hlídá (a to ve všech větvích -
        // Gemini, Groq/Byok i novel). Selhání detekce = null = "nejde rozhodnout" =
        // isWrongTargetLanguage vrátí false a dávka projde bez retry, což je bezpečný
        // degradovaný režim (stejná semantika jako addOnFailureListener níž).
        val client = runCatching { languageIdentifier }.getOrNull() ?: return null
        return suspendCancellableCoroutine { cont ->
            client.identifyLanguage(text)
                .addOnSuccessListener { code -> cont.resume(if (code == "und") null else code) }
                .addOnFailureListener { cont.resume(null) }
        }
    }

    private suspend fun glossaryFor(mangaId: String, targetLanguage: String): Map<String, String> {
        val stored = glossaryRepository.getMap(mangaId, targetLanguage)
        // CS seed glosář (Volume->Svazek apod., audit "Hlasitost") - uložený per-manga
        // záznam má vždy přednost (+ je univerzální - platí i pro BYOK/on-device cesty).
        return if (targetLanguage == "Czech") GeminiUltraPrompt.DEFAULT_CS_GLOSSARY + stored else stored
    }

    /**
     * EN slovník (~20k nejčastějších slov, `assets/en_common_words.txt`) pro slovníkový
     * lint v [cleanOcrLatinText]. Načte se jednou a sdílí; když asset chybí, lint se
     * prostě přeskočí (slovníková oprava je best-effort nadstavba, ne povinná fáze).
     */
    @Volatile
    private var enOcrDictionary: Set<String>? = null

    private fun enOcrDictionary(): Set<String> {
        enOcrDictionary?.let { return it }
        val loaded = runCatching {
            context.assets.open(EN_WORDLIST_ASSET).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
        }.getOrNull()
        if (loaded != null) enOcrDictionary = loaded
        return loaded.orEmpty()
    }

    /**
     * Velký EN slovník (~76k tvarů včetně infleksí, `assets/en_wordlist_full.txt`) -
     * JEN jako dehyphenační důkaz v [normalizeMtInput]: "KID-NAPPED" se spojí, protože
     * "kidnapped" je slovo, kdežto frekvenční 20k slovník [enOcrDictionary] inflekční
     * tvary méně častých slov neobsahuje. Do lint oprav se nemíchá - tam frekvenční
     * povaha malého slovníku brání false-positive opravám.
     */
    @Volatile
    private var enFullWordlist: Set<String>? = null

    private fun enFullWordlist(): Set<String> {
        enFullWordlist?.let { return it }
        val loaded = runCatching {
            context.assets.open(EN_FULL_WORDLIST_ASSET).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
        }.getOrNull()
        if (loaded != null) enFullWordlist = loaded
        return loaded.orEmpty()
    }

    /**
     * CS frekvenční slovník (~160k tvarů, `assets/cs_common_words.txt`) pro výstupní
     * lint [suspiciousCzechTokens] - pozná zkomoleniny typu "ZATÍŽETE"/"NEMYSL"/
     * "MUSELI". Stejný lazy/sdílený vzor jako [enOcrDictionary]; bez assetu se lint
     * přeskočí (prázdný slovník -> flaguje nic).
     */
    @Volatile
    private var csWordlist: Set<String>? = null

    private fun csWordlist(): Set<String> {
        csWordlist?.let { return it }
        val loaded = runCatching {
            context.assets.open(CS_WORDLIST_ASSET).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
        }.getOrNull()
        if (loaded != null) csWordlist = loaded
        return loaded.orEmpty()
    }

    /**
     * Jádro CS slovníku (top ~50k tvarů, `assets/cs_core_words.txt`) - čistá hlava
     * frekvenčního seznamu, kam titulkový šum ještě nedosáhl. Lint ho používá jako
     * výjimku z anglického-leak flagu: slovo v `en_common_words.txt` se odpustí jen
     * když je tady ("ale", "to"), nikdy jen protože se objevilo v ocásku velkého
     * slovníku (tam jsou i "enemy"/"line" z titulků).
     */
    @Volatile
    private var csCoreWordlist: Set<String>? = null

    private fun csCoreWordlist(): Set<String> {
        csCoreWordlist?.let { return it }
        val loaded = runCatching {
            context.assets.open(CS_CORE_WORDLIST_ASSET).bufferedReader().useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            }
        }.getOrNull()
        if (loaded != null) csCoreWordlist = loaded
        return loaded.orEmpty()
    }

    /**
     * Stránky (cacheId), u kterých se v téhle session už jednou retryly `isUntranslated`
     * bloky - viz cache-hit větev v [translatePage] a cache průchod v [translateChapter].
     * Bez ní by se trvale nepřeložitelný text pokoušel znovu při KAŽDÉM zobrazení stránky
     * nebo každém spuštění batch překladu.
     */
    private val untransRetriedPages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val degradedRetriedPages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Strop velikosti per-chapter/per-page singleton map ([untransRetriedPages],
     * [chapterTranslationMutexes]) - dlouha session s desitkami kapitol by je jinak
     * nafukovala bez omezeni (audit #33). Horni mez je "mekka": prekroceni jen uklizi,
     * neblokuje funkcionalitu.
     */
    private fun untransRetriedAdd(cacheId: String): Boolean {
        // Vycisteny set znamena jeden navic retry te stranky - neparatelna cena za
        // ohraniceni pameti; o mene invazivni reseni nestoji.
        if (untransRetriedPages.size > MAX_SINGLETON_CACHE_ENTRIES) untransRetriedPages.clear()
        return untransRetriedPages.add(cacheId)
    }

    /**
     * Per-chapter mutex serializující překladové zápisy (audit TR-6). Před tím nic
     * nechránilo souběžné [translatePage]/[translateChapter]/[translateNovelChapter]
     * nad stejnou kapitolou - reálně se potkávají: auto-překlad při otevření,
     * "Přeložit vše", [ReaderViewModel.retranslatePage], preload další kapitoly
     * a TranslateChapterWorker ze stažené kapitoly. Všechny čtou/píší stejné
     * `translated_page` řádky (cacheId = chapterId|pageIndex|jazyky) a seam-dedup
     * navíc dělá read-modify-write na SUSEDNÍ stránky (previousRaw/nextRaw), takže
     * se souběžné běhy vzájemně přebíjely - přešitá bublina pak mohla zůstat
     * vykreslená dvakrát (starý overlay + nový vítěz).
     *
     * Klíč je jen chapterId (jazyky schválně kolabují do stejného mutexu): překlad
     * stejné kapitoly do jiného jazyka by jinak souběžně zdvojil OCR nad stejnými
     * bitmapami i tlak na API kvótu. Čekání v [Mutex.withLock] je cancellable -
     * zrušená korutina ve frontě se uklidí sama.
     *
     * POZOR: [getCachedPage] záměrně lock NEBERE - volá se uvnitř zamčených sekcí
     * (úvodní cache průchod translateChapter by se jinak zdeadlockoval) i z read
     * path čtečky. Jeho shape-migration upsert je idempotentní přepis starého
     * formátu na nový - residuální race s probíhajícím překladem existuje, ale
     * prohraje jen proti čerstvému překladu (ten má novější formát už vždy).
     */
    private val chapterTranslationMutexes = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    private fun chapterMutex(chapterId: String): Mutex =
        chapterTranslationMutexes.getOrPut(chapterId) { Mutex() }
            .also {
                // Uklidet zamky mrtvych kapitol - zamceny Mutex vyhodit nesmime
                // (porusila by se serializace jeho drzitelu), odemcene ano.
                if (chapterTranslationMutexes.size > MAX_SINGLETON_CACHE_ENTRIES) {
                    chapterTranslationMutexes.entries
                        .filter { (_, m) -> !m.isLocked }
                        .take(chapterTranslationMutexes.size - MAX_SINGLETON_CACHE_ENTRIES)
                        .forEach { (k, m) -> chapterTranslationMutexes.remove(k, m) }
                }
            }

    /**
     * Má stránka blok označený `isUntranslated` (model vrátil echo/zkomoleninu), který
     * dává smysl zkoušet znovu? SFX/art bloky se nepočítají - ty se nepřekládají záměrně.
     * Poražený seamCover fragment taky ne - ten je schovaný pod krycí výplní a jeho
     * překlad nese viditelný vítěz na sousední stránce (která se retryne sama, když
     * je untrans). Blok bez jediného písmene (samotná interpunkce) taky ne - ten by
     * jen znovu proběhl a znovu skončil untrans.
     */
    /**
     * JIYU-98: degraded cache nesmi zmrznout jako finalni kvalita. Stranka prelozena
     * zaloznim modelem (viz DEGRADED_MODELS) se pri cache hitu prelozi znovu JEDNOU
     * za session - ale jen kdyz je primarni provider zase dostupny (jinak by retry
     * vyrobil zase jen degraded vysledek a spalil kvotu). Zrcadli echo-retry pattern
     * z [hasRetryableUntrans]: trvale degraded stranka pri nedostupnych primarnich
     * nevolá API pri kazdem zobrazeni.
     */
    internal fun hasDegradedBlocks(blocks: List<TranslatedBlock>): Boolean =
        blocks.any { it.degraded && it.countsTowardTranslationStats() && !it.isArtText }

    private fun degradedRetriedAdd(cacheId: String): Boolean {
        if (degradedRetriedPages.size > MAX_SINGLETON_CACHE_ENTRIES) degradedRetriedPages.clear()
        return degradedRetriedPages.add(cacheId)
    }

    /** true = aspon jeden primarni provider je obsluzny - podminka pro retry degraded cache. */
    private fun anyPrimaryAvailable(): Boolean =
        providerHealth.isAvailable("groq") || providerHealth.isAvailable("openrouter") || providerHealth.isAvailable(OVH_DIRECT_PROVIDER)

    internal fun hasRetryableUntrans(blocks: List<TranslatedBlock>): Boolean =
        blocks.any {
            it.isUntranslated && it.countsTowardTranslationStats() && !it.isArtText && !it.seamCover &&
                // TR-13: stejný práh jako fillUntranslatedBlocks (>=2 písmena) - blok
                // s jedním písmenem by stránku držel "retryable" donekonečna, ale
                // repair cesta ho nikdy neopraví, takže retry bylo jen mrhání API.
                it.originalText.count { c -> c.isLetter() } >= 2
        }

    /**
     * true = primární provider pro [targetLanguage] je schopný obsluhy hned - gate pro
     * NEPODSTATNÉ práce navíc (před-překlad další kapitoly na pozadí, viz
     * ReaderViewModel.preloadNextChapterMangaTranslation). Bez něj se při vyčerpané
     * kvótě primárního providera prefetchovalo přes levné záložní modely: výsledek se
     * trvale cachoval v degradované kvalitě a zároveň to spálilo malý denní rozpočet
     * zálohy na kapitolu, kterou si uživatel ještě ani neotevřel (důvod, proč se limit
     * najednou vyčerpal ~2x rychleji - dřív prefetch vůbec nebyl).
     *
     * Primární = první krok řetězce v [translateChapterSerialized] pro daný jazyk
     * (čeština jede přes "ultra" prompt na gemini, ostatní jazyky přes groq). Bez
     * nakonfigurované proxy je cesta on-device ML Kit, která žádnou kvótu nemá - tam
     * se neomezuje.
     */
    fun hasPrimaryProviderCapacity(targetLanguage: String): Boolean {
        if (!groqClient.isConfigured) return true
        val primary = if (targetLanguage == "Czech") "gemini" else "groq"
        return providerHealth.isAvailable(primary)
    }

    /**
     * Označí bloky, jejichž český překlad obsahuje podezřelé tokeny ([isSuspiciousCzechOutput]),
     * jako `isUntranslated` - tak projdou repair retry přes [fillUntranslatedBlocks] a když
     * ani jiný provider lepší výsledek nedá, čtenář uvidí originál místo zkomoleniny
     * (audit: radši anglické "THAT'S NOT WHAT I MEANT" než useknuté "TO JSEM NEMYSL.").
     */
    private fun flagSuspiciousCzechOutput(
        blocks: List<TranslatedBlock>,
        classified: List<ClassifiedBubble>,
        targetLanguage: String,
    ): List<TranslatedBlock> {
        if (targetLanguage != "Czech" || blocks.size != classified.size) return blocks
        val dictionary = csWordlist()
        if (dictionary.isEmpty()) return blocks
        var changed = false
        val result = blocks.mapIndexed { i, b ->
            // Korekce recurring typo-patternů (DŘÍŽET→DRŽET, LOWEC→LOVEC - validace v68)
            // před lintem: opravené tvary jsou platná čeština, takže je lint neflaguje
            // a zbytečný repair retry nespálí kvótu na reprodukci téže deterministické
            // halucinace. Koreguje se jen nečeský tvar na český - legitimní text je
            // z definice netknutý (viz [CzechTypoCorrections]).
            val corrected = if (b.isSfx || b.isArtText) {
                b
            } else {
                // Restaurace celovětní ztráty diakritiky (PRACE→PRÁCE - validace v68)
                // před lintem i typo korekcemi: restaurované tvary jsou platná čeština,
                // lint je proto neflaguje a neplýtvá se repair kvóta na reprodukci
                // deterministického stripu. Idempotentní - text s diakritikou gate
                // neprojde a funkce je pro něj identita (viz [CzechDiacriticsRestorer]).
                // Sanitace před vším: strip CJK rezidua („TOTO JE SMLOUVA だは") a kolaps
                // adjacent repetencí („ZAMĚSTNANCE ZAMĚSTNANCE") - obě evidence validace v68.
                // Reziduum by jinak zbylo v renderu čtenáři a repetice zbytečně zhoršuje fit;
                // čištěný tvar je pak vstupem diakritické restaurace i lintu.
                val sanitized = CzechOutputSanitizer.collapseRepetitions(
                    CzechOutputSanitizer.stripScriptResidue(b.translatedText),
                )
                val restored = if (CzechDiacriticsRestorer.needsRestoration(sanitized, csCoreWordlist())) {
                    CzechDiacriticsRestorer.restore(sanitized, csCoreWordlist())
                } else sanitized
                val fixed = CzechTypoCorrections.correct(restored)
                if (fixed != b.translatedText) {
                    changed = true
                    b.copy(translatedText = fixed)
                } else b
            }
            if (corrected.isSfx || corrected.isUntranslated || corrected.isArtText) {
                corrected
            } else if (isSuspiciousCzechOutput(corrected.translatedText, classified[i].raw.text, dictionary, enOcrDictionary(), csCoreWordlist())) {
                changed = true
                // Forenzika: přesně které tokeny rozhodly - z produkční diagnostiky pak jde
                // poznat false positive lintu (vlastní jména z CJK, vzácné tvary) bez reprodukce.
                val flagged = suspiciousCzechTokens(corrected.translatedText, classified[i].raw.text, dictionary, enOcrDictionary(), csCoreWordlist())
                corrected.copy(
                    isUntranslated = true,
                    untranslatedReason = "lint",
                    lintFlaggedTokens = flagged.take(5).joinToString(","),
                )
            } else corrected
        }
        return if (changed) result else blocks
    }

    /**
     * Kontrola kvality pro přijetí výsledku REPAIR retry v [fillUntranslatedBlocks] - bez
     * ní se zkomolenina z retry ("HLUPAKI" z auditu) tiše přijala jako hotový překlad,
     * protože se přepisovalo přímo do výsledku bez re-lintu. Leaked placeholdery
     * ("__g8__") odchytává [fillUntranslatedBlocks] samo, tady řešíme jen český lint.
     */
    private fun isRetryResultSuspicious(translated: String, source: String, targetLanguage: String): Boolean =
        // Zacyklený repair výsledek je špatný v JAKÉMKOLI cílovém jazyce - bez kontroly
        // by se zdegenerovaná smyčka z repair retry přijala jako oprava a vrátila se do
        // výsledku, před kterým původní loop právě utíkáme (JIYU-95 uniformita).
        isRepetitionLoop(translated) ||
            (targetLanguage == "Czech" &&
                isSuspiciousCzechOutput(translated, source, csWordlist(), enOcrDictionary(), csCoreWordlist()))

    /**
     * Self-review pass (WP11): stejný free proxy řetězec nechá model zkontrolovat vlastní
     * dvojice zdroj->překlad (verdikty OK/FIX/BAD, viz [TranslationReview]). Chytá chyby,
     * které slovníkový lint strukturálně neodhalí, protože všechna slova jsou platná
     * ("ZABIJ U TĚ", "PŘEDALI JSME MAČKY", "BYT MOŽNÉ MÍT DRINK").
     *
     * FIX se aplikuje jen když sám projde všemi kontrolami normálního překladu (lint +
     * verbatim + leaked token) - review tak nemůže propašovat horší text než měl vstup.
     * Neparsovatelná/nedostupná odpověď = fail-open, nic se nemění; jde o přídavnou
     * vrstvu nad překladem, ne o kritický krok.
     */
    private suspend fun applySelfReview(
        blocks: List<TranslatedBlock>,
        classified: List<ClassifiedBubble>,
        targetLanguage: String,
        /** true = překlad vyrobil degradovaný záložní model (viz DEGRADED_MODELS) -
         *  kvóta je právě vzácná a review volání by ji spálilo na kontrolu výstupu,
         *  který už je označený jako omezené kvality - review se přeskočí. */
        degraded: Boolean = false,
    ): List<TranslatedBlock> {
        if (targetLanguage != "Czech" || blocks.size != classified.size) return blocks
        if (degraded) return blocks
        // GT arm A/B validace (F): review je gemini LLM volani a v armu "svet bez LLM"
        // nema co delat - vystup GT armu musi byt cisty keyless GT, jinak se vysledky
        // zamichaji a mereni ztrati vypovidaci hodnotu.
        if (TranslationLaneOverride.gtOnly) return blocks
        // Bez nakonfigurovaného proxy nemá review smysl. Gate na primárního providera
        // (gemini), ne na allUnavailable: když gemini právě cooluje, review by pálilo
        // kvótu ZÁLOŽNÍHO providera na nepovinnou kontrolu - ta je pro samotný překlad
        // důležitější. Důvod, proč se limit najednou vyčerpal ~2x rychleji.
        if (!geminiClient.isConfigured || !providerHealth.isAvailable("gemini")) return blocks
        val indices = blocks.indices.filter { i ->
            val b = blocks[i]
            !b.isSfx && !b.isUntranslated && !b.isArtText &&
                b.translatedText.count { it.isLetter() } >= 3
        }
        if (indices.isEmpty()) return blocks
        val pairs = indices.map { classified[it].raw.text to blocks[it].translatedText }
        // Bez openrouter fallbacku - review je nepovinná kvalitní vrstva a nemá sahat
        // na kvótu záložního providera, když primární pokus selže (druhé volání na
        // dávku navíc). Fail-open, jak je u review zvykem.
        val raw = runReviewAttempt(pairs, "gemini", targetLanguage) ?: return blocks
        val verdicts = TranslationReview.parse(raw) ?: return blocks
        if (verdicts.isEmpty()) return blocks
        val csDict = csWordlist()
        val csCore = csCoreWordlist()
        val enDict = enOcrDictionary()
        val out = blocks.toMutableList()
        var changed = false
        indices.forEachIndexed { pos, i ->
            val r = verdicts[pos] ?: return@forEachIndexed
            when (r.verdict) {
                TranslationReview.Verdict.BAD -> {
                    changed = true
                    out[i] = out[i].copy(
                        translatedText = out[i].originalText,
                        displayText = out[i].originalText,
                        isUntranslated = true,
                        untranslatedReason = "review_bad",
                    )
                }
                TranslationReview.Verdict.FIX -> {
                    val fixed = r.fixed.trim()
                    if (fixed.isNotEmpty() && !hasLeakedToken(fixed) &&
                        !isSuspiciousVerbatimCopy(classified[i].raw.text, fixed) &&
                        !isSuspiciousCzechOutput(fixed, classified[i].raw.text, csDict, enDict, csCore)
                    ) {
                        changed = true
                        out[i] = out[i].copy(
                            translatedText = fixed,
                            displayText = ensureFallbackHyphens(fixed),
                            isArtText = out[i].isArtText || isArtTextEcho(classified[i].raw.text, fixed),
                        )
                    }
                }
                TranslationReview.Verdict.OK -> Unit
            }
        }
        return if (changed) out else blocks
    }

    /** Jedno review volání na jednom providerovi - jakékoli selhání vrací null (fail-open). */
    private suspend fun runReviewAttempt(
        pairs: List<Pair<String, String>>,
        provider: String,
        targetLanguage: String,
    ): String? = try {
        geminiClient.reviewPairs(pairs, provider, targetLanguage)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RateLimitedException) {
        null
    } catch (e: Exception) {
        e.report("translate:review:$provider")
        null
    }

    /**
     * Aplikuje registr jmen kapitoly/stránky ([ChapterNameRegistry], WP13) na hotové bloky:
     * (1) poškozené varianty jmen v překladu se sjednotí na kanonický tvar ze zdroje
     *     ("TSIJJIKAZE"->"TSUJIKAZE"), (2) identická zdrojová fráze dostane identický
     *     překlad ("NO WAY I'M GONNA DIE!" se podruhé přeloží stejně; z cache se může
     *     do-přeložit blok, který model tentokrát vynechal - a od TR-14 se retroaktivně
     *     do-překládá i DŘÍV zaznamenaný untranslated výskyt, když překlad dodal až
     *     pozdější výskyt téže fráze).
     */
    internal fun applyChapterConsistency(
        blocks: List<TranslatedBlock>,
        classified: List<ClassifiedBubble>,
        registry: ChapterNameRegistry,
    ): List<TranslatedBlock> {
        if (blocks.size != classified.size) return blocks
        var changed = false
        val out = blocks.mapIndexed { i, b ->
            if (b.isSfx || b.isArtText) return@mapIndexed b
            val (consistent, fromCache) = registry.consistentTranslation(
                classified[i].raw.text, b.translatedText, wasTranslated = !b.isUntranslated,
            )
            if (b.isUntranslated && !fromCache) {
                // Nepřeložený blok - translatedText JE anglický zdroj, na něj se cache
                // ani normalizace nesahají. Ale i ten zdroj je OCR text a jména v něm
                // bývají poškozená ("TAKEZO" bez makronu, co na stránce je) - displayText
                // proto přes registr projdeme, ať viditelný výstup neswapuje tvary
                // proti přeloženým bublinám ("TAKEZŌ!!" vs "TAKEZO.").
                val fixedDisplay = ensureFallbackHyphens(registry.normalizeText(b.originalText))
                if (fixedDisplay == b.displayText) return@mapIndexed b
                changed = true
                return@mapIndexed b.copy(displayText = fixedDisplay)
            }
            val named = registry.normalizeText(consistent)
            if (!fromCache && named == b.translatedText) return@mapIndexed b
            changed = true
            b.copy(
                translatedText = named,
                displayText = ensureFallbackHyphens(named),
                isUntranslated = false,
                // Blok je teď přeložený - reason popisující proč nebyl je zastaralý
                // (invariant: reason jen u finálně nepřeložených). Repair počitadlo se
                // nenavyšuje - consistency fill je lokální operace bez sítě, ne lane retry.
                untranslatedReason = null,
                isArtText = b.isArtText || isArtTextEcho(classified[i].raw.text, named),
            )
        }
        // TR-14: phraseCache se plní průběžně - první výskyt fráze, co byl
        // untranslated, minul cache-hit i když ji pozdější výskyt přeložil
        // (jednosměrný zápis: wasTranslated=false nic neukládá). Druhý průchod
        // nad právě těmi bloky je zdarma a doplní jim překlad z už zaplněné
        // cache, ať stejná věta nesvítí na stránce jednou česky, jednou anglicky.
        val retried = out.mapIndexed { i, b ->
            if (b.isSfx || b.isArtText || !b.isUntranslated) return@mapIndexed b
            val (consistent, fromCache) = registry.consistentTranslation(
                classified[i].raw.text, b.translatedText, wasTranslated = false,
            )
            if (!fromCache) return@mapIndexed b
            val named = registry.normalizeText(consistent)
            changed = true
            b.copy(
                translatedText = named,
                displayText = ensureFallbackHyphens(named),
                isUntranslated = false,
                untranslatedReason = null,
                isArtText = b.isArtText || isArtTextEcho(classified[i].raw.text, named),
            )
        }
        return if (changed) retried else blocks
    }

    /**
     * Krátký kontext o samotné maze (název/typ obsahu/žánry) pro [GeminiUltraPrompt] -
     * model bez něj nemá tušení, jestli překládá temné fantasy, komedii nebo herní systém,
     * a volí tón/slovník podle toho. Prázdný řetězec, když se manga nenajde nebo nemá
     * vyplněné žánry (starý/ještě nenačtený záznam) - prompt takový řádek prostě vynechá.
     *
     * Typ obsahu se přidává DVAKRÁT a je to schválně: jednou jako nálepka v závorce (kvůli
     * názvu díla) a jednou rozepsaný do pravidel ([GeminiUltraPrompt.mediumRules]). Ze
     * samotné nálepky si model musel domýšlet, co z ní plyne - a u manhwy si typicky
     * domyslel japonská oslovení.
     */
    private suspend fun mangaContextFor(mangaId: String): String {
        val manga = mangaDao.getById(mangaId) ?: return ""
        val genres = manga.genres.split(",").map { it.trim() }.filter { it.isNotBlank() }
        return GeminiUltraPrompt.buildMangaContext(manga.title, manga.contentType, genres, manga.translationContextNote)
    }

    /**
     * Vrátí přeložené bloky pro jednu stránku.
     * Cache-first: pokud jsou v Room, vrátí okamžitě.
     * @return bloky nebo emptyList() pokud OCR/API selže
     */
    suspend fun translatePage(
        pageUrl: String,
        chapterId: String,
        mangaId: String,
        pageIndex: Int,
        targetLanguage: String = "Czech",
        sourceLanguage: String = "Auto",
        forceRefresh: Boolean = false,
        sfxMode: SfxTranslationMode = SfxTranslationMode.DEFAULT,
        onAdjacentPageRewritten: suspend (pageIndex: Int, blocks: List<TranslatedBlock>) -> Unit = { _, _ -> },
    ): List<TranslatedBlock> =
        // TR-6: celá read-modify-write sekvence pod per-chapter mutexem - viz
        // chapterTranslationMutexes. Seam-dedup tu čte/přepisuje i SUSEDNÍ stránky,
        // takže nestačí serializovat jen stejný pageIndex.
        chapterMutex(chapterId).withLock {
            translatePageSerialized(
                pageUrl, chapterId, mangaId, pageIndex,
                targetLanguage, sourceLanguage, forceRefresh, sfxMode, onAdjacentPageRewritten,
            )
        }

    /** Tělo [translatePage] - běží už pod per-chapter mutexem, viz wrapper výše. */
    private suspend fun translatePageSerialized(
        pageUrl: String,
        chapterId: String,
        mangaId: String,
        pageIndex: Int,
        targetLanguage: String,
        sourceLanguage: String,
        // Uzivatelem vyzadane "preloz znovu" (viz ReaderViewModel.retranslatePage) - obejde
        // cache-hit zkratku nize, ale ulozeni vysledku (dao.upsert nize) uz je STEJNA cesta
        // jako pri normalnim cache-miss, takze existujici radek proste prepise (upsert =
        // REPLACE podle primarniho klice cacheId). Zadny novy zapis navic netreba.
        forceRefresh: Boolean = false,
        sfxMode: SfxTranslationMode = SfxTranslationMode.DEFAULT,
        /**
         * Ozve se, když dedup přešité bubliny přepíše cache PŘEDCHOZÍ stránky
         * (poražený fragment dostane seamCover - viz dropSliceBoundaryDuplicates). Bez
         * re-emise by čtečka držela in-memory starý seznam a fragment se vykreslil
         * dvakrát - jednou překlad z winner stránky, jednou starý overlay souseda
         * (audit RWS ch.215 - duplicitní text na přešití, jednou bíle jednou černě).
         */
        onAdjacentPageRewritten: suspend (pageIndex: Int, blocks: List<TranslatedBlock>) -> Unit = { _, _ -> },
    ): List<TranslatedBlock> {
        // A/B validacni seam (F) - stav override souboru se nacte jednou na stranku,
        // takze validacni skript preppne arm adb prikazem bez rebuildu/restartu.
        TranslationLaneOverride.refreshFromDevice(context)
        val translateSfx = sfxMode.translatesSfx
        if (!forceRefresh) getCachedPage(chapterId, pageIndex, targetLanguage, sourceLanguage, pageUrl, sfxMode)?.let { cached ->
            // Echo retry: cache stránky s isUntranslated bloky (model vrátil echo) se
            // považuje za hotovou jen po první retry v session - jinak by taková
            // bublina zůstala EN napořád (audit RWS ch.215 p91: "HUMANS, DON'T" drželo
            // EN přes všechna další otevření). Set.add -> true jen při prvním pokusu;
            // trvale nepřeložitelný text tak nevolá API při každém zobrazení stránky.
            val key = cacheId(chapterId, pageIndex, targetLanguage, sourceLanguage, translateSfx)
            if (!hasRetryableUntrans(cached) || !untransRetriedAdd(key)) {        prefetchRapidOcrModelIfUseful(sourceLanguage)

                // Degraded retry (JIYU-98): stránka ze záložního modelu se přepočítá
                // jednou za session, když už je primární řetězec zase obslužný - bez
                // toho by slabší překlad z doby vyčerpané kvóty zůstal zamrzlý jako
                // finální kvalita. Primárně nedostupný řetězec = vrať cache (retry by
                // stejně vyrobilo jen další degraded výstup).
                val degradedRetry = hasDegradedBlocks(cached) && anyPrimaryAvailable() && degradedRetriedAdd(key)
                if (!degradedRetry) return cached
            }
        }
        // Když jsou odstavení všichni cloud provideři, nemá smysl volat jejich řetězec,
        // ale on-device překlad (ML Kit) a keyless Google Web se zkusí jako poslední možnost.
        // Dřív se tu házelo RateLimitedException - to zabíjelo překlad i tehdy, když keyless
        // zálohy mohly normálně obsloužit (GT/ML Kit proxy vůbec nepoužívají). Kroky řetězce
        // se díky ProviderHealth přeskočí samy až na ty keyless, takže žádná hlídka není
        // potřeba - zde záměrně nic neházíme.

        // Stejný strop jako v translateChapter - bez něj by jedna zaseklá síťová odpověď
        // (viz komentář tam, až 180s na jeden obrázek) nechala appku bez zpětné vazby
        // stejně dlouho i tady, jen na jedné stránce místo celé kapitoly.
        val visionOcrBudget = newVisionOcrBudgetIfConfigured()
        // K čemu stránka došla, když OCR nic nenajde - pro diagnostiku (viz
        // TranslationDiagnostics), jinak se prázdná stránka od žádného záznamu
        // nepozná (vypadá jako crash mimo pipeline).
        var ocrOutcome = "timeout"
        // Nejlepsi dosud rozpoznana podoba stranky - recognize() ji postupne plni
        // pres onPartial sink; pri timeoutu se z ni posklada castecny vysledek misto
        // "bez textu" (audit OCR-3).
        val partial = AtomicReference<List<RawTextBlock>>(emptyList())
        // First-chapter race - viz translateChapterSerialized. Záměrně PŘED stránkovým
        // timeoutem: čekání na download by jinak sežralo budget samotného OCR.
        awaitCoreOnnxModelsIfNeeded(sourceLanguage)
        awaitRapidOcrModelIfUseful(sourceLanguage)
        // Bitmapa se zachovává i vně timeout bloku - prázdný výsledek (no_text/timeout)
        // může chytit automatický retry s jinými OCR parametry (validace v68 M7/A1.2c,
        // viz [OcrNoTextRetry]).
        var pageBitmap: android.graphics.Bitmap? = null
        val firstPass = withTimeoutOrNull(PAGE_OCR_TIMEOUT_MILLIS) {
            val bitmap = pageBitmapLoader.load(pageUrl).also { pageBitmap = it }
            if (bitmap == null) {
                ocrOutcome = "bitmap_failed"
                emptyList()
            } else {
                try {
                    ocrEngine.recognize(bitmap, sourceLanguage, visionOcrFallbackFor(visionOcrBudget)) {
                        partial.set(it)
                    }.also {
                        ocrOutcome = if (it.isEmpty()) "no_text" else "ok"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OutOfMemoryError) {
                    // OCR-2: OOM je Error, ne Exception - bez teto vetve by uletel do
                    // viewModelScope jako crash, i kdyz ostatni stranky jedou dal.
                    e.report("translate:ocr:oom")
                    ocrOutcome = "oom"
                    emptyList()
                } catch (e: Exception) {
                    // Driv vyjimka z recognize() uletela do viewModelScope cela - tady
                    // ji menime na tichy diag zaznam + prazdnou stranku, stejne jako
                    // davkova cesta v translateChapter.
                    e.report("translate:ocr:recognize")
                    ocrOutcome = "engine_error"
                    emptyList()
                }
            }
        } ?: partial.get().also { if (it.isNotEmpty()) ocrOutcome = "partial" }
        // Retry s jinými parametry (snížený YOLO práh + upscale) - gate v [OcrNoTextRetry]:
        // jen no_text barevných stran a timeout s prázdným partial. První průchod se
        // nemění, cache tedy zůstává konzistentní (no_text se nikdy necachuje).
        val rawBlocks = if (
            firstPass.isEmpty() &&
            OcrNoTextRetry.shouldRetry(ocrOutcome, pageBitmap != null) { pageBitmap?.let { OcrNoTextRetry.isColorfulPage(it) } == true }
        ) {
            val bmp = pageBitmap!!
            val retryInput = OcrNoTextRetry.retryBitmap(bmp)
            val retried = try {
                withTimeoutOrNull(PAGE_OCR_TIMEOUT_MILLIS) {
                    try {
                        ocrEngine.recognize(
                            retryInput,
                            sourceLanguage,
                            visionOcrFallbackFor(visionOcrBudget),
                            yoloConfThreshold = OcrNoTextRetry.RETRY_YOLO_CONF,
                        ) {
                            partial.set(it)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: OutOfMemoryError) {
                        e.report("translate:ocr:oom")
                        emptyList()
                    } catch (e: Exception) {
                        e.report("translate:ocr:retry")
                        emptyList()
                    }
                } ?: partial.get()
            } finally {
                if (retryInput !== bmp) retryInput.recycle()
            }
            if (retried.isNotEmpty()) {
                ocrOutcome = "retry_ok"
                retried
            } else {
                firstPass
            }
        } else {
            firstPass
        }
        if (rawBlocks.isEmpty()) {
            TranslationDiagnostics.recordPage(context, chapterId, pageIndex, targetLanguage, emptyList(), emptyList(), note = "ocr_$ocrOutcome")
            return emptyList()
        }

        val glossary = glossaryFor(mangaId, targetLanguage)
        val mangaContext = mangaContextFor(mangaId)
        val classifiedRaw = BubbleClassifier.classifyPage(
            rawBlocks.withCleanedOcrText(enOcrDictionary()),
            englishWords = enOcrDictionary(),
        )
        // Hustá seznamová stránka (obsah kapitol/titulní list s oblouky drobného textu -
        // audit Vagabondu: TOC dostal šedé patche a gibberish "ZacZachycéneí kapitolaí").
        // Nemá co překládat - všechny bloky se označí jako "preserve" (SFX), takže se
        // nikdy nepošlou modelu ani nemaskují; stránka zůstane čistý originál.
        // Credits/copyright front-matter stránky (kolofon, autorova biografie -
        // audit Chainsaw Man EN ch.1: fragmenty ratings boxu se překládaly do guláše)
        // poznává stránková klíčová slova napříč VŠEMI bloky včetně sfx - hlavní
        // kolofon už je typicky preserved blob a jeho text je nejsilnější evidence.
        val densePage = isDenseTextPage(classifiedRaw)
        val creditsPage = isCreditsLikePage(classifiedRaw)
        val classified = if (densePage || creditsPage) {
            classifiedRaw.map { it.asPreservedBlock() }
        } else {
            // Per-block pojistka proti obřím sloučeninám drobného textu (credits/letters
            // stránky comicsu - audit Invincible #144: 27řádková sloučenina přes třetinu
            // stránky dostala destruktivní masku a překlad-guláš jmen). Merge je zlepil
            // do JEDNoho bloku, takže stránková dense pojistka výš nic nepozná.
            // Stejně tak obří display lettering titulků (nlh >= 6 % stránky) je
            // dekorativní art - OCR ho čte jako šum a maska ho ničí.
            classifiedRaw.map {
                if (isOversizedTextDump(it) || isDisplayLettering(it)) it.asPreservedBlock() else it
            }
        }
        // Registr jmen stránky (WP13) - zdrojové kandidáty jmen pro kanonický tvar
        // (včetně tvarů z titulku s diakritikou, "TAKEZŌ").
        val nameRegistry = ChapterNameRegistry(englishWords = enOcrDictionary(), czechWords = csWordlist())
        classified.forEach { if (!it.isSfx) nameRegistry.observeSource(it.raw.text) }

        // Návaznost při čtení stránku po stránce: co zaznělo na té předchozí. Bere se jen
        // z cache - dohledávat ji překladem by znamenalo přeložit stránku, kterou čtenář
        // možná vůbec neotevře. Na začátku kapitoly (a při skoku doprostřed) prostě není.
        // Slouží zároveň pro deduplikaci přešitých webtoon fragmentů (viz níž).
        // previousRaw = cache záznam BEZ napařených ručních oprav - při deduplikaci se z
        // něj může fragment odebrat a přepsat; psát napařené opravy zpátky do strojové
        // cache by posuny/editace zdvojilo (naparují se znovu při každém čtení).
        val previousRaw = if (pageIndex > 0) {
            dao.getById(cacheId(chapterId, pageIndex - 1, targetLanguage, sourceLanguage, translateSfx))?.deserialize().orEmpty()
        } else {
            emptyList()
        }
        val previousBlocks = previousRaw.withManualEdits(chapterId, pageIndex - 1, targetLanguage)
        val recentLines = GeminiUltraPrompt.recentContextLines(
            previousBlocks.filter { !it.isSfx && !it.isUntranslated }.map { it.translatedText },
        )

        // GeminiUltraPrompt je napsaný natvrdo pro češtinu (znakové limity a kompresní
        // pravidla mají české příklady) - pro jiný cílový jazyk zůstáváme na obecném
        // Groq promptu (translate-proxy mode="manga"), který jazyk dostává jako parametr.
        //
        // Pokud není nakonfigurovaný žádný cloudový provider (Supabase/Groq/Gemini),
        // rovnou zkusíme on-device ML Kit překlad, aby uživatel viděl alespoň náhled.
        // Upstream modely, které na stránce doopravdy odpověděly - degradace na slabý
        // záložní model proxy se zaznamená do diagnostiky (viz "degraded" note v page
        // záznamu a DEGRADED_MODELS), výsledek se ale cachuje stejně.
        val usedModels = mutableListOf<String>()
        val onModel: (String?) -> Unit = { m -> if (m != null) usedModels += m }
        val chainBlocks = if (!groqClient.isConfigured) {
            // Bez proxy nebezi zadna LLM cesta, ale keyless Google Translate web tier
            // nepotrebuje zadnou konfiguraci - je o tridu lepsi nez ML Kit fallback
            // (viz komentar GoogleWebTranslateClient), ML Kit zustava offline zachrana.
            translateWithGoogleWeb(classified, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx)
                ?: translateOnDevice(classified, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx)
                ?: emptyList()
        } else if (targetLanguage == "Czech") {
            // 1) Gemini. 2) Stejný "ultra" prompt (komprese/sylabické dělení), ale přes OpenRouter
            //    free-tier model (provider="openrouter") - zachytí Gemini-specifické selhání
            //    (deprekovaný model, jeho vlastní výpadek) beze ztráty kvality. 3) Holý Groq
            //    překlad bez komprese jako záchrana, 4) stejně přes OpenRouter.
            //
            // "Ultra" prompt přes Groq (provider="groq") se SCHVÁLNĚ VYNECHÁVÁ - Groq po
            // vyřazení llama-3.3-70b-versatile (viz [GeminiTranslateClient] komentář u třídy)
            // zbyl jen na gpt-oss-120b, kterému free tier dává jen ~200K tokenů/den. Celý
            // "ultra" prompt (pravidla/příklady/glosář) má přes 2000 tokenů SÁM O SOBĚ - jedna
            // kapitola tak dokázala vyčerpat celý denní rozpočet Groq účtu na pár desítkách
            // bublin, než se appka vůbec dostala k levnému [translateWithGroq] níž (viz
            // uživatelská zpětná vazba - "denní limit vyčerpán" po jedné přeložené kapitole).
            // Groq má teď v řetězci jen ten levný, holý mód (mode="manga", jen texty/glosář/
            // kontext, žádná pravidla ani příklady) - ten samý malý rozpočet vydrží mnohem déle.
            //
            // RateLimitedException z JEDNOHO kroku už neznamená konec (viz translateChain) -
            // Gemini/Groq/OpenRouter jsou tři nezávislé komerční služby s vlastní kvótou,
            // 429 na proxy je jen jeho VLASTNÍ limit počtu požadavků (viz komentář u
            // RateLimitedException), ne nutně důkaz, že mají vyčerpáno i ostatní dva.
            // Mistral - další nezávislý free-tier provider přidaný kvůli kapacitě, jen tenhle levný
            // holý mód (bez "ultra" promptu, stejný důvod jako u Groq výš). Cerebras je z řetězce
            // vyřazený (2026-09-19): free kvóta vyčerpaná, API vrací HTTP 402 "Payment required" a
            // pokračování by vyžadovalo kartu, což projekt nikdy nepoužívá.
            translateChain(
                // Stejná politika jako v dávkové cestě níž (viz komentář tam): degradaci
                // z prvního Gemini kroku odmítnout, když je zdravá alternativa.
                { timedLane("gemini") { translateWithGemini(classified, glossary, mangaContext, provider = "gemini", mangaId, targetLanguage, recentLines,
                    acceptDegradedModel = !providerHealth.isAvailable("groq") && !providerHealth.isAvailable("openrouter"),
                    translateSfx = translateSfx,
                    onModel = onModel) } },
                { timedLane("openrouter_ultra") { translateWithGemini(classified, glossary, mangaContext, provider = "openrouter", mangaId, targetLanguage, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                { timedLane("groq") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, "groq", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                { timedLane("openrouter") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, "openrouter", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                // Mistral lane je z retezce vyrazeny (2026-12-21): Mistral free API vraci
                // 402 (free tier zrusen), upstream je trvale mrtvy. Mistral Small je navic
                // dostupny keyless pres OVH v direct lane nize, takze se nic neztraci.
                { timedLane("byok") { translateWithByok(classified, glossary, targetLanguage, sourceLanguage, translateSfx = translateSfx) } },
                { timedLane("gemini_nocheck") { translateWithGemini(classified, glossary, mangaContext, provider = "gemini", mangaId, targetLanguage, recentLines, skipHealthCheck = true, translateSfx = translateSfx, onModel = onModel) } },
                // OVH DIRECT keyless lane - vola OVHcloud endpoint primo ze zarizeni, bez
                // proxy a bez loginu. Rate limit 2 req/min/IP/model je per-IP, takze direct
                // ma kazde zarizeni vlastni košík (pres proxy by se jeden košík edge funkce
                // sdílel všemi uživateli - lane byl v praxi nepoužitelný). Poslední LLM
                // kvalita před pádem na Google Translate - funguje i když jsou VŠECHNY
                // klíče mrtvé a uživatel není přihlášený.
                { timedLane("ovh_direct") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, OVH_DIRECT_PROVIDER, mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                // Proxy OVH lane jako záloha directu - edge funkce má jinou egress IP než
                // zařízení, takže když je device IP saturované (CGNAT), proxy košík může
                // být ještě volný. Vyžaduje ale funkční session (proxy verify_jwt).
                { timedLane("ovh") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, "ovh", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                { timedLane("google_web") { translateWithGoogleWeb(classified, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
                { timedLane("mlkit") { translateOnDevice(classified, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
            )
        } else {
            // GeminiUltraPrompt je psaný natvrdo pro češtinu, takže pro jiné cílové jazyky
            // nemá smysl - ale i tak appka dřív měla jen JEDNU cestu (holý Groq) bez jakékoli
            // zálohy. Teď zkusí Groq a při selhání OpenRouter/Mistral (stejný obecný
            // "manga"/"novel" prompt parametrizovaný cílovým jazykem, viz translate-proxy
            // systemPromptFor).
            translateChain(
                { timedLane("groq") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, "groq", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                { timedLane("openrouter") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, "openrouter", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                { timedLane("byok") { translateWithByok(classified, glossary, targetLanguage, sourceLanguage, translateSfx = translateSfx) } },
                // OVH direct+proxy keyless lanes - viz komentar v ceske vetvi. Pro neceske
                // cile jedine LLM bez klice (mistral lane vyrazen - mrtvy upstream).
                { timedLane("ovh_direct") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, OVH_DIRECT_PROVIDER, mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                { timedLane("ovh") { translateWithGroq(classified, glossary, targetLanguage, sourceLanguage, mangaId, "ovh", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                { timedLane("google_web") { translateWithGoogleWeb(classified, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
                { timedLane("mlkit") { translateOnDevice(classified, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
            )
        }
        if (chainBlocks.isEmpty()) return emptyList()
        // Výstupní lint před gap-fill: zkomolený český výstup ("ZATÍŽETE", "NEMYSL.")
        // se označí jako untranslated, takže dostane repair retry přes další providery
        // v řetězci a když ani to nepomůže, čtenář vidí originál, ne gibberish.
        val linted = flagSuspiciousCzechOutput(chainBlocks, classified, targetLanguage)
        val filled = fillUntranslatedBlocks(
            linted, classified,
            gapFillSteps(glossary, targetLanguage, sourceLanguage, mangaId, mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel),
            qualityGate = { b, c -> isRetryResultSuspicious(b.translatedText, c.raw.text, targetLanguage) },
            translateSfx = translateSfx,
            czechCore = if (targetLanguage == "Czech") csCoreWordlist() else emptySet(),
        )
        // Degradovaný upstream model (vyčerpaná kvóta primárního - viz DEGRADED_MODELS)
        // se propíše na bloky, ať UI i při znovuotevření z cache pozná, že kvalita byla
        // dočasně omezená (staré záznamy flag nemají -> default false). Počítá se PŘED
        // self-review - degradovaný výstup review nepálí vzácnou kvótu (viz parametr).
        val pageDegraded = usedModels.any { it in DEGRADED_MODELS }
        // Self-review pass (WP11): model zdarma zkontroluje vlastní dvojice zdroj->překlad -
        // chytá chyby, které slovníkový lint neodhalí ("ZABIJ U TĚ", "MAČKY", "OBECNÉ").
        val reviewed = applySelfReview(filled, classified, targetLanguage, degraded = pageDegraded)
        // Kanonické tvary jmen + konzistence frází (WP13) a nakonec render safety gate
        // (WP9 - placeholder/echo leak -> untranslated, ".." -> "…").
        val blocks = applyChapterConsistency(reviewed, classified, nameRegistry).applyRenderSafetyGate()
            .let { b -> if (pageDegraded) b.map { it.copy(degraded = true) } else b }

        // Webtoon řez: bublina protnutá spodním okrajem předchozí stránky a horním okrajem
        // téhle se OCR'd dvakrát a oba fragmenty by se vykreslily -> dvojitý text na
        // přešití (audit RWS ch.215). Přežije větší fragment a nese překlad; menší se
        // označí seamCover (render přes něj položí jen záplatu, originál neprosvítá).
        // Prohraje-li fragment NA PŘEDCHOZÍ stránce, přepíšeme její cache záznam.
        val dedup = dropSliceBoundaryDuplicates(blocks, previousBlocks)
        var dedupedBlocks = dedup.kept
        // Zapisuje se do RAW záznamu (previousRaw), ne z previousBlocks - indexy sedí
        // 1:1 (withManualEdits jen mapuje, neřadí), ale previousBlocks by do strojové
        // cache zapekl ruční opravy.
        val marked = previousRaw.mapIndexed { i, b ->
            val span = dedup.spanOnPrevious[i]
            when {
                // Poražený fragment: seamCover + span. Vítěz na předchozí stránce:
                // jen span - jeho krytí má taky pokrýt celý přeříznutý řádek.
                i in dedup.coverOnPrevious && span != null ->
                    b.copy(seamCover = true, displayText = "", seamSpanLF = span.first, seamSpanRF = span.second)
                i in dedup.coverOnPrevious -> b.copy(seamCover = true, displayText = "")
                span != null -> b.copy(seamSpanLF = span.first, seamSpanRF = span.second)
                // Stary seamCover z drivejsiho dedupu: retranslate predchozi stranky
                // uz dvojici nespdruje, flag by prekryl bublinu navzdy (audit #32).
                b.seamCover -> b.copy(seamCover = false, displayText = b.translatedText)
                else -> b
            }
        }
        // Zapis/re-emise jen kdyz se zaznam skutecne zmenil (kryti, span, NEBO uklizeni
        // zastaraleho coveru) - drive se zapisovalo jen pri coverOnPrevious/spanOnPrevious,
        // takze stale cover prezil i force-refresh (audit #32).
        if (marked != previousRaw) {
            val prevId = cacheId(chapterId, pageIndex - 1, targetLanguage, sourceLanguage, translateSfx)
            val prevExisting = dao.getById(prevId)
            dao.upsert(
                TranslatedPageEntity(
                    id = prevId,
                    blocksJson = marked.serialize(),
                    contentHash = prevExisting?.contentHash.orEmpty(),
                    glossaryHash = prevExisting?.glossaryHash.orEmpty(),
                ),
            )
            // Bez re-emise by čtečka držela in-memory starý seznam a fragment by se
            // vykreslil dvakrát (starý overlay + winner na téhle stránce).
            onAdjacentPageRewritten(pageIndex - 1, marked.withManualEdits(chapterId, pageIndex - 1, targetLanguage))
        }

        // Symetricky i proti NASLEDUJICI strance: kdyz se tahle stránka překládá až po
        // následující (čtenář skočil doprostřed kapitoly / scrolluje pozpátku), pár
        // N(dole)/N+1(nahore) by prev-dedup výš neviděl a oba fragmenty by se vykreslily.
        // Voláme dropSliceBoundaryDuplicates s prohozenými rolemi: "current"=next stránka
        // (její horní fragmenty), "previous"=tahle (její spodní fragmenty).
        val nextId = cacheId(chapterId, pageIndex + 1, targetLanguage, sourceLanguage, translateSfx)
        val nextExisting = dao.getById(nextId)
        val nextRaw = nextExisting?.deserialize().orEmpty()
        if (nextRaw.isNotEmpty()) {
            // Dedup nad RAW záznamem (ne nad withManualEdits) - ruční opravy nemění
            // originalText ani geometrii, takže výsledek je identický a indexy jsou
            // zarovnané s nextRaw z definice.
            val nextDedup = dropSliceBoundaryDuplicates(nextRaw, dedupedBlocks)
            if (nextDedup.coverOnPrevious.isNotEmpty() || nextDedup.spanOnPrevious.isNotEmpty()) {
                // Spodní fragmenty TEHLE stránky prohrály proti next - označíme je
                // (do vlastního výsledku i cache zápisu níž se propíšou). Span sedí i na
                // vítězných blocích téhle stránky - jejich krytí má pokrýt celý řádek.
                dedupedBlocks = dedupedBlocks.mapIndexed { i, b ->
                    val span = nextDedup.spanOnPrevious[i]
                    when {
                        i in nextDedup.coverOnPrevious && span != null ->
                            b.copy(seamCover = true, displayText = "", seamSpanLF = span.first, seamSpanRF = span.second)
                        i in nextDedup.coverOnPrevious -> b.copy(seamCover = true, displayText = "")
                        span != null -> b.copy(seamSpanLF = span.first, seamSpanRF = span.second)
                        else -> b
                    }
                }
            }
            // nextDedup.kept obsahuje next stránku s označenými prohrou i jen-span změnami
            // (vítěz na next stránce bez seamCover - jeho krycí výplň má díky spanu pokrýt
            // celý přeříznutý řádek). Rozdíl oproti nextRaw = cokoliv se mělo persistovat.
            if (nextDedup.kept != nextRaw) {
                dao.upsert(
                    TranslatedPageEntity(
                        id = nextId,
                        blocksJson = nextDedup.kept.serialize(),
                        contentHash = nextExisting?.contentHash.orEmpty(),
                        glossaryHash = nextExisting?.glossaryHash.orEmpty(),
                    ),
                )
                onAdjacentPageRewritten(pageIndex + 1, nextDedup.kept.withManualEdits(chapterId, pageIndex + 1, targetLanguage))
            }
        }
        TranslationDiagnostics.recordPage(
            context, chapterId, pageIndex, targetLanguage, classified, dedupedBlocks,
            note = listOfNotNull(
                if (densePage) "dense_skip" else null,
                if (creditsPage) "credits_skip" else null,
                // Degradovaný model se cachuje stejně (viz komentář u dao.upsert níž), ale
                // v diagnostice zůstane označený, ať jde poznat, odkud výsledek pochází.
                if (usedModels.any { it in DEGRADED_MODELS }) "degraded" else null,
                // Přešitá webtoon bublina: fragment téhle stránky přešel do režimu
                // seamCover (jen záplata) nebo pokryl fragment předchozí - ať jde
                // v diagnostice poznat, kde se dvojice sešla.
                if (dedup.coveredFromCurrent.isNotEmpty()) "slice_dup_covered" else null,
                if (dedup.coverOnPrevious.isNotEmpty()) "slice_dup_won" else null,
            ).joinToString("+").ifEmpty { null },
            ocrRawCount = rawBlocks.size,
        )

        // translateWithGemini/translateWithGroq mají svoje vlastní "accept-best-available" -
        // po vyčerpání retry řetězce použijí i výsledek ve špatném jazyce, aby jedna
        // systematicky špatná odpověď nezahodila celou stránku (viz jejich doc komentáře).
        // Tenhle FINÁLNÍ check PŘED zápisem do cache je jiná věc: nemění se, co se ukáže
        // TEĎ, jen se takový výsledek neuloží natrvalo - příští (nevynucené) otevření
        // stejné stránky tak dostane novou šanci na správný překlad, místo aby zůstalo
        // navždy zamrzlé na jednou vadné odpovědi.
        val cacheableText = dedupedBlocks.filter { it.countsTowardTranslationStats() }.joinToString(" ") { it.translatedText }
        // Degradovaný model (viz DEGRADED_MODELS) se ULOŽÍ stejně - dřív se výsledek z
        // záložního modelu zahazoval, aby příští otevření zkusilo lepší model. V praxi ale
        // proxy při vyčerpané denní kvótě jede degradovaně celý den, takže se každé otevření
        // kapitoly překládalo kompletně znovu (minuty čekání + další spálená kvóta, která
        // degradaci držela dál). Kvalitu už hlídají per-blok gaty výše (lint, self-review,
        // safety gate) a refresh existuje přes manuální "přeložit znovu" na stránce.
        if (!isWrongTargetLanguage(cacheableText, targetLanguage, identifyLanguage = ::identifyLanguageCode)) {
            dao.upsert(
                TranslatedPageEntity(
                    id = cacheId(chapterId, pageIndex, targetLanguage, sourceLanguage, translateSfx),
                    blocksJson = dedupedBlocks.serialize(),
                    contentHash = safeLocalFingerprint(pageUrl).orEmpty(),
                    glossaryHash = glossaryCacheFingerprint(glossary),
                ),
            )
        }
        // Ručně opravené bubliny se napařují AŽ TEĎ, na čerstvý strojový překlad, a do cache
        // se schválně neukládají - cache se při zvednutí PIPELINE_VERSION zahodí, kdežto oprava
        // má přežit. Viz [ManualTranslationEntity].
        return dedupedBlocks.withManualEdits(chapterId, pageIndex, targetLanguage)
    }

    /**
     * Napařuje uložené ruční opravy textu i pozice jedním geometry/ordinal-aware
     * průchodem ([applyManualEditsAware]) - vždy jen opravy pro [targetLanguage], aby česká
     * oprava neležela na anglickém přepočtu (audit TR-5).
     */
    private suspend fun List<TranslatedBlock>.withManualEdits(chapterId: String, pageIndex: Int, targetLanguage: String): List<TranslatedBlock> {
        val edits = manualDao.forPage(chapterId, pageIndex, targetLanguage)
        if (edits.isEmpty()) return this
        // JIYU-06: geometry/ordinal-aware parovani - edit jedne z duplicitnich replik
        // uz neprepise vsechny ostatni; legacy zaznamy bez pozice se paruji jen pri
        // unikatnim textu (migrace nesmi nejednoznacnou opravu priradit naslepo).
        return applyManualEditsAware(this, edits.map {
            ManualEditMatch(
                originalText = it.originalText,
                text = it.text,
                centerX = it.centerX,
                centerY = it.centerY,
                occurrenceOrdinal = it.occurrenceOrdinal,
                offsetXDp = it.offsetXDp,
                offsetYDp = it.offsetYDp,
            )
        })
    }

    /**
     * Lookup-first pro [saveManualEdit] (JIYU-06): najde existujici zaznam tehoz
     * uzivatelskeho zameru, aby re-edit/zeleznice opravy nevytvarely osirele radky.
     * Pozicni save nejdriv zkusi nejblizsi pozicni radek v okruhu (OCR drift pri
     * re-editu jinak vyrobi novy radek vedle stareho), potom - je-li jen JEDEN radek
     * s timto textem - prevezme ho at je legacy nebo ne (jediny radek = nejednoznacnost
     * neexistuje; duplicitni dormantni legacy radek prepurposed na pozicni je cistsi
     * nez hromadeni mrtvych zaznamu). Ordinalni save (novely) paruje stejny ordinal,
     * legacy-save bez identity jen unikatni radek.
     */
    private suspend fun findMatchingManualEdit(
        chapterId: String,
        pageIndex: Int,
        targetLanguage: String,
        originalText: String,
        centerX: Float?,
        centerY: Float?,
        occurrenceOrdinal: Int?,
    ): com.haise.jiyu.data.db.entity.ManualTranslationEntity? {
        val sameText = manualDao.forPage(chapterId, pageIndex, targetLanguage)
            .filter { normalizeOriginal(it.originalText) == normalizeOriginal(originalText) }
        if (sameText.isEmpty()) return null
        if (centerX != null && centerY != null) {
            var best: com.haise.jiyu.data.db.entity.ManualTranslationEntity? = null
            var bestDist = Float.MAX_VALUE
            for (row in sameText) {
                val rx = row.centerX ?: continue
                val ry = row.centerY ?: continue
                val dx = rx - centerX
                val dy = ry - centerY
                val dist = dx * dx + dy * dy
                if (dist < bestDist) {
                    bestDist = dist
                    best = row
                }
            }
            if (best != null && bestDist <= MANUAL_EDIT_MATCH_THRESHOLD * MANUAL_EDIT_MATCH_THRESHOLD) return best
        }
        if (occurrenceOrdinal != null) {
            sameText.firstOrNull { it.occurrenceOrdinal == occurrenceOrdinal }?.let { return it }
        }
        // Hijack jedineho radku jen kdyz nema vlastni identitu (legacy). Pozicni radek
        // mimo okruh je s jistotou JINA bublina - unest ho znamena prepsat opravu cizi
        // bubliny (ztrata dat), zatimco novy radek pri ojedinelen massive-drift re-editu
        // je jen neviditelny dormantni osirelec. Ordinalni analogie stejna.
        val hijackable = sameText.singleOrNull()?.takeIf {
            if (centerX != null) it.centerX == null
            else if (occurrenceOrdinal != null) it.occurrenceOrdinal == null
            else true
        }
        return hijackable
    }

    /**
     * Uloží ruční opravu jedné bubliny. Prázdný text opravu ZRUŠÍ a vrátí strojový překlad -
     * jinak by nešlo vzít změnu zpět jinak než přeložením celé kapitoly znovu.
     *
     * @param offsetXDp/[offsetYDp] ruční posun bubliny (viz [com.haise.jiyu.data.db.entity.ManualTranslationEntity]) -
     *   null znamená "beze změny", NE "zruš posun": uložení jen textu (běžný Save v dialogu bez
     *   přetažení) nesmí vynulovat dřív nastavenou pozici, proto se při `null` zachovává
     *   existující hodnota z DB, ne přepisuje.
     *
     * @param targetLanguage cílový jazyk, ve kterém uživatel opravoval - oprava se
     *   naparuje jen na přepočet do téhož jazyka (audit TR-5), jinak by český edit
     *   překryl i anglický/německý překlad stejné bubliny.
     */
    suspend fun saveManualEdit(
        chapterId: String,
        pageIndex: Int,
        originalText: String,
        text: String,
        targetLanguage: String,
        offsetXDp: Float? = null,
        offsetYDp: Float? = null,
        centerX: Float? = null,
        centerY: Float? = null,
        occurrenceOrdinal: Int? = null,
    ) {
        // Lookup-first (JIYU-06): re-edit/mazani musi trefit existujici zaznam tehoz
        // zameru i pri OCR driftu, ne slepe pocitat fresh id (to by vedle sebe
        // hromadilo osirele radky a smazani by netrefilo nic).
        val matched = findMatchingManualEdit(chapterId, pageIndex, targetLanguage, originalText, centerX, centerY, occurrenceOrdinal)
        val id = matched?.id ?: manualEditIdAware(chapterId, pageIndex, targetLanguage, originalText, centerX, centerY, occurrenceOrdinal)
        if (text.isBlank()) {
            manualDao.delete(id)
            return
        }
        val existing = manualDao.getById(id)
        manualDao.upsert(
            ManualTranslationEntity(
                id = id,
                chapterId = chapterId,
                pageIndex = pageIndex,
                targetLanguage = targetLanguage,
                originalText = originalText,
                text = text.trim(),
                updatedAt = System.currentTimeMillis(),
                offsetXDp = offsetXDp ?: existing?.offsetXDp,
                offsetYDp = offsetYDp ?: existing?.offsetYDp,
                centerX = centerX ?: existing?.centerX,
                centerY = centerY ?: existing?.centerY,
                occurrenceOrdinal = occurrenceOrdinal ?: existing?.occurrenceOrdinal,
            )
        )
    }

    /**
     * Přeloží celou kapitolu v omezeném počtu dávkových API volání místo jednoho volání na
     * stránku (viz [translatePage]) - snižuje počet požadavků na proxy a odstraňuje potřebu
     * prodlevy mezi KAŽDOU stránkou v ReaderViewModelu, protože jedno volání umí přeložit
     * bubliny z více stránek najednou.
     *
     * Bublinám z více stránek se nepřidává žádné "page" pole do promptu ani JSON schématu -
     * stránky se před odesláním jen spojí do jednoho plochého seznamu (stejné id-schéma jako
     * [translatePage] pro jednu stránku, viz [GeminiUltraPrompt.buildUserPrompt] - "id" je
     * pozice v předaném seznamu) a po odpovědi se podle známého počtu bublin na stránku
     * rozdělí zpátky. Díky tomu tahle cesta nevyžaduje žádnou změnu [GeminiUltraPrompt] ani
     * Edge Function proxy.
     *
     * Dávky mají omezenou velikost (viz [chunkPages]/[CHAPTER_CHUNK_CHAR_LIMIT]), aby výstup
     * nepřekročil limit tokenů jednoho API volání - jedno volání na CELOU kapitolu by se u
     * delší kapitoly snadno oříznulo v půlce JSON odpovědi a celá kapitola by neuspěla najednou.
     *
     * @param onPageReady zavolá se pro KAŽDOU stránku zvlášť, jakmile je hotová (i když šla
     *   v dávce s ostatními) - zachovává postupné zobrazování stránek v ReaderViewModelu
     *   místo čekání na celou kapitolu najednou.
     * @param onOcrProgress granularita během úvodní OCR fáze - bez něj progress UI stálo
     *   na poslední emitované stránce celou dobu, co worker pool rozpoznával stránky
     *   (u 24stránkové kapitoly klidně minuty; hlášeno jako "counter zmrzl na 14/24").
     * @param onPageFailed stránka skutečně selhala (OCR error/timeout, žádný provider
     *   dávky neodpověděl) - odliší "selhalo, jde zkusit znovu" od legitimní "stránka
     *   bez překladatelného textu", které se do teď slévaly do stejného prázdného emitu.
     * @throws RateLimitedException stejná sémantika jako [translatePage] - NEODCHYTÁVÁ se
     *   tady, volající (ReaderViewModel) na to má vlastní hlášku a přeruší zbytek kapitoly.
     */
    suspend fun translateChapter(
        pages: List<String>,
        chapterId: String,
        mangaId: String,
        targetLanguage: String = "Czech",
        sourceLanguage: String = "Auto",
        sfxMode: SfxTranslationMode = SfxTranslationMode.DEFAULT,
        onOcrProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        onPageFailed: suspend (pageIndex: Int) -> Unit = {},
        // Stránka kde OCR čistě doběhl a nenašel ŽÁDNÝ text (outcome "no_text") - není to
        // selhání (ty hlásí onPageFailed), ale u flaky OCR na barevném artu to často je
        // false negative a čtenář o něm musí vědět (validace v68: 5/54 manga stran tiše).
        onPageNoText: suspend (pageIndex: Int) -> Unit = {},
        onPageReady: suspend (pageIndex: Int, blocks: List<TranslatedBlock>) -> Unit,
    ) {
        // TR-6: per-chapter mutex kolem CELE kapitoly (úvodní cache průchod + OCR
        // dávka + per-chunk upserty + seam-dedup sousedů). Souběžné volání pro
        // jinou kapitolu běží paralelně dál; pro stejnou se počká - výsledek pak
        // dostane z cache, kterou první běh právě zaplnil.
        // Tee na onPageReady: posbírá OCR zdrojové texty pro extrakci glosářových kandidátů.
        // Zachycuje cache-hity i čerstvé stránky a je lane-independent (TranslatedBlock.originalText
        // je zdrojový text bez ohledu na to, který lane překládal) - právě keyless/GT čtenáři
        // glosář potřebují nejvíc a new_terms auto-učení se jich netýká.
        val suggestionSourceTexts = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val teeOnPageReady: suspend (Int, List<TranslatedBlock>) -> Unit = { pageIndex, blocks ->
            // SFX a art-text (loga/titulky - echo detekce) nejsou zdroj jmen; bez filtru
            // by se obálky s názvem titulu na každé straně staly top false-positive kandidátem.
            blocks.forEach { block -> if (!block.isSfx && !block.isArtText) suggestionSourceTexts.add(block.originalText) }
            onPageReady(pageIndex, blocks)
        }
        chapterMutex(chapterId).withLock {
            translateChapterSerialized(pages, chapterId, mangaId, targetLanguage, sourceLanguage, sfxMode, onOcrProgress, onPageFailed, onPageNoText, teeOnPageReady)
        }
        // Extrakce až po úspěšném doběhnutí kapitoly (zrušený překlad nic neakumuluje - příští
        // dokončený běh posbírá znovu). runCatching: návrhy jsou best-effort nadstavba a nesmí
        // NIKDY shodit překlad samotný. Per-session dedupe zabraňuje dvojčítání při opakovaném
        // čtení/retry téže kapitoly; cross-session přečtení počítá znovu (dokumentovaná
        // aproximace v GlossarySuggestionEntity.chapterRunCount).
        val suggestionRepo = glossarySuggestionRepository
        if (suggestionRepo != null && suggestionExtractionDone.add(chapterId)) {
            runCatching {
                val glossarySources = glossaryFor(mangaId, targetLanguage).keys.mapTo(mutableSetOf()) { it.lowercase() }
                val candidates = extractGlossaryCandidates(suggestionSourceTexts.toList(), enFullWordlist(), glossarySources)
                if (candidates.isNotEmpty()) suggestionRepo.mergeChapterCandidates(mangaId, candidates)
            }
        }
    }

    /** Kapitoly, pro které už tato session zapracovala glosářové kandidáty - viz translateChapter. */
    private val suggestionExtractionDone = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Tělo [translateChapter] - běží už pod per-chapter mutexem, viz wrapper výše. */
    private suspend fun translateChapterSerialized(
        pages: List<String>,
        chapterId: String,
        mangaId: String,
        targetLanguage: String,
        sourceLanguage: String,
        sfxMode: SfxTranslationMode,
        onOcrProgress: suspend (done: Int, total: Int) -> Unit,
        onPageFailed: suspend (pageIndex: Int) -> Unit,
        onPageNoText: suspend (pageIndex: Int) -> Unit,
        onPageReady: suspend (pageIndex: Int, blocks: List<TranslatedBlock>) -> Unit,
    ) {
        // A/B validacni seam (F) - batch cesta nemusti prochazet translatePageSerialized,
        // takze refresh priznaku potrebuje vlastni. Levny stat jednou na davku.
        TranslationLaneOverride.refreshFromDevice(context)
        val translateSfx = sfxMode.translatesSfx
        prefetchRapidOcrModelIfUseful(sourceLanguage)
        val uncached = mutableListOf<Int>()
        for (pageIndex in pages.indices) {
            val cached = getCachedPage(chapterId, pageIndex, targetLanguage, sourceLanguage, pages[pageIndex], sfxMode)
            if (cached != null) {
                onPageReady(pageIndex, cached)
                // Echo retry - viz translatePage: stránka s untrans bloky se do fronty
                // přidá i přes cache-hit a dávka ji přepočítá (emit cached už proběhl,
                // takže čtenář mezitím vidí stávající originál místo čekání na nic).
                // Jednou za session - trvale nepřeložitelný text tak nežere volání
                // při každém spuštění překladu kapitoly.
                val key = cacheId(chapterId, pageIndex, targetLanguage, sourceLanguage, translateSfx)
                if (hasRetryableUntrans(cached) && untransRetriedAdd(key)) {
                    uncached += pageIndex
                } else if (hasDegradedBlocks(cached) && anyPrimaryAvailable() && degradedRetriedAdd(key)) {
                    // Degraded retry (JIYU-98) - stejny pattern jako echo retry: ctenar
                    // mezitim vidi degradovanou cache, lepsi preklad se dopocita na pozadi
                    // a preplacne se az pri dokonceni stranky.
                    uncached += pageIndex
                }
            } else uncached += pageIndex
        }
        if (uncached.isEmpty()) return

        // First-chapter race: download rescue modelu běží od prefetch výše na pozadí;
        // tady se na něj počká (s timeout stropem) PŘED startem OCR, aby i úplně první
        // kapitola po instalaci měla rescue. Cache-hit-only návrat výš žádné čekání
        // nepřidává - await se děje jen když je skutečně co překládat.
        awaitCoreOnnxModelsIfNeeded(sourceLanguage)
        awaitRapidOcrModelIfUseful(sourceLanguage)

        val glossary = glossaryFor(mangaId, targetLanguage)
        val mangaContext = mangaContextFor(mangaId)

        // OCR-7: fronta stránek + pevný počet workerů (runOrderedWorkerPool) místo
        // "každá stránka vlastní coroutine + semafor". Dřív měla každá stránka 90 s
        // strop na ČEKÁNÍ ve frontě na OCR permit - u webtoonu (300+ sliců) pozdní
        // stránky vypršely dřív, než dostaly řadu, a tiše skončily jako "bez textu"
        // (na reálné kapitole takto propadlo ~185 stran). Worker model čekací
        // deadline nemá - stránka se zpracuje, když na ni dojde řada - a deadlock
        // pojistku přebral watchdog na ŽÁDNÝ pokrok (viz OcrWorkerPool).
        // Souběžnost bitmap v RAM i OCR enginu drží ocrPermits stejně jako dřív
        // OCR-1 semafor: worker drží svojí bitmapu od loadu po recognize, takže
        // najednou je v paměti nejvíc workerCount plných stránek. Samostatný
        // bitmapLoadSemaphore odpadl - worker count je přísnější ze dvou limitů
        // (bitmapConcurrencyFor >= ocrConcurrencyFor vždy - viz DeviceResourcePolicy).
        // Číslo se odvozuje od aktuálního stavu zařízení (dostupná RAM, počet jader,
        // low-memory příznak), ne pevná konstanta pro všechna zařízení stejně.
        val ocrPermits = DeviceResourcePolicy.recommendedOcrConcurrency(context)
        // OCR-13: dlouhé webtoon pruhy (>= 12 MP) se na OCR serializují přes jediný permit,
        // aby 4-6 paralelních workerů nikdy nenaalokovalo stovky MB až >1 GB nativní paměti najednou.
        val tallStripOcrGate = kotlinx.coroutines.sync.Semaphore(1)
        // EXPERIMENT (plán položka 18) - JEDEN sdílený rozpočet na CELOU kapitolu, ne na
        // stránku (viz newVisionOcrBudgetIfConfigured) - stránky níž běží paralelně, takže
        // AtomicInteger je nutný, obyčejný Int by se souběhem prošel bez ochrany.
        val visionOcrBudget = newVisionOcrBudgetIfConfigured()
        // Per-stránkový výsledek OCR se táhne vedle bublin - bez něj se v diagnostice
        // timeout/selhání bitmapy/prázdná stránka nerozliší (všechno skončilo jako
        // ploché "ocr_empty"; stejné rozlišení používá translatePage výš).
        // rawCount vysledek nosi vedle classified - "OCR nasel N regionu, bloku vyslo M"
        // je jediny metrika, ktera odhali tichy ztraceny text (audit - vynechane bubliny).
        // Granulární progress OCR fáze pro UI - bez něj progress stál na poslední
        // cache-hit stránce celou dobu průchodu (hlášené "zmrzlé 14/24").
        val ocrDone = AtomicInteger(0)
        val ocrResultsByPage: Map<Int, PageOcrResult> = runOrderedWorkerPool(
            workItems = uncached,
            workerCount = ocrPermits,
            stallTimeoutMillis = OCR_STALL_TIMEOUT_MS,
            dispatcher = ocrDispatcher,
        ) { pageIndex ->
            // Postup se hlásí (onPageReady) až PO celém tomhle OCR průchodu - jedna
            // stránka s pomalým/zaseklým síťovým požadavkem by bez stropu zamrazila
            // ukazatel postupu na 0/N pro CELOU kapitolu, i kdyby zbytek dávno doběhl
            // (viz uživatelská zpětná vazba "3 minuty prekladam a porad 0/11").
            // Stránkový strop proto zůstává; čekání ve frontě strop nemá - OCR-7.
            var ocrOutcome = "timeout"
            // Nejlepsi dosud rozpoznana podoba stranky - recognize() ji postupne
            // plni pres onPartial sink; pri timeoutu stranky z ni poskladame
            // castecny vysledek misto "bez textu" (audit OCR-3).
            val partial = AtomicReference<List<RawTextBlock>>(emptyList())
            var pageBitmap: android.graphics.Bitmap? = null
            val rawFirst = try {
                ocrOutcome = "bitmap_failed"
                val bitmap = withTimeoutOrNull(PAGE_OCR_TIMEOUT_MILLIS) {
                    pageBitmapLoader.load(pages[pageIndex])
                }.also { pageBitmap = it }
                if (bitmap == null) {
                    emptyList()
                } else {
                    val recognized = withTimeoutOrNull(PAGE_OCR_TIMEOUT_MILLIS) {
                        // runOrderedWorkerPool: vyhozená výjimka z process() shodí
                        // VŠECHNY sourozenecké workery - jedna poškozená/nepodporovaná
                        // bitmapa by tak zabila OCR celé dávky (třeba 53 z 54 stránek),
                        // ne jen sebe. Stejnou ochranu má outer catch pod loadem.
                        try {
                            val runRecognize: suspend () -> List<RawTextBlock> = {
                                ocrEngine.recognize(bitmap, sourceLanguage, visionOcrFallbackFor(visionOcrBudget)) {
                                    partial.set(it)
                                }
                            }
                            // runCatching chrání proti ne-relaxed MockK<Bitmap>() v unit testech
                            // (kde getWidth()/getHeight() není stubnutý) i proti poškozené bitmapě.
                            val isTallStrip = runCatching {
                                DeviceResourcePolicy.isTallStripBitmap(bitmap.width, bitmap.height)
                            }.getOrDefault(false)
                            if (isTallStrip) {
                                tallStripOcrGate.withPermit { runRecognize() }
                            } else {
                                runRecognize()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: OutOfMemoryError) {
                            // OCR-2: OOM je Error, ne Exception - bez explicitni
                            // vetve by pres scope zabil celou davku i s vysledky.
                            e.report("translate:ocr:oom")
                            ocrOutcome = "oom"
                            emptyList()
                        } catch (e: Exception) {
                            e.report("translate:ocr:recognize")
                            ocrOutcome = "engine_error"
                            emptyList()
                        }
                    }
                    if (ocrOutcome != "engine_error" && ocrOutcome != "oom") {
                        ocrOutcome = when {
                            recognized != null -> if (recognized.isEmpty()) "no_text" else "ok"
                            partial.get().isNotEmpty() -> "partial"
                            else -> "timeout"
                        }
                    }
                    recognized ?: partial.get()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Chyba loadu bitmapy (síť/decode) - jedna stránka nesmí shodit dávku.
                e.report("translate:ocr:load")
                ocrOutcome = "bitmap_error"
                emptyList()
            }
            // Retry prázdných stran s jinými OCR parametry (validace v68 M7/A1.2c) -
            // stejný gate jako interaktivní cesta, viz [OcrNoTextRetry]. Cena je jeden
            // navýšený průchod jen u stránek, které by jinak skončily zcela bez textu.
            val raw = if (
                rawFirst.isEmpty() &&
                OcrNoTextRetry.shouldRetry(ocrOutcome, pageBitmap != null) { pageBitmap?.let { OcrNoTextRetry.isColorfulPage(it) } == true }
            ) {
                val bmp = pageBitmap!!
                val retryInput = OcrNoTextRetry.retryBitmap(bmp)
                val retried = try {
                    withTimeoutOrNull(PAGE_OCR_TIMEOUT_MILLIS) {
                        try {
                            ocrEngine.recognize(
                                retryInput,
                                sourceLanguage,
                                visionOcrFallbackFor(visionOcrBudget),
                                yoloConfThreshold = OcrNoTextRetry.RETRY_YOLO_CONF,
                            ) {
                                partial.set(it)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: OutOfMemoryError) {
                            e.report("translate:ocr:oom")
                            emptyList()
                        } catch (e: Exception) {
                            e.report("translate:ocr:retry")
                            emptyList()
                        }
                    } ?: partial.get()
                } finally {
                    if (retryInput !== bmp) retryInput.recycle()
                }
                if (retried.isNotEmpty()) {
                    ocrOutcome = "retry_ok"
                    retried
                } else {
                    rawFirst
                }
            } else {
                rawFirst
            }
            // TOC/titulní stránky se nepřekládají (viz isDenseTextPage u
            // translatePage) - jen by spotřebovaly volání a dostaly šedé patche.
            val cls = BubbleClassifier.classifyPage(
                raw.withCleanedOcrText(enOcrDictionary()),
                englishWords = enOcrDictionary(),
            )
            val dense = isDenseTextPage(cls)
            val creditsLike = isCreditsLikePage(cls)
            val doneCount = ocrDone.incrementAndGet()
            Log.d("TranslateRepository", "ocr page $pageIndex: outcome=$ocrOutcome bubbles=${cls.size} ($doneCount/${uncached.size})")
            onOcrProgress(doneCount, uncached.size)
            PageOcrResult(
                pageIndex,
                // Stejné per-block pojistky jako translatePage - obří text dumpy
                // (credits/letters comicsu) zůstávají v originále, jinak by dávková
                // cesta pro ně slepě překládala guláš a maskovala půl stránky.
                if (dense || creditsLike) cls.map { it.asPreservedBlock() }
                else cls.map {
                    if (isOversizedTextDump(it) || isDisplayLettering(it)) it.asPreservedBlock() else it
                },
                ocrOutcome, raw.size, dense, creditsLike,
            )
        }
        val ocrPass: List<PageOcrResult> = List(pages.size) { idx ->
            ocrResultsByPage[idx] ?: PageOcrResult(
                idx, emptyList(),
                // Stránka vynechaná po watchdog abortu (zaseklý worker) nebo cancel -
                // není v cache, příští běh ji zkusí znovu. Stránky mimo uncached
                // výsledek nemají vůbec a nikde se nečtou.
                if (idx in uncached) "stall" else "not_in_pass",
                -1,
            )
        }
        var bubblesByPage: Map<Int, List<ClassifiedBubble>> = ocrPass.associate { it.pageIndex to it.classified }

        // Rohové watermarky zdrojového webu (漫画台/www.baozimh.com apod.) - jeden výskyt
        // za stránku, pokaždé jinak zkomolený OCR, takže ho nepoznáš ani z jednoho bloku
        // (looksLikeWatermark) ani z jedné stránky (dlaždicová detekce); poznávací znamení
        // je až napříč kapitolou - viz [detectCrossPageCornerWatermarks]. Musí běžet PŘED
        // výpočtem translatable, aby watermark-only stránky šly prázdnou cestou a bloky
        // se vůbec nedostaly do překladu (jinak se přeloží jako "DLOUHÝ KRESLÍCÍ STŮL").
        val cornerWatermarks = detectCrossPageCornerWatermarks(bubblesByPage)
        if (cornerWatermarks.isNotEmpty()) {
            bubblesByPage = bubblesByPage.mapValues { (pageIndex, bubbles) ->
                val marked = cornerWatermarks[pageIndex] ?: return@mapValues bubbles
                bubbles.mapIndexed { i, bubble ->
                    if (i in marked && !bubble.isSfx) {
                        bubble.copy(
                            isSfx = true,
                            sizeTag = SizeTag.SFX,
                            bubbleType = BubbleType.SFX,
                            sfxKind = SfxKind.DECORATIVE_NOISE,
                        )
                    } else {
                        bubble
                    }
                }
            }
        }

        val ocrOutcomes = ocrPass.associate { it.pageIndex to it.outcome }
        val ocrRawCounts = ocrPass.associate { it.pageIndex to it.rawCount }
        val ocrDense = ocrPass.associate { it.pageIndex to it.dense }
        val ocrCredits = ocrPass.associate { it.pageIndex to it.credits }

        val translatable = uncached.filter { bubblesByPage.getValue(it).isNotEmpty() }
        for (pageIndex in uncached) {
            if (pageIndex !in translatable) {
                // Prázdný záznam stránky - bez něj se stránka bez textu (nebo s OCR
                // selháním) od absence záznamu nepozná (viz komentář v translatePage).
                // "ok" tady znamená: OCR bubliny našel, ale všechny skončily jako
                // nepřekladatelné (SFX/šum) - stránka je v pořádku, jen nemá text.
                TranslationDiagnostics.recordPage(context, chapterId, pageIndex, targetLanguage, emptyList(), emptyList(), note = "ocr_${ocrOutcomes[pageIndex] ?: "empty"}", ocrRawCount = ocrRawCounts[pageIndex] ?: 0)
                // Selhání OCR (mrtvá bitmapa, timeout, engine error, watchdog stall) se
                // od legitimní "bez textu" liší - čtenář musí poznat, že se stránka
                // nepřeložila CHYBOU a jde zkusit znovu, ne že tam nic není.
                if (ocrOutcomes[pageIndex] in OCR_FAILURE_OUTCOMES) onPageFailed(pageIndex)
                // Legitimně prázdné stránky (art-only, obálka) a flaky false-negative
                // se outcome-samotným nerozliší - čtenář dostane informativní chip
                // s možností retry u obou (validace: color spread stránky flip-flopují
                // no_text/ok mezi běhy, takže retry má reálnou šanci něco najít).
                if (ocrOutcomes[pageIndex] == "no_text") onPageNoText(pageIndex)
                onPageReady(pageIndex, emptyList())
            }
        }
        if (translatable.isEmpty()) {
            // Chapter souhrn i pro kapitolu bez překladatelného textu - "0 bubbles"
            // je legitimní výsledek, ne absence dat (viz recordChapter).
            TranslationDiagnostics.recordChapter(context, chapterId, targetLanguage, pages = uncached.size, bubbles = 0, translated = 0, sfx = 0, untranslated = 0)
            return
        }

        // Webtoon/manhwa: bublina klidne pokracuje pres hranici mezi sousednimi strankami
        // (ty jsou jen rez jednoho dlouheho pruhu, ne skutecne oddelene panely) - viz
        // [CrossPageBubbleMerger]. Oba fragmenty dostanou STEJNY spojeny text pred prekladem,
        // takze model preklada CELOU vetu mista pulky bez kontextu. Jen manhwa (webtoon format
        // v tomhle taxonomii - viz contentType) - u manga/manhua stranky odpovidaji skutecnym
        // kresleny panelum, kde tenhle jev nedava smysl.
        if (mangaDao.getById(mangaId)?.contentType == "MANHWA") {
            val merges = findCrossPageMerges(bubblesByPage, translatable.sorted())
            if (merges.isNotEmpty()) bubblesByPage = applyCrossPageMerges(bubblesByPage, merges)
        }

        // Registr jmen CELE kapitoly (WP13) - kanonický tvar jména (např. "TAKEZŌ"
        // z titulku) se naučí ze všech stránek najednou a pak sjednotí poškozené
        // varianty v překladech ("TSIJJIKAZE", "SAKUSHO"). Slovníky slov brání
        // přepsání běžného slova za jméno.
        val nameRegistry = ChapterNameRegistry(englishWords = enOcrDictionary(), czechWords = csWordlist())
        bubblesByPage.values.flatten().forEach { if (!it.isSfx) nameRegistry.observeSource(it.raw.text) }

        // Ocásek replik z PŘEDCHOZÍ dávky. Uvnitř dávky měl model kontext odjakživa (jde do
        // jednoho požadavku celá, v pořadí čtení), ale na hranici dávky začínal s čistým
        // stolem - uprostřed rozhovoru se pak mohlo přehodit tykání/vykání nebo oslovení.
        // Viz [GeminiUltraPrompt.recentContextLines], kde je i rozpočet.
        var recentLines = emptyList<String>()

        // Akumulátory pro souhrnný "chapter" diagnostický záznam na konci - jeden řádek
        // na kapitolu místo luštění jednotlivých page záznamů (viz recordChapter).
        var chapterBlocks = 0
        var chapterTranslated = 0
        var chapterSfx = 0
        var chapterUntranslated = 0

        chunkPages(translatable, bubblesByPage).forEachIndexed { chunkIndex, chunk ->
            // Dřív tu bývalo throw RateLimitedException při allUnavailable - to po opravě
            // DNS-odstavování (UnknownHost -> markAllUnavailable) zabíjelo celou kapitolu
            // hned po první dávce, přestože keyless zálohy (GT/ML Kit) mohou překládat dál:
            // první chain-walk odstavil všechny proxy providery, druhá dávka na guardu
            // chcípla a kapitola zamrzla (změřeno: 1 batch hotový, pak mrtvo). Kroky na
            // odstavené providery se přeskakují samy přes ProviderHealth, takže zbytek
            // kapitoly nikdy "nedoběhne naprázdno" - dojde na GT/ML Kit, které proxy
            // nesdílejí. 800ms prodleva mezi dávky zůstává jako šetrnost k keyless GT.
            // Skutečné 429 proxy se hlásí z klientů přímo (RateLimitedException výjimkou).
            if (chunkIndex > 0) delay(800L)
            val flatBubbles = chunk.flatMap { bubblesByPage.getValue(it) }
            Log.d("TranslateRepository", "chapter batch $chunkIndex start: pages=$chunk bubbles=${flatBubbles.size}")

            // Stejný fallback řetězec jako translatePage - viz komentář tam ("ultra" prompt
            // přes Groq schválně vynechaný kvůli malému dennímu tokenovému rozpočtu
            // gpt-oss-120b). Volá se přes sdílené translateWithGemini/translateWithGroq beze
            // změny: obě funkce už dnes vždy vrací seznam přesně dlouhý jako vstupní
            // "flatBubbles" (chybějící "id" v odpovědi se doplní originálem, nikdy se
            // nezahodí), takže rozdělení jedné odpovědi zpátky po stránkách podle počtu
            // bublin níž je bezpečné.
            //
            // Pokud není nakonfigurovaný cloud (Supabase/Groq/Gemini), rovnou zkusíme
            // on-device ML Kit překlad.
            // Upstream modely použité pro TUTO dávku - degradace na slabý záložní model
            // proxy se teď jen zaznamená do diagnostiky (viz DEGRADED_MODELS a "degraded"
            // note v page záznamu), výsledek se cachuje stejně.
            val chunkModels = mutableListOf<String>()
            val onModel: (String?) -> Unit = { m -> if (m != null) chunkModels += m }
            val chainBlocks = if (!groqClient.isConfigured) {
                translateWithGoogleWeb(flatBubbles, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx)
                    ?: translateOnDevice(flatBubbles, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) ?: emptyList()
            } else if (targetLanguage == "Czech") {
                translateChain(
                    // První Gemini krok degradovaný model ODMÍTNE, když je po cestě
                    // nedegradovaná alternativa - dřív každá dávka zůstala na flash-lite
                    // a stránka se označila degraded, přestože groq/gpt-oss-120b byl
                    // zdravý (hlášené "po jedné kapitole omezená kvalita").
                    { timedLane("gemini") { translateWithGemini(flatBubbles, glossary, mangaContext, provider = "gemini", mangaId, targetLanguage, recentLines,
                        acceptDegradedModel = !providerHealth.isAvailable("groq") && !providerHealth.isAvailable("openrouter"),
                        translateSfx = translateSfx,
                        onModel = onModel) } },
                    { timedLane("openrouter_ultra") { translateWithGemini(flatBubbles, glossary, mangaContext, provider = "openrouter", mangaId, targetLanguage, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("groq") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, "groq", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("openrouter") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, "openrouter", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("byok") { translateWithByok(flatBubbles, glossary, targetLanguage, sourceLanguage, translateSfx = translateSfx) } },
                    // Poslední pojistka před on-device: degradovaný překlad je pořád
                    // lepší než žádný - skipHealthCheck, protože první krok providera
                    // za degradaci mohl odstavit.
                    { timedLane("gemini_nocheck") { translateWithGemini(flatBubbles, glossary, mangaContext, provider = "gemini", mangaId, targetLanguage, recentLines, skipHealthCheck = true, translateSfx = translateSfx, onModel = onModel) } },
                    // OVH direct+proxy keyless lanes - viz komentar u strankove cesty
                    // (mistral lane vyrazen - mrtvy upstream).
                    { timedLane("ovh_direct") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, OVH_DIRECT_PROVIDER, mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("ovh") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, "ovh", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("google_web") { translateWithGoogleWeb(flatBubbles, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
                    { timedLane("mlkit") { translateOnDevice(flatBubbles, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
                )
            } else {
                translateChain(
                    { timedLane("groq") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, "groq", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("openrouter") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, "openrouter", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("byok") { translateWithByok(flatBubbles, glossary, targetLanguage, sourceLanguage, translateSfx = translateSfx) } },
                    // OVH direct+proxy keyless lanes - viz komentar u strankove cesty.
                    { timedLane("ovh_direct") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, OVH_DIRECT_PROVIDER, mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("ovh") { translateWithGroq(flatBubbles, glossary, targetLanguage, sourceLanguage, mangaId, "ovh", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
                    { timedLane("google_web") { translateWithGoogleWeb(flatBubbles, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
                    { timedLane("mlkit") { translateOnDevice(flatBubbles, targetLanguage, sourceLanguage, mangaId, translateSfx = translateSfx) } },
                )
            }

            // Celá dávka bez výsledku (všichni provideři odpověděli null/prázdno, žádný
            // 429 - ten by hodil RateLimitedException nahoru) = SELHÁNÍ, ne "stránky bez
            // textu". Bez hlášení přes onPageFailed se stránky tvářily jako přeložené
            // s prázdným obsahem a chyba byla neviditelná (hlášená stránka s dialogem,
            // co "prostě neměla překlad"). Do cache se nic nezapíše - další běh je
            // zkusí znovu jako uncached.
            Log.d("TranslateRepository", "chapter batch $chunkIndex chain done: ${chainBlocks.size} blocks")
            if (chainBlocks.isEmpty()) {
                for (pageIndex in chunk) {
                    TranslationDiagnostics.recordPage(context, chapterId, pageIndex, targetLanguage, bubblesByPage[pageIndex].orEmpty(), emptyList(), note = "chain_empty", ocrRawCount = ocrRawCounts[pageIndex] ?: 0)
                    onPageFailed(pageIndex)
                    onPageReady(pageIndex, emptyList())
                }
                return@forEachIndexed
            }

            // Výstupní lint před gap-fill - viz stejné volání v translatePage výše.
            val linted = flagSuspiciousCzechOutput(chainBlocks, flatBubbles, targetLanguage)
            val filled = fillUntranslatedBlocks(
                linted, flatBubbles,
                gapFillSteps(glossary, targetLanguage, sourceLanguage, mangaId, mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel),
                qualityGate = { b, c -> isRetryResultSuspicious(b.translatedText, c.raw.text, targetLanguage) },
                translateSfx = translateSfx,
                czechCore = if (targetLanguage == "Czech") csCoreWordlist() else emptySet(),
            )
            // Degradace platí pro celou dávku najednou - bubliny z ní se rozdělují po
            // stránkách až dodatečně, takže slabý model zasáhl i stránky, kde se nic
            // nepřeložilo jinak. Do cache se ukládá stejně (viz dao.upsert níž) - tahle
            // proměnná je čistě diagnostická (note v page záznamu). Počítá se PŘED
            // self-review - degradovaná dávka review nepálí vzácnou kvótu.
            val chunkDegraded = chunkModels.any { it in DEGRADED_MODELS }
            // Self-review + registr jmen/konzistence + render gate - viz translatePage.
            val reviewed = applySelfReview(filled, flatBubbles, targetLanguage, degraded = chunkDegraded)
            val blocks = applyChapterConsistency(reviewed, flatBubbles, nameRegistry).applyRenderSafetyGate()
            // Flag degraded na blocích (stejně jako translatePage) - cachuje se a UI
            // ho čte i po znovuotevření z cache, viz TranslatedBlock.degraded.
            val markedBlocks = if (chunkDegraded) blocks.map { it.copy(degraded = true) } else blocks
            val perPage = splitBlocksByPage(chunk, chunk.map { bubblesByPage.getValue(it).size }, markedBlocks)
            for ((pageIndex, untrimmedPageBlocks) in perPage) {
                // Webtoon řezy: bublina protnutá hranicí stránky N/N+1 se OCR'd dvakrát a
                // každý fragment se vykreslí -> dvojitý překlad na přešití (audit RWS
                // ch.215). Předchůdce je v cache (z minulé dávky/běhu) NEBO právě teď
                // upsertnutý na konci předchozí iterace tahle smyčky. Větší fragment
                // přežije a nese překlad; menší dostane seamCover - render přes něj
                // položí jen záplatu, aby nepřesvítal originál (kdyby se blok jen
                // smazal, na přešití zůstala číst původní angličtina). Prohrál-li
                // fragment NA PŘEDCHOZÍ stránce, její cache záznam přepíšeme a readeru
                // pošleme opravený seznam (putTranslatedPage jen přepíše mapu; progress
                // se přitom nesmí navyšovat - viz emittedPages v ReaderViewModel).
                val prevId = cacheId(chapterId, pageIndex - 1, targetLanguage, sourceLanguage, translateSfx)
                val prevExisting = dao.getById(prevId)
                val previousRaw = prevExisting?.deserialize().orEmpty()
                val dedup = dropSliceBoundaryDuplicates(untrimmedPageBlocks, previousRaw)
                var pageBlocks = dedup.kept
                if (dedup.coverOnPrevious.isNotEmpty() || dedup.spanOnPrevious.isNotEmpty()) {
                    val marked = previousRaw.mapIndexed { i, b ->
                        val span = dedup.spanOnPrevious[i]
                        when {
                            i in dedup.coverOnPrevious && span != null ->
                                b.copy(seamCover = true, displayText = "", seamSpanLF = span.first, seamSpanRF = span.second)
                            i in dedup.coverOnPrevious -> b.copy(seamCover = true, displayText = "")
                            span != null -> b.copy(seamSpanLF = span.first, seamSpanRF = span.second)
                            else -> b
                        }
                    }
                    dao.upsert(
                        TranslatedPageEntity(
                            id = prevId,
                            blocksJson = marked.serialize(),
                            contentHash = prevExisting?.contentHash.orEmpty(),
                            glossaryHash = prevExisting?.glossaryHash.orEmpty(),
                        ),
                    )
                    onPageReady(pageIndex - 1, marked.withManualEdits(chapterId, pageIndex - 1, targetLanguage))
                }
                // Symetricky i proti NASLEDUJICI strance: muze uz byt v cache z minuleho
                // behu, kdyz tenhle zkusil stranku, co predtim selhala (napr. bitmapa se
                // nestahla -> zadny cache zaznam). Bez kontroly by se dvojice fragmentu
                // na rezu N/N+1 vykreslila obema smery (viz translatePage vyse).
                val nextId = cacheId(chapterId, pageIndex + 1, targetLanguage, sourceLanguage, translateSfx)
                val nextExisting = dao.getById(nextId)
                val nextRaw = nextExisting?.deserialize().orEmpty()
                if (nextRaw.isNotEmpty()) {
                    val nextDedup = dropSliceBoundaryDuplicates(nextRaw, pageBlocks)
                    if (nextDedup.coverOnPrevious.isNotEmpty() || nextDedup.spanOnPrevious.isNotEmpty()) {
                        pageBlocks = pageBlocks.mapIndexed { i, b ->
                            val span = nextDedup.spanOnPrevious[i]
                            when {
                                i in nextDedup.coverOnPrevious && span != null ->
                                    b.copy(seamCover = true, displayText = "", seamSpanLF = span.first, seamSpanRF = span.second)
                                i in nextDedup.coverOnPrevious -> b.copy(seamCover = true, displayText = "")
                                span != null -> b.copy(seamSpanLF = span.first, seamSpanRF = span.second)
                                else -> b
                            }
                        }
                    }
                    // kept != nextRaw = nové seamCover nebo jen-span změny na next stránce.
                    if (nextDedup.kept != nextRaw) {
                        dao.upsert(
                            TranslatedPageEntity(
                                id = nextId,
                                blocksJson = nextDedup.kept.serialize(),
                                contentHash = nextExisting?.contentHash.orEmpty(),
                                glossaryHash = nextExisting?.glossaryHash.orEmpty(),
                            ),
                        )
                        onPageReady(pageIndex + 1, nextDedup.kept.withManualEdits(chapterId, pageIndex + 1, targetLanguage))
                    }
                }
                TranslationDiagnostics.recordPage(
                    context, chapterId, pageIndex, targetLanguage, bubblesByPage[pageIndex].orEmpty(), pageBlocks,
                    note = listOfNotNull(
                        if (ocrDense[pageIndex] == true) "dense_skip" else null,
                        if (ocrCredits[pageIndex] == true) "credits_skip" else null,
                        if (chunkDegraded) "degraded" else null,
                        if (dedup.coveredFromCurrent.isNotEmpty()) "slice_dup_covered" else null,
                        if (dedup.coverOnPrevious.isNotEmpty()) "slice_dup_won" else null,
                    ).joinToString("+").ifEmpty { null },
                    ocrRawCount = ocrRawCounts[pageIndex] ?: 0,
                )
                chapterBlocks += pageBlocks.size
                chapterTranslated += pageBlocks.count { it.countsTowardTranslationStats() && !it.isUntranslated }
                chapterSfx += pageBlocks.count { it.isSfx }
                chapterUntranslated += pageBlocks.count { it.countsTowardTranslationStats() && it.isUntranslated }
                if (pageBlocks.isNotEmpty()) {
                    // Stejný důvod jako u translatePage výš - accept-best-available výsledek se
                    // pořád zobrazí (onPageReady níž), jen se neuloží natrvalo do cache.
                    // Degradovaný model se ukládá taky - viz komentář u translatePage: jinak se
                    // při celodenně vyčerpané kvótě každé otevření kapitoly překládalo znovu.
                    val cacheableText = pageBlocks.filter { it.countsTowardTranslationStats() }.joinToString(" ") { it.translatedText }
                    if (!isWrongTargetLanguage(cacheableText, targetLanguage, identifyLanguage = ::identifyLanguageCode)) {
                        val pageContentHash = pages.getOrNull(pageIndex)
                            ?.let { safeLocalFingerprint(it) }
                            .orEmpty()
                        dao.upsert(
                            TranslatedPageEntity(
                                id = cacheId(chapterId, pageIndex, targetLanguage, sourceLanguage, translateSfx),
                                blocksJson = pageBlocks.serialize(),
                                contentHash = pageContentHash,
                                glossaryHash = glossaryCacheFingerprint(glossary),
                            ),
                        )
                    }
                }
                onPageReady(pageIndex, pageBlocks)
                // Tichá per-page ztráta UVNITŘ úspěšné dávky: stránka měla překladatelné
                // bubliny (dialog/titulek, případně SFX při zapnutém překladu SFX), ale
                // výsledek pro ni nemá žádný přeložený blok - model je zahodil (nedodržel
                // počet řádků, zabalil ji jako SFX...). chain_empty výš chytá jen dávku, co
                // nevrátila NIC - sem propadne stránka, jejíž chunk přeložil sousedy a ji
                // vynechal. Bez flagu byla k nerozeznání od stránky bez textu (hlášená str. 13
                // Vagabond ch7 - "ARRGH!! YOU BASTARD!" dvakrát tiše zmizel). Vykreslí se retry chip.
                // POZOR až PO onPageReady - putTranslatedPage u neprázdného
                // emitu fail flag hned smaže (řeší "samovolný" repair retry).
                if (pageBlocks.none { it.countsTowardTranslationStats() && !it.isUntranslated } &&
                    bubblesByPage[pageIndex].orEmpty().any { shouldTranslateBubble(it, translateSfx) }
                ) {
                    onPageFailed(pageIndex)
                }
            }

            // Ocásek pro DALŠÍ dávku. Zvukové efekty a bubliny, které model označil za
            // nečitelné, se vynechávají - jako "co zaznělo" by jen zabíraly rozpočet.
            recentLines = GeminiUltraPrompt.recentContextLines(
                blocks.filter { !it.isSfx && !it.isUntranslated }.map { it.translatedText },
            )
        }

        // Jeden souhrnný záznam na celou kapitolu - "kolik procent detekovaného textu se
        // přeložilo" bez sčítání jednotlivých page záznamů (audit Vagabondu).
        TranslationDiagnostics.recordChapter(
            context, chapterId, targetLanguage,
            pages = uncached.size,
            bubbles = chapterBlocks,
            translated = chapterTranslated,
            sfx = chapterSfx,
            untranslated = chapterUntranslated,
        )
    }

    /** Výsledek OCR fáze jedné stránky v [translateChapter] - viz ocrPass. */
    private data class PageOcrResult(
        val pageIndex: Int,
        val classified: List<ClassifiedBubble>,
        val outcome: String,
        val rawCount: Int,
        /** Dense/seznamová stránka (TOC/titulní list) - překlad se přeskočí, originál zůstane. */
        val dense: Boolean = false,
        /** Credits/copyright front-matter stránka - překlad se přeskočí, originál zůstane. */
        val credits: Boolean = false,
    )


    /**
     * @param provider "gemini", "groq" nebo "openrouter" - viz [GeminiTranslateClient.translateBubbles].
     *   Všichni tři provideři používají STEJNÝ [GeminiUltraPrompt] (komprese, sylabické dělení),
     *   liší se jen upstream model, na který proxy request přepošle.
     * @return null když se nepodařilo přeložit ani jednu bublinu (proxy nemá nasazený
     *   "gemini" mód, síť selhala po všech pokusech, upstream model vrátil chybu...) -
     *   volající ([translatePage]) pak zkusí dalšího providera nebo nakonec
     *   [translateWithGroq] (bez komprese) jako poslední záchrannou síť.
     * @throws RateLimitedException když je vyčerpaná sdílená denní kvóta proxy - viz
     *   [translatePage], tohle se záměrně NEODCHYTÁVÁ tady.
     */
    private suspend fun translateWithGemini(
        classified: List<ClassifiedBubble>,
        glossary: Map<String, String>,
        mangaContext: String,
        provider: String,
        mangaId: String,
        targetLanguage: String,
        previousLines: List<String> = emptyList(),
        // false = degradovaný výsledek (proxy na vyčerpaném primáru sama sestoupí na
        // slabší model - DEGRADED_MODELS) ODMÍTNOUT a providera odstavit, ať řetězec
        // zkusí jiného nedegradovaného providera plné kvality (hlášené "po jedné
        // kapitole hned omezená kvalita" - každá dávka sama skončila na flash-lite,
        // přitom groq/gpt-oss-120b byl zdravý). Poslední pojistka řetězce volá s
        // defaultem a přijme cokoli.
        acceptDegradedModel: Boolean = true,
        // Přeskočit ProviderHealth odstavení - jen pro pojistný krok na konci řetězce
        // (viz komentář u parametru v GeminiTranslateClient.translateBubbles).
        skipHealthCheck: Boolean = false,
        /** Zda do překladové dávky zahrnout i skutečné zvukové efekty (JIYU-94). */
        translateSfx: Boolean = false,
        // Zpětná volba pro hlášení upstream modelu, který doopravdy odpověděl (viz
        // GeminiTranslationResponse.model) - volající podle něj pozná degradaci na
        // slabší záložní model a takový výsledek necachuje (viz translatePage).
        onModel: (String?) -> Unit = {},
    ): List<TranslatedBlock>? {
        if (!geminiClient.isConfigured) return null

        // "protectExact" glosářové pojmy (viz GlossaryEntity.protectExact) se před odesláním
        // nahradí neprůhlednými tokeny a HNED po přijetí odpovědi zase vrátí zpátky (viz
        // [GlossaryPlaceholders]) - zbytek téhle funkce (originalMatches, isUsableTranslation,
        // retryIndicesWithQualityChecks...) tak dál pracuje se SKUTEČNÝM textem, jako by
        // substituce vůbec neproběhla. `substitution.classified` se používá VÝHRADNĚ pro
        // samotné odchozí requesty níže, nikde jinde.
        val substitution = GlossaryPlaceholders.substitute(classified, glossaryRepository.getProtectedEntries(mangaId, targetLanguage))
        // Poslední nahlášený model - pro diagnostiku provider záznamu (viz níže).
        var lastModel: String? = null
        val response = geminiClient.translateBubbles(substitution.classified, glossary, provider, mangaContext, previousLines, skipHealthCheck, translateSfx = translateSfx)
            ?.let(substitution::restoreResponse) ?: return null
        lastModel = response.model
        if (!acceptDegradedModel && response.model in DEGRADED_MODELS) {
            // Degradace = proxy interně přepnula na záložní model (primár upstream
            // odmítl). Odstavíme providera, ať další dávky kapitoly rovnou zkouší
            // zdravé alternativy místo opakovaného pálení dvou requestů za jeden
            // zamítnutý výsledek. onModel se záměrně nehlásí - zamítnutý model nemá
            // do diagnostiky/degraded flagu stránky co mluvit.
            providerHealth.markUnavailable(provider)
            return null
        }
        onModel(response.model)

        // Model občas bublinu v odpovědi vynechá, vrátí prázdný řetězec, zacyklí se
        // (isRepetitionLoop) nebo ztratí větu (likelyDroppedSentence). Doptáme se JEN na ty
        // postižené (ne na celou dávku znovu) - je jich pár, takže je to jedno krátké volání
        // navíc, a bez něj by se místo překladu vykreslil anglický originál, prázdná bublina,
        // nebo zacyklený nesmysl (viz [TranslationMerge] a uživatelské screenshoty s
        // "THE FIRST PLACE.").
        val missing = retryIndicesWithQualityChecks(classified, response.bubbles.associateBy { it.id }, translateSfx = translateSfx)
        var byId = if (missing.isEmpty()) {
            response.bubbles.associateBy { it.id }
        } else {
            val retryResponse = geminiClient.translateBubbles(
                bubbles = missing.map { substitution.classified[it] },
                glossary = glossary,
                provider = provider,
                mangaContext = mangaContext,
                previousLines = previousLines,
                skipHealthCheck = skipHealthCheck,
                translateSfx = translateSfx,
            )?.let(substitution::restoreResponse)
                ?.also { lastModel = it.model; onModel(it.model) }
            mergeRetry(response.bubbles.associateBy { it.id }, missing, retryResponse, classified)
        }

        // Poslední pojistka NA CELOU DÁVKU: kontroly výš jsou per-bublina a mohou projít i
        // když je celá dávka ve špatném jazyce (anglicky/japonsky misto cesky) - kratsi
        // bubliny (jmena, citoslovce) samy o sobě detekci jazyka nezmatou dost na to, aby to
        // per-bublina kontroly odchytily. Zkusí se cela davka JESTE JEDNOU, max jednou (ne
        // smyckou), aby systematicky spatne chovani neplatilo neomezene API kvoty - pokud
        // ani druhy pokus neni ve spravnem jazyce, pouzije se stejne (accept-best-available,
        // ne úplné selhání celé stránky).
        val combinedText = classified.indices
            .filter { i -> shouldTranslateBubble(classified[i], translateSfx) }
            .mapNotNull { i -> byId[i]?.translated?.trim()?.takeIf { it.isNotEmpty() && it != GeminiUltraPrompt.UNTRANSLATED_MARKER } }
            .joinToString(" ")
        if (isWrongTargetLanguage(combinedText, targetLanguage, identifyLanguage = ::identifyLanguageCode)) {
            val wholeBatchRetry = geminiClient.translateBubbles(substitution.classified, glossary, provider, mangaContext, previousLines, skipHealthCheck, translateSfx = translateSfx)
                ?.let(substitution::restoreResponse)
                ?.also { lastModel = it.model; onModel(it.model) }
            if (wholeBatchRetry != null) byId = wholeBatchRetry.bubbles.associateBy { it.id }
        }

        // Auto-učení glosáře (viz GeminiUltraPrompt sekce "NOVÉ POJMY") - model sám
        // identifikuje vlastní jména v téhle dávce, appka je uloží, aby byla konzistentní
        // i v dalších kapitolách BEZ nutnosti ručního zásahu. Ruční záznam uživatele má
        // vždycky přednost - proto se přeskočí, když glosář už stejný zdrojový termín má
        // (ignoreCase, protože ID záznamu je case-insensitive, viz GlossaryRepository.upsert).
        for (term in response.newTerms) {
            // Do te doby se ukladalo VSECHNO, co model vratil, bez kontroly - a glosar je
            // v promptu zavazny, takze jeden nesmysl si model vnucoval ve vsech dalsich
            // kapitolach. Viz [isPlausibleGlossaryTerm].
            if (!isPlausibleGlossaryTerm(term.source, term.target)) continue
            if (glossary.keys.none { it.equals(term.source, ignoreCase = true) }) {
                glossaryRepository.upsert(mangaId, term.source, term.target, targetLanguage)
            }
        }

        // mapIndexed (ne mapIndexedNotNull) - chybějící "id" v odpovědi musí zůstat na svém
        // místě jako blok s originálem místo zmizet, jinak by se posunula pozice ostatních
        // bublin v seznamu, na které translateChapter spoléhá při rozdělování jedné dávky
        // (víc stránek najednou) zpátky po stránkách podle počtu bublin.
        val result = classified.mapIndexed { i, c ->
            if (!shouldTranslateBubble(c, translateSfx)) return@mapIndexed sfxBlock(c)
            val t = byId[i]
            // Bublina je "nepřeložená" ve čtyřech případech: model vrátil UNTRANSLATED_MARKER
            // (OCR nedává smysl, viz prompt), vrátil prázdný řetězec, vynechal ji v odpovědi
            // úplně (a to i po opravném dotazu výš), nebo jeho echované "original" neodpovídá
            // tomu, co bublina doopravdy obsahovala (viz [originalMatches] - model si spletl
            // číslování "id" pod velkou dávkou a odpověděl na JINOU bublinu). Ve VŠECH čtyřech
            // se musí označit isUntranslated, aby ji TranslationLayer vůbec nekreslil a originál
            // zůstal čitelný. Bez posledního případu appka slepě věřila poli "id" a bublina
            // dostala cizí text patřící jiné bublině o pár pozic dál - viz uživatelská zpětná
            // vazba ("NOT LIKE THAT." zobrazila překlad patřící jiné bublině na jiné stránce).
            val isUntranslated = !isUsableTranslation(t, c.raw.text)
            val translatedText = if (isUntranslated) c.raw.text else t!!.translated
            if (!isUntranslated) {
                logIfSuspiciousVerbatimCopy(c.raw.text, translatedText)
                logIfLikelyDroppedSentence(c.raw.text, translatedText)
                logIfGlossaryViolation(c.raw.text, translatedText, glossary)
            }
            // Model syllable_breaks se použije JEN, když opravdu odpovídá translatedText po
            // odstranění rozdělovníků (viz isValidSyllableBreaks) - jinak by poškozený/
            // neshodující se výstup modelu potichu nahradil správný překlad viditelně
            // rozbitým textem (viz uživatelská zpětná vazba - "OKAMŽITĚ" -> "OKAM" + zbytek).
            // ensureFallbackHyphens navíc doplní rozdělovník do dlouhých slov, která ho
            // nemají ani po týhle validaci (model ho pro ně nevrátil vůbec).
            val syllableBreaks = t?.syllableBreaks
            val validatedDisplay = if (syllableBreaks != null && isValidSyllableBreaks(translatedText, syllableBreaks)) {
                syllableBreaks
            } else {
                translatedText
            }
            TranslatedBlock(
                originalText = c.raw.text,
                translatedText = translatedText,
                leftF = c.raw.leftF,
                topF = c.raw.topF,
                rightF = c.raw.rightF,
                bottomF = c.raw.bottomF,
                displayText = if (isUntranslated) c.raw.text else ensureFallbackHyphens(validatedDisplay),
                bgColorArgb = c.raw.bgColorTopArgb,
                bgColorBottomArgb = c.raw.bgColorBottomArgb,
                isSfx = c.isSfx,
                sfxTranslated = c.isSfx,
                // isArtTextEcho hlídá logo/titul (Vagakond->Vagabond); na krátká přeložená SFX
                // se nesmí použít (jinak by např. PING->CINK lev<=2 označil jako echo a zahodil).
                isArtText = !c.isSfx && !isUntranslated && isArtTextEcho(c.raw.text, translatedText),
                lineCount = c.lineCount,
                shape = c.raw.shape,
                bubbleType = c.bubbleType,
                isUntranslated = isUntranslated,
                bgUniform = c.raw.bgUniform,
                nativeLineHeightF = c.raw.nativeLineHeightF,
                translationSource = provider,
                untranslatedReason = if (isUntranslated) "unusable" else null,
            )
        }
        TranslationDiagnostics.recordProvider(context, provider, result.count { it.countsTowardTranslationStats() }, result.count { it.countsTowardTranslationStats() && it.isUntranslated }, targetLanguage, model = lastModel)
        return result.ifEmpty { null }
    }

    /**
     * Legacy/fallback cesta - vrací jen holé přeložené texty, žádné syllable_breaks.
     * @param provider "groq" (výchozí) nebo "openrouter" - stejný obecný prompt
     *   (translate-proxy mode="manga"/"novel"), jiný upstream model.
     * @return null při selhání (žádný text se nepřeložil) - volající zkusí dalšího
     *   providera nebo nakonec vrátí prázdný seznam.
     */
    internal suspend fun translateWithGroq(
        classified: List<ClassifiedBubble>,
        glossary: Map<String, String>,
        targetLanguage: String,
        sourceLanguage: String,
        mangaId: String,
        provider: String = "groq",
        mangaContext: String = "",
        previousLines: List<String> = emptyList(),
        translateSfx: Boolean = false,
        // Viz translateWithGemini - hlášení upstream modelu, který doopravdy odpověděl.
        onModel: (String?) -> Unit = {},
    ): List<TranslatedBlock>? {
        val toTranslate = classified.filter { shouldTranslateBubble(it, translateSfx) }
        // Stejná substituce jako v translateWithGemini (viz [GlossaryPlaceholders]), ale
        // jednodušší obnova - Groq cesta nemá echo "original" k porovnání (viz níže, výsledek
        // se páruje POZICÍ, ne id), takže stačí vrátit tokeny zpátky přímo v odpovědi.
        val substitution = GlossaryPlaceholders.substitute(toTranslate, glossaryRepository.getProtectedEntries(mangaId, targetLanguage))
        // Poslední nahlášený model - pro diagnostiku provider záznamu (viz níže).
        var lastModel: String? = null
        val reportModel: (String?) -> Unit = { m -> if (m != null) lastModel = m; onModel(m) }
        var translations = if (toTranslate.isEmpty()) emptyList() else groqClient.translateBatch(
            texts = substitution.classified.map { it.raw.text },
            targetLanguage = targetLanguage,
            sourceLanguage = sourceLanguage,
            glossary = glossary,
            provider = provider,
            mangaContext = mangaContext,
            previousLines = previousLines,
            onModel = reportModel,
        )
        // TR-7: odpověď se páruje POZICÍ - jiný počet položek než se poslalo znamená,
        // že model položku vynechal a každá následující odpověď sedí na cizí bublinu
        // (Groq/OpenRouter/Mistral nemají echo-guard [originalMatches] jako Gemini
        // cesta). Celá dávka je nedůvěryhodná - řetězec zkusí dalšího providera.
        if (translations.size != toTranslate.size) return null

        // Jeden (ne opakovaný) retry pro bubliny, co selžou kvalitativní kontrolu - stejná
        // disciplína jako translateWithGemini's missing/mergeRetry, jen bez závislosti na
        // id-keyed GeminiBubbleTranslation tvaru (Groq odpověď je pozičně indexovaný List<String>).
        // isRepetitionLoop se na týhle větvi (na rozdíl od Gemini/Čestiny) dřív vůbec nevolalo -
        // opakující se/zaseknutý výstup se tiše přijal jako hotový překlad (nahlášeno: "MANY OF
        // THE USERS WERE HOSPITALIZED AND WERE HOSPITALIZED", "TODAY'S LAND'S LAND...TODAY!").
        if (translations.isNotEmpty()) {
            val badIndices = badPositionalTranslationIndices(
                originals = substitution.classified.map { it.raw.text },
                translations = translations,
            )
            if (badIndices.isNotEmpty()) {
                val retryTranslations = groqClient.translateBatch(
                    texts = badIndices.map { substitution.classified[it].raw.text },
                    targetLanguage = targetLanguage,
                    sourceLanguage = sourceLanguage,
                    glossary = glossary,
                    provider = provider,
                    mangaContext = mangaContext,
                    previousLines = previousLines,
                    onModel = reportModel,
                )
                translations = mergePositionalRetry(translations, badIndices, retryTranslations)
            }
        }
        // Poslední pojistka NA CELOU DÁVKU - stejná jako v translateWithGemini: per-bublina
        // kontroly výš nemusí odchytit dávku, která je CELOU DOBROU ve špatném jazyce
        // (krátké bubliny - jména, citoslovce - samy detekci nespustí). Jedna celodávková
        // oprava, ne smyčka; ani ta nemusí pomoct (accept-best-available), ale finální
        // cache guard v translatePage/translateChapter takový výsledek neuloží natrvalo.
        // JIYU-95: Groq/OpenRouter/Mistral větev tu kontrolu dřív neměla vůbec - anglická
        // dávka se rovnou použila, i když druhý pokus o pár sekund později běžně vyjde česky.
        if (translations.isNotEmpty()) {
            // Kontrola na RESTOROVANÉM textu (bez glosářových tokenů) - opakovaný
            // neprůhledný token by jinak zahuštěl krátké dávky a zmatek v detekci jazyka.
            val combinedText = translations.map { substitution.restoreTranslatedOnly(it) }.filter {
                it.isNotBlank() && it != GeminiUltraPrompt.UNTRANSLATED_MARKER
            }.joinToString(" ")
            if (isWrongTargetLanguage(combinedText, targetLanguage, identifyLanguage = ::identifyLanguageCode)) {
                val wholeBatchRetry = groqClient.translateBatch(
                    texts = substitution.classified.map { it.raw.text },
                    targetLanguage = targetLanguage,
                    sourceLanguage = sourceLanguage,
                    glossary = glossary,
                    provider = provider,
                    mangaContext = mangaContext,
                    previousLines = previousLines,
                    onModel = reportModel,
                )
                // Stejná disciplína jako TR-7 guard výš - jiný počet = nedůvěryhodné, nechat původní.
                if (wholeBatchRetry.size == toTranslate.size) translations = wholeBatchRetry
            }
        }

        var ti = 0
        val groqBlocks = classified.map { c ->
            if (!shouldTranslateBubble(c, translateSfx)) {
                sfxBlock(c)
            } else {
                val raw = translations.getOrNull(ti)?.trim()?.let { substitution.restoreTranslatedOnly(it) }
                ti++
                // Stejné pravidlo jako u translateWithGemini: chybějící (kratší odpověď než
                // vstup), prázdný i UNTRANSLATED_MARKER výsledek znamená NEPŘELOŽENO. Dřív se
                // v prvních dvou případech potichu propadl originál a vykreslil se jako
                // překlad - viz [TranslationMerge]. Doslovná kopie originálu (viz
                // isSuspiciousVerbatimCopy) je stejná třída selhání - bez tyhle kontroly appka
                // klidně vykreslila anglickou větu jako hotový český překlad (nahlášeno: "HOW WE
                // MAKE A LIVING."/"ABOUT WHAT?").
                // isRepetitionLoop v usable-gatu - stejná uniformita jako isUsableTranslation
                // v Gemini větvi (JIYU-95): neopravitelná smyčka se vykreslí jako čitelný
                // originál s isUntranslated flagem a cache-read retry dostane další šanci,
                // místo aby se nesmysl natrvalo vykresloval i ukládal.
                val usable = raw?.takeIf {
                    it.isNotEmpty() && it != GeminiUltraPrompt.UNTRANSLATED_MARKER && !isSuspiciousVerbatimCopy(c.raw.text, it) && !isRepetitionLoop(it)
                }
                val isUntranslated = usable == null
                val translated = usable ?: c.raw.text
                if (!isUntranslated) {
                    logIfSuspiciousVerbatimCopy(c.raw.text, translated)
                    logIfLikelyDroppedSentence(c.raw.text, translated)
                    logIfGlossaryViolation(c.raw.text, translated, glossary)
                }
                TranslatedBlock(
                    originalText = c.raw.text,
                    translatedText = translated,
                    leftF = c.raw.leftF,
                    topF = c.raw.topF,
                    rightF = c.raw.rightF,
                    bottomF = c.raw.bottomF,
                    // Groq/OpenRouter cesta nemá žádný syllable_breaks od modelu (jen
                    // GeminiUltraPrompt ho umí) - ensureFallbackHyphens je tu JEDINÁ ochrana
                    // proti tomu, aby dlouhé slovo přeteklo a Compose ho useklo bez pomlčky.
                    displayText = if (isUntranslated) translated else ensureFallbackHyphens(translated),
                    bgColorArgb = c.raw.bgColorTopArgb,
                    bgColorBottomArgb = c.raw.bgColorBottomArgb,
                    isSfx = c.isSfx,
                    sfxTranslated = c.isSfx,
                    isArtText = !c.isSfx && !isUntranslated && isArtTextEcho(c.raw.text, translated),
                    lineCount = c.lineCount,
                    shape = c.raw.shape,
                    bubbleType = c.bubbleType,
                    isUntranslated = isUntranslated,
                    bgUniform = c.raw.bgUniform,
                    nativeLineHeightF = c.raw.nativeLineHeightF,
                    translationSource = provider,
                    untranslatedReason = if (isUntranslated) "unusable" else null,
                )
            }
        }
        TranslationDiagnostics.recordProvider(context, "$provider-bare", groqBlocks.count { it.countsTowardTranslationStats() }, groqBlocks.count { it.countsTowardTranslationStats() && it.isUntranslated }, targetLanguage, model = lastModel)
        return groqBlocks
    }

    /**
     * Volitelný "bring your own key" vlastní LLM endpoint (viz [ByokTranslateClient], item 14
     * v plánu) - poslední záloha PŘED on-device ML Kit, NIKDY výchozí (appka bez konfigurace
     * tenhle krok jen tiše přeskočí, [ByokTranslateClient.translateBatch] sama vrátí prázdný
     * seznam). Stejná struktura jako [translateWithGroq] výš (bez glosářového
     * protect-substitute - u volitelné, uživatelem přidané zálohy navíc by to byla zbytečná
     * složitost, glosář se sem posílá jen jako obyčejná promptová instrukce).
     */
    /**
     * EXPERIMENT (plán položka 18): nový rozpočet volání vision-OCR fallbacku na JEDNU
     * kapitolu (viz [visionOcrFallbackFor]) - null, když uživatel BYOK vůbec nenastavil, appka
     * se pak chová přesně jako dřív (viz [OcrEngine.recognize] parametr `visionOcrFallback`).
     * Sdílený [AtomicInteger], ne obyčejný Int - stránky kapitoly běží paralelně
     * (viz [runOrderedWorkerPool] v [translateChapter]), takže rozpočet musí být
     * bezpečný proti souběhu.
     */
    private suspend fun newVisionOcrBudgetIfConfigured(): AtomicInteger? =
        if (visionOcrClient != null || byokClient.isConfigured()) AtomicInteger(MAX_VISION_OCR_FALLBACKS_PER_CHAPTER) else null

    /**
     * Lambda pro [OcrEngine.recognize] - null (rovnou, nebo když rozpočet dojde) = appka se
     * chová jako bez fallbacku vůbec. Pořadí lanes: free chaina ([VisionOcrClient] - OVH
     * direct + proxy gemini/groq/openrouter) je primární, protože nic nestojí; BYOK endpoint
     * uživatele je poslední dobrovolná záloha (je to jeho případný placený klíč, free lanes
     * ho mají šetřit, ne naopak).
     */
    private fun visionOcrFallbackFor(budget: AtomicInteger?): (suspend (Bitmap) -> String?)? {
        if (budget == null) return null
        return fallback@{ crop ->
            if (budget.getAndDecrement() <= 0) return@fallback null
            visionOcrClient?.readText(crop)?.takeIf { it.isNotBlank() }
                ?: if (byokClient.isConfigured()) byokClient.readBubbleText(bitmapToPngBytes(crop)) else null
        }
    }

    private fun bitmapToPngBytes(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().use { stream ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            stream.toByteArray()
        }

    internal suspend fun translateWithByok(
        classified: List<ClassifiedBubble>,
        glossary: Map<String, String>,
        targetLanguage: String,
        sourceLanguage: String,
        translateSfx: Boolean = false,
    ): List<TranslatedBlock>? {
        val toTranslate = classified.filter { shouldTranslateBubble(it, translateSfx) }
        var translations = if (toTranslate.isEmpty()) emptyList() else byokClient.translateBatch(
            texts = toTranslate.map { it.raw.text },
            targetLanguage = targetLanguage,
            sourceLanguage = sourceLanguage,
            glossary = glossary,
        )
        // TR-7: poziční párování - jiný počet položek než se poslalo = posunuté
        // překlady na cizí bubliny (viz translateWithGroq). Celá dávka se zahodí.
        if (translations.size != toTranslate.size) return null

        // JIYU-95 uniformizace: stejná jednorázová kvalitativní oprava jako Groq/Gemini
        // větve - Byok ji dřív neměl VŮBEC, takže zacyklený výstup/ztracená věta/doslovná
        // kopie z uživatelského endpointu prošly jako hotový překlad (je to poslední
        // cloudová záloha, chyba v ní se nikde jinde nechytila). Jedna dávka navíc, ne
        // smyčka - stejný rozpočet jako translateWithGroq.
        if (translations.isNotEmpty()) {
            var mutableTranslations = translations
            val originals = toTranslate.map { it.raw.text }
            val badIndices = badPositionalTranslationIndices(originals, mutableTranslations)
            if (badIndices.isNotEmpty()) {
                val retryTranslations = byokClient.translateBatch(
                    texts = badIndices.map { originals[it] },
                    targetLanguage = targetLanguage,
                    sourceLanguage = sourceLanguage,
                    glossary = glossary,
                )
                mutableTranslations = mergePositionalRetry(mutableTranslations, badIndices, retryTranslations)
            }
            // Celodávková jazyková pojistka - stejná semantika jako v translateWithGroq
            // (viz komentář tam): jedna oprava, accept-best-available, cache guard ji
            // případně neuloží.
            val combinedText = mutableTranslations.filter {
                it.isNotBlank() && it != GeminiUltraPrompt.UNTRANSLATED_MARKER
            }.joinToString(" ")
            if (isWrongTargetLanguage(combinedText, targetLanguage, identifyLanguage = ::identifyLanguageCode)) {
                val wholeBatchRetry = byokClient.translateBatch(
                    texts = originals,
                    targetLanguage = targetLanguage,
                    sourceLanguage = sourceLanguage,
                    glossary = glossary,
                )
                if (wholeBatchRetry.size == toTranslate.size) mutableTranslations = wholeBatchRetry
            }
            translations = mutableTranslations
        }

        var ti = 0
        return classified.map { c ->
            if (!shouldTranslateBubble(c, translateSfx)) {
                sfxBlock(c)
            } else {
                val raw = translations.getOrNull(ti)?.trim()
                ti++
                val usable = raw?.takeIf {
                    it.isNotEmpty() && it != GeminiUltraPrompt.UNTRANSLATED_MARKER && !isSuspiciousVerbatimCopy(c.raw.text, it) && !isRepetitionLoop(it)
                }
                val isUntranslated = usable == null
                val translated = usable ?: c.raw.text
                if (!isUntranslated) {
                    logIfSuspiciousVerbatimCopy(c.raw.text, translated)
                    logIfLikelyDroppedSentence(c.raw.text, translated)
                    logIfGlossaryViolation(c.raw.text, translated, glossary)
                }
                TranslatedBlock(
                    originalText = c.raw.text,
                    translatedText = translated,
                    leftF = c.raw.leftF,
                    topF = c.raw.topF,
                    rightF = c.raw.rightF,
                    bottomF = c.raw.bottomF,
                    // Stejný důvod jako u translateWithGroq - žádný jiný obecný LLM endpoint
                    // nevrací syllable_breaks, ensureFallbackHyphens je JEDINÁ ochrana proti
                    // přetečení dlouhého slova.
                    displayText = if (isUntranslated) translated else ensureFallbackHyphens(translated),
                    bgColorArgb = c.raw.bgColorTopArgb,
                    bgColorBottomArgb = c.raw.bgColorBottomArgb,
                    isSfx = c.isSfx,
                    sfxTranslated = c.isSfx,
                    isArtText = !c.isSfx && !isUntranslated && isArtTextEcho(c.raw.text, translated),
                    lineCount = c.lineCount,
                    shape = c.raw.shape,
                    bubbleType = c.bubbleType,
                    isUntranslated = isUntranslated,
                    bgUniform = c.raw.bgUniform,
                    nativeLineHeightF = c.raw.nativeLineHeightF,
                    translationSource = "byok",
                    untranslatedReason = if (isUntranslated) "unusable" else null,
                )
            }
        }
    }




    /** SFX bublina se nikdy nepřekládá (viz [BubbleClassifier]) - originál zůstává, jen si nese klasifikaci pro render. */
    private fun sfxBlock(c: ClassifiedBubble) = TranslatedBlock(
        originalText = c.raw.text,
        translatedText = c.raw.text,
        leftF = c.raw.leftF,
        topF = c.raw.topF,
        rightF = c.raw.rightF,
        bottomF = c.raw.bottomF,
        displayText = c.raw.text,
        bgColorArgb = c.raw.bgColorTopArgb,
        bgColorBottomArgb = c.raw.bgColorBottomArgb,
        isSfx = true,
        lineCount = c.lineCount,
        shape = c.raw.shape,
        bubbleType = c.bubbleType,
        bgUniform = c.raw.bgUniform,
        nativeLineHeightF = c.raw.nativeLineHeightF,
    )

    /**
     * Kroky pro [fillUntranslatedBlocks]: holý překlad přes zbylé cloudové providery. "Ultra" prompt se tu nepoužívá
     * (stejný důvod jako v řetězci výš - malý denní rozpočet), jde jen o pár bublin. ML Kit tu SCHVÁLNĚ NENÍ: bez
     * kontextu překládá slovo po slově a jméno postavy ("Takezō") by vyšlo jako běžné slovo ("těžko") - anglický
     * originál je pro čtenáře lepší než takový nesmysl.
     */
    private fun gapFillSteps(
        glossary: Map<String, String>,
        targetLanguage: String,
        sourceLanguage: String,
        mangaId: String,
        mangaContext: String,
        recentLines: List<String>,
        translateSfx: Boolean = false,
        onModel: (String?) -> Unit = {},
    ): List<suspend (List<ClassifiedBubble>) -> List<TranslatedBlock>?> = listOf(
        { bubbles -> timedLane("repair_groq") { translateWithGroq(bubbles, glossary, targetLanguage, sourceLanguage, mangaId, "groq", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
        { bubbles -> timedLane("repair_openrouter") { translateWithGroq(bubbles, glossary, targetLanguage, sourceLanguage, mangaId, "openrouter", mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
        { bubbles -> timedLane("repair_ovh_direct") { translateWithGroq(bubbles, glossary, targetLanguage, sourceLanguage, mangaId, OVH_DIRECT_PROVIDER, mangaContext, recentLines, translateSfx = translateSfx, onModel = onModel) } },
    )

    /**
     * Poslední záchrana: on-device ML Kit překlad, když není dostupný žádný cloudový provider.
     * Kvalita je nižší než u modelových API, ale nepotřebuje žádný klíč ani Supabase.
     * Vrací null, když ML Kit buď nepodporuje daný jazykový pár, nebo selhal úplně všechen text.
     */
    /**
     * Keyless Google Translate web tier - viz [GoogleWebTranslateClient]. Sedí v řetězci
     * před on-device ML Kit: když je celá proxy/LLM cesta mrtvá (smazaný Supabase projekt,
     * nevyplněné local.properties), je tahle vrstva jediná online záloha a kvalitativně
     * výrazně předčí ML Kit (slang "grand"->"tisíc", idiomy, slovosled). Výstup má stejnou
     * semantiku jako [translateOnDevice] - null = celá cesta selhala, jinak poziční bloky.
     */
    private suspend fun translateWithGoogleWeb(
        classified: List<ClassifiedBubble>,
        targetLanguage: String,
        sourceLanguage: String,
        mangaId: String,
        translateSfx: Boolean = false,
    ): List<TranslatedBlock>? {
        val toTranslate = classified.filter { shouldTranslateBubble(it, translateSfx) }
        if (toTranslate.isEmpty()) return classified.map { sfxBlock(it) }

        android.util.Log.d("GoogleWebTranslate", "tier entered: ${toTranslate.size} bubbles target=$targetLanguage")
        // Vstupni normalizace pro MT (protaine letteringove znaky, pomlckove deleni slov) -
        // jen do MT volani, originalText zustava pro cache/echo/display netknuty.
        val enWords = enFullWordlist()
        val mtInputs = toTranslate.map { normalizeMtInput(it.raw.text, enWords) }
        val translations = try {
            googleWebClient.translate(
                texts = mtInputs,
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                glossary = glossaryFor(mangaId, targetLanguage),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("translate:googleweb")
            return null
        } ?: run {
            android.util.Log.d("GoogleWebTranslate", "tier result: null (client global failure)")
            return null
        }
        android.util.Log.d("GoogleWebTranslate", "tier result: ${translations.count { !it.isNullOrBlank() }}/${translations.size} nonblank")
        if (translations.all { it.isNullOrBlank() }) return null
        // Poziční párování - stejná pojistka jako translateOnDevice (TR-7).
        if (translations.size != toTranslate.size) return null

        var ti = 0
        return classified.map { c ->
            if (!shouldTranslateBubble(c, translateSfx)) {
                sfxBlock(c)
            } else {
                val rawEcho = translations.getOrNull(ti)?.trim()
                val mtInput = mtInputs.getOrNull(ti).orEmpty()
                ti++
                // Verbatim echo (typicky kratke CJK fragmenty, ktere GT vrati neprelozene)
                // se chova jako chybejici preklad - jinak by se original zbytecne inpaintnul
                // a prepsal stejnym textem spatnym fontem, navic bez pokusu o opravu.
                val raw = if (rawEcho != null && isMtVerbatimEcho(mtInput, rawEcho)) null else rawEcho
                val isUntranslated = raw.isNullOrEmpty()
                val translated = raw ?: c.raw.text
                TranslatedBlock(
                    originalText = c.raw.text,
                    translatedText = translated,
                    leftF = c.raw.leftF,
                    topF = c.raw.topF,
                    rightF = c.raw.rightF,
                    bottomF = c.raw.bottomF,
                    displayText = if (isUntranslated) translated else ensureFallbackHyphens(translated),
                    bgColorArgb = c.raw.bgColorTopArgb,
                    bgColorBottomArgb = c.raw.bgColorBottomArgb,
                    isSfx = c.isSfx,
                    sfxTranslated = c.isSfx,
                    isArtText = !c.isSfx && !isUntranslated && isArtTextEcho(c.raw.text, translated),
                    lineCount = c.lineCount,
                    shape = c.raw.shape,
                    bubbleType = c.bubbleType,
                    isUntranslated = isUntranslated,
                    bgUniform = c.raw.bgUniform,
                    nativeLineHeightF = c.raw.nativeLineHeightF,
                    translationSource = "google_web",
                    untranslatedReason = if (isUntranslated) "unusable" else null,
                )
            }
        }
    }

    private suspend fun translateOnDevice(
        classified: List<ClassifiedBubble>,
        targetLanguage: String,
        sourceLanguage: String,
        mangaId: String,
        translateSfx: Boolean = false,
    ): List<TranslatedBlock>? {
        val toTranslate = classified.filter { shouldTranslateBubble(it, translateSfx) }
        if (toTranslate.isEmpty()) return classified.map { sfxBlock(it) }

        // Stejna vstupni normalizace jako GT tier (protazene letteringove znaky, pomlcky,
        // okrajove pipe artefakty z OCR obrysu) - ML Kit je stejne citlivy na zkuseny vstup
        // a bez ni kopiroval '|' z okraje bubliny do prekladu ('|烈焰妖狐' -> '|Flammendämonenfuchs').
        val enWords = enFullWordlist()
        val mlInputs = toTranslate.map { normalizeMtInput(it.raw.text, enWords) }
        val translations = try {
            onDeviceTranslator.translate(
                texts = mlInputs,
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
                glossary = glossaryFor(mangaId, targetLanguage),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // ML Kit init na zařízení bez Play services (degooglované ROMy) nebo
            // při absenci modelů může hodit IllegalStateException - poslední záchrana
            // řetězce nesmí shodit celou stránku, jen vrátí "nepřeloženo".
            e.report("translate:ondevice")
            return null
        }
        if (translations.all { it.isNullOrBlank() }) return null
        // TR-7: poziční párování - kratší/delší odpověď by posunula překlady na cizí
        // bubliny (stejná pojistka jako translateWithGroq/translateWithByok).
        if (translations.size != toTranslate.size) return null

        var ti = 0
        return classified.map { c ->
            if (!shouldTranslateBubble(c, translateSfx)) {
                sfxBlock(c)
            } else {
                val rawEcho = translations.getOrNull(ti)?.trim()
                val mlInput = mlInputs.getOrNull(ti).orEmpty()
                ti++
                // Stejna verbatim-echo pojistka jako GT tier - ML Kit na necitelny vstup
                // obcas odpovi echem; bez detekce by se original zbytecne prepsal.
                val raw = if (rawEcho != null && isMtVerbatimEcho(mlInput, rawEcho)) null else rawEcho
                val isUntranslated = raw.isNullOrEmpty()
                val translated = raw ?: c.raw.text
                TranslatedBlock(
                    originalText = c.raw.text,
                    translatedText = translated,
                    leftF = c.raw.leftF,
                    topF = c.raw.topF,
                    rightF = c.raw.rightF,
                    bottomF = c.raw.bottomF,
                    displayText = if (isUntranslated) translated else ensureFallbackHyphens(translated),
                    bgColorArgb = c.raw.bgColorTopArgb,
                    bgColorBottomArgb = c.raw.bgColorBottomArgb,
                    isSfx = c.isSfx,
                    sfxTranslated = c.isSfx,
                    isArtText = !c.isSfx && !isUntranslated && isArtTextEcho(c.raw.text, translated),
                    lineCount = c.lineCount,
                    shape = c.raw.shape,
                    bubbleType = c.bubbleType,
                    isUntranslated = isUntranslated,
                    bgUniform = c.raw.bgUniform,
                    nativeLineHeightF = c.raw.nativeLineHeightF,
                    translationSource = "mlkit",
                    untranslatedReason = if (isUntranslated) "unusable" else null,
                )
            }
        }
    }

    /**
     * Vrátí výsledek z Room cache bez volání překladového API; null = není v cache.
     * @param pageUrl když je zadané a cache záznam ještě nemá dopočítaný tvar bubliny
     *   (starý formát), dopočítá se tvar (bez nového OCR/překladu) a cache se přepíše -
     *   viz OcrEngine.detectShapesOnly. Bitmapa se stahuje (přes PageBitmapLoader) JEN když
     *   je migrace opravdu potřeba, ne při každém cache-hitu. Bez pageUrl (starší volající,
     *   co ho nemají po ruce) se migrace přeskočí a bloky zůstanou s shape=null (heuristický
     *   fallback v layoutu). Selhání stažení bitmapy vrátí nezmigrované bloky, ne null.
     */
    suspend fun getCachedPage(
        chapterId: String,
        pageIndex: Int,
        targetLanguage: String,
        sourceLanguage: String = "Auto",
        pageUrl: String? = null,
        sfxMode: SfxTranslationMode = SfxTranslationMode.DEFAULT,
    ): List<TranslatedBlock>? {
        val id = cacheId(chapterId, pageIndex, targetLanguage, sourceLanguage, sfxMode.translatesSfx)
        // TR-3: migrace tvarů i její upsert MUSÍ běžet nad SUROVÝM cache záznamem.
        // Dřív se detectShapesOnly volalo nad bloky s napařenými manual edity a
        // výsledek se zapsal zpátky do strojové cache - uživatelova oprava se tak
        // trvale vpálila do strojového překladu a smazání editu ji neschovalo.
        // Manual edity se proto aplikují až na hodnotu, která se vrací čtečce.
        val rawEntity = dao.getById(id) ?: return null
        val raw = rawEntity.deserialize() ?: return null
        if (pageUrl == null) return raw.withManualEdits(chapterId, pageIndex, targetLanguage)

        // OCR-14: ověření obsahového otisku proti lokálně dostupnému obrázku stránky
        // (stažený soubor / Coil disk cache — nulový síťový provoz). Neshoda znamená
        // re-release/výměnu stránky -> cache miss; u legacy řádku bez otisku ho doplníme.
        val localFingerprint = safeLocalFingerprint(pageUrl)
        if (!isPageCacheValid(rawEntity, currentContentHash = localFingerprint)) return null
        if (localFingerprint != null && rawEntity.contentHash.isEmpty()) {
            dao.upsert(rawEntity.copy(contentHash = localFingerprint))
        }

        val needsShapeMigration = raw.any { !it.isPreservedSfx() && it.shape == null }
        if (!needsShapeMigration) return raw.withManualEdits(chapterId, pageIndex, targetLanguage)

        // translateChapter volá getCachedPage SEKVENČNĚ pro každou stránku (viz cache-check
        // smyčka) ještě PŘED paralelní dávkou nepřeložených stránek - stejný strop jako tam,
        // ať zaseklá migrace jedné staré stránky nezablokuje i tenhle úvodní průchod.
        val migrated = withTimeoutOrNull(PAGE_OCR_TIMEOUT_MILLIS) {
            val bitmap = pageBitmapLoader.load(pageUrl) ?: return@withTimeoutOrNull null
            val m = ocrEngine.detectShapesOnly(bitmap, raw)
            // Read-check-write: mezi ctenim rawEntity a timto upsertem mohla dobehnout
            // cerstva translatePage teze stranky (migrace lock NEBERE - viz komentar u
            // chapterTranslationMutexes). Prepsat cerstvy preklad migrovanym starym
            // tvarem by ho znicilo (audit #31) - upsert jen kdyz zaznam nezmenil.
            val current = dao.getById(id)
            if (current != null && current.blocksJson == rawEntity.blocksJson) {
                dao.upsert(
                    current.copy(
                        blocksJson = m.serialize(),
                        contentHash = current.contentHash.ifEmpty { localFingerprint.orEmpty() },
                    ),
                )
                m
            } else {
                current?.deserialize() ?: m
            }
        }
        return (migrated ?: raw).withManualEdits(chapterId, pageIndex, targetLanguage)
    }

    /** Best-effort obsahový otisk lokálně dostupné stránky (OCR-14) — selhání nesmí shodit čtení ani překlad. */
    private suspend fun safeLocalFingerprint(pageUrl: String): String? = try {
        pageBitmapLoader.contentFingerprintIfLocal(pageUrl)
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        null
    }

    /**
     * Má kapitola v cache aspoň jednu přeloženou stránku pro aktuální pár jazyků a
     * PIPELINE_VERSION? Gate pro obnovu translateMode po reopenu readeru (A1.4) - viz
     * ReaderViewModel.maybeRestoreTranslateMode.
     */
    suspend fun hasCachedChapterTranslation(chapterId: String, targetLanguage: String, sourceLanguage: String): Boolean {
        val suffix = "::" + sourceLanguage + "::" + targetLanguage + "::v" + PIPELINE_VERSION
        return dao.countForChapterLanguage(chapterId, suffix) > 0
    }

    private fun cacheId(
        chapterId: String,
        pageIndex: Int,
        targetLanguage: String,
        sourceLanguage: String,
        includeSfx: Boolean = false,
    ) = pageCacheKey(chapterId, pageIndex, targetLanguage, sourceLanguage, includeSfx)

    companion object {
        /**
         * Verze překladového pipeline (OCR klasifikace + prompt), zahrnutá do klíče cache.
         * Bez ní zůstávaly po aktualizaci appky viset staré, rozbité výsledky - uživatel
         * nainstaloval opravu, ale pořád viděl přesně tu chybu, co byla opravená, protože se
         * stránka vzala z cache a znovu se nezpracovala (viz uživatelská zpětná vazba
         * "nic si neopravil"). Zvyš tohle číslo VŽDY, když se změní něco, co ovlivňuje
         * ULOŽENÁ data (klasifikace SFX/vodoznaku, prompt, struktura bloků) - ne když se
         * mění jen vykreslování (to se počítá při zobrazení a na cache nezávisí).
         *
         * v2 (2026-07-27): detekce vodoznaku scanlation skupiny + krátká slova už nejsou SFX.
         * v3 (2026-07-31): chybějící/prázdná odpověď modelu se ukládá jako isUntranslated
         *   místo tichého propadnutí originálu (viz [TranslationMerge]) - staré záznamy nesou
         *   isUntranslated=false u bublin, kde má nově být true, takže se musí přepočítat.
         * v4 (2026-07-31): dvě změny mění, co se z OCR/modelu doopravdy uloží -
         *   (1) hasWallBetween veden středem PŘEKRYVU, ne středy celých bloků (viz
         *   BubbleMerge.kt) - kaskádová/"dvouhrbá" bublina s vodorovně posunutým druhým
         *   řádkem se dřív omylem rozdělila na dvě bubliny a půlka textu zmizela (viz
         *   uživatelská zpětná vazba "GOOD HEAVENS," chybějící z "TO GET LOST..."); (2)
         *   ověření modelem echovaného "original" proti tomu, co bublina doopravdy
         *   obsahovala (viz [originalMatches]) - dřív appka slepě věřila poli "id" a
         *   posunuté číslování u velké dávky (víc stránek najednou) přeneslo překlad na
         *   jinou bublinu, než pro kterou byl určen. Staré cache záznamy mají obojí
         *   spočítané podle starší, chybové logiky, proto se musí přepočítat.
         * v5 (2026-07-31): další dvě změny mění, co se z OCR doopravdy uloží -
         *   (1) hasWallBetween teď vyžaduje VĚTŠINU vzorků na úsečce, ne jediný, aby
         *   prohlásil "zeď" (viz BubbleMerge.kt) - tenký/diagonální vodoznak nastříknutý
         *   přes bublinu (např. "VORTEXSCANS.COM" ležící mezi dvěma půlkami repliky)
         *   protínal přímou úsečku jen v 1 z 5 bodů, což dřív stačilo na rozdělení jedné
         *   bubliny na dvě a půlka textu zmizela z překladu; (2) BubbleClassifier.classifyPage
         *   navíc detekuje rozházený/dlaždicovaný vodoznak NAPŘÍČ CELOU stránkou (víc
         *   samostatných OCR bloků se stejným, různě zkomoleným jménem skenlační skupiny),
         *   ne jen jeden blok samotný - staré záznamy mají obojí spočítané podle starší
         *   logiky, proto se musí přepočítat.
         * v6 (2026-08-01): dvě změny mění, co se z OCR doopravdy uloží -
         *   (1) zdrojový jazyk "Auto" konečně vybírá rozpoznávač podle toho, co na stránce
         *   opravdu je (viz [resolveAutoLanguage]) - dřív pro něj nebyla větev a spadl na
         *   LATINKOVÝ model, takže japonská/korejská/čínská stránka vrátila nesmysl nebo nic
         *   a bubliny se navíc seřadily zleva doprava; (2) shlukování dlaždicovaného vodoznaku
         *   už nebere souvislý úsek jako důkaz (viz [looksLikeGarbledRepeat]) - tři repliky,
         *   kde každá jen prodlužuje předchozí ("HELP" / "HELP ME" / "HELP ME NOW"), se dřív
         *   označily za vodoznak a vůbec se nepřeložily. Staré záznamy mají obojí spočítané
         *   podle starší logiky, proto se musí přepočítat.
         * v7 (2026-08-01): prompt nově dostává informaci o tom, které bubliny tvoří JEDNU
         *   větu rozdělenou do dvou (viz [detectContinuations] a sekce "VĚTY PŘES VÍC BUBLIN"
         *   v [GeminiUltraPrompt]). Dřív model viděl jen plochý seznam textů a kaskádovou
         *   repliku překládal po kouscích - každou půlku bez druhé, takže z první vypadl úvod
         *   nebo se druhá přeložila jako samostatná věta. Změna ovlivňuje ULOŽENÝ překlad,
         *   proto se staré záznamy musí přepočítat.
         * v8 (2026-08-01): obrys bubliny se ořezává, aby nesahal přes text bubliny sousední
         *   (viz [clampShapeToOwnLobe]). Kaskádová replika bývá nakreslená jako dvě
         *   PŘEKRÝVAJÍCÍ SE bublinky tvořící jednu spojitou bílou plochu; flood-fill se přes
         *   ten pas přelil do druhého laloku a výplň spodní bubliny pak přemalovala text té
         *   horní - včetně textu, který se vůbec nepřeložil, takže z něj nezbylo nic. Obrys se
         *   ukládá do bloku, proto se staré záznamy musí přepočítat.
         * v9 (2026-08-01): ořez z v8 se u kaskádové bubliny vůbec nespustil. Rozhodoval se podle
         *   toho, jestli se OCR boxy vodorovně překrývají aspoň ze čtvrtiny - jenže laloky
         *   kaskádové bubliny jsou ZÁMĚRNĚ posunuté do stran (horní vpravo, spodní vlevo), právě
         *   to jim dává ten schodovitý tvar, takže se boxy překrývají sotva. Změřeno na zařízení:
         *   oba bloky dostaly totožný tvar celého balónu (0.102..0.637), přesně jako bez opravy.
         *   Nově rozhoduje, jestli tvar POKRÝVÁ cizí text (viz [clampShapeToOwnLobe]); po opravě
         *   tytéž bloky dostaly 0.102..0.311 a 0.335..0.637. Obrys se ukládá, proto přepočet.
         * v10 (2026-08-01): [detectContinuations] u kaskádové bubliny nikdy nesepnulo. Vyžadovalo
         *   vodorovný překryv aspoň 0,35 užší bubliny, jenže laloky jsou posunuté do stran -
         *   změřeno na nahlášené stránce: 0,178. Model se tedy nedozvěděl, že obě půlky tvoří
         *   JEDNU větu, a přeložil je odděleně. Práh je nově 0,15. Ovlivňuje prompt, tedy
         *   ULOŽENÝ překlad, proto se staré záznamy musí přepočítat.
         * v11 (2026-08-02): útržek věty se nikdy nepřeložil. Dvě nezávislé příčiny, obě mění
         *   uložený výsledek: (1) [BubbleClassifier] označil "...SAY," za zvukový efekt, takže
         *   se blok vůbec neposlal na překlad - "core" se ořezávalo jen o !?. a mezeru, čárka
         *   mezi ně nepatřila, a tím se rozbila jediná pojistka pravidla o krátkém ALL CAPS
         *   textu (porovnávalo se "WAIT," místo "WAIT", takže propadla i slova, která seznam
         *   VÝSLOVNĚ chrání); nově se ořezává veškerá okrajová interpunkce a text pokračující
         *   ve větě (čárka na konci, výpustka na začátku) není zvuk. (2) Prompt v sekci CHYBY
         *   uváděl "útržek" jako důvod pro [GeminiUltraPrompt.UNTRANSLATED_MARKER], což si
         *   protiřečilo se sekcí o větách přes víc bublin - marker je nově jen pro NEČITELNÝ
         *   text. Staré záznamy mají obojí spočítané podle starší logiky, proto přepočet.
         * v12 (2026-08-02): obrys se odmítne, když je nesmyslně velký proti textu uvnitř (viz
         *   [BubbleShapeDetector] MAX_SHAPE_TO_TEXT_AREA_RATIO). Plošný limit byl vztažený ke celé
         *   stránce, což je u vysokých stránek obrovská rezerva - flood-fill, který unikl z bubliny
         *   do tmavé kresby, se do ní pohodlně vešel a výplň pak přemalovala půl panelu. Změřeno na
         *   zařízení na nahlášené stránce: skutečné bubliny 2,6x až 17,4x plochy svého OCR boxu,
         *   vodoznak na tmavém pruhu 54x až 216x. Obrys se ukládá do bloku, proto přepočet.
         * v13 (2026-08-02): tri opravy kvality prekladu naraz, vsechny meni ULOZENY vysledek.
         *   (1) Slova, ktera lettering deli pomlckou na konci radku, se pred odeslanim spoji.
         *   Bublina "EVERY-" / "ONE DON'T SCATTER..." dorazila k modelu jako rozsypany zacatek
         *   vety a v prekladu z ni vypadl zapor - vysla veta, ktera si odporuje sama v sobe
         *   ("rozptylte se, zustavejte spolu"). Viz [joinHyphenatedLineBreaks].
         *   (2) Do glosare uz nejde ulozit cokoliv. Do ted se zapsalo vse, co model vratil,
         *   a glosar je v promptu zavazny, takze jeden nesmysl si model vnucoval i ve vsech
         *   dalsich kapitolach - odtud nahlaseny nesmysl "ZAVRI PANU" misto "drz hubu",
         *   pricemz slovo "mouth" zadny druhy vyznam nema. Viz [isPlausibleGlossaryTerm].
         *   (3) Prompt ma nove pet pravidel uplne nahore (zapor se nesmi ztratit, veta si nesmi
         *   odporovat) a zaverecnou kontrolu pred sestavenim JSON; glosar uz neni nadrazeny
         *   smyslu vety.
         * v14 (2026-08-02): typ dila se modelu posila rozepsany do pravidel, ne jen jako nalepka
         *   v zavorce (viz [GeminiUltraPrompt.mediumRules]). Ze samotneho "(manhwa)" si model
         *   musel domyslet, co z toho plyne - a u manhwy si typicky domyslel japonska
         *   honorifika, prestoze "hyung" a "senpai" nejsou zamenitelne a jmena se prepisuji
         *   jinak. Meni to prompt, tedy i ulozeny preklad.
         *   Ve stejne verzi: k davce se pribaluje ocasek uz prelozenych replik (viz
         *   [GeminiUltraPrompt.recentContextLines]). Uvnitr davky mel model kontext vzdycky,
         *   na jeji hranici ale zacinal s cistym stolem - uprostred rozhovoru se pak mohlo
         *   prehodit tykani/vykani nebo osloveni postavy.
         * v15 (2026-08-02): svisle sazena japonstina se slucuje vlastnim pravidlem. ML Kit vraci
         *   cely SLOUPEC jako jeden "radek" a stare pravidlo porovnavalo mezeru mezi sloupci
         *   s VYSKOU sloupce - 1,8x vyska sloupce je pres pul stranky, takze se slily i bubliny
         *   350 px od sebe. Namereno sondou na zarizeni: cela stranka se slila do JEDNOHO bloku
         *   s promichanym textem. Meni to vysledek OCR, tedy i ulozene bloky.
         * v16 (2026-08-03): tri opravy z nahlasene stranky Vagabonda, vsechny meni ulozena data.
         *   (1) Zrusene pravidlo "kratky text velkymi pismeny bez mezer = zvuk" (viz
         *   [BubbleClassifier]) - v komiksu je verzalkami VSECHNO, takze nerozlisovalo nic a
         *   polykalo bezne repliky ("I", "TOO...", "TAKEZO."). Meni to, ktere bloky jsou SFX,
         *   tedy i ktere se vubec prelozi.
         *   (2) Rozdelovnik od modelu se overuje i na to, KAM padne, ne jen jestli po jeho
         *   odstraneni sedi text (viz [isValidSyllableBreaks]) - odtud "POSLEDN" + osamocene
         *   "I" na dalsim radku. Meni to ulozeny displayText.
         *   (3) Zalozni cesta (Groq/OpenRouter) dostava kontext dila a ocasek predchozich
         *   replik, ktere do teto chvile mela jen cesta pres Gemini - bez nich prekladala
         *   izolovane vety naslepo ("JUST LEAVE ME HERE." -> "ZUSTANTE ME TADY").
         *   (4) Jednolitost pozadi uz neurcuje NEJVETSI odchylka vzorku (viz
         *   [isBackgroundUniform]). Prstenec se vzorkuje par pixelu od OCR boxu a ten obcas
         *   kraj pismene orizne, takze jediny vzorek spadly na tah pisma prehodil i ciste
         *   bilou bublinu na "pestra kresba" - a ta pak dostala zaplatu misto plne vyplne.
         *   Zaplata z principu nedocisti vsechno, odtud zbytky originalu pod prekladem.
         *   Zmereno sondou na zarizeni: "SURVIVOR..." uprostred bile bubliny vychazelo
         *   bgUniform=false. Meni to ulozeny priznak bgUniform, tedy i vzhled bubliny.
         *
         *   Body (1)-(4) sly ven najednou ve v1.0.6.
         * v17 (2026-08-03): bod (4) z v16 se VRACI zpet - percentil byl chyba a v1.0.6 ji
         *   vydal. Vodovkova bitevni scena z Vagabonda je barevne docela jednotna: vetsina
         *   prstence padne do tolerance a mimo ni je jen MENSINA vzorku (kmen stromu, tmavy
         *   teren pod popiskem). S percentilem tedy prosla jako "jednolite pozadi", dostala
         *   plnou vypln a pres kresbu se rozlila placka - nahlaseno okamzite, popisek "BITVA U
         *   SEKIGAHARY" a panely "DUP"/"TROMP". Rozhoduje zase NEJVETSI odchylka; proc to
         *   nejde zachranit jinou mezi, je zapsane u [isBackgroundUniform]. Vraci se tim i
         *   znamy ustupek: v bubline muze pod prekladem zustat drobny zbytek originalu.
         *   Priznak bgUniform je ULOZENY, takze bez zvednuti verze by placky na uz prelozenych
         *   strankach zustaly viset.
         * v18 (2026-09-07): japonsky OCR model vymenen za `ogkalu/manga-ocr-mobile` (viz
         *   [MangaOcrPipeline], assets/models/NOTICE.md) - stary `kha-white/manga-ocr-base`
         *   export bez KV-cache posilal na kazdem kroku dekodovani CELOU dosavadni sekvenci
         *   znovu do dekoderu, novy model dekoduje s KV-cache pres dva samostatne ONNX grafy
         *   (decoder_init + decoder_step). K tomu dva nove filtry na rozpoznany text:
         *   [MangaOcrGarbageFilter] (opakujici se vzor = zdegenerovany vystup na
         *   prazdnem/sumovem vyrezu) a prumerna pravdepodobnost vybranych tokenu pod prahem -
         *   obojí zahodi vysledek (vrati `null`) a spadne na ML Kit fallback misto ulozeni
         *   nesmyslu. Meni to rozpoznany text pro japonstinu, tedy i ulozeny preklad.
         * v19 (2026-09-07): automaticka kontrola kvality prekladu + retry (viz
         *   [TranslationMerge]). [likelyDroppedSentence] a nova [isRepetitionLoop] uz jen
         *   nelogujou, ale pridavaji bublinu do stejneho retry-setu jako chybejici odpoved
         *   (viz [retryIndicesWithQualityChecks], nahrazuje puvodni primy vyvolani
         *   `missingTranslationIndices` v translateWithGemini). K tomu nova kontrola CELE
         *   davky [isWrongTargetLanguage] (ML Kit LanguageIdentification) - kdyz model
         *   odpovi ve spatnem jazyce, cela davka se zkusi JESTE JEDNOU (max jednou). Stejna
         *   kontrola se pouziva i v translateNovelChapter uvnitr existujiciho 4-providerova
         *   fallbacku (groq->openrouter->mistral) - spatny jazyk teď posune na
         *   dalsiho providera stejne jako driv jen strukturalni selhani (spatny pocet
         *   odstavcu). Meni to, jaky preklad se ulozi do cache - drivejsi nedoptany/zacykleny/
         *   spatnojazycny vysledek se muze nahradit lepsim.
         * v20 (2026-09-07): glosarove pojmy s [com.haise.jiyu.data.db.entity.GlossaryEntity.protectExact]
         *   se pred odeslanim k prekladu nahradi neprazdnym tokenem a po odpovedi vrati presne
         *   zpatky (viz [GlossaryPlaceholders]) - na rozdil od bezne promptove injekce (glosar
         *   jako "doporuceni") je token garance na urovni retezce, model ho nema jak prelozit/
         *   ohnout jinak. Opt-in (vychozi false) - ceske skolonovani obcas potrebuje pojem
         *   ohnout podle padu, coz by zmrazeny token znemoznil. Meni to preklad bublin
         *   obsahujicich chraneny pojem, tedy i ulozeny vysledek.
         * v21 (2026-09-07): extremne vysoke stranky (dlouhy webtoon/manhwa pruh, pomer stran
         *   >= 3.5) se pred detekci bublin ([BubbleBoxDetector]) rozrezou na prekryvajici se
         *   vodorovne dily (viz [detectWithTallImageSlicing]) - detektor vzdycky zmensuje vstup na
         *   ctverec 640x640, takze na extremne vysoke strance vysla bublina ve vstupu modelu
         *   jen jako par pixelu, pod rozlisenim, na kterem byl model trenovany. Zatim jen pro
         *   japonskou vetev (jediny existujici volajici [BubbleBoxDetector.detect]). Meni to,
         *   ktere bubliny se najdou na dlouhych strankach, tedy i ulozeny OCR text/preklad.
         * v22 (2026-09-07): YOLO detektor bublin ([BubbleBoxDetector], drive jen pro japonstinu)
         *   se ted pocita pro VSECHNY jazyky a pouziva jako DALSI veto proti spatnemu sloucenim
         *   radku v [mergeNearbyLines] - vedle [hasWallBetween] (vizualni "zed") ted i
         *   [linesInDifferentYoloBoxes] (dva radky padajici do DVOU RUZNYCH YOLO boxu se
         *   nikdy nesloucí, i kdyz by je geometrie/wall-check jinak povolily). Zadny novy
         *   model - recykluje se stejny detektor, ktery uz japonska vetev pouzivala. Gatovano
         *   stejnou [com.haise.jiyu.util.DeviceResourcePolicy.shouldAttemptOnDeviceModels]
         *   politikou jako manga-ocr. Meni to, jak se OCR radky sluci do bublin pro NE-japonske
         *   jazyky, tedy i ulozeny text/preklad.
         * v23 (2026-09-07): bublina pokracujici pres hranici dvou sousednich webtoon/manhwa
         *   "stranek" (ve skutecnosti jen rez jednoho dlouheho pruhu) uz se nepreklada jako
         *   dva nesouvisle useknute fragmenty - viz [CrossPageBubbleMerger]. Oba fragmenty
         *   dostanou pred prekladem STEJNY spojeny text (viz [findCrossPageMerges]/
         *   [applyCrossPageMerges]), takze model prelozi CELOU vetu s kontextem, ne pulku
         *   naslepo. Zatim jen preklad - kazda polovina se poti vykresli zvlast na svem
         *   puvodnim miste (viz komentar v souboru, proc). Jen contentType == "MANHWA". Meni
         *   to preklad bublin u hranice stranky v manhwe, tedy i ulozeny vysledek.
         * v24 (2026-09-07): nove pravidlo 6 v [GeminiUltraPrompt] ("SEST PRAVIDEL", drive
         *   "PET") - model si nesmi vymyslet pohlavi mluvciho, kdyz to anglicky originál
         *   nerika (ceske priceti minule/pridavna jmena rod vynucuji, anglictina ne) - u nove
         *   postavy se ma drzet rodu z predchozich replik, ne hadat podle jmena/stereotypu.
         *   Netyka se novel cesty (jeji prompt zije na serveru translate-proxy, mimo tenhle
         *   repozitar - viz plan, item 10). Meni to volbu rodu v prekladu, tedy i ulozeny text.
         * v25 (2026-09-13): tri nezavisle opravy stejny den - (1) [MangaOcrGarbageFilter] (drive
         *   jen manga-ocr) se ted pouziva i v [OcrEngine.recognizeLines] (ML Kit, VSECHNY
         *   jazyky) - male UI prvky (napr. teckovy ukazatel postupu) uz se neprectou jako
         *   "text" a nekolidujou s realnym prekladem. (2) [BubbleShapeDetector] ma novy
         *   [BubbleShapeDetector.MAX_JAGGED_SHAPE_TO_TEXT_AREA_RATIO] pro hranate/hvezdicovite
         *   ("shout") obrysy - drive je odmital stejny plochy strop jako hladke bubliny. (3)
         *   [CrossPageBubbleMerger] uz nepáruje jen 1:1 - pokracujici radek rozpadly na vic OCR
         *   radku na zacatku dalsi stranky se ted spoji vsechny (viz [shouldMerge] retezeni),
         *   drive osirely zbytek unikal bez kontextu. Meni to, ktery text se vubec ulozi jako
         *   blok, jaky tvar bublina dostane, a jak se spoji fragmenty pres hranici stranky -
         *   tedy i ulozeny vysledek u vsech tri.
         * v26: [BubbleClassifier.looksLikeWatermark] uz doménu nehledá ve zřetězeném textu
         *   (mezery odstraněné) - vznikala falešná doména z hranice vět ("THIS. I OWE" ->
         *   "THIS.IO" ≈ doména .io) a celá bublina se uložila jako SFX = nikdy přeložená.
         *   Taková cache by bez zvýšení verze chybný příznak nesla navždy.
         * v27: [cleanOcrLatinText] nově opravuje i OCR šum uvnitř verzálkových slov
         *   ("MAKE6"->"MAKES", "LIMlTS"->"LIMITS") - mění se `original` bloků i vstup
         *   pro překlad, takže stránky uložené se zkomoleným textem se mají překladit
         *   znovu.
         * v28: Vagabond audit balík - (1) [BubbleClassifier]: krátká slova se samohláskou
         *   nad kresbou už nejsou automaticky SFX (hranice snížená na <=4 písmena) - "THAT'S…",
         *   "SWORDS?", "LETHAL…" už nejsou tiché vynechání. (2) [BubbleMerge]: fragmenty ve
         *   stejném YOLO boxu se sloučí před překladem ("MATA-HACHI'S BEEN" + "PTÁM SE TĚ."
         *   už nejsou dvě půlky). (3) [cleanOcrLatinText]: slovníkový lint přes
         *   en_common_words.txt (unikátní edit-distance-1 oprava, "FOGET"->"FORGET").
         *   (4) [TranslatedBlock.isArtText]: "Vagakond"->"Vagabond" echo se nově ukládá jako
         *   art-text a render ho přeskočí - staré záznamy by obyčejný overlay přes logo
         *   kreslily dál. (5) WP6: nová prompt sekce "ČESKÁ MORFOLOGIE" (vokativ, genitivní
         *   slovosklad, Volume->Svazek, povinná diakritika i ve verzálkách, konzistence
         *   makronů), seed glosář [GeminiUltraPrompt.DEFAULT_CS_GLOSSARY] a výstupní lint
         *   [isSuspiciousCzechOutput] nad cs_common_words.txt - zkomoleniny ("ZATÍŽETE",
         *   "NEMYSL.") se označí untranslated a dostanou repair retry místo zobrazení.
         * v29: Vagabond QA audit druhého kola - sedm změn uložených/vykreslených dat:
         *   (1) [isDenseTextPage] - husté seznamové stránky (TOC/titulní list) se označí
         *   "dense_skip" a nepřekládají vůbec (čistý originál místo šedých patchů a
         *   gibberishe "ZacZachycéneí kapitolaí"). (2) [applyRenderSafetyGate] -
         *   leaked placeholdery ("__g8__", "⟦JIYU_PROTECT_0⟧", "[UNTRANSLATED]") a
         *   překlad-echo cizí bubliny se nikdy nevykreslí; ".." se normalizuje na "…".
         *   (3) Lint [isSuspiciousCzechOutput] je přísnější na krátkých blocích a dostává
         *   anglický slovník pro detekci EN úniku; výsledky repair retry v
         *   [fillUntranslatedBlocks] jím nově procházejí znovu (předtím se zkomolenina
         *   "HLUPAKI" tiše přijala). (4) [ChapterNameRegistry] - kanonické tvary jmen a
         *   konzistence frází v rámci kapitoly ("TSIJJIKAZE"->"TSUJIKAZE"; stejná věta =
         *   stejný překlad). (5) Self-review pass [applySelfReview] - model zkontroluje
         *   vlastní dvojice zdroj->překlad (OK/FIX/BAD) přes stávající free proxy.
         *   (6) [joinIntraLineHyphens] v [cleanOcrLatinText] - "VAL- LAGE"->"VILLAGE",
         *   "MUSH- ROOM"->"MUSHROOM". (7) Inverzní OCR pass v [OcrEngine.recognize] pro
         *   bílý text na tmavé kresbě. (8) [isArtTextEcho] nově kryje logo+přilepený
         *   pojem (cover "VAGAKOND...SVAZEK"). (9) [mergeUntranslatedSiblingBlocks]
         *   pohltí i drobné SFX fragmenty sousedící s přeloženou bublinou.
         *
         * v30: Záchrana useknutých odpovědí - [GeminiUltraPrompt.parseTruncatedResponse]
         *   parsuje kompletní bubliny z prefixu uříznutého JSONu místo zahození celé
         *   dávky (v auditu na zařízení takhle zůstalo ~40 % bublin anglicky, protože
         *   Gemini narazil na output limit a ocásek se ztratil). V [applyChapterConsistency]
         *   se navíc normalizují jména i v displayText nepřeložených bloků - "TAKEZO."
         *   bez makronu vedle "TAKEZŌ!!" vypadalo jako swap tvaru.
         * v31: SFX se už nikdy nesmí překládat - [BubbleClassifier.sfxWords] rozšířený o
         *   Vizbig/VIZ i běžné manga zvuky (TROMP, PLISH, SPLORSH, THOOSH, BRAAR, ...),
         *   které sedí V bílé bublině (bgUniform) a mají samohlásky, takže je žádné
         *   obsahové pravidlo nechytilo a šly na překlad (TROMP->"DUP", "(HLIF HLUF)"->
         *   "(Huf huf)" se dokonce vykreslilo přes originál). [isAllSfxTokens] místo
         *   opakování TÉHOŽ slova teď přijímá jakoukoli kombinaci zvukových tokenů s
         *   OCR tolerancí lev<=1 - "HLIF HLUF" už nejde na model, zůstává originál.
         * v32: Rozbitý český slovník lintu - `cs_common_words.txt` postrádal top
         *   frekventovaná slova ("ale", "tady", "aby", "věc", "tráva", "svazek",
         *   "dej", "zemřu"...), takže [isSuspiciousCzechOutput] flagoval prakticky
         *   každou správnou větu ("Nechte mě tady." - "tady" mimo slovník; "Ale ..." -
         *   "ale" navíc v EN slovníku jako homografum). Blok dostal isUntranslated,
         *   repair retry vyrobil další českou větu, kterou lint flagoval znovu, a
         *   čtenář viděl angličtinu přestože v cache seděl hotový překlad (~16 bublin
         *   na Vagabond ch.1). Nový slovník = top 50k tvarů OpenSubtitles 2018 místo
         *   poškozených 35k. Zároveň zrušeno pravidlo "1 podezřelé slovo flaguje
         *   <=5slovný blok" (zbylý false-positive zdroj po opravě slovníku - "ztrátové
         *   straně"); třtinový práh dokumentované zkomoleniny pokrývá dál.
         * v33: BubbleClassifier - hlavní cesta detectSfx dostala fuzzy shodu lev<=1
         *   proti sfxWords ("HUIF"~"HUF" předtím prošlo jako text -> "Huf" překryl
         *   lettering) a pravidlo "CJK interpunkce uvnitř latinky = OCR šum"
         *   ("LIR..、R" -> model halucinoval "Ugh… uh." přes kresbu). Fuzzy shoda
         *   běží jen s EN slovníkem - skutečné slovo lev<=1 od zvuku ("SHOOT"~"SHOOM",
         *   "MISS"~"HISS") je replika, ne zkomolenina. slovník CS lintu rozšířen z
         *   50k na 250k frekvenčních tvarů - "poseté"/"mrtvolami" (ř. 50k+/117k) už
         *   neflagují hotový překlad. isSfx se ukládá do cache, proto invalidace.
         * v34: Slovník CS lintu 50k->250k (v33 běžel ještě s 50k - "poseté"/"mrtvolami"
         *   flagovaly platný překlad "THIS AREA'S SPRAWLED WITH CORPSE") a sfxWords
         *   doplněné o pozorované OCR varianty ("HIJE"->"Hija" přes kresbu). Flagy
         *   isUntranslated/isSfx jsou v cache, proto další invalidace.
         * v35: Samostatné citoslovčité vokalizace ("OH…", "AH", "UH", "HA", "HAHA",
         *   "HUH?", "OW", "ER", "EH", "UM", "OWW", "HEH") přesunuté z chráněných
         *   replik do sfxWords - uživatel chce zvuky/vokalizace vždy v originále,
         *   překládat se mají jen věty. Osamocený blok "OH…" se překládal na "Ach…".
         *   Flag isSfx je v cache, proto další invalidace.
         * v36: Korejské transliterované zvuky do sfxWords (DUN/DDUN/DUDUN/DADUN,
         *   KUNG/KWANG/KWAANG, PUK/TAK/HWIK/SYUT apod.) - audit RWS ch.215:
         *   "DADUN" (더덩) se překládalo na "BUM". isSfx je v cache → invalidace.
         * v37: Webtoon řezy - bublina protnutá spodním okrajem stránky N a horním okrajem
         *   N+1 se OCR'd dvakrát a oba fragmenty se vykreslily (audit RWS ch.215:
         *   "LÍBÍ SE TI MANS, TY…?" jednou v bublině a podruhé přes kresbu; dvojitý
         *   "DOSTANOU MALINKATÉ…" přes přešití). dropSliceBoundaryDuplicates přežije
         *   větší fragment, menší zahodí / přepíše cache předchozí stránky. Uložený
         *   seznam bloků se mění → invalidace.
         * v38: Samotné smazání poraženého fragmentu odhalilo kopii originálního
         *   lettering pod overlay (řezové slicy se překrývají, textový region existuje
         *   na obou) - přešitá bublina četla 2 řádky EN nad českým překladem. Poražený
         *   fragment se teď NEmaže, jen se označí seamCover → render položí jen
         *   záplatu přes jeho box. Nové persistované pole → invalidace.
         * v39: Uvolněné párování fragmentů na řezu (seamTextMatch - jen
         *   písmena/číslice + prefixová shoda oříznutých útržků): přísná shoda přes
         *   normalizeOriginal propustila OCR varianty ("...?" vs "…?", oříznutý
         *   konec věty) → staré cache záznamy můžou obsahovat nededuplikované
         *   páry, které by se vykreslily dvakrát. A symetrický dedup i proti
         *   NÁSLEDUJÍCÍ stránce (skok doprostřed/čtení pozpátku).
         * v40: Poražený fragment navíc dostává prázdný displayText - pojistka,
         *   aby se překlad nemohl vykreslit ani cestou, co by seamCover gate
         *   minula (v39 cache drželo na seamCover blocích text ještě plný).
         * v41: Řezové fragmenty dostávají seamSpanLF/RF - sjednocený horizontální
         *   dosah dedup-páru + rezerva, aby krycí výplň pokryla celý přeříznutý
         *   řádek (kraje "HU…ON'T" vykukovaly za užším OCR boxem útržku).
         * v42: Seam dedup + provider/pipeline opravy (audit TR-1/2/3/7/8/13/14),
         *   všechno mění uložená data.
         *   (1) Dedup pásmo je sjednocené s merge pásmem (EDGE_TOUCH_FRACTION 5%,
         *   dřív dedup 3%) - fragment v zóně 3-5% dostal z mergeru identický
         *   mergedText, ale dedup ho přeskočil a překlad se vykreslil na švu
         *   dvakrát. (2) Další continuation fragment téže merge skupiny se pokryje
         *   i když jeho protějšek už prohrál souboj - dřív zůstal nepokrytý a stejný
         *   text se kreslil tolikrát, kolik měla věta řezových pokračování.
         *   (3) Shape migrace v getCachedPage ukládá RAW bloky - dřív se do cache
         *   vpálil i manuální edit a po jeho smazání se strojový překlad nevrátil.
         *   (4) Poziční provider cesty (Groq/OpenRouter/Mistral/BYOK/on-device)
         *   odmítají odpověď s jiným počtem položek, než se poslalo - vynechaná
         *   položka uprostřed jinak posunula každý další překlad na cizí bublinu.
         *   (5) SFX se už neposílají do Gemini promptu vůbec (dřív zabíraly id
         *   sloty a model je "překládal" nadarmo). (6) Práh retry-ability je
         *   sjednocený s repair cestou (>=2 písmena). (7) Fráze, jejíž první výskyt
         *   zůstal untranslated a pozdější se přeložil, se retroaktivně
         *   do-překládá z phrase cache.
         * v43: Glosářové placeholdery - restore už není přesný tvar "⟦JIYU_PROTECT_n⟧",
         *   ale toleruje varianty, do kterých model token přepíše ("__JIYU_PROTECT_0__",
         *   "[JIYU_PROTECT_0]", "jiyu_protect_0", holé jádro). Prompt přitom od v20
         *   dokumentoval zastarale právě tvar "__JIYU_PROTECT_0__", takže model
         *   poslané "⟦⟧" "opravoval" na podtržítka - restore je nenašel, syrový token
         *   protekl do render gate a celá bublina padla na isUntranslated, přestože
         *   překlad byl správný (změřeno na zařízení: "NA CO ČEKÁŠ,
         *   __JIYU_PROTECT_0__?!"). Prompt nově dokumentuje skutečný tvar ⟦⟧ a zakazuje
         *   přepisování. Cache drží chybné isUntranslated → invalidace.
         * v44: Audit Vagabond ch.6 - (1) mask-explosion pojistka v TextPatch
         *   (světlý rektágl za "KDO...?" na tmavé šrafě), (2) invertovaný OCR
         *   průchod jako fallback pro stránky/recovery cropy kde normal OCR nic
         *   nenašel (bílý lettering na tmavém art - str.19 ocr_no_text),
         *   (3) mergeArtCaptionBlocks - rozsekaný art caption se sloučí do jedné
         *   překladové věty (str.19 "FOR THE FIRST TIME IN MY LIFE..." napůl
         *   EN napůl CS), (4) slovníkový lint umí číslice->písmena jen přes
         *   přímý slovníkový hit ("SAYL3"), (5) TranslatedBlock.degraded flag -
         *   nové persistované pole. Všechno mění uložená data → invalidace.
         * v45: Řazení řádků uvnitř merge skupiny respektuje laloky (x-překryv
         *   shlukování, sloupce zprava doleva) - dvoj-oblačkové bubliny se dřív
         *   propletly podle Y ("MY RIGHT 300 EYE WAS... GRAND.") a překlad byl
         *   nesmysl. MergedText je vstup překladu uložený v cache → invalidace.
         * v46: mergeArtCaptionBlocks respektuje zed (hasWallBetween) - tři
         *   samostatné narační boxy ve vertikálním sloupci panelů (Chainsaw Man
         *   ch.1: "STILL, IS IT REALLY OKAY..." / "THING IS..." / "WON'T JUST
         *   LET YAKUZA...") se sloučily v jeden vysoký úzký pás 273x652 px,
         *   čeština se vysázela jako sloupec jednoslovných řádků. Černá
         *   panelová čára mezi boxy teď sloučení vetuje. Změna mergedText →
         *   invalidace.
         * v47: GoogleWebTranslateClient - keyless Google Translate web tier před
         *   ML Kit. Celá LLM proxy cesta byla mrtvá (Supabase projekt smazaný,
         *   NXDOMAIN) a všechny překlady padaly na on-device ML Kit, který
         *   kalkuje ("the other day"→"druhý den"), nechává slang nepřeložený
         *   ("grand") a propouští angličtinu. Versálkový vstup se normalizuje
         *   na lowercase (GT pak pozná slang: "grand"→"tisíc"). Nový provider
         *   mění výstupy → invalidace.
         * v48: mergeArtCaptionBlocks zostřen - mezera max 0.7 řádku (z 1.2) a veto
         *   při terminálním bang horního fragmentu. Roztroušené výkřiky mimo
         *   YOLO boxy (spiky bubliny detektor minul) sedí občas ve volném sloupci
         *   a slučovaly se do obřího bloku - překlad vycházel jako guláš napůl
         *   česky/napůl anglicky v jedné záplatě (Chainsaw Man ch.5 finale:
         *   "FUCKIN' RESOLUTION, MURDER THAT IMPURE YET GENUINE! DEVIL!").
         *   Změna mergedText → invalidace.
         * v49: normalizeMtInput pro GoogleWeb tier - protáhlá letteringová písmena
         *   ("PAAATHETIC"→"PATHETIC") a pomlčkové dělení slov se slovníkovým
         *   důkazem ("KID-NAPPED"→"KIDNAPPED"). GT na surovém letteringovém
         *   vstupu vracel buď verbatim passthrough (lint ho zabíjel → bublina
         *   zůstala anglická) nebo nesmysl ("kid-napped"→"podřimovaný").
         *   Změna překladových výstupů → invalidace.
         * v50: mergeNearbyLines - split proplatenych vyskovych clusteru. Roztrousena
         *   drama sazba (maly caption + velky vykrk) se tranzitivne slucovala do jednoho
         *   bloku a radky se v Y prolinaly - preklad vychazel jako nemozny gulas napul
         *   cesky/napul anglicky. Stat-box a zduraznene prvni slovo vety zustavaji
         *   jednim blokem (velky cluster jednoradkovy / blocky Y rozlozeni).
         *   Zmena mergedText → invalidace.
         * v51: novely - GoogleWeb fallback za mrtvou LLM chain (groq/openrouter/mistral
         *   jedou pres odstavenou supabase proxy → novely se neprekladaly vubec a
         *   zobrazoval se anglicky original) + GT kod pro Chinese (Traditional), ktery
         *   v toGoogleCode chybel → pro zh-TW se cely GT tier preskakoval.
         *   Zmena prekladovych vystupu → invalidace.
         * v52: verbatim-echo detekce v GT/ML Kit tieru - kratke CJK fragmenty ("哇",
         *   "好厉害") GT obcas vrati echem a bez detekce se original zbytecne inpaintnul
         *   a prepsal stejnym textem spatnym fontem. Echo = untranslated → repair cesta.
         *   Zmena prekladovych vystupu → invalidace.
         * v53: (a) isOversizedTextDump - obri slouceniny drobneho textu (credits/letters
         *   stranky comicsu, evidence Invincible #144: 13-54 radku pres 9-36 % stranky)
         *   se neprekladaji ani nemaskuji - zustavaji v originale misto gulase a destruktivni
         *   masky. (b) digit-fix v normalizeMtInput - comics lettering cte O jako 0
         *   ("D0"/"G0"/"B0T" jsou pro GT neprelozitelne). Zmena vystupu → invalidace.
         * v54: isOversizedTextDump zapojen i do DAVKOVE cesty kapitoly - v53 ho mela jen
         *   interaktivni translatePage, takze comics credits stranky se prelozily do gulase
         *   i po oprave (overeno na zarizeni: Invincible #144 credits stale znicena).
         * v55: latinkovy scope bgUniform SFX pravidla v BubbleClassifier - bez nej podminka
         *   "zadna latinska samohlaska" platila pro kazdy ciste CJK text a pravidlo spolklo
         *   veskere kratke CJK repliky (<=6 znaku = pro CJK cela veta) nad kresbou. Audit
         *   manhuy: '这是哪儿'/'最后力战而亡'/'好厉害' se jako SFX nikdy neprelozily.
         *   Zmena klasifikace → invalidace (SFX se cachuje v blocich).
         * v56: auto-detekce CZK rozpoznavace - kana-ratio brana pro japanstinu (0.15,
         *   mereno na realnych strankach: halucinace 0.6-6% vs realna japanstina 20%+),
         *   brana se hodnoti na celostrankovem souctu (ne per-blok), poradi Chinese
         *   pred Korean, cinsko-korejsky par se vzdy dohodnoti bez early-breaku
         *   (korejsky model halucinuje 25 hangul na cinske strance, cinsky zase cte
         *   hangul jako han - early-break by ukradl vyhru halucinaci). Mereno
         *   CjkRecognizerProbeTest na Twmanga yaoshenji: driv se cinska manhua
         *   rozpoznala jako japanstina/korejstina a OCR bylo neprelozitelne rusivo
         *   ('F대호표E물교곱거'). Zmena OCR vystupu → invalidace.
         * v57: (a) rohovy mikrotext (h<1% stranky u okraje, watermark typu 'Image'/
         *   'wkjbound cam') klasifikovan jako sum misto dialogu; (b) strip okrajovych
         *   pipe artefaktu z MT vstupu - OCR cte tenky tah obrysu bubliny jako '|'
         *   slepeny s textem ('|烈焰妖狐' -> '|FLAMMENDAMONENFUCHS' v prekladu).
         *   Zmena vystupu → invalidace.
         * v58: normalizeMtInput zapojena i do ML Kit tieru (translateOnDevice) -
         *   v57 stripovala pipy jen pro GoogleWeb, takze zarizeni na ML Kit fallbacku
         *   (offline / GT throttling) porad prekladalo s okrajovou pipe z OCR.
         *   Echo porovnani jede proti normalizovanemu vstupu v obou tierech.
         *   Zmena vystupu → invalidace.
         * v59: strip zpetnych lomitek z MT vstupu v han kontextu - OCR cte tahy kresby
         *   jako '\\' uvnitr CJK textu ('到了过去 \\!不是梦') a GT je kopiruje do prekladu
         *   ('ZURUCKGEKEHRT \\! ES IST'). Latinka zustava netknuta (systemove cesty).
         *   Zmena vystupu → invalidace.
         * v60: (a) texture_field prah 60→92 - husta CJK sazba legitimne syti 54-85%
         *   boxu (mereni na produkci: caption stripy i bile bubliny zmizely z OCR bez
         *   prekladu, rescue zachranoval jen co melo YOLO), zatimco saturujici textura
         *   (crosshatch/rastr) jde na 95-100% jedinou komponentou; (b) leading slash
         *   strip v han kontextu (OCR levi obrys bubliny jako '/' na zacatku radku).
         *   Zmena detekce → invalidace.
         * v61: uniformity-gate rollbacku masky - na prokazatelne uniformnim podkladu
         *   se komponentni filtr (minArea/thin-long) preskakuje, protoze tam textura
         *   z principu neni; bez nej zahodil disjunktni tenke tahy huste CJK sazby
         *   a poskozena maska se zapekakovala v konzervativni vetvi rollbacku
         *   (pokryti inkoustu maskou 74%→99%). Zmena masky → invalidace.
         * v62: vision OCR eskalační post-pass - bloky s malými CJK glyfy (<19px,
         *   měřená halucinační zóna ML Kit) a zkomolenou drama sazbou se přečtou
         *   znovu free vision chainou (OVH Qwen2.5-VL-72B → proxy gemini/groq/
         *   openrouter) a jejich text se nahradí. Změna OCR vstupu → invalidace.
         * v63: RapidOCR PP-OCRv6 rec-only rescue před merge chainou - horizontální
         *   CJK řádky pod 24px (jen Chinese cesty, unified slovník nemá hangul)
         *   se přečtou on-device druhým názorem. Měřeno: 15px JPEG q75 čte 23/23
         *   přesně, kde ML Kit halucinuje. Opravený text proteče merge/validací
         *   a vision eskalace se pro něj už neaktivuje (úspora kvót). Model 21MB
         *   se stahuje on-demand při překladu z čínštiny/Auto. Změna OCR vstupu
         *   → invalidace.
         * v64: sfx misklasifikace dlouhého CJK obsahu opravena dvojvrstvě - (a) pravidlo
         *   "CJK interpunkce uvnitř latinského bloku" vyžaduje DOMINANCI latinky: dřív
         *   stačil jediný latin znak z OCR šumu ("F" místo 几) a celá čínská věta s
         *   legitimní interpunkcí se označila za šum; (b) strukturální brána - nic s
         *   25+ písmeny nikdy není zvukový efekt. Audit yaoshenji ch.2 str.5: 7řádková
         *   expozice příběhu (120 znaků) byla SFX a nikdy se nepřeložila, zatímco
         *   strukturálně identické narration bloky bez latin znaků prošly.
         *   Změna klasifikace → invalidace (SFX se cachuje v blocích).
         * v65: cross-page detekce rohových watermarků zdrojového webu - watermark typu
         *   最新免费漫画/www.baozimh.com je vypálený do rohu každé stránky a OCR ho čte
         *   pokaždé jinak zkomolený (長画台/|浸画/漫画), takže ho nechytila ani
         *   single-block heuristika (velké glyfy, doména přežije jen občas) ani
         *   dlaždicová detekce (jeden výskyt za stránku). Audit yaoshenji ch.2: str.4
         *   se přeložil jako "DLOUHÝ KRESLÍCÍ STŮL" a vysázel na stránku, str.10 jako
         *   "KOMIKSY". Nový pass [detectCrossPageCornerWatermarks] shlukuje výskyty
         *   přilepené na okraj v dolním pásmu bez obrysu podle textové podobnosti
         *   napříč stránkami (3+) a označí je jako DECORATIVE_NOISE - nepatchují se,
         *   nechávají prosvítat jako dosud. Změna klasifikace → invalidace.
         * v66: český lint - únik pro transliterovaná vlastní jména z CJK originálů.
         *   Jmenový escape edit-distance ≤2 je pro CJK strukturálně mrtvý (zdrojové
         *   tokeny jsou CJK znaky, transliterace se jim nikdy nepřiblíží), takže lint
         *   zabíjel korektní překlady bublin s výčtem vlastních jmen - audit yaoshenji
         *   ch.2 str.9: "Jaké hory Tianze, sněhové pole Tianbei?" skončilo untranslated
         *   (tianze+tianbei = 2/6 = přesně třtinový práh). Nový únik: u CJK originálu
         *   se title-case token (první velké, zbytek malé) neflaguje - čeština vlastní
         *   jména ortograficky pozná. All-caps zkomoleniny (ZATÍŽETE) ani lowercase
         *   únikem neprochází, anglická slova chytá EN filtr před ním.
         *   Změna překladových výstupů → invalidace.
         * v67: RapidOCR rescue gate - odstranění kruhové závislosti na rozbitém výstupu.
         *   Audit yaoshenji ch.2 str.7: ML Kit bublinu 杜泽…… přečetl jako "(t." a gate
         *   na cjkRatio VÝSTUPU znamenal, že rescue nikdy nezkusil (čím hůř ML Kit selhal,
         *   tím méně pravděpodobné rescue). Nově se rescuují i interpunkčně-halucinované
         *   výstupy (letter-density diskriminace - slovní latin zůstává bez rescue) a práh
         *   výšky řádku je 27px (dřív 24 - produkční řádek 24,9px unikal). OCR výstup se
         *   peče do cachovaných bloků → invalidace.
         * v68: OCR scope pro bílý/stylizovaný text na art pozadí (F3, audit yaoshenji
         *   ch.2: str.2/3/7 halucinované překlady z OCR šumu - "ZAÚTOČÍ NA MĚSTO
         *   GUANGDAN"). Kalibrace "20px+ glyfy ML Kit čte bezchybně" platila jen pro
         *   uniformní bubliny; white-on-dark panely halucinují i při 35-50px.
         *   (1) invertovaný průchod a crop-inverze v recovery teď nesou provenance
         *   příznak [RawTextBlock.fromInvertedPass] propagovaný přes merge chainu.
         *   (2) dedup inverze: degenerované normální čtení (`(t.`) už čistého
         *   invertovaného kandidáta nepotlačí. (3) rescue cropuje inverted řádky
         *   v opravené polaritě (PP-OCR je trénovaný na dark-on-light) a cap výšky
         *   řádku je uniformity-aware: 27px uniformní / 60px nonuniform+inverted.
         *   (4) vision eskalace nově triggeruje pro inverted-provenance CJK bloky
         *   do 55px glyph pitch a pro kanu v nejaponském textu (přímý důkaz
         *   halucinace - produkce "赋凭借一己之カ成"). OCR výstupy se mění → invalidace.
         * v69: glosářová placeholder substituce v MT lanes (Google Web + ML Kit) -
         *   case-sensitive shoda nikdy nevstřelila pro all-caps lettering ("POCHITA"
         *   vs uložené "Pochita"), takže GT/ML Kit pojmy překládaly jako běžná slova
         *   - produkční POPOCHITA/BOCHITĚ/DEDENJI, TRAUMEREI→"traumatizující",
         *   LIGHT BEARER→"lehký bobr" (validace v68, U1). LLM lane měla tentýž fix
         *   dřív, pro MT se neportnul. Substituce je nově case-insensitive a sdílená
         *   v [MtGlossaryPlaceholders]; restore je tolerantní na case/space mutace
         *   tokenu, které MT engine produkčně dělá. Změna překladových výstupů
         *   → invalidace.
         * v70: ochrana cenzurovaných tokenů v MT lanes - hvězdičkový token rozložil
         *   GT překlad celé věty (validace v68, manhwa str.16: "THAT SLIMY SON OF A
         *   B****" -> "TEN ŠTÍHLÝ SYN", zbytek věty zahozen). [CensorTokens] je
         *   extrahuje a slévá do glosářové mapy jako identity záznamy, takže projdou
         *   placeholder infrastrukturou bez vlastního restore kódu - věta přežije
         *   intaktní a hvězdičková forma se po překladu vrátí věrně (cenzura je
         *   tištěná v originále, appka ji zachovává). Změna překladových výstupů
         *   → invalidace.
         * v71: korekční slovník recurring typo-patternů [CzechTypoCorrections] -
         *   GT produkčně halucinuje stabilní nečeské tvary napříč stranami (validace
         *   v68: DŘÍŽET/DŘÍŘEN místo DRŽET str.50/55-56, LOWEC/LOWCŮ místo LOVEC
         *   str.26-27). Slovníkový lint je proti nim slepý - v běžné větě se zkomolenina
         *   zředí mezi správnými slovy pod třtinový práh a překlad projde. Korekce je
         *   bezpečná bez kontextu: mění se jen tvar, který není platné české slovo.
         *   Aplikuje se před lintem (jinak krátké věty zbytečně pálí repair kvótu na
         *   reprodukci téže deterministické halucinace) i na retry výstupy. Změna
         *   překladových výstupů → invalidace.
         * v72: restaurace celovětní ztráty diakritiky [CzechDiacriticsRestorer] -
         *   GT občas vrátí překlad systematicky bez české diakritiky (validace v68,
         *   comics str.46: „PRACE" za „PRÁCE", „ZAMESTNANCE" za „ZAMĚSTNANCE").
         *   Slovníkový lint je slepý, protože frekvenční slovník z OpenSubtitles
         *   obsahuje internetovou češtinu bez diakritiky - stripnuté tvary jsou v něm
         *   samy „platná slova". Gate (≥15 písmen, nulová diakritika, ≥2 unikátně
         *   restaurovatelné tokeny) + reverse index nad cs_core; ambiguální klíče
         *   (jeste/porad) se zásadně nerestauují - zůstane čitelný stripped tvar
         *   místo hádanky měnící význam. Změna překladových výstupů → invalidace.
         * v73: sanitace českého výstupu [CzechOutputSanitizer] - (a) strip CJK/kana/
         *   hangul rezidua v českém textu (validace v68, M7b: „TOTO JE SMLOUVA だは",
         *   „なハデしち JAKÝ ÚHLEDNÝ…") - pro českého čtenáře je CJK glyf vždy chyba,
         *   obsah věty po stripu je lepší než nic; (b) kolaps adjacent exact repetencí
         *   MT degenerace („ZAMĚSTNANCE ZAMĚSTNANCE" C8, „vychutnával…vychutnával" N3) -
         *   jen tokeny ≥6 písmen a ngramy ≥2 slov, krátké interjekce („no no", „ha ha")
         *   zůstávají netknuté. Změna překladových výstupů → invalidace.
         * v74: front-matter skip comicsu [CreditsPageGuard] - (a) isCreditsLikePage:
         *   credits/copyright/bio stránky se poznávají klíčovými slovy skenovanými
         *   napříč VŠEMI bloky včetně sfx (hlavní kolofon už je preserved blob a jeho
         *   text je nejsilnější evidence - audit Chainsaw Man EN ch.1: fragmenty
         *   ratings boxu „RATE cOm"→„sazba com" a „rages 16 and up" protekly překladem
         *   do guláše); pravidla: 1+ colophon fráze, nebo shluk 2+ redakčních rolí,
         *   nebo role+imprint, nebo shluk 2+ publisher imprintů - validace napříč
         *   kapitolou: str.1 bio i str.2 copyright detekovány, nula false positive
         *   na 50+ story stránkách. (b) isDisplayLettering: obří titulkové logo
         *   (nlh ≥ 6 % stránky - „CHAINSAWMAN" 16 %, „HAINSAMMAN" 9,2 %) je per-block
         *   preserve - stylizované display písmo je pro OCR principiálně nečitelný
         *   šum a maska přes něj ničí art; story křiky max nlh 0,049 zůstávají
         *   překládány. Titulky bez klíčových slov (merged mixed-scale bloky) a
         *   contents stránky zůstávají zdokumentovaný residuál. Změna překladových
         *   výstupů → invalidace.
         * v75: digit-dominance exemption dlaždicové watermark detekce - validace v68
         *   (U3/C2, Chainsaw Man EN ch.1 str.5): stránka počítání dluhu nese několik
         *   částek s OCR záměnou 0->O („1,200,00o", „300,00O", „...38,040,000 YEN."),
         *   záměnná normalizace číslice→písmeno je zkolabovala do vzájemných
         *   podposloupností s dírami („EOOOOO" ⊂ „EBOAOOOOOYEN") a shluk 3+ se označil
         *   za dlaždicový vodoznak - číselné bubliny se nikdy nepřeložily. Dlaždicovaný
         *   vodoznak je vždy textový název/doména; číslicemi dominovaný opakovaný obsah
         *   jsou data (částky, míry). Reprodukce page-level celé produkční stránky
         *   v BubbleClassifierTest. Změna klasifikace → invalidace (SFX se cachuje).
         * v76: deterministická expanze CJK myriad numeriků v MT vstupu - validace v68
         *   (U3): „3804万円" GT zhalucinoval na nesouvisející „NAJETO 99.800 KM",
         *   „120万" vyšlo „11,2 MILIONU" (desetiná chyba o řád). digit+万/億/千/百 se
         *   přepíše na arabské číslo PŘED MT voláním (přepis téhož čísla, ne překlad);
         *   myriad řetězce se sčítají („3万5千"=35000), shorthand s holou koncovou
         *   číslicí („12万5") se záměrně neexpanduje. Změna překladových výstupů +
         *   cache klíčuje originál (špatné myriad výstupy by jinak zůstaly cachované)
         *   → invalidace.
         * v77: CJK interjekce jako sfx (A1.8 režim „skip vše") - validace v68:
         *   哈哈 (reduplikace, chycená už dřív) zůstala čínsky, ale 哇 se přeložilo
         *   na „WOW" - nekonzistence. Nová větev isCjkInterjection v klasifikátoru
         *   chytá čisté vokalizace BEZ dialogové homonymie: smíchové glyfové sekvence
         *   (i neperiodické うふふ/あはは a dlouhé >6 znaků, kam repeat pravidlo
         *   nedosáhne), čínské křikové glyfy 哇啊呀呃唉哎哦噢 (1-3 znaky čisté) a
         *   uzavřený JP/KO lexikon křiků (あっ, うわっ, きゃっ, 앗, 헉). Obsahové
         *   repliky (うん/そうか/这是哪儿) chrání samotná konstrukce množin - žádná
         *   neobsahuje jejich glyfy. Známý pre-existující residuál: periodická
         *   reduplikace obsahových replik (ええ/だめだめ/好好好) chycená starším
         *   repeat pravidlem - A1.8 ho ani nezesiluje, ani neřeší. Změna klasifikace
         *   → invalidace (SFX flag se cachuje).
         * v78: restaurace diakritiky (v72) přepisovala platná slova bez diakritiky na jiná
         *   („je"→„jé", „moc"→„moč", „za"→„ža") - viz MIN_RANK_RATIO v CzechDiacriticsRestorer.
         *   Poškozený text je uložený v cache → invalidace.
         * v79: manga-ocr dostával pozici tokenu o jedna menší (viz [mangaOcrPositionId]) -
         *   každá japonská bublina měla zdvojený první znak a místy opakované úseky.
         *   Přečtený originál se peče do cachovaných bloků → invalidace.
         *   Zároveň japonský blok nese rámeček písma místo celé bubliny (viz
         *   [textBoxInsideBubble]) - z rámečku bubliny vycházela barva pozadí z okolní
         *   kresby a žádný obrys. Obojí se také cachuje.
         * v80: opravená OCR-time geometrie a pozadí bublin (vylité obrysy a YOLO masky se
         *   už necachují jako velké/borderless tvary, svislá CJK nativeLineHeightF je v
         *   jednotkách výšky stránky a directionální gradient mění bgUniform). Všechny tyto
         *   hodnoty jsou persistované v TranslatedBlock cache → invalidace.
         */
        internal const val PIPELINE_VERSION = 80

        /**
         * Záložní modely, na které proxy sama přepne při přetížení hlavního (viz
         * GROQ_FALLBACK_MODEL/GEMINI_FALLBACK_MODEL v supabase/functions/translate-proxy/index.ts)
         * a které hlásí v poli "model" odpovědi. Jejich výstup se ukáže i cachuje
         * (kvalitu už hlídá lint + self-review per blok; bez cache by se každé otevření
         * kapitoly překládalo znova a pálilo kvótu, která degradaci drží) - degradace
         * se zapíše do diagnostiky jako note="degraded". Kvalitnější překlad se dobere
         * při ručním "přeložit znovu" na stránce, nebo při dalším version bumpu.
         */
        internal val DEGRADED_MODELS = setOf("gemini-3.5-flash-lite", "qwen/qwen3.8-27b")

        /** Maximální počet znaků originálu na jedno API volání - drží výstup pod limitem max_tokens. */
        internal const val NOVEL_CHUNK_CHAR_LIMIT = 2500

        /**
         * Maximální součet délky bublinových textů (přes všechny stránky v jedné dávce)
         * pro [translateChapter]/[chunkPages] - nižší než [NOVEL_CHUNK_CHAR_LIMIT], protože
         * odpověď na jednu bublinu nese original+translated+syllable_breaks+notes (několik
         * násobků vstupní délky) plus JSON obálku, ne jen jeden přeložený odstavec.
         *
         * Zvednuto z 1200 (odhad: JSON obálka ~105 znaků/bublinu + cca 3x vstupní délka na
         * obsah bubliny dává při 1800 znacích originálu kolem 1700 tokenů výstupu - pořád
         * bezpečně pod nejnižším max_tokens stropem v proxy, 4096 u Groq/OpenRouter). Cíl:
         * míň API volání na stejný obsah kapitoly, tedy míň opakovaně placené ~3000tokenové
         * "daně" za systémový prompt (viz [GeminiUltraPrompt.buildSystemPrompt]) - ten se
         * posílá znovu při KAŽDÉM volání bez ohledu na velikost dávky, takže se draze
         * amortizuje jen tím, kolik bublin/stránek se do jedné dávky vejde. Pokud by odhad
         * byl moc optimistický a odpověď modelu se začala řezat, appka to odhalí přes
         * existující Crashlytics hlášení neparsovatelné odpovědi (viz
         * [GeminiTranslateClient.translateBubbles] `e.report(...)`), ne tichým selháním.
         */
        internal const val CHAPTER_CHUNK_CHAR_LIMIT = 1800

        /**
         * Horní strop POČTU bublin v jedné API dávce - doplňuje [CHAPTER_CHUNK_CHAR_LIMIT],
         * protože výstupní JSON obálka stojí ~60-130 tokenů na bublinu i u dvoupísmenného
         * textu. 28 × ~130 tokenů ≈ 3,6k výstupních tokenů - bezpečně pod nejnižším
         * max_tokens stropem (4096 u Groq/OpenRouter). Jedna hustá stránka limit překročit
         * může (stránka je atomická) - její přebytek doběhne salvage+repair cestou.
         */
        internal const val CHAPTER_CHUNK_BUBBLE_LIMIT = 28

        /**
         * Tvrdý strop na stažení bitmapy + OCR JEDNÉ stránky (viz [translateChapter],
         * [translatePage], [getCachedPage] migrace).
         *
         * Bez něj mohla jediná stránka s pomalou/mrtvou síťovou odpovědí viset neomezeně
         * dlouho: OkHttp klient má 30s connect + 30s read timeout a RetryInterceptor to
         * opakuje 3x (viz AppModule), takže jeden nešťastný obrázek dokázal zablokovat
         * celý požadavek až 180 sekund - a [translateChapter] hlásí postup (onPageReady)
         * teprve AŽ PO dokončení OCR úplně všech stránek dávky, takže ta jedna zaseklá
         * stránka zamrazila ukazatel na 0/N pro CELOU kapitolu, i kdyby zbytek dávno
         * doběhl (viz uživatelská zpětná vazba "3 minuty prekladam a porad 0/11" -
         * 3 minuty odpovídají přesně tomu nejhoršímu případu 30s×2×3).
         *
         * 40 sekund je dost pro pomalou mobilní síť, ale citelně pod oněmi 180s - stránka,
         * která tenhle strop nestihne, se prostě přeskočí jako bez textu místo toho, aby
         * appka vypadala zaseklá donekonečna.
         */
        private const val PAGE_OCR_TIMEOUT_MILLIS = 40_000L

        /**
         * Strop per-chapter/per-page singleton map (untransRetriedPages,
         * chapterTranslationMutexes) - viz komentar u untransRetriedAdd (audit #33).
         */
        private const val MAX_SINGLETON_CACHE_ENTRIES = 1024

        /**
         * Watchdog strop na ŽÁDNÝ pokrok v OCR frontě (audit OCR-7 - nahradil
         * původní 90s strop na čekání o permit). Zaseklý nativní recognizer
         * (ML Kit Task se zrušit nedá) by bez něj držel workera navěky a kapitola
         * by visela donekonečna. 3× stránkový timeout: mezera mezi dokončeními
         * stránek ve zdravé frontě nepřesáhne ~[PAGE_OCR_TIMEOUT_MILLIS], takže
         * dvojnásobná rezerva pozná zaseklost do ~2 minut bez falešných poplachů.
         */
        private const val OCR_STALL_TIMEOUT_MS = PAGE_OCR_TIMEOUT_MILLIS * 3

        /**
         * OCR výsledky, které znamenají SELHÁNÍ stránky (bitmapa se nepodařila, engine
         * spadl, watchdog abort) - ne legitimní "stránka nemá překladatelný text".
         * Takové stránky hlásí [translateChapter] přes onPageFailed, aby čtenář
         * poznal opakovatelnou chybu od prázdné/SFX stránky. "no_text"/"ok"/"partial"
         * sem NEpatří - OCR doběhl, jen nebylo co překládat.
         */
        private val OCR_FAILURE_OUTCOMES = setOf(
            "bitmap_failed", "bitmap_error", "engine_error", "oom", "timeout", "stall",
        )

        /**
         * Kolikrát nejvíc se za JEDNU kapitolu smí zkusit vision OCR eskalaci/fallback
         * (viz [visionOcrFallbackFor]). Od přepnutí na free chainu už nejde o placené
         * volání, takže rozpočet kryje i hustě typesetou manhuu (yaoshenji: desítky
         * maloglyfových CJK bublin) - strop pořád existuje jako pojistka proti rozjeté
         * stránce, kde by "podezřelé" skončilo skoro každý blok (nekvalitní sken),
         * a protože OVH lane má 2 req/min per IP (zbytek chainy se doplní přes Gemini).
         */
        private const val MAX_VISION_OCR_FALLBACKS_PER_CHAPTER = 40

        /**
         * Asset s ~20k nejčastějšími anglickými slovy (jedno na řádek, lowercase) -
         * slovníkový lint v [cleanOcrLatinText], viz [enOcrDictionary].
         */
        private const val EN_WORDLIST_ASSET = "en_common_words.txt"
        private const val EN_FULL_WORDLIST_ASSET = "en_wordlist_full.txt"

        /**
         * Asset s ~160k nejčastějšími českými slovními tvary (jedno na řádek,
         * lowercase, frekvenční seznam z OpenSubtitles) - výstupní lint
         * [suspiciousCzechTokens], viz [csWordlist]. Hranice 160k kryje řidčí
         * skloňované tvary ("poseté" ~133k), ale ještě ne typosy ocásku
         * ("nemysl" ~231k).
         */
        private const val CS_WORDLIST_ASSET = "cs_common_words.txt"

        /**
         * Čisté jádro CS slovníku (top 50k frekvencí) pro výjimku z EN-leak flagu
         * v [suspiciousCzechTokens] - viz [csCoreWordlist].
         */
        private const val CS_CORE_WORDLIST_ASSET = "cs_core_words.txt"
    }

    // ── Light novel překlad (prostý text, ne obrázek) ────────────────────────

    /**
     * Přeloží celou kapitolu light novel (odstavce oddělené \n). Rozdělí dlouhý text
     * do více dávek, aby výstup nepřekročil limit tokenů jednoho API volání.
     * @return přeložený text (odstavce spojené \n) nebo null při selhání
     */
    suspend fun translateNovelChapter(
        chapterId: String,
        mangaId: String,
        text: String,
        targetLanguage: String = "Czech",
        sourceLanguage: String = "Auto",
        forceRefresh: Boolean = false,
    ): String? =
        // TR-6: stejný per-chapter mutex jako manga cesta - preload další kapitoly
        // a uživatelem vynucený retranslate se nesmí potkat nad stejným novelDao řádkem.
        chapterMutex(chapterId).withLock {
            translateNovelChapterSerialized(chapterId, mangaId, text, targetLanguage, sourceLanguage, forceRefresh)
        }

    /** Tělo [translateNovelChapter] - běží už pod per-chapter mutexem, viz wrapper výše. */
    private suspend fun translateNovelChapterSerialized(
        chapterId: String,
        mangaId: String,
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
        // Uzivatelem vyzadane "preloz kapitolu znovu" (viz ReaderViewModel.retranslateNovelChapter) -
        // stejny vzor jako translatePage's forceRefresh. Ulozeni vysledku (novelDao.upsert nize)
        // uz je STEJNA cesta jako pri normalnim cache-miss (upsert = REPLACE podle primarniho
        // klice), takze existujici radek proste prepise.
        forceRefresh: Boolean = false,
    ): String? {
        // A/B validacni seam (F) - viz translateChapterSerialized.
        TranslationLaneOverride.refreshFromDevice(context)
        if (!forceRefresh) getCachedNovel(chapterId, targetLanguage, sourceLanguage, text)?.let { return it }
        // Pozor: tady záměrně NENÍ dřívější guard `if (!groqClient.isConfigured) return null`.
        // Nezkonfigurovaný/mrtvý LLM řetězec padá rychle a zdarma (prázdná odpověď bez sítě,
        // případně markAllUnavailable skip v řádu ms) a poslední úroveň - GoogleWeb - je
        // keyless, takže novely se překládají i bez jakékoli LLM konfigurace.

        val paragraphs = text.split("\n").filter { it.isNotBlank() }
        if (paragraphs.isEmpty()) return null

        val glossary = glossaryFor(mangaId, targetLanguage)
        // Stejný kontext (název/typ/žánry) jako manga cesta - novely jsou v mangaDao vedené
        // stejně (contentType = "NOVEL"), jen se odsud dřív nikdy neposílal, takže si model
        // musel domýšlet, jestli překládá temné fantasy nebo komedii. Viz mediumRules("NOVEL").
        val mangaContext = mangaContextFor(mangaId)
        // Odstavce se nikdy nedělí NAPŘÍČ dávkami (viz chunkUnits) - jediná výjimka je jeden
        // odstavec delší než limit sám o sobě, ten se rozseká na věty (viz toTranslationUnits),
        // nikdy uprostřed věty.
        val units = toTranslationUnits(paragraphs)
        val chunks = chunkUnits(units)
        val translatedUnits = mutableListOf<String>()
        // Ocásek přeložených odstavců z PŘEDCHOZÍHO chunku téže kapitoly - stejný mechanismus
        // (a stejný rozpočet) jako "recentLines" u manga cesty (viz [translateChapter]), jen
        // se u novel dřív nikdy nepoužíval. Dlouhá kapitola rozseknutá na víc dávek (viz
        // [NOVEL_CHUNK_CHAR_LIMIT]) tak na hranici dávky ztrácela návaznost tónu/oslovení -
        // proxy i systémový prompt to zapojit uměly odjakživa (sdílené s manga cestou),
        // chybělo to jen tady.
        var previousLines = emptyList<String>()
        // Pokud i po vyčerpání celého retry řetězce zůstane KTERÝKOLI chunk ve špatném
        // jazyce (accept-best-available, viz komentář níž), výsledek se sice použije pro
        // TOHLE zobrazení (uživatel nečeká na další request navíc), ale NEUKLÁDÁ se do
        // cache - jinak by jednou vadná odpověď zůstala navždy zamrzlá i pro příští,
        // nevynucené otevření téže kapitoly, bez šance na samoopravu.
        var cacheable = true
        var anyChunkTranslated = false
        for (chunk in chunks) {
            val texts = chunk.map { it.text }
            // Na rozdíl od manga cesty tu dřív nebyl ŽÁDNÝ fallback - vyčerpaná denní kvóta
            // Groq free tieru (přesně scénář, pro který vznikla ProviderHealth) rovnou
            // shodila celý překlad novely, i kdyby byl OpenRouter volný. Stejný vzor jako
            // poslední tři kroky manga řetězce (translateWithGroq "groq"->"openrouter"->
            // "mistral").
            // Krome poctu odstavcu (strukturalni selhani) se stejnym pokusem-znovu resi i
            // spatny cilovy jazyk (viz isWrongTargetLanguage) - posledni provider (mistral)
            // uz svuj vysledek prijme i pri spatnem jazyce (accept-best-available), aby jedna
            // systematicky spatna odpoved nezahodila celou kapitolu; strukturalni selhani
            // (nespravny pocet odstavcu) porad kapitolu necachuje, viz return null nize.
            // JIYU-95: vedle počtu odstavců a cílového jazyka je dávka špatná i když je
            // KTERÝKOLI odstavec zacyklený výstup (isRepetitionLoop) - dřív prošel tiše
            // jako hotový překlad (počet sedí, jazyk smyčky bývá cílový, takže ani jedna
            // pojistka nechytala). Poslední provider v řetězci ji přijme accept-best-available
            // stejně jako u jazyka - zdegenerovaný chunk se pak necachuje, viz cacheable níž.
            suspend fun isBadBatch(candidate: List<String>) =
                candidate.size != chunk.size ||
                    candidate.any { isRepetitionLoop(it) } ||
                    isWrongTargetLanguage(candidate.joinToString(" "), targetLanguage, identifyLanguage = ::identifyLanguageCode)

            var translated = groqClient.translateNovelBatch(texts, targetLanguage, sourceLanguage, glossary, provider = "groq", mangaContext = mangaContext, previousLines = previousLines)
            if (isBadBatch(translated)) {
                translated = groqClient.translateNovelBatch(texts, targetLanguage, sourceLanguage, glossary, provider = "openrouter", mangaContext = mangaContext, previousLines = previousLines)
            }
            // Mistral lane vyrazen (2026-12-21, mrtvy upstream) - misto nej OVH direct,
            // ktery Mistral Small keyless hosti. Pro novelu o to cennejsi: dlouhe souvisle
            // vety jsou presne obsah, kde LLM predci Google Translate nejvic, a direct lane
            // nepotrebuje ani login.
            if (isBadBatch(translated)) {
                translated = groqClient.translateNovelBatch(texts, targetLanguage, sourceLanguage, glossary, provider = OVH_DIRECT_PROVIDER, mangaContext = mangaContext, previousLines = previousLines)
            }
            // OVH keyless lane pres proxy - zaloha directu pres jinou egress IP (viz manga cesta).
            if (isBadBatch(translated)) {
                translated = groqClient.translateNovelBatch(texts, targetLanguage, sourceLanguage, glossary, provider = "ovh", mangaContext = mangaContext, previousLines = previousLines)
            }
            // Poslední úroveň před originálem: keyless GoogleWeb. Bez něj novely při mrtvé
            // LLM chain (odstavená proxy) zůstaly komplet anglicky - přitom právě novela
            // je pro GT nejvděčnější obsah: celé věty, žádný OCR šum, žádné versálky.
            // Poziční kontrakt je stejný jako u LLM dávek (1 odstavec = 1 položka), takže
            // se výsledek zapojí do existujícího isBadBatch/reconstruction toku beze změn.
            if (isBadBatch(translated)) {
                val gtResult = googleWebClient.translate(texts, sourceLanguage, targetLanguage, glossary)
                if (gtResult != null && gtResult.size == chunk.size && gtResult.all { !it.isNullOrBlank() }) {
                    translated = gtResult.filterNotNull()
                }
            }
            // Offline ML Kit záloha pro novely (shodná se stránkovou cestou): když selžou LLM
            // i GoogleWeb (429 / bez přihlášení), novela nezůstane potichu v angličtině.
            if (isBadBatch(translated)) {
                val mlResult = try {
                    novelOnDeviceTranslate(texts, sourceLanguage, targetLanguage, glossary)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.report("translate:novel:ondevice")
                    null
                }
                if (mlResult != null && mlResult.size == chunk.size && mlResult.all { !it.isNullOrBlank() }) {
                    translated = mlResult.filterNotNull()
                }
            }
            // Strukturalni selhani na VSECH providerech (spatny pocet odstavcu v odpovedi) -
            // drive `return null` zahodilo i vsechny uz uspesne prelozene predchozi chunky
            // cele kapitoly (nahlaseno v auditu). Misto toho se pro tenhle kus pouzije puvodni
            // (neprelozeny) text - kapitola tak zustane cela a citelna, jen s jednou spatnou
            // dávkou navic - a cely vysledek se necachuje, aby dalsi (nevynucene) otevreni
            // dostalo novou sanci na plny preklad. Stejna filozofie jako manga cesta
            // (accept-best-available/necachovat vadny vysledek), jen tady navic nikdy
            // nezahodi UZ hotovou praci.
            val chunkActuallyTranslated = translated.size == chunk.size &&
                translated.indices.any { i -> translated[i].trim() != texts[i].trim() }
            if (chunkActuallyTranslated) {
                anyChunkTranslated = true
            }
            val effectiveTranslated = if (translated.size == chunk.size) {
                translated
            } else {
                cacheable = false
                texts
            }
            if (isWrongTargetLanguage(effectiveTranslated.joinToString(" "), targetLanguage, identifyLanguage = ::identifyLanguageCode)) {
                cacheable = false
            }
            // Accept-best-available akceptuje i zacyklený odstavec z posledního providera
            // (viz isBadBatch) - zobrazit se smí (čtenář aspoň vidí, že tu text je), ale
            // natrvalo se neukládá, stejná filozofie jako u špatného jazyka výš.
            if (effectiveTranslated.any { isRepetitionLoop(it) }) {
                cacheable = false
            }
            translatedUnits += effectiveTranslated
            previousLines = GeminiUltraPrompt.recentContextLines(effectiveTranslated)
        }

        if (!anyChunkTranslated) {
            return null
        }

        // Rekonstrukce odstavců: "continuation" kousky (části jednoho moc dlouhého odstavce
        // rozdělené podle vět, viz toTranslationUnits) se spojí zpátky mezerou do JEDNOHO
        // odstavce - teprve mezi SKUTEČNÝMI odstavci jde nový řádek.
        val resultParagraphs = mutableListOf<StringBuilder>()
        units.forEachIndexed { i, unit ->
            if (unit.isContinuation && resultParagraphs.isNotEmpty()) {
                resultParagraphs.last().append(" ").append(translatedUnits[i])
            } else {
                resultParagraphs += StringBuilder(translatedUnits[i])
            }
        }
        val result = resultParagraphs.joinToString("\n") { it.toString() }
        if (cacheable) {
            novelDao.upsert(TranslatedNovelEntity(
                id = novelCacheId(chapterId, sourceLanguage, targetLanguage),
                translatedText = result,
                // JIYU-12: hash zdrojoveho textu pro kontrolu identity obsahu pri cteni -
                // bez nej by editace kapitoly u zdroje znamenala servis stareho prekladu.
                sourceHash = novelSourceHash(text),
            ))
        }
        // Rucni opravy odstavcu (viz saveNovelParagraphEdit) se schvalne NEUKLADAJI do cache
        // vys - stejny duvod jako u manga bublin (ManualTranslationEntity dok. komentar):
        // preziji zvednuti PIPELINE_VERSION, kdezto cache se pri nem zahodi.
        return result.withNovelManualEdits(chapterId, targetLanguage, text)
    }

    suspend fun getCachedNovel(chapterId: String, targetLanguage: String, sourceLanguage: String = "Auto", originalText: String? = null): String? {
        val row = novelDao.getById(novelCacheId(chapterId, sourceLanguage, targetLanguage)) ?: return null
        // JIYU-12 validace identity obsahu: klic cache je pozicni (chapterId), takze bez
        // kontroly by se po editaci kapitoly u zdroje nalepil preklad STARE verze na novy
        // text - presne scenar, kteremu ma zabranit. Tri stavy:
        // 1) radek nese hash a nesouhlasi s aktualnim textem -> cache MISS (prelozit znovu,
        //    write cesta radu prepise upsertem podle stejneho klice),
        // 2) radek nese hash a souhlasi -> plnohodnotny hit,
        // 3) legacy radek bez hashe (vznikl pred zavedenim validace) -> duvera s backfill:
        //    doplnime hash z aktualniho textu a cache servirujeme. Zamerne NEinvalidujeme -
        //    novel preklad je nejdrazsi operace v appce (cele kapitoly pres LLM retezec na
        //    uzivatelske kvote) a naprosta vetsina legacy radku je korektnich, takze hromadna
        //    invalidace by byla presne to "zbytecne mazani spravnych prekladu", ktere JIYU-12
        //    zakazuje. Pripadny uz precementovany stary zaznam resi uzivatel manualnim
        //    "preloz znovu" - stejny escape jako u zaseklych chyb prekladu.
        // Bez textu (probe z preloaderu) validovat nejde - hit se serviruje nevalidovany,
        // ale write/reader cesta s textem ho pri nejhorsim znovu overi.
        if (originalText != null && row.sourceHash.isNotEmpty() && row.sourceHash != novelSourceHash(originalText)) return null
        if (originalText != null && row.sourceHash.isEmpty()) {
            novelDao.upsert(row.copy(sourceHash = novelSourceHash(originalText)))
        }
        val cached = row.translatedText
        return if (originalText != null) cached.withNovelManualEdits(chapterId, targetLanguage, originalText) else cached
    }

    /**
     * Sentinel `pageIndex` pro [ManualTranslationEntity] u novel - ta tabulka je navrzena pro
     * manga stranky (chapterId + pageIndex + originalText), ale novel kapitola zadne stranky
     * nema, je to jeden plynuly text. -1 nikdy nekoliduje se skutecnym indexem manga stranky
     * (ten vzdy zacina na 0).
     */
    private val NOVEL_MANUAL_EDIT_PAGE_INDEX = -1

    /**
     * Naparuje ulozene rucni opravy odstavcu (viz [saveNovelParagraphEdit]) na cerstve
     * prelozenou/cachovanou kapitolu - stejny princip jako [withManualEdits] u manga bublin,
     * jen misto seznamu bloku pracuje s [originalText] rozdelenym na odstavce (viz
     * [applyManualEditsToNovelParagraphsAware]).
     */
    private suspend fun String.withNovelManualEdits(chapterId: String, targetLanguage: String, originalText: String): String {
        val edits = manualDao.forPage(chapterId, NOVEL_MANUAL_EDIT_PAGE_INDEX, targetLanguage)
        if (edits.isEmpty()) return this
        val originalParagraphs = originalText.split("\n").filter { it.isNotBlank() }
        val translatedParagraphs = this.split("\n")
        val edited = applyManualEditsToNovelParagraphsAware(
            translatedParagraphs = translatedParagraphs,
            originalParagraphs = originalParagraphs,
            edits = edits.map {
                ManualEditMatch(
                    originalText = it.originalText,
                    text = it.text,
                    occurrenceOrdinal = it.occurrenceOrdinal,
                )
            },
        )
        return edited.joinToString("\n")
    }

    /**
     * Rucni oprava jednoho odstavce prelozene novel kapitoly - viz [ReaderViewModel.saveNovelParagraphEdit].
     * Znovupouziva stejnou [ManualTranslationEntity]/[saveManualEdit] jako manga bubliny, jen s
     * fixnim [NOVEL_MANUAL_EDIT_PAGE_INDEX] (novel kapitola nema "stranky").
     */
    suspend fun saveNovelParagraphEdit(chapterId: String, originalParagraphText: String, text: String, targetLanguage: String, occurrenceOrdinal: Int? = null) {
        saveManualEdit(chapterId, NOVEL_MANUAL_EDIT_PAGE_INDEX, originalParagraphText, text, targetLanguage, occurrenceOrdinal = occurrenceOrdinal)
    }

    /**
     * Stabilní hash zdrojového textu novel kapitoly pro kontrolu identity obsahu cache
     * (JIYU-12). SHA-256 zkrácený na 16 hex znaků - kolize je v kontextu JEDNOHO chapterId
     * prakticky vyloučená (utocna plocha je jen "zmenil se text od minule"), a plny hash
     * by zbytecne nafukoval kazdy radek.
     */
    internal fun novelSourceHash(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Klíč cache přeložených novel - viz [novelCacheKey]. */
    internal fun novelCacheId(chapterId: String, sourceLanguage: String, targetLanguage: String) =
        novelCacheKey(chapterId, sourceLanguage, targetLanguage)





    // ── JSON (de)serialization ───────────────────────────────────────────────

    private fun List<TranslatedBlock>.serialize(): String = toCacheJson()

    /** null = poškozený záznam = cache miss (viz [toBlocks]); volající `.orEmpty()` si poradí. */
    private fun TranslatedPageEntity.deserialize(): List<TranslatedBlock>? = toBlocks()
}

/**
 * Zkusí [steps] popořadě - výsledek prvního, co vrátí ne-null seznam, se použije. Na
 * rozdíl od prostého řetězce `?:` (dřívější řešení) [RateLimitedException] z JEDNOHO
 * kroku už neznamená okamžitý konec: Gemini/Groq/OpenRouter jsou tři nezávislé komerční
 * služby s vlastní kvótou, 429 z proxy je jen JEJÍ VLASTNÍ limit počtu požadavků (viz
 * komentář u [RateLimitedException]), ne důkaz, že mají vyčerpáno i zbylé dva kroky -
 * "první rate limit = vzdej to" tak zbytečně promarnilo kapacitu, kterou další krok
 * třeba ještě měl.
 *
 * [RateLimitedException] se propaguje dál JEN když byly rate-limited (nebo selhaly)
 * úplně všechny kroky - `ReaderViewModel` na ni má vlastní hlášku a měl by ji dostat
 * pořád, jen ne už po prvním neúspěchu.
 *
 * Top-level (ne metoda [TranslateRepository]) - jde tak otestovat čistě na dvojici
 * fake suspend lambd, bez nutnosti mockovat celý repository se všemi závislostmi.
 */
/**
 * Rozdělí JEDNU dávkovou odpověď zpátky po stránkách podle toho, kolik bublin která stránka
 * poslala. [pageIndices] a [bubbleCounts] jsou dvě strany téhož - i-tá stránka poslala
 * i-tý počet bublin.
 *
 * Vytaženo z [TranslateRepository.translateChapter] kvůli testům: tohle je přesně to místo,
 * kde se text může tiše ztratit nebo (hůř) přesunout k cizí bublině, a přitom to bylo
 * schované uvnitř 90řádkové suspend funkce se sítí, OCR i databází, takže se to nedalo
 * otestovat jinak než celou kapitolou.
 *
 * Když je [blocks] kratší, než součet počtů (model odpověděl méně, než dostal), dostanou
 * chybějící stránky prázdný seznam místo výjimky - nepřeložená stránka je pořád lepší než
 * spadlý překlad celé kapitoly.
 */
internal fun splitBlocksByPage(
    pageIndices: List<Int>,
    bubbleCounts: List<Int>,
    blocks: List<TranslatedBlock>,
): List<Pair<Int, List<TranslatedBlock>>> {
    // Invariant: `blocks` MUSÍ mít přesně `bubbleCounts.sum()` položek - všechny
    // provider cesty ho drží (chybějící odpověď se doplňuje originálem, ne zahazuje).
    // Kdyby ho nějaká budoucí cesta porušila, slicování "naslepo" by tiše přidělilo
    // bloky stránkám, které je neposlaly (posunuté mapování z auditu zlodějské
    // sekvence). Neshoda se proto aspoň zaloguje - koncové stránky dostanou prázdno.
    val expected = bubbleCounts.sum()
    if (blocks.size != expected) {
        Log.w("TranslateRepository", "splitBlocksByPage: odpověď má ${blocks.size} bloků, stránky poslaly $expected - koncové stránky zůstanou bez překladu")
    }
    var offset = 0
    return pageIndices.mapIndexed { i, pageIndex ->
        val count = bubbleCounts[i]
        val from = offset.coerceAtMost(blocks.size)
        val to = (offset + count).coerceAtMost(blocks.size)
        offset += count
        pageIndex to blocks.subList(from, to)
    }
}

internal suspend fun translateChain(vararg steps: suspend () -> List<TranslatedBlock>?): List<TranslatedBlock> {
    var anyRateLimited = false
    for (step in steps) {
        try {
            val result = step()
            if (result != null) return result
        } catch (e: RateLimitedException) {
            anyRateLimited = true
        }
    }
    if (anyRateLimited) throw RateLimitedException()
    return emptyList()
}

/**
 * Per-lane timing observabilita chainy. Audit: batch bez user session "visel" ~2 minuty
 * a lanes samotné failovaly rychle - bez per-lane elapsed času bylo nezjistitelné, která
 * lane kolik stála (kandidáti DoH/connect timeouty × počet laní). Každý průchod zaloguje
 * outcome + ms pod tagem TranslateRepository, aby ho chytal existující adb filtr.
 * CancellationException propaguje bez logu (není selhání lane), ostatní výjimky se zalogují
 * a rethrownou - chování chainy se nemění, jde čistě o observabilitu.
 */
internal suspend fun <T> timedLane(name: String, run: suspend () -> T): T {
    // A/B validacni seam (F): v GT armu non-GT lane konci okamzitym missem bez site.
    // `null as T` je bezpecne, protoze vsechna volani timedLane vraci nullable vysledek
    // lane (List<TranslatedBlock>?) - null je pro ne platna hodnota = chain pokracuje
    // na dalsi lane, presne jako prirodzeny miss. Pokryva primarni chainu i repair
    // lanes v obou cestach (single-page i batch), protoze vsechny jedou pres timedLane.
    if (!TranslationLaneOverride.laneAllowed(name)) {
        Log.d("TranslateRepository", "lane $name: skipped gt-only arm")
        @Suppress("UNCHECKED_CAST")
        return null as T
    }
    val started = System.nanoTime()
    try {
        val result = run()
        val ms = (System.nanoTime() - started) / 1_000_000
        Log.d("TranslateRepository", "lane $name: ${if (result != null) "hit" else "miss"} ${ms}ms")
        return result
    } catch (e: CancellationException) {
        throw e
    } catch (e: RateLimitedException) {
        Log.d("TranslateRepository", "lane $name: rate-limited ${(System.nanoTime() - started) / 1_000_000}ms")
        throw e
    } catch (e: Exception) {
        Log.d("TranslateRepository", "lane $name: error ${e.javaClass.simpleName} ${(System.nanoTime() - started) / 1_000_000}ms")
        throw e
    }
}

/**
 * Dopřeloží bubliny, které po celém řetězci providerů zůstaly nepřeložené (model je vynechal nebo vrátil
 * nepoužitelně a opravný dotaz selhal, typicky při přetíženém Gemini). Dřív takové bubliny zůstaly anglicky,
 * protože [translateChain] se zajímá jen o to, jestli provider vrátil něco - ne o to, jestli přeložil všechno.
 *
 * Posílají se JEN nepřeložené bubliny (levné volání navíc), postupně přes [steps], dokud nějaké zbývají.
 * [blocks] a [classified] musí být stejně dlouhé (pozice = bublina), jinak se nic nemění. Selhání kroku
 * (výjimka RateLimited, null, jiný počet výsledků) se přeskočí a zkusí se další - nikdy to neshodí stránku.
 */
internal suspend fun fillUntranslatedBlocks(
    blocks: List<TranslatedBlock>,
    classified: List<ClassifiedBubble>,
    steps: List<suspend (List<ClassifiedBubble>) -> List<TranslatedBlock>?>,
    /**
     * Poslední kontrola před přijetím opraveného výsledku - retry může vyrobit
     * zkomoleninu znovu ("HLUPAKI" z auditu se tiše přijalo jako hotový překlad).
     * true = výsledek je nedůvěryhodný a blok má zůstat untranslated (zkusí se další
     * provider, nakonec originál). Výchozí = bez kontroly; u českého cíle se předává
     * lint [isSuspiciousCzechOutput].
     */
    qualityGate: (TranslatedBlock, ClassifiedBubble) -> Boolean = { _, _ -> false },
    translateSfx: Boolean = false,
    // Český core slovník jen pro restauraci diakritiky retry výstupů - retry reprodukuje
    // strip stejně jako primární pokus. Neprázný jen pro český cíl (call site rozhoduje);
    // default prázdný kvůli testovacím harnessům = restaurace se neaplikuje, chování jako dřív.
    czechCore: Set<String> = emptySet(),
): List<TranslatedBlock> {
    if (blocks.size != classified.size) return blocks
    var remaining = classified.indices.filter { i ->
        shouldTranslateBubble(classified[i], translateSfx) && blocks[i].isUntranslated && classified[i].raw.text.count { it.isLetter() } >= 2
    }
    if (remaining.isEmpty()) return blocks
    val result = blocks.toMutableList()
    for (step in steps) {
        if (remaining.isEmpty()) break
        val translated = try {
            step(remaining.map { classified[it] })
        } catch (e: CancellationException) {
            throw e
        } catch (_: RateLimitedException) {
            null
        }
        if (translated == null || translated.size != remaining.size) continue
        remaining = remaining.filterIndexed { j, i ->
            val candidate = translated[j]
            // Placeholder z retry ("__g8__", "[UNTRANSLATED]") ani opakovaná zkomolenina
            // se nepřijmou - blok zůstane v remaining pro dalšího providera / nakonec
            // pro originál, místo aby se vykreslil rozbitý overlay.
            if (candidate.isUntranslated || hasLeakedToken(candidate.translatedText) ||
                qualityGate(candidate, classified[i])
            ) {
                true
            } else {
                // Forenzika opravy: untranslatedReason popisuje finální stav - po úspěšném
                // retry se smaže (blok je přeložený). lintFlaggedTokens zůstávají záměrně
                // nastavené - false positive lintu stojí repair kvótu i když se nakonec
                // opraví, a bez stopy by ta cena byla neviditelná.
                result[i] = candidate.copy(
                    // Korekce recurring typo-patternů i na retry výstupu - retry
                    // často volá stejný provider, který halucinaci vyrobí znovu, a
                    // zředěná pod třtinovým prahem quality gate projde. Bezpečné pro
                    // všechny cílové jazyky: korektované tvary nejsou platná slova
                    // v žádném z nich (viz [CzechTypoCorrections]).
                    translatedText = run {
                        // Sanitace (rezidua/repetice) je czech-core-gated stejně jako restaurace -
                        // pro nečeské cíle je CJK reziduum i repetice legitimní obsah (např. cíl
                        // japonština), takže se nesahá. Bezpečná i pro latinkové cíle obecně,
                        // ale evidence je česká a restorer bránu sdílíme.
                        val raw = candidate.translatedText
                        val cleaned = if (czechCore.isNotEmpty()) {
                            CzechOutputSanitizer.collapseRepetitions(CzechOutputSanitizer.stripScriptResidue(raw))
                        } else raw
                        val restored = if (czechCore.isNotEmpty() && CzechDiacriticsRestorer.needsRestoration(cleaned, czechCore)) {
                            CzechDiacriticsRestorer.restore(cleaned, czechCore)
                        } else cleaned
                        CzechTypoCorrections.correct(restored)
                    },
                    repairAttempts = result[i].repairAttempts + 1,
                    untranslatedReason = null,
                    lintFlaggedTokens = result[i].lintFlaggedTokens,
                )
                false
            }
        }
    }
    return result
}
