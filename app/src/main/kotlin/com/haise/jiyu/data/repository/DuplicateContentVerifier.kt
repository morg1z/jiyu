package com.haise.jiyu.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.di.ImageHttpClient
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.source.interceptor.SlowdownInterceptor
import com.haise.jiyu.util.ChapterDuplicateMatcher
import com.haise.jiyu.util.ChapterStorage
import com.haise.jiyu.util.LazyPageUrl
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.PageImageSource
import com.haise.jiyu.util.RowProfileMatcher
import com.haise.jiyu.util.RowSignature
import com.haise.jiyu.util.ScrambledImageUrl
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Kanonický symetrický klíč páru kandidátských kapitol (JIYU-36).
 *
 * Stejný pár `(A:26 ↔ B:28)` a `(B:28 ↔ A:26)` má vždy totožný klíč, takže
 * cache funguje napříč edicemi i po přepnutí pohledu. Čísla kapitol jsou
 * kvantizována na tisíciny (shodně s tolerancí 0.001 v [LogicalChapters]).
 */
data class DuplicatePairKey(
    val firstEditionId: String,
    val firstNumberMillis: Int,
    val secondEditionId: String,
    val secondNumberMillis: Int,
) {
    companion object {
        fun of(candidate: LogicalChapters.DuplicationCandidate): DuplicatePairKey =
            of(candidate.firstEditionId, candidate.firstNumber, candidate.secondEditionId, candidate.secondNumber)

        fun of(editionA: String, numberA: Float, editionB: String, numberB: Float): DuplicatePairKey {
            val normA = (numberA * 1000f).roundToInt()
            val normB = (numberB * 1000f).roundToInt()
            return if (editionA < editionB || (editionA == editionB && normA <= normB)) {
                DuplicatePairKey(editionA, normA, editionB, normB)
            } else {
                DuplicatePairKey(editionB, normB, editionA, normA)
            }
        }
    }
}

/** Důvod dočasné/strukturální nedostupnosti obsahové verifikace (degradace, NIKOLI chyba). */
enum class DuplicateUnavailableReason {
    /** Offline a alespoň jedna kapitola není stažená lokálně. */
    OFFLINE,
    /** Zdroj je jen metadatový (např. ComicK bez vyřešeného reálného zdroje) nebo nedostupný. */
    SOURCE_UNAVAILABLE,
    /** Kapitola není obrázková (např. novela). */
    NOT_IMAGE_CHAPTER,
    /** Obrázky zdroje používají klient-side scrambling dlaždic. */
    SCRAMBLED_PAGES,
    /** Seznam stránek nebo vzorkové obrázky se ze sítě nepodařilo načíst / vypršel limit. */
    FETCH_FAILED,
}

/** Výsledek on-demand multi-page obsahové verifikace páru kapitol (JIYU-36). */
sealed interface DuplicateVerificationResult {
    /** Obsahová shoda potvrzena na více vnitřních stránkách -> povýšeno na „ověřená duplicita“. */
    data class VerifiedDuplicate(
        val matchedPages: Int,
        val comparedPages: Int,
        val averageScore: Float,
        val checkedAt: Long,
        val chapterIdsKey: String = "",
    ) : DuplicateVerificationResult

    /** Obsahová duplicita vyvrácena – porovnané vnitřní stránky si neodpovídají. */
    data class Refuted(
        val matchedPages: Int,
        val comparedPages: Int,
        val averageScore: Float,
        val checkedAt: Long,
        val chapterIdsKey: String = "",
    ) : DuplicateVerificationResult

    /** Neprůkazné – málo informativních stránek nebo nejednoznačná částečná shoda. */
    data class Inconclusive(
        val matchedPages: Int,
        val comparedPages: Int,
        val averageScore: Float,
        val checkedAt: Long,
        val chapterIdsKey: String = "",
    ) : DuplicateVerificationResult

    /** Nedostupné (offline degradace apod.) – nikdy neukládáno natrvalo do cache. */
    data class Unavailable(
        val reason: DuplicateUnavailableReason,
    ) : DuplicateVerificationResult
}

internal fun DuplicateVerificationResult.chapterIdsKeyOrNull(): String? = when (this) {
    is DuplicateVerificationResult.VerifiedDuplicate -> chapterIdsKey
    is DuplicateVerificationResult.Refuted -> chapterIdsKey
    is DuplicateVerificationResult.Inconclusive -> chapterIdsKey
    is DuplicateVerificationResult.Unavailable -> null
}

internal fun DuplicateVerificationResult.checkedAtOrZero(): Long = when (this) {
    is DuplicateVerificationResult.VerifiedDuplicate -> checkedAt
    is DuplicateVerificationResult.Refuted -> checkedAt
    is DuplicateVerificationResult.Inconclusive -> checkedAt
    is DuplicateVerificationResult.Unavailable -> 0L
}

/**
 * Cache výsledků on-demand obsahové verifikace duplicit (JIYU-36).
 *
 * Definitivní výsledky ([DuplicateVerificationResult.VerifiedDuplicate],
 * [DuplicateVerificationResult.Refuted], [DuplicateVerificationResult.Inconclusive]) drží
 * reaktivně v paměti ([entries]) i perzistentně v JSON souboru v `filesDir` (atomický zápis
 * `.tmp` → rename, strop [maxEntries]). [DuplicateVerificationResult.Unavailable] se do cache
 * záměrně neukládá, aby šlo po návratu připojení ověření provést.
 */
class DuplicateVerificationCache(
    private val cacheFile: File?,
    private val maxEntries: Int = MAX_ENTRIES,
) {
    private val lock = Any()
    @Volatile private var loaded = cacheFile == null

    private val _entries = MutableStateFlow<Map<DuplicatePairKey, DuplicateVerificationResult>>(emptyMap())
    val entries: StateFlow<Map<DuplicatePairKey, DuplicateVerificationResult>> = _entries.asStateFlow()

    /** Jednorázové načtení z disku na IO vlákně – nikdy neblokuje hlavní vlákno. */
    suspend fun ensureLoaded() {
        if (loaded) return
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                if (loaded) return@synchronized
                val fromDisk = readFromDisk()
                if (fromDisk.isNotEmpty()) {
                    // Paměťové zápisy z aktuální session mají přednost před starším diskem.
                    _entries.value = fromDisk + _entries.value
                }
                loaded = true
            }
        }
    }

    fun get(key: DuplicatePairKey): DuplicateVerificationResult? = _entries.value[key]

    /** Uloží definitivní výsledek do paměti i (je-li nakonfigurován soubor) atomicky na disk. */
    suspend fun put(key: DuplicatePairKey, result: DuplicateVerificationResult) {
        if (result is DuplicateVerificationResult.Unavailable) return
        ensureLoaded()
        val snapshot = synchronized(lock) {
            val updated = LinkedHashMap(_entries.value)
            updated[key] = result
            if (updated.size > maxEntries) {
                val sortedKeys = updated.entries
                    .sortedBy { it.value.checkedAtOrZero() }
                    .map { it.key }
                val toDrop = updated.size - maxEntries
                for (i in 0 until toDrop) {
                    updated.remove(sortedKeys[i])
                }
            }
            val immutable = updated.toMap()
            _entries.value = immutable
            immutable
        }
        if (cacheFile != null) {
            withContext(Dispatchers.IO) {
                synchronized(lock) {
                    writeToDisk(snapshot)
                }
            }
        }
    }

    private fun readFromDisk(): Map<DuplicatePairKey, DuplicateVerificationResult> {
        val file = cacheFile ?: return emptyMap()
        if (!file.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(file.readText())
            if (root.optInt("version", 0) != SCHEMA_VERSION) return emptyMap()
            val arr = root.optJSONArray("entries") ?: return emptyMap()
            val map = LinkedHashMap<DuplicatePairKey, DuplicateVerificationResult>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val firstEd = obj.optString("firstEditionId", "")
                val secondEd = obj.optString("secondEditionId", "")
                if (firstEd.isEmpty() || secondEd.isEmpty()) continue
                if (!obj.has("firstNumberMillis") || !obj.has("secondNumberMillis")) continue
                val key = DuplicatePairKey(
                    firstEditionId = firstEd,
                    firstNumberMillis = obj.getInt("firstNumberMillis"),
                    secondEditionId = secondEd,
                    secondNumberMillis = obj.getInt("secondNumberMillis"),
                )
                val matched = obj.optInt("matchedPages", 0)
                val compared = obj.optInt("comparedPages", 0)
                val score = obj.optDouble("averageScore", 0.0).toFloat()
                val checkedAt = obj.optLong("checkedAt", 0L)
                val chapterIdsKey = obj.optString("chapterIdsKey", "")
                val value = when (obj.optString("verdict", "")) {
                    VERDICT_VERIFIED -> DuplicateVerificationResult.VerifiedDuplicate(
                        matchedPages = matched,
                        comparedPages = compared,
                        averageScore = score,
                        checkedAt = checkedAt,
                        chapterIdsKey = chapterIdsKey,
                    )
                    VERDICT_REFUTED -> DuplicateVerificationResult.Refuted(
                        matchedPages = matched,
                        comparedPages = compared,
                        averageScore = score,
                        checkedAt = checkedAt,
                        chapterIdsKey = chapterIdsKey,
                    )
                    VERDICT_INCONCLUSIVE -> DuplicateVerificationResult.Inconclusive(
                        matchedPages = matched,
                        comparedPages = compared,
                        averageScore = score,
                        checkedAt = checkedAt,
                        chapterIdsKey = chapterIdsKey,
                    )
                    else -> continue
                }
                map[key] = value
            }
            map
        }.getOrDefault(emptyMap())
    }

    private fun writeToDisk(snapshot: Map<DuplicatePairKey, DuplicateVerificationResult>) {
        val file = cacheFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JSONArray()
            for ((key, value) in snapshot) {
                val verdictTag = when (value) {
                    is DuplicateVerificationResult.VerifiedDuplicate -> VERDICT_VERIFIED
                    is DuplicateVerificationResult.Refuted -> VERDICT_REFUTED
                    is DuplicateVerificationResult.Inconclusive -> VERDICT_INCONCLUSIVE
                    is DuplicateVerificationResult.Unavailable -> continue
                }
                val matched = when (value) {
                    is DuplicateVerificationResult.VerifiedDuplicate -> value.matchedPages
                    is DuplicateVerificationResult.Refuted -> value.matchedPages
                    is DuplicateVerificationResult.Inconclusive -> value.matchedPages
                    is DuplicateVerificationResult.Unavailable -> 0
                }
                val compared = when (value) {
                    is DuplicateVerificationResult.VerifiedDuplicate -> value.comparedPages
                    is DuplicateVerificationResult.Refuted -> value.comparedPages
                    is DuplicateVerificationResult.Inconclusive -> value.comparedPages
                    is DuplicateVerificationResult.Unavailable -> 0
                }
                val score = when (value) {
                    is DuplicateVerificationResult.VerifiedDuplicate -> value.averageScore
                    is DuplicateVerificationResult.Refuted -> value.averageScore
                    is DuplicateVerificationResult.Inconclusive -> value.averageScore
                    is DuplicateVerificationResult.Unavailable -> 0f
                }
                arr.put(
                    JSONObject().apply {
                        put("firstEditionId", key.firstEditionId)
                        put("firstNumberMillis", key.firstNumberMillis)
                        put("secondEditionId", key.secondEditionId)
                        put("secondNumberMillis", key.secondNumberMillis)
                        put("verdict", verdictTag)
                        put("matchedPages", matched)
                        put("comparedPages", compared)
                        put("averageScore", score.toDouble())
                        put("checkedAt", value.checkedAtOrZero())
                        put("chapterIdsKey", value.chapterIdsKeyOrNull().orEmpty())
                    },
                )
            }
            val root = JSONObject().apply {
                put("version", SCHEMA_VERSION)
                put("entries", arr)
            }
            val tmp = File(file.parentFile, "${file.name}.${System.nanoTime()}.tmp")
            tmp.writeText(root.toString())
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 500
        private const val SCHEMA_VERSION = 1
        private const val VERDICT_VERIFIED = "VERIFIED_DUPLICATE"
        private const val VERDICT_REFUTED = "REFUTED"
        private const val VERDICT_INCONCLUSIVE = "INCONCLUSIVE"
    }
}

/**
 * Abstrakce pro načtení seznamu stránek a výpočet [RowSignature] jedné stránky.
 * Umožňuje čisté unit testy nad fixture podpisy i reálnými bitmapami bez živé sítě.
 */
internal interface DuplicateChapterPageSource {
    data class PageHandle(
        val index: Int,
        val uri: String,
        val sourceId: String?,
        val referer: String?,
        val isLocal: Boolean,
        val lazyPage: Page? = null,
    )

    sealed interface PageListResult {
        data class Ready(val pages: List<PageHandle>) : PageListResult
        data class Unavailable(val reason: DuplicateUnavailableReason) : PageListResult
    }

    sealed interface SignatureResult {
        data class Ok(val signature: RowSignature) : SignatureResult
        data object Scrambled : SignatureResult
        data object Failed : SignatureResult
    }

    suspend fun loadPages(chapter: ChapterEntity, manga: MangaEntity): PageListResult
    suspend fun loadSignature(handle: PageHandle): SignatureResult
}

/**
 * On-demand orchestrátor multi-page obsahové verifikace duplicit kapitol (JIYU-36).
 *
 * Invarianty:
 * - **Striktně on-demand:** spouští se výhradně na explicitní volání [verify] z UI dialogu;
 *   nikdy nespouští stahování stránek na pozadí při otevírání detailu nebo analýze kapitol.
 * - **Nikdy neposouvá progress ani nemodifikuje uživatelská data:** čte Room jen read-only,
 *   nesahá na `read`/`lastPageRead`/`translatedPageDao`/soubory stažených kapitol.
 * - **Cache výsledků:** definitivní verdikt pro stejný pár se uloží do [DuplicateVerificationCache]
 *   pod symetrickým [DuplicatePairKey] – stejný pár se neověřuje opakovaně.
 * - **Offline degradace:** pokud zařízení není online a alespoň jedna kapitola není lokálně
 *   stažená, vrací [DuplicateVerificationResult.Unavailable] (`OFFLINE`), nikdy chybu.
 */
@Singleton
class DuplicateContentVerifier internal constructor(
    private val mangaDao: MangaDao,
    private val chapterDao: ChapterDao,
    private val pageSource: DuplicateChapterPageSource,
    private val cache: DuplicateVerificationCache,
    private val isOnline: () -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    @Inject
    constructor(
        mangaDao: MangaDao,
        chapterDao: ChapterDao,
        sourceManager: SourceManager,
        networkMonitor: NetworkMonitor,
        pageImageSource: PageImageSource,
        @ApplicationContext context: Context,
        @ImageHttpClient httpClient: OkHttpClient,
    ) : this(
        mangaDao = mangaDao,
        chapterDao = chapterDao,
        pageSource = DefaultDuplicateChapterPageSource(
            context = context,
            mangaDao = mangaDao,
            chapterDao = chapterDao,
            sourceManager = sourceManager,
            networkMonitor = networkMonitor,
            pageImageSource = pageImageSource,
            httpClient = httpClient,
        ),
        cache = DuplicateVerificationCache(File(context.filesDir, CACHE_FILE_NAME)),
        isOnline = { networkMonitor.isOnline },
    )

    /** Reaktivní pohled na uložené výsledky verifikace (0 sítě – jen lokální cache). */
    val cachedResults: StateFlow<Map<DuplicatePairKey, DuplicateVerificationResult>>
        get() = cache.entries

    /** Per-pár zámky proti duplicitnímu souběžnému běhu při rychlém dvojkliku. */
    private val pairLocks = ConcurrentHashMap<DuplicatePairKey, Mutex>()

    /** Načte perzistentní cache z disku na IO vlákně (0 sítě, žádný download stránek). */
    suspend fun preloadCache() {
        cache.ensureLoaded()
    }

    /**
     * Provede on-demand multi-page obsahovou verifikaci kandidátského páru [candidate].
     *
     * Pokud už existuje platný cachovaný verdikt pro stejný pár kapitol, vrátí ho okamžitě
     * bez jediného síťového dotazu.
     */
    suspend fun verify(candidate: LogicalChapters.DuplicationCandidate): DuplicateVerificationResult =
        withContext(Dispatchers.IO) {
            cache.ensureLoaded()
            val pairKey = DuplicatePairKey.of(candidate)
            val mutex = pairLocks.computeIfAbsent(pairKey) { Mutex() }
            mutex.withLock {
                verifyLocked(candidate, pairKey)
            }
        }

    private suspend fun verifyLocked(
        candidate: LogicalChapters.DuplicationCandidate,
        pairKey: DuplicatePairKey,
    ): DuplicateVerificationResult {
        val resolved = resolveCandidateChapters(candidate)
            ?: return DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.SOURCE_UNAVAILABLE)
        val (firstPair, secondPair) = resolved
        val chapterIdsKey = listOf(firstPair.first.id, secondPair.first.id).sorted().joinToString("|")

        // 1) Cache hit – stejný pár neověřovat opakovaně (funguje i offline!).
        val cached = cache.get(pairKey)
        if (cached != null && cached !is DuplicateVerificationResult.Unavailable) {
            val storedIds = cached.chapterIdsKeyOrNull().orEmpty()
            if (storedIds.isEmpty() || storedIds == chapterIdsKey) {
                return cached
            }
        }

        // 2) Načtení seznamů stránek a progresivní multi-page srovnání pod časovým stropem.
        val result = withTimeoutOrNull(VERIFY_TIMEOUT_MS) {
            runMultiPageComparison(
                chapterA = firstPair.first,
                mangaA = firstPair.second,
                chapterB = secondPair.first,
                mangaB = secondPair.second,
                chapterIdsKey = chapterIdsKey,
            )
        } ?: DuplicateVerificationResult.Unavailable(
            if (!isOnline()) DuplicateUnavailableReason.OFFLINE else DuplicateUnavailableReason.FETCH_FAILED,
        )

        if (result !is DuplicateVerificationResult.Unavailable) {
            cache.put(pairKey, result)
        }
        return result
    }

    private suspend fun runMultiPageComparison(
        chapterA: ChapterEntity,
        mangaA: MangaEntity,
        chapterB: ChapterEntity,
        mangaB: MangaEntity,
        chapterIdsKey: String,
    ): DuplicateVerificationResult = coroutineScope {
        val pagesDeferredA = async { pageSource.loadPages(chapterA, mangaA) }
        val pagesDeferredB = async { pageSource.loadPages(chapterB, mangaB) }
        val resA = pagesDeferredA.await()
        val resB = pagesDeferredB.await()

        // Offline degradace má přednost před generickým selháním sítě.
        val unavailA = resA as? DuplicateChapterPageSource.PageListResult.Unavailable
        val unavailB = resB as? DuplicateChapterPageSource.PageListResult.Unavailable
        if (unavailA?.reason == DuplicateUnavailableReason.OFFLINE ||
            unavailB?.reason == DuplicateUnavailableReason.OFFLINE
        ) {
            return@coroutineScope DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.OFFLINE)
        }
        if (unavailA != null) return@coroutineScope DuplicateVerificationResult.Unavailable(unavailA.reason)
        if (unavailB != null) return@coroutineScope DuplicateVerificationResult.Unavailable(unavailB.reason)

        val pagesA = (resA as DuplicateChapterPageSource.PageListResult.Ready).pages
        val pagesB = (resB as DuplicateChapterPageSource.PageListResult.Ready).pages

        val anchorsA = ChapterDuplicateMatcher.selectAnchorIndices(pagesA.size)
        if (anchorsA.size < ChapterDuplicateMatcher.MIN_INFORMATIVE_COMPARISONS ||
            pagesB.size < ChapterDuplicateMatcher.MIN_CHAPTER_PAGES
        ) {
            return@coroutineScope DuplicateVerificationResult.Inconclusive(
                matchedPages = 0,
                comparedPages = 0,
                averageScore = 0f,
                checkedAt = clock(),
                chapterIdsKey = chapterIdsKey,
            )
        }

        val sem = Semaphore(FETCH_CONCURRENCY)
        val signaturesA = mutableMapOf<Int, RowSignature>()
        val signaturesB = mutableMapOf<Int, RowSignature>()
        var scrambledCount = 0
        var failedCount = 0
        var anyRemoteFailure = false

        suspend fun fetchHandles(
            indices: List<Int>,
            handles: List<DuplicateChapterPageSource.PageHandle>,
            target: MutableMap<Int, RowSignature>,
        ) {
            val results = indices.map { idx ->
                val handle = handles[idx]
                async {
                    val outcome = try {
                        sem.withPermit { pageSource.loadSignature(handle) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        DuplicateChapterPageSource.SignatureResult.Failed
                    }
                    Triple(idx, handle.isLocal, outcome)
                }
            }.awaitAll()

            for ((idx, isLocal, outcome) in results) {
                when (outcome) {
                    is DuplicateChapterPageSource.SignatureResult.Ok -> target[idx] = outcome.signature
                    DuplicateChapterPageSource.SignatureResult.Scrambled -> scrambledCount++
                    DuplicateChapterPageSource.SignatureResult.Failed -> {
                        failedCount++
                        if (!isLocal) anyRemoteFailure = true
                    }
                }
            }
        }

        // Fáze 0: stáhnout vnitřní kotevní stránky z kapitoly A (max 4).
        fetchHandles(anchorsA, pagesA, signaturesA)
        val informativeAnchorsA = signaturesA.values.count { it.isInformative(0, it.rows) }
        if (informativeAnchorsA < ChapterDuplicateMatcher.MIN_INFORMATIVE_COMPARISONS) {
            return@coroutineScope classifyInsufficientEvidence(
                matchedPages = 0,
                comparedPages = 0,
                averageScore = 0f,
                scrambledCount = scrambledCount,
                failedCount = failedCount,
                anyRemoteFailure = anyRemoteFailure,
                chapterIdsKey = chapterIdsKey,
            )
        }

        // Fáze 1..3: progresivní stahování cílových stránek z B (nejdřív přímé proporční,
        // pak ±1 a ±2 jen pokud shoda ještě nebyla prokázána).
        val batchesB = ChapterDuplicateMatcher.progressiveTargetBatches(
            anchorsA = anchorsA,
            pageCountA = pagesA.size,
            pageCountB = pagesB.size,
        )
        var lastEval = ChapterDuplicateMatcher.Evaluation(
            verdict = ChapterDuplicateMatcher.ContentVerdict.INCONCLUSIVE,
            comparedPages = 0,
            matchedPages = 0,
            averageScore = 0f,
            details = emptyList(),
        )
        for (batch in batchesB) {
            fetchHandles(batch, pagesB, signaturesB)
            lastEval = ChapterDuplicateMatcher.evaluate(
                anchorsA = anchorsA,
                pageCountA = pagesA.size,
                pageCountB = pagesB.size,
                signaturesA = signaturesA,
                signaturesB = signaturesB,
            )
            if (lastEval.verdict == ChapterDuplicateMatcher.ContentVerdict.VERIFIED_DUPLICATE) {
                break
            }
        }

        if (BuildConfig.DEBUG) {
            android.util.Log.i(
                TAG,
                "verify ${chapterA.id} <-> ${chapterB.id}: verdict=${lastEval.verdict} " +
                    "matched=${lastEval.matchedPages}/${lastEval.comparedPages} score=${lastEval.averageScore} " +
                    "(fetched A=${signaturesA.size}, B=${signaturesB.size}, fail=$failedCount, scram=$scrambledCount)",
            )
        }

        if (lastEval.comparedPages < ChapterDuplicateMatcher.MIN_INFORMATIVE_COMPARISONS) {
            return@coroutineScope classifyInsufficientEvidence(
                matchedPages = lastEval.matchedPages,
                comparedPages = lastEval.comparedPages,
                averageScore = lastEval.averageScore,
                scrambledCount = scrambledCount,
                failedCount = failedCount,
                anyRemoteFailure = anyRemoteFailure,
                chapterIdsKey = chapterIdsKey,
            )
        }

        val now = clock()
        when (lastEval.verdict) {
            ChapterDuplicateMatcher.ContentVerdict.VERIFIED_DUPLICATE ->
                DuplicateVerificationResult.VerifiedDuplicate(
                    matchedPages = lastEval.matchedPages,
                    comparedPages = lastEval.comparedPages,
                    averageScore = lastEval.averageScore,
                    checkedAt = now,
                    chapterIdsKey = chapterIdsKey,
                )
            ChapterDuplicateMatcher.ContentVerdict.REFUTED ->
                DuplicateVerificationResult.Refuted(
                    matchedPages = lastEval.matchedPages,
                    comparedPages = lastEval.comparedPages,
                    averageScore = lastEval.averageScore,
                    checkedAt = now,
                    chapterIdsKey = chapterIdsKey,
                )
            ChapterDuplicateMatcher.ContentVerdict.INCONCLUSIVE ->
                DuplicateVerificationResult.Inconclusive(
                    matchedPages = lastEval.matchedPages,
                    comparedPages = lastEval.comparedPages,
                    averageScore = lastEval.averageScore,
                    checkedAt = now,
                    chapterIdsKey = chapterIdsKey,
                )
        }
    }

    private fun classifyInsufficientEvidence(
        matchedPages: Int,
        comparedPages: Int,
        averageScore: Float,
        scrambledCount: Int,
        failedCount: Int,
        anyRemoteFailure: Boolean,
        chapterIdsKey: String,
    ): DuplicateVerificationResult = when {
        scrambledCount > 0 -> DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.SCRAMBLED_PAGES)
        failedCount > 0 && anyRemoteFailure && !isOnline() ->
            DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.OFFLINE)
        failedCount > 0 -> DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.FETCH_FAILED)
        else -> DuplicateVerificationResult.Inconclusive(
            matchedPages = matchedPages,
            comparedPages = comparedPages,
            averageScore = averageScore,
            checkedAt = clock(),
            chapterIdsKey = chapterIdsKey,
        )
    }

    /**
     * Kanonicky rozliší obě kandidátské kapitoly z Room DB (read-only) v deterministickém
     * pořadí podle [DuplicatePairKey], aby výsledek verifikace nezávisel na pořadí argumentů.
     */
    internal suspend fun resolveCandidateChapters(
        candidate: LogicalChapters.DuplicationCandidate,
    ): Pair<Pair<ChapterEntity, MangaEntity>, Pair<ChapterEntity, MangaEntity>>? {
        val normFirst = (candidate.firstNumber * 1000f).roundToInt()
        val normSecond = (candidate.secondNumber * 1000f).roundToInt()
        val orderedFirstIsA = candidate.firstEditionId < candidate.secondEditionId ||
            (candidate.firstEditionId == candidate.secondEditionId && normFirst <= normSecond)

        val edA = if (orderedFirstIsA) candidate.firstEditionId else candidate.secondEditionId
        val numA = if (orderedFirstIsA) candidate.firstNumber else candidate.secondNumber
        val edB = if (orderedFirstIsA) candidate.secondEditionId else candidate.firstEditionId
        val numB = if (orderedFirstIsA) candidate.secondNumber else candidate.firstNumber

        val mangaA = mangaDao.getById(edA) ?: return null
        val mangaB = if (edB == edA) mangaA else (mangaDao.getById(edB) ?: return null)

        val allA = chapterDao.getAllForManga(edA).preferEnglishChapters()
            .filter { abs(it.chapterNumber - numA) < 0.001f }
        val allB = chapterDao.getAllForManga(edB).preferEnglishChapters()
            .filter { abs(it.chapterNumber - numB) < 0.001f }
        if (allA.isEmpty() || allB.isEmpty()) return null

        val expectedNormName = candidate.evidence
            .filterIsInstance<LogicalChapters.DupEvidence.SameName>()
            .firstOrNull()
            ?.let { LogicalChapters.normalizeChapterName(it.name) }
        val wantsSameScanlator = candidate.evidence.any { it is LogicalChapters.DupEvidence.SameScanlator }

        var bestPair: Pair<ChapterEntity, ChapterEntity>? = null
        var bestScore = Int.MIN_VALUE
        for (a in allA) {
            for (b in allB) {
                if (a.id == b.id) continue
                var score = 0
                if (expectedNormName != null) {
                    if (LogicalChapters.normalizeChapterName(a.name) == expectedNormName) score += 20
                    if (LogicalChapters.normalizeChapterName(b.name) == expectedNormName) score += 20
                }
                if (wantsSameScanlator) {
                    val sa = a.scanlationGroup?.trim()?.lowercase()
                    val sb = b.scanlationGroup?.trim()?.lowercase()
                    if (!sa.isNullOrEmpty() && sa == sb) score += 15
                }
                if (a.downloadStatus == DownloadStatus.DOWNLOADED && !a.localPath.isNullOrBlank()) score += 4
                if (b.downloadStatus == DownloadStatus.DOWNLOADED && !b.localPath.isNullOrBlank()) score += 4
                score -= languageOpenRank(a.language) * 2
                score -= languageOpenRank(b.language) * 2

                val better = score > bestScore ||
                    (score == bestScore && bestPair != null &&
                        (a.id < bestPair.first.id || (a.id == bestPair.first.id && b.id < bestPair.second.id)))
                if (bestPair == null || better) {
                    bestPair = a to b
                    bestScore = score
                }
            }
        }
        val (chA, chB) = bestPair ?: return null
        return (chA to mangaA) to (chB to mangaB)
    }

    companion object {
        private const val TAG = "DuplicateContentVerifier"
        private const val CACHE_FILE_NAME = "dup_verify_cache.json"
        private const val FETCH_CONCURRENCY = 4
        private const val VERIFY_TIMEOUT_MS = 25_000L
    }
}

/**
 * Produkční adaptér pro získání stránek kapitoly a výpočet [RowSignature]:
 * - Resolvuje ComicK metadatové kapitoly jen přes existující `fallbackChapterId` / `resolvedMangaId`
 *   (žádný drahý cross-source sweep).
 * - Pro lokálně stažené kapitoly čte přímo z disku/SAF (funguje i 100 % offline).
 * - Pro online kapitoly nejprve zkontroluje Coil disk cache, jinak stáhne jen vybrané vzorky
 *   s `inSampleSize` downsamplingem přes `@ImageHttpClient` (okamžité `recycle()` bitmapy).
 */
internal class DefaultDuplicateChapterPageSource(
    private val context: Context,
    private val mangaDao: MangaDao,
    private val chapterDao: ChapterDao,
    private val sourceManager: SourceManager,
    private val networkMonitor: NetworkMonitor,
    private val pageImageSource: PageImageSource,
    private val httpClient: OkHttpClient,
) : DuplicateChapterPageSource {

    override suspend fun loadPages(
        chapter: ChapterEntity,
        manga: MangaEntity,
    ): DuplicateChapterPageSource.PageListResult = withContext(Dispatchers.IO) {
        if (manga.contentType.equals("NOVEL", ignoreCase = true)) {
            return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                DuplicateUnavailableReason.NOT_IMAGE_CHAPTER,
            )
        }

        val (effChapter, effManga) = resolveReadableChapter(chapter, manga)
            ?: return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                DuplicateUnavailableReason.SOURCE_UNAVAILABLE,
            )

        if (effManga.contentType.equals("NOVEL", ignoreCase = true)) {
            return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                DuplicateUnavailableReason.NOT_IMAGE_CHAPTER,
            )
        }

        // 1) Lokálně stažená kapitola – funguje i plně offline.
        if (effChapter.downloadStatus == DownloadStatus.DOWNLOADED && !effChapter.localPath.isNullOrBlank()) {
            val localUrls = runCatching { ChapterStorage.listPageUrls(context, effChapter.localPath) }.getOrDefault(emptyList())
            if (localUrls.isNotEmpty()) {
                return@withContext DuplicateChapterPageSource.PageListResult.Ready(
                    localUrls.mapIndexed { idx, uri ->
                        DuplicateChapterPageSource.PageHandle(
                            index = idx,
                            uri = uri,
                            sourceId = null,
                            referer = null,
                            isLocal = true,
                        )
                    },
                )
            }
        }

        // 2) Online kapitola – striktní kontrola offline degradace PŘED jakýmkoli HTTP dotazem.
        if (!networkMonitor.isOnline) {
            return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                DuplicateUnavailableReason.OFFLINE,
            )
        }

        val source = sourceManager.getById(effChapter.sourceId)
            ?: return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                DuplicateUnavailableReason.SOURCE_UNAVAILABLE,
            )
        if (source.contentType.equals("NOVEL", ignoreCase = true)) {
            return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                DuplicateUnavailableReason.NOT_IMAGE_CHAPTER,
            )
        }

        val sChapter = SChapter(
            sourceId = source.id,
            mangaUrl = effManga.url,
            url = effChapter.url,
            name = effChapter.name,
            chapterNumber = effChapter.chapterNumber,
            dateUpload = effChapter.dateUpload,
        )
        val pages = try {
            withTimeoutOrNull(PAGE_LIST_TIMEOUT_MS) {
                InteractiveChallengePolicy.noSolve {
                    source.getPageList(sChapter)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                if (!networkMonitor.isOnline) DuplicateUnavailableReason.OFFLINE
                else DuplicateUnavailableReason.FETCH_FAILED,
            )
        }

        if (pages.isNullOrEmpty()) {
            return@withContext DuplicateChapterPageSource.PageListResult.Unavailable(
                if (!networkMonitor.isOnline) DuplicateUnavailableReason.OFFLINE
                else DuplicateUnavailableReason.FETCH_FAILED,
            )
        }

        DuplicateChapterPageSource.PageListResult.Ready(
            pages.mapIndexed { idx, page ->
                val rawUri = page.imageUrl ?: page.url
                val needsResolve = page.imageUrl == null || LazyPageUrl.isMarked(rawUri)
                DuplicateChapterPageSource.PageHandle(
                    index = idx,
                    uri = rawUri,
                    sourceId = source.id,
                    referer = source.homepageUrl,
                    isLocal = false,
                    lazyPage = if (needsResolve) page else null,
                )
            },
        )
    }

    override suspend fun loadSignature(
        handle: DuplicateChapterPageSource.PageHandle,
    ): DuplicateChapterPageSource.SignatureResult = withContext(Dispatchers.IO) {
        if (handle.isLocal) {
            val sig = decodeLocalSignature(handle.uri)
            return@withContext if (sig != null) {
                DuplicateChapterPageSource.SignatureResult.Ok(sig)
            } else {
                DuplicateChapterPageSource.SignatureResult.Failed
            }
        }

        val (resolvedUrl, effectiveReferer) = resolveRemoteUrl(handle)
            ?: return@withContext DuplicateChapterPageSource.SignatureResult.Failed

        if (ScrambledImageUrl.parse(resolvedUrl) != null) {
            return@withContext DuplicateChapterPageSource.SignatureResult.Scrambled
        }

        // Nejdřív zkus už nacachované bajty z Coil disk cache (0 sítě).
        val cachedSig = pageImageSource.withExistingFile(resolvedUrl) { file ->
            decodeSampledSignatureFromFile(file)
        }
        if (cachedSig != null) {
            return@withContext DuplicateChapterPageSource.SignatureResult.Ok(cachedSig)
        }

        if (!networkMonitor.isOnline) {
            return@withContext DuplicateChapterPageSource.SignatureResult.Failed
        }

        val bytes = downloadBytes(resolvedUrl, effectiveReferer)
            ?: return@withContext DuplicateChapterPageSource.SignatureResult.Failed
        val sig = decodeSampledSignatureFromBytes(bytes)
            ?: return@withContext DuplicateChapterPageSource.SignatureResult.Failed
        DuplicateChapterPageSource.SignatureResult.Ok(sig)
    }

    private suspend fun resolveReadableChapter(
        chapter: ChapterEntity,
        manga: MangaEntity,
    ): Pair<ChapterEntity, MangaEntity>? {
        if (chapter.sourceId != "comick") return chapter to manga

        // 1) Přímý fallback link z dřívějšího otevření ve čtečce.
        val fallbackId = chapter.fallbackChapterId
        if (!fallbackId.isNullOrBlank()) {
            val targetCh = chapterDao.getById(fallbackId)
            if (targetCh != null && targetCh.sourceId != "comick") {
                val targetManga = mangaDao.getById(targetCh.mangaId)
                if (targetManga != null) return targetCh to targetManga
            }
        }

        // 2) Zapamatovaný reálný zdroj titulu (resolvedMangaId) + shoda čísla kapitoly.
        val resolvedMangaId = manga.resolvedMangaId
        if (!resolvedMangaId.isNullOrBlank()) {
            val targetManga = mangaDao.getById(resolvedMangaId)
            if (targetManga != null && targetManga.sourceId != "comick") {
                val match = chapterDao.getAllForManga(targetManga.id)
                    .preferEnglishChapters()
                    .firstOrNull { abs(it.chapterNumber - chapter.chapterNumber) < 0.001f }
                if (match != null) return match to targetManga
            }
        }

        return null
    }

    private suspend fun resolveRemoteUrl(handle: DuplicateChapterPageSource.PageHandle): Pair<String, String?>? {
        val lazy = handle.lazyPage ?: return handle.uri to handle.referer
        val marked = LazyPageUrl.decodeFragment(runCatching { Uri.parse(handle.uri).fragment }.getOrNull())
        val effectiveSourceId = marked?.first ?: handle.sourceId ?: return null
        val effectivePage = if (marked != null) {
            Page(index = marked.second, url = handle.uri.substringBefore('#'), imageUrl = lazy.imageUrl)
        } else {
            lazy
        }
        val source = sourceManager.getById(effectiveSourceId) ?: return null
        val url = try {
            InteractiveChallengePolicy.noSolve {
                source.getImageUrl(effectivePage)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        return url to (source.homepageUrl ?: handle.referer)
    }

    private fun decodeLocalSignature(uri: String): RowSignature? = when {
        uri.startsWith("file://") -> decodeSampledSignatureFromFile(File(uri.removePrefix("file://")))
        uri.startsWith("/") -> decodeSampledSignatureFromFile(File(uri))
        uri.startsWith("content://") -> runCatching {
            context.contentResolver.openInputStream(Uri.parse(uri))?.use { stream ->
                readBoundedBytes(stream)?.let { decodeSampledSignatureFromBytes(it) }
            }
        }.getOrNull()
        else -> null
    }

    private suspend fun downloadBytes(url: String, referer: String?): ByteArray? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val request = Request.Builder().url(url).apply {
                if (!referer.isNullOrBlank()) header("Referer", referer)
                header(SlowdownInterceptor.HEADER_PRIORITY, "1")
            }.build()
            val call = httpClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.use { r ->
                        if (!cont.isActive) return
                        if (!r.isSuccessful) {
                            cont.resume(null)
                            return
                        }
                        val bytes = r.body?.byteStream()?.use { readBoundedBytes(it) }
                        cont.resume(bytes)
                    }
                }
            })
        }

    private fun readBoundedBytes(stream: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_IMAGE_BYTES) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun decodeSampledSignatureFromFile(file: File): RowSignature? {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_IMAGE_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val sample = computeSampleSize(bounds.outWidth, bounds.outHeight) ?: return null
        val bmp = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        return bitmapToSignatureAndRecycle(bmp)
    }

    private fun decodeSampledSignatureFromBytes(bytes: ByteArray): RowSignature? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = computeSampleSize(bounds.outWidth, bounds.outHeight) ?: return null
        val bmp = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        return bitmapToSignatureAndRecycle(bmp)
    }

    private fun computeSampleSize(width: Int, height: Int): Int? {
        if (width <= 0 || height <= 0) return null
        var sample = 1
        while (width / (sample * 2) >= RowProfileMatcher.PROFILE_WIDTH) sample *= 2
        while (height / sample > MAX_DECODED_HEIGHT) sample *= 2
        return sample
    }

    private fun bitmapToSignatureAndRecycle(bmp: Bitmap): RowSignature? = try {
        RowProfileMatcher.of(bmp)
    } catch (_: Exception) {
        null
    } finally {
        if (!bmp.isRecycled) bmp.recycle()
    }

    companion object {
        private const val PAGE_LIST_TIMEOUT_MS = 12_000L
        private const val MAX_IMAGE_BYTES = 25 * 1024 * 1024
        private const val MAX_DECODED_HEIGHT = 4096
    }
}
