package com.haise.jiyu.ui.resolver

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.haise.jiyu.R
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.repository.englishOnlyChapters
import com.haise.jiyu.data.repository.isEnglishChapterLanguage
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comick.ComicKChapterResolver
import com.haise.jiyu.source.comick.ResolvedCandidate
import com.haise.jiyu.source.comickart.ComicKArtSource
import com.haise.jiyu.util.ErrorReporter
import com.haise.jiyu.util.report
import com.haise.jiyu.util.toFriendlyMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.floor

/**
 * Early-exit (viz [SourceResolverViewModel] init) smi vybrat zdroj JEN kdyz ma skoro
 * vsechny kapitoly, ne jen tu jednu pozadovanou - nahlaseny bug: zdroj mel jmenem
 * sedici prekladatelskou skupinu i pozadovanou kapitolu, ale jinak byl neuplny
 * (chybely kapitoly jinde v serii). 90% hranice necha prostor pro rozdil v tom, jak
 * rychle ktery web zverejnuje nejnovejsi kapitolu (ComicK muze mit o par kapitol vic).
 * `totalComicKChapters <= 0` znamena, ze jeste nemame spolehlivy udaj o celkovem
 * poctu (nemelo by nastat, ale radeji nebrzdit early-exit na chybejicich datech).
 */
internal fun isCompleteEnoughForEarlyExit(matchedChapterCount: Int, totalComicKChapters: Int): Boolean {
    if (totalComicKChapters <= 0) return true
    return matchedChapterCount >= totalComicKChapters * EARLY_EXIT_COMPLETENESS_THRESHOLD
}

private const val EARLY_EXIT_COMPLETENESS_THRESHOLD = 0.9

/**
 * Je zapamatovaný reálný zdroj (viz MangaEntity.resolvedMangaId) použitelný pro požadovanou
 * kapitolu? Musí ji mít A zároveň pokrývat rozsah ComicK titulu (viz [coversChapterRange]) -
 * zdroj, který je oproti ComicKu pozadu (chybí mu nejnovější kapitoly), se přeskočí a místo
 * něj proběhne plný sweep, aby se našel aktuálnější. Bez druhé podmínky by se appka "lepila"
 * na zdroj, který přestal vydávat - nahlaseny pozadavek "kdyztak projit, jestli tam je
 * nejaktualnejsi kapitola".
 */
internal fun rememberedSourceUsable(
    sourceChapterNumbers: List<Float>,
    requestedChapter: Float,
    comicKRange: ChapterRange?,
): Boolean =
    sourceChapterNumbers.any { abs(it - requestedChapter) < 0.01f } &&
        coversChapterRange(sourceChapterNumbers.minOrNull(), sourceChapterNumbers.maxOrNull(), comicKRange)

/** Od které do které kapitoly ComicK titul eviduje (nejnižší a nejvyšší číslo kapitoly). */
internal data class ChapterRange(val first: Float, val last: Float)

/**
 * Pokrývá zdroj rozsah kapitol titulu? Zdroj s počtem kapitol "skoro jako ComicK" může mít jen jeho část (třeba jen
 * posledních 40 kapitol nebo převzatý překlad až od kapitoly 30) a nemá smysl ho otevírat místo úplného.
 * Tolerance:
 *  - na KONCI pár kapitol (zdroje vydávají nejnovější o něco později: `max(3, 3 %)`),
 *  - na ZAČÁTKU pevně max 2 kapitoly (ComicK často začíná od 0/prologu, zdroje od 1) —
 *    nesmí škálovat procentem délky, jinak by u 1000kapitolové série prošel zdroj začínající
 *    až od kapitoly 30 bez prvních 29 kapitol!
 * Neznámý rozsah zdroje nebo titulu = pokrývá (není důvod ho vyřazovat).
 */
internal fun coversChapterRange(candidateFirst: Float?, candidateLast: Float?, range: ChapterRange?): Boolean {
    if (range == null || candidateFirst == null || candidateLast == null) return true
    val span = (range.last - range.first).coerceAtLeast(0f)
    val endTolerance = maxOf(3f, span * 0.03f)
    val startTolerance = 2f
    return candidateLast >= range.last - endTolerance && candidateFirst <= range.first + startTolerance
}

/** Skupiny, které titul překládají TEĎ (poslední 2 kapitoly), a ty, které ho začaly (první 3 kapitoly). */
internal data class GroupSignals(
    val activeTokens: List<String>,
    val originTokens: List<String>,
    val consistentTokens: List<String> = computeConsistentTokens(activeTokens, originTokens),
) {
    /**
     * Které skupiny mají ovlivnit výběr zdroje:
     * 1) pokud mají oba konce (první 3 i poslední 2 kapitoly) známé skupiny a existuje
     *    průnik ([consistentTokens]) -> vyhrává výhradně skupina, co dělala začátek I konec,
     * 2) pokud mají oba konce známé skupiny, ale průnik je PRÁZDNÝ (sérii v průběhu přebrala
     *    jiná skupina, např. až od kapitoly 30) -> prázdný seznam, aby se šlo ROVNOU na
     *    agregátory (Comix, Weeb Central, ComicK Art…), které drží všechny kapitoly od 1.,
     * 3) pokud jednomu konci metadata skupiny úplně chybí -> fallback na známý konec
     *    (rozsah od kap. 1 po konec stejně vždy hlídá [coversChapterRange]).
     */
    val preferredTokens: List<String>
        get() = when {
            consistentTokens.isNotEmpty() -> consistentTokens
            activeTokens.isNotEmpty() && originTokens.isNotEmpty() -> emptyList()
            else -> activeTokens.ifEmpty { originTokens }
        }

    /** true = oba konce znají skupiny a žádná se neshoduje (série v průběhu změnila překladatele). */
    val hasConfirmedGroupSwitch: Boolean
        get() = activeTokens.isNotEmpty() && originTokens.isNotEmpty() && consistentTokens.isEmpty()
}

private fun groupTokensOverlap(a: String, b: String): Boolean =
    a == b || a.contains(b) || b.contains(a)

/**
 * Průnik skupin z prvních 3 kapitol ([originTokens]) a posledních 2 kapitol ([activeTokens])
 * s podporou podmnožinových variant jména (např. `"asurascans"` na kap. 1–3 vs `"asura"` na
 * posledních kapitolách).
 */
internal fun computeConsistentTokens(activeTokens: List<String>, originTokens: List<String>): List<String> {
    if (activeTokens.isEmpty() || originTokens.isEmpty()) return emptyList()
    val matched = LinkedHashSet<String>()
    for (active in activeTokens) {
        val matchingOrigins = originTokens.filter { origin -> groupTokensOverlap(active, origin) }
        if (matchingOrigins.isNotEmpty()) {
            matched.add(active)
            matched.addAll(matchingOrigins)
        }
    }
    return matched.toList()
}

/**
 * Z kapitol ComicK titulu (jedna kapitola bývá vícekrát, po jednom záznamu za skupinu) vytáhne
 * skupiny prvních 3 a posledních 2 kapitol. Čísla se sjednocují přes floor(), stejně jako
 * počítání kompletnosti.
 */
internal fun deriveGroupSignals(chapters: List<ChapterEntity>, normalize: (String) -> String, isGeneric: (String) -> Boolean): GroupSignals {
    val numbersDesc = chapters.map { floor(it.chapterNumber).toInt() }.distinct().sortedDescending()
    fun tokensOf(numbers: Set<Int>): List<String> = chapters
        .filter { floor(it.chapterNumber).toInt() in numbers }
        .flatMap { (it.scanlationGroup ?: "").split(",") }
        .map(normalize)
        .filter { it.length >= 3 && !isGeneric(it) }
        .distinct()
    val active = tokensOf(numbersDesc.take(2).toSet())
    val origin = tokensOf(numbersDesc.takeLast(3).toSet())
    return GroupSignals(
        activeTokens = active,
        originTokens = origin,
        consistentTokens = computeConsistentTokens(active, origin),
    )
}

private const val SUSPICIOUSLY_SHORT_PAGE_FLOOR = 6

/**
 * Skupinove tokeny (viz preferredGroupTokens/matchesPreferredGroup) pouzivaji fuzzy
 * `contains` obema smery - samotne obecne slovo jako "scans" by tak matchlo KAZDY zdroj
 * se stejnym obecnym slovem ve jmene (napr. kazdy "*-scans" zdroj), i kdyz jde o uplne
 * jinou prekladatelskou skupinu (nahlaseny bug). Delkovy filtr (>=3 znaky) tohle
 * nezachyti, protoze "scans"/"manga" uz maji 3+ znaku sami o sobe.
 */
private val GENERIC_GROUP_TOKENS = setOf(
    "scans", "scan", "manga", "manhwa", "manhua", "team", "group",
    "translations", "translation", "sub", "subs", "comics", "comic",
)

internal fun isGenericGroupToken(token: String): Boolean = token in GENERIC_GROUP_TOKENS

/** lowercase + jen alfanumericke znaky, aby "Asura Scans" a "Asura" vysly stejne. */
internal fun normalizeGroupToken(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

/** Strop na kontrolu kompletnosti kapitoly (viz resolveCompleteChapter) - stejny duvod jako
 * ReaderViewModel.CHAPTER_LOAD_TIMEOUT_MS (RetryInterceptor x CloudflareInterceptor umi viset
 * beze jakekoli vyjimky i pres minutu). Kratsi nez tam (45s) - u alternativnich kandidatu jde
 * jen o spekulativni kontrolu (appka ma vzdy fallback na puvodni bestMatch), ne o skutecne
 * cteni, na ktere uzivatel primo ceka. */
private const val FALLBACK_PAGE_CHECK_TIMEOUT_MS = 15_000L

/**
 * Kdyz je nainstalovany zdroj preferovane prekladatelske skupiny (Asura...), comick.art
 * mirror nesmi auto-otevrit hned po probe fazi 0 - pocka na soubezne bezici skupinovy
 * zdroj (faze 1 ted startuje od t=0 zaroven s probem, takze strop 8,5 s presne kryje
 * 8s per-source timeout skupiny). Navic jakmile dorazi prvni kandidat z faze 2 (rest),
 * vime ze faze 1 uz skoncila bez shody a mirror se otevre ihned bez cekani.
 */
private const val MIRROR_GROUP_GRACE_MS = 8_500L

/**
 * Jak dlouho platí zapamatovaná resoluce bez KONTROLY zdroje vůbec (uživatelský
 * požadavek "zapamatovat na pár dní, hledat znovu jen když přibyla kapitola") -
 * viz source_resolution. Po expiraci se nejede full sweep, jen levný refresh
 * zapamatovaného zdroje (ten resoluzi zase prodlouží, dokud zdroj funguje).
 */
internal const val RESOLUTION_FRESH_MS = 3L * 24 * 60 * 60 * 1000

/** Kapitola s min poctem stranek je podezrela z neuplnosti - viz nahlaseny bug (MangaK/The
 * Raider/kap.19: 5 stranek vs. 11-19 u sousednich). Zaporne/nulove hodnoty (getPageList
 * selhalo/prazdne) jsou taky podezrele. */
internal fun isSuspiciouslyShort(pageCount: Int): Boolean = pageCount < SUSPICIOUSLY_SHORT_PAGE_FLOOR

/**
 * JIYU-37: fallback/redirect nesmi vest na jinou volume jen proto, ze cislo kapitoly sedi.
 * Serie s per-volume numeraci (restart cislovani v kazdem svazku) maji vice kapitol tehoz
 * cisla - bez volume kontroly by redirect zapsany na volume 1/kap.5 mohl otevrit volume 2/kap.5.
 * Pravidlo: konflikt jen kdyz OBE volume jsou zname (non-null) a lisi se; chybejici volume
 * metadata znamenaji absenci dukazu, ne dukaz nekompatibility (scanlatory volume casto neuvadeji).
 * Normalizace: trim + lowercase, prazdny retezec = null.
 */
internal fun volumesCompatible(hostVolume: String?, candidateVolume: String?): Boolean {
    fun norm(v: String?): String? = v?.trim()?.lowercase()?.ifBlank { null }
    val h = norm(hostVolume)
    val c = norm(candidateVolume)
    return h == null || c == null || h == c
}

/** Ze seznamu uz OVERENYCH alternativ (kandidat, pocet stranek) vybere tu s nejvic strankami,
 * pokud prekonava jak puvodni pocet, tak minimalni prah - jinak null (puvodni kapitola je porad
 * nejlepsi dostupna moznost, i kdyz je kratka - napr. MangaK/kap.19, kde zadna alternativa
 * nemela vic). Pri shode poctu stranek zustava puvodni (>, ne >=). */
internal fun <T> pickBetterAlternative(originalPageCount: Int, alternatives: List<Pair<T, Int>>): T? =
    alternatives
        .filter { (_, count) -> count >= SUSPICIOUSLY_SHORT_PAGE_FLOOR && count > originalPageCount }
        .maxByOrNull { (_, count) -> count }
        ?.first

/**
 * Sdilene razeni kandidatu zdroje - shoda prekladatelske skupiny > comick.art mirror >
 * oblibeny > ma pozadovanou kapitolu > nejuplnejsi pokryti > nejblizsi kapitola.
 *
 * Skupinovy zdroj je PRVNI - uzivatelsky pozadavek: kdyz titul preklada skupina, jejiz
 * zdroj appka ma (Asura, Thunderscans, ...), cte se PRIMO u ni (vlastni web prekladatele
 * ma typicky lepsi kvalitu i rychlejsi vydavani nez aggregator mirror) a comick.art je
 * fallback pro pripad, ze skupinovy zdroj titul nema / nema cilovou kapitolu / je neuplny.
 * Proto tier-1 vyzaduje i hasRequestedChapter - skupinovy zdroj bez pozadovane kapitoly
 * propadne pod mirror, ktery ji ma (uzivatelsky fallback "kdyz tam chybi kapitola").
 *
 * "Oblibeny"/"shoda skupiny"/"mirror" bonus plati JEN kdyz je kandidat aspon skoro
 * kompletni (stejny prah jako [isCompleteEnoughForEarlyExit], zamerne sdileny - jedna
 * hranice "kompletnosti" v cele tride) - bez tehle podminky vyhral oblibeny/skupinovy
 * zdroj se 4 kapitolami ze 163 nad uplnym, jen neoblibenym zdrojem (nahlaseno uzivatelem:
 * early-exit ma tenhle strop uz drive, ale finalni razeni po dokoncenem hledani ho vubec
 * nepouzivalo). Kdyz ZADNY kandidat neni dost kompletni, bonusy vyjdou false pro vsechny
 * a razeni spadne na matchedChapterCount nize - stale se vybere nejlepsi dostupny.
 */
internal fun rankCandidates(
    candidates: List<ResolvedCandidate>,
    totalComicKChapters: Int,
    isPreferredGroup: (ResolvedCandidate) -> Boolean,
    comicKRange: ChapterRange? = null,
): List<ResolvedCandidate> {
    fun isCompleteEnough(c: ResolvedCandidate) =
        isCompleteEnoughForEarlyExit(c.matchedChapterCount, totalComicKChapters) &&
            coversChapterRange(c.minChapterNumber, c.maxChapterNumber, comicKRange)
    return candidates.sortedWith(
        // Zdroj preferovane prekladatelske skupiny PRVNI (viz doc vyse) - musi byt
        // kompletni A mit pozadovanou kapitolu, jinak je to jen "nejaky zdroj se
        // sedici jmenem" a mirror/agregator ho poradi nize.
        compareByDescending<ResolvedCandidate> { isPreferredGroup(it) && isCompleteEnough(it) && it.hasRequestedChapter }
            .thenByDescending { it.isDirectMirror && isCompleteEnough(it) }
            .thenByDescending { it.isFavorite && isCompleteEnough(it) }
            .thenByDescending { it.isAggregator && isCompleteEnough(it) && it.hasRequestedChapter }
            .thenByDescending { it.hasRequestedChapter }
            .thenByDescending { it.matchedChapterCount }
            .thenBy { it.nearestChapterDistance ?: Float.MAX_VALUE }
    )
}

@HiltViewModel
class SourceResolverViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val resolver: ComicKChapterResolver,
    private val repository: MangaRepository,
    private val sourceManager: SourceManager,
    private val settings: SettingsRepository,
    @param:ApplicationContext private val appContext: Context,
) : ViewModel() {

    private val chapterId: String = checkNotNull(savedStateHandle["chapterId"])
    val incognito: Boolean = savedStateHandle["incognito"] ?: false

    private var requestedChapterNumber: Float? = null

    // ID ComicK titulu (ne realneho zdroje, na ktery se to nakonec vyresi) - potreba pro
    // synchronizaci "precteno"/Pokracovat ve cteni zpet na ComicK entitu, viz selectCandidate.
    private var comicKMangaId: String? = null

    // Jmeno/jmena prekladatelske skupiny prave te kapitoly, kterou uzivatel otevrel v seznamu
    // (napr. "Asura" u radku "Ch.5 Asura") - normalizovano (lowercase, jen alfanumericke znaky)
    // pro fuzzy porovnani se jmeny nasich zdroju (viz matchesPreferredGroup). ComicK umi u jedne
    // kapitoly vracet i vic skupin najednou, oddelene carkou (ChapterEntity.scanlationGroup).
    private var preferredGroupTokens: List<String> = emptyList()

    // Od které do které kapitoly ComicK titul eviduje - zdroj s jen částí rozsahu se nebere jako "kompletní"
    // (viz coversChapterRange) a nevyhrává ani early-exit, ani bonusy za oblíbený zdroj / skupinu.
    private var comicKRange: ChapterRange? = null

    // Jakmile prijde dost dobry kandidat (viz collect nize), appka uz nemusi cekat na
    // zbytek desitek zdroju - zrusi zbyvajici hledani (searchJob) a rovnou otevre. Flag
    // hlida, aby se stejny vysledek nevybral 2x (jednou tady, jednou v onCompletion,
    // ktery po zruseni jobu taky jeste dobehne - viz onCompletion nize).
    private var searchJob: Job? = null
    private var hasAutoResolved = false

    // Odlozeny auto-vyber mirroru - viz MIRROR_GROUP_GRACE_MS. Bezva se jen, kdyz
    // dorazil mirror a zaroven existuje nainstalovany zdroj skupiny, co by se jeste
    // mohl najit ve sweepu.
    private var mirrorGraceJob: Job? = null

    // null = jeste nevime; podle nej se gateuje mirror early-exit i remembered-mirror fast path.
    private var groupSourceInstalled: Boolean? = null

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _comicKTitle = MutableStateFlow("")
    val comicKTitle: StateFlow<String> = _comicKTitle.asStateFlow()

    private val _candidates = MutableStateFlow<List<ResolvedCandidate>>(emptyList())
    val candidates: StateFlow<List<ResolvedCandidate>> = _candidates.asStateFlow()

    // Zdroje se prohledavaji soubezne a kazdy nalezeny kandidat se do seznamu prida hned,
    // ne az uplne vsechny dohledaji - viz ComicKChapterResolver.findCandidatesFlow. Tenhle
    // flag rika, jestli se jeste na pozadi hleda dal (drobny "Hledam dalsi zdroje..." radek
    // pod uz nalezenymi kandidaty), nezavisle na _loading (ten je jen pro uplne prvni spinner,
    // nez prijde vubec prvni vysledek).
    private val _searchingMore = MutableStateFlow(false)
    val searchingMore: StateFlow<Boolean> = _searchingMore.asStateFlow()

    private val _totalComicKChapters = MutableStateFlow(0)
    val totalComicKChapters: StateFlow<Int> = _totalComicKChapters.asStateFlow()

    private val _resolving = MutableStateFlow(false)
    val resolving: StateFlow<Boolean> = _resolving.asStateFlow()

    private val _openedChapterId = MutableStateFlow<String?>(null)
    val openedChapterId: StateFlow<String?> = _openedChapterId.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun clearError() { _error.value = null }

    init {
        searchJob = viewModelScope.launch {
            try {
                val chapter = repository.getChapter(chapterId)
                if (chapter == null) { _loading.value = false; return@launch }
                val manga = repository.getManga(chapter.mangaId)
                if (manga == null) { _loading.value = false; return@launch }
                _comicKTitle.value = manga.title
                comicKMangaId = manga.id
                requestedChapterNumber = chapter.chapterNumber

                // ComicK eviduje jednu kapitolu vícekrát, jednou za každou skupinu, co ji
                // přeložila - .size by tak počítal "3× Ch.890" jako 3, ne 1. floor() navíc
                // sjednocuje granularitu s ComicKChapterResolver.matchedChapterCount (některé
                // zdroje dělí jeden překlad na X, X.1, X.2 - bez floor() by šel poměr přes
                // 100 %, viz komentář tam).
                // Jen EN radky - kompletnost/rozsah/signaly se meri proti cislum,
                // ktera jdou skutecne otevrit v anglictine (viz strict gate v
                // selectCandidate; jinak by VN/PT-predbehnuty titul nafouknul
                // total i rozsah a kompletni EN zdroj selhal v thresholdu).
                val allComicKChapters = repository.getAllChapters(chapter.mangaId).englishOnlyChapters()
                _totalComicKChapters.value = allComicKChapters
                    .map { floor(it.chapterNumber).toInt() }.distinct().size

                // Preferované skupiny: porovnáme první 3 kapitoly a poslední 2 kapitoly —
                // kdo přeložil začátek (1.–3.) A zároveň poslední nebo předposlední kapitolu
                // (`consistentTokens`), drží s největší pravděpodobností celou sérii a dostane
                // výhradní přednost (bez ředění jednorázovou skupinou ze střední kapitoly).
                // Pokud žádná skupina nemá obojí, zkusí se aktivní/původní + skupina kapitoly
                // a při neúspěchu (nebo když skupinu nemáme) nastupují agregátory (Comix,
                // Weeb Central, MangaFire, ...).
                val signals = deriveGroupSignals(allComicKChapters, ::normalizeGroupToken, ::isGenericGroupToken)
                val openedChapterTokens = (chapter.scanlationGroup ?: "").split(",")
                    .map(::normalizeGroupToken)
                    .filter { it.length >= 3 && !isGenericGroupToken(it) }
                preferredGroupTokens = when {
                    // Shodná skupina na začátku (1.–3.) i na konci (poslední 2) -> výhradně ona.
                    signals.consistentTokens.isNotEmpty() -> signals.consistentTokens
                    // Potvrzená změna skupiny v průběhu série (např. jiná skupina až od kap. 30) ->
                    // nepreferovat dílčí skupinu a jít rovnou na agregátory se všemi kapitolami od 1.
                    signals.hasConfirmedGroupSwitch -> emptyList()
                    else -> (signals.preferredTokens + openedChapterTokens).distinct()
                }
                val numbers = allComicKChapters.map { it.chapterNumber }
                comicKRange = if (numbers.isEmpty()) null else ChapterRange(numbers.min(), numbers.max())

                // Fast path A: tahle kapitola uz byla drive vyresolvovana na konkretni
                // realnou kapitolu (fallbackChapterId) - otevrit ji rovnou, nula site.
                val linkedRaw = chapter.fallbackChapterId
                    ?.let { repository.getChapter(it) }
                if (linkedRaw != null && linkedRaw.sourceId == "comick") {
                    // Self-link comick->comick: takeIf nize ho vzdy jen preskocil, takze
                    // fast path selhaval pri kazdem otevreni a sweep bezel zbytecne
                    // dokola (audit #19). Link smazat a nechat normalni resoluci.
                    repository.setChapterFallbackTarget(chapterId, null)
                }
                val linked = linkedRaw?.takeIf { it.sourceId != "comick" }
                if (linked != null) {
                    if (abs(linked.chapterNumber - chapter.chapterNumber) < 0.01f) {
                        // Stejne ukotveni "Pokracovat" jako selectCandidate - otevrena
                        // ComicK kapitola se stane lastRead titulu.
                        repository.updateLastReadChapter(manga.id, chapterId)
                        _loading.value = false
                        _openedChapterId.value = linked.id
                        return@launch
                    }
                    // Otraveny link: starsi resolver linkoval i "nejblizsi" kapitolu,
                    // kdyz cilova na zdroji chybela (kap.62 -> kap.61) - a ten link
                    // pak selhal navzdy i po tom, co zdroj skutecnou kapitolu pridal
                    // (nahlaseny bug "nedostanu se za kap.61"). Link smazat a
                    // resolvovat znovu - samolecba bez nutnosti cistit DB rucne.
                    ErrorReporter.breadcrumb(
                        "resolver:staleFallback",
                        "comickCh=${chapter.chapterNumber} linked=${linked.chapterNumber} (${linked.sourceId}) - relinking",
                    )
                    repository.setChapterFallbackTarget(chapterId, null)
                }

                // Fast path B: titul ma zapamatovany realny zdroj z minuleho resolvovani
                // (resolvedMangaId) - refreshnout jen jeho seznam kapitol, overit cil i
                // aktualnost (nejnovetsi ComicK kapitola) a otevrit bez sweepu vsech zdroju.
                rememberedCandidate(manga, chapter.chapterNumber)?.let { candidate ->
                    // Stejny duvod jako early-exit v collect nize: auto-vyber bez kompletniho
                    // seznamu kandidatu - resolveCompleteChapter pak nezapisuje
                    // verifiedPageCount, dokud nemelo sanci zkusit zadnou alternativu.
                    hasAutoResolved = true
                    _loading.value = false
                    selectCandidate(candidate)
                    return@launch
                }

                _searchingMore.value = true
                val sweepStartMs = System.currentTimeMillis()
                resolver.findCandidatesFlow(
                    comicKMangaId = manga.id,
                    comicKMangaUrl = manga.url,
                    comicKTitle = manga.title,
                    comicKContentType = manga.contentType,
                    requestedChapterNumber = chapter.chapterNumber,
                    priorityGroupTokens = preferredGroupTokens,
                )
                    .onCompletion {
                        _searchingMore.value = false
                        // Uz vybrano drive (viz "early-exit" v collect nize, ktery searchJob
                        // zrusil) - onCompletion po zruseni jobu porad jeste dobehne (s
                        // CancellationException jako "cause"), ale znovu vybirat/otevirat netreba.
                        if (hasAutoResolved) return@onCompletion
                        // Odlozeny mirror-vyber (grace za existenci skupinoveho zdroje) zrusit -
                        // rozhoduje se tady a ted z kompletniho seznamu kandidatu.
                        mirrorGraceJob?.cancel()
                        // Trideni az na konci hledani, ne po kazdem prubeznem vysledku - uzivatelsky
                        // pozadavek: seznam by se jinak mohl prehazet pod prstem, kdyz uz si nekdo
                        // vybira, zatimco jeste hleda dal na pozadi.
                        //
                        // Priorita (vsechny urovne sestupne dulezite):
                        // 1. comick.art mirror (stejna DB jako ComicK, sdileny slug) -
                        //    uzivatelsky pozadavek: vychozi zdroj pro kazdy titul, kdyz ho ma
                        // 2. oblibeny zdroj
                        // 3. zdroj STEJNE prekladatelske skupiny, jako mela otevrena kapitola
                        //    (matchesPreferredGroup) - uzivatelsky pozadavek: kdyz napr. "Asura"
                        //    prekladala kapitolu, kterou chce cist, a appka Asuru mezi zdroji ma,
                        //    dat ji prednost pred jinym zdrojem, i kdyz ma o par kapitol vic
                        // 4. zdroj, ktery ma presne POZADOVANOU kapitolu
                        // 5. zdroj s nejuplnejsim pokrytim (nejvic kapitol celkem) - NENI to proste
                        //    "nejvic kapitol" samo o sobe (to by mohlo sahnout po zdroji, co uz davno
                        //    skoncil daleko pred cilem, nebo zacal az pozdeji), ale az po bodech 1-3
                        //    uz to jen odlisuje kompletni zdroj od neuplneho
                        // 6. nejmensi vzdalenost nejblizsi dostupne kapitoly od cile (kdyz ani jeden
                        //    kandidat pozadovanou kapitolu nema)
                        val sorted = rankedCandidates()
                        _candidates.value = sorted
                        // Zapamatovat kompletni seznam kandidatu - ctecka ho ukaze
                        // v prepinaci zdroju bez opakovaneho sweepu (uzivatelsky
                        // pozadavek "vsechny zdroje, kde kapitoly jsou"). Resoluce
                        // se tim označi za čerstvou (RESOLUTION_FRESH_MS).
                        comicKMangaId?.let { cid ->
                            upsertResolution(
                                comickMangaId = cid,
                                resolvedMangaId = sorted.firstOrNull()
                                    ?.let { repository.mangaId(it.source.id, it.manga.url) }
                                    ?: "",
                                resolvedLastChapter = sorted.firstOrNull()?.maxChapterNumber,
                                candidatesJson = if (sorted.isEmpty()) {
                                    com.haise.jiyu.data.repository.SourceResolutionCodec.EMPTY_RESULT
                                } else {
                                    com.haise.jiyu.data.repository.SourceResolutionCodec.encode(
                                        sorted.map { with(com.haise.jiyu.data.repository.SourceResolutionCodec) { it.toCached() } }
                                    )
                                },
                            )
                        }
                        // Uzivatelsky pozadavek: appka ma vzdycky sama vybrat a rovnou otevrit
                        // nejvhodnejsi zdroj podle poradi vyse - rucni seznam (SourceResolverScreen)
                        // se tak realne ukaze jen na kratky okamzik pred prekrytim "resolving"
                        // overlayem, pripadne vubec, kdyz zadny kandidat nebyl nalezen (viz
                        // candidates.isEmpty() stav v SourceResolverScreen).
                        sorted.firstOrNull()?.let {
                            // Flag proti dvojimu vyberu s odlozenym mirrorGraceJob - viz collect.
                            hasAutoResolved = true
                            selectCandidate(it)
                        }
                    }
                    .collect { candidate ->
                        _candidates.value = _candidates.value + candidate
                        // Prvni vysledek uz staci na to prestat ukazovat celoobrazovkovy
                        // spinner - dal se hleda na pozadi, viz _searchingMore.
                        _loading.value = false

                        // Early-exit: uzivatelsky pozadavek - kdyz dorazi zdroj, ktery je
                        // oblibeny NEBO stejne prekladatelske skupiny jako otevirana kapitola
                        // (Asura, Thunderscans, ...) A rovnou ma pozadovanou kapitolu, appka uz
                        // nema duvod cekat, az se prohledaji zbyvajici desitky zdroju - tohle je
                        // uz jasna volba (nejsilnejsi kriteria z razeni v onCompletion), takze
                        // rovnou otevre a zbytek hledani zrusi (viz searchJob).
                        //
                        // comick.art mirror tu muze early-exitnout JEN kdyz zadny skupinovy
                        // zdroj nenainstalovany neni - jinak probe faze 0 (mirror se hleda
                        // driv, nez sweep odstartuje) vyhrala vzdy a skupinovy zdroj se
                        // nikdy ani neprohledal (nahlaseny bug). V tom pripade se misto
                        // toho spusti odlozeny vyber - viz mirrorGraceJob nize.
                        val isCompleteCandidate =
                            candidate.hasRequestedChapter &&
                                isCompleteEnoughForEarlyExit(candidate.matchedChapterCount, _totalComicKChapters.value) &&
                                coversChapterRange(candidate.minChapterNumber, candidate.maxChapterNumber, comicKRange)
                        val mirrorMayEarlyExit = candidate.isDirectMirror && !hasInstalledGroupSource()
                        // Fáze 2b (agregátory — Comix, Weeb Central, MangaFire...) startuje až po
                        // dokončení fáze 0 (mirror), fáze 1 (skupina) i fáze 2a (oblíbené zdroje).
                        // Jakmile tedy dorazí kompletní agregátor, žádný zbývající zdroj ho už nemůže
                        // v rankCandidates porazit -> okamžitý early-exit bez čekání na desítky
                        // nesouvisejících scanlation webů (1–2 s místo 20–30 s).
                        val aggregatorMayEarlyExit = candidate.isAggregator && !candidate.isDirectMirror
                        if (!hasAutoResolved && mirrorGraceJob?.isActive == true &&
                            !candidate.isDirectMirror && !matchesPreferredGroup(candidate)
                        ) {
                            // Kandidát mimo mirror i preferovanou skupinu dorazil až z fáze 2 —
                            // fáze 1 (skupinové zdroje) už tedy skončila bez vyhovující shody.
                            // Kompletní mirror (tier 2) už porazí i oblíbené/agregátory, takže
                            // otevřeme nejlepšího seřazeného kandidáta okamžitě bez čekání na grace.
                            val best = rankedCandidates().firstOrNull { it.hasRequestedChapter }
                            if (best != null) {
                                hasAutoResolved = true
                                mirrorGraceJob?.cancel()
                                selectCandidate(best)
                                coroutineContext.job.cancel()
                            }
                        } else if (!hasAutoResolved && isCompleteCandidate &&
                            (candidate.isFavorite || matchesPreferredGroup(candidate) || mirrorMayEarlyExit || aggregatorMayEarlyExit)
                        ) {
                            hasAutoResolved = true
                            mirrorGraceJob?.cancel()
                            val best = rankedCandidates().firstOrNull { it.hasRequestedChapter } ?: candidate
                            selectCandidate(best)
                            coroutineContext.job.cancel()
                        } else if (!hasAutoResolved && candidate.isDirectMirror &&
                            isCompleteCandidate &&
                            hasInstalledGroupSource() && mirrorGraceJob == null
                        ) {
                            // Kompletni mirror dorazil, ale skupinovy zdroj jeste dobiha ve fazi 1
                            // (startoval od sweepStartMs soubezne s probem). Lhuta je jen
                            // zbyvajici okno do dokonceni 8s timeoutu faze 1.
                            val remainingGraceMs = (MIRROR_GROUP_GRACE_MS - (System.currentTimeMillis() - sweepStartMs))
                                .coerceIn(1_500L, MIRROR_GROUP_GRACE_MS)
                            mirrorGraceJob = viewModelScope.launch {
                                delay(remainingGraceMs)
                                if (hasAutoResolved) return@launch
                                val best = rankedCandidates().firstOrNull { it.hasRequestedChapter }
                                    ?: return@launch
                                hasAutoResolved = true
                                selectCandidate(best)
                                searchJob?.cancel()
                            }
                        }
                    }
            } catch (e: Exception) {
                e.report("resolver:findCandidates")
            } finally {
                _loading.value = false
                _searchingMore.value = false
            }
        }
    }

    /**
     * Fuzzy shoda: normalizovane jmeno zdroje obsahuje normalizovany token skupiny nebo naopak
     * (delsi retezec obvykle obsahuje kratsi - "asurascans" obsahuje "asura", ne naopak). Kratke
     * tokeny (< 3 znaky) i obecna slova (viz GENERIC_GROUP_TOKENS/isGenericGroupToken) uz
     * preferredGroupTokens vyfiltrovalo pri nastaveni, aby se predeslo falesnym shodam u
     * krakich/prilis obecnych jmen skupin.
     */
    private fun matchesPreferredGroup(candidate: ResolvedCandidate): Boolean =
        sourceNameMatchesPreferredGroup(candidate.source.name)

    private fun sourceNameMatchesPreferredGroup(sourceName: String): Boolean {
        if (preferredGroupTokens.isEmpty()) return false
        val normalized = normalizeGroupToken(sourceName)
        return normalized.isNotEmpty() &&
            preferredGroupTokens.any { token -> normalized.contains(token) || token.contains(normalized) }
    }

    /**
     * Je mezi zdroji appky aspon jeden, jehoz jmeno fuzzy-matchne preferovanou
     * skupinu? Uziva se pro:
     *  - mirror early-exit: kdyz skupinovy zdroj existuje, mirror pocka na sweep
     *    (jinak by probe faze 0 vyhral drive, nez se skupina vubec prohledala)
     *  - remembered-mirror fast path: zapamatovany comick.art nesmi obejit
     *    skupinovy zdroj napořad
     */
    private suspend fun hasInstalledGroupSource(): Boolean =
        groupSourceInstalled ?: (
            preferredGroupTokens.isNotEmpty() &&
                sourceManager.getAllForCrossSourceSearch().any { src ->
                    src.id != "comick" &&
                        src.id != ComicKArtSource.SOURCE_ID &&
                        src.includeInGlobalSearch &&
                        !src.isBroken &&
                        sourceNameMatchesPreferredGroup(src.name)
                }
            ).also { groupSourceInstalled = it }

    /**
     * Sdilene razeni kandidatu - viz [rankCandidates] pro poradi priorit a duvod, proc "oblibeny"/
     * "shoda skupiny" bonus vyzaduje i kompletnost. Pouziva se jak pro finalni serazeny seznam
     * pro uzivatele, tak pro vyber alternativ v [resolveCompleteChapter].
     */
    private fun rankedCandidates(): List<ResolvedCandidate> =
        rankCandidates(_candidates.value, _totalComicKChapters.value, ::matchesPreferredGroup, comicKRange)

    /**
     * Fast-path kandidát ze zapamatovaného reálného zdroje titulu ([MangaEntity.resolvedMangaId]).
     * Refreshne jeho seznam kapitol (tim zaroven overi, ze ma cilovou i nejnovetsi ComicK
     * kapitolu - viz [rememberedSourceUsable]) a vrati synteticky kandidat pro
     * [selectCandidate]; null = sweep se spusti normalne (neexistujici/mrtvy/nedostatecny
     * zdroj, sitovy vypadek - vse se hlasit neresi, plny sweep to vyresi sam).
     */
    private suspend fun rememberedCandidate(manga: MangaEntity, requested: Float): ResolvedCandidate? {
        val resolvedManga = manga.resolvedMangaId?.let { repository.getManga(it) } ?: return null
        if (resolvedManga.sourceId == "comick") return null
        // Zapamatovany MIRROR nesmi obejit skupinovy zdroj - uzivatelsky pozadavek:
        // vlastni web prekladatele (Asura...) ma prednost pred comick.art (viz
        // rankCandidates - skupina je tier 1). Kdyz skupinovy zdroj existuje,
        // nech probehnout normalni sweep (cache dela opakovane otevreni levne a
        // probe emituje mirror hned - early-exit/grace ho pridrzi az po
        // prohledani skupiny); az se absence skupiny potvrdi, vyhraje mirror a
        // znovu se zapamatuje.
        if (resolvedManga.sourceId == ComicKArtSource.SOURCE_ID && hasInstalledGroupSource()) return null
        val source = sourceManager.getById(resolvedManga.sourceId) ?: return null
        val smanga = resolvedManga.toSManga()

        // Cerstva resoluce (< RESOLUTION_FRESH_MS) a ComicK, co NEPRIBYL o kapitolu od
        // resolvovani (comicKMax <= comicKLastChapter zaznamu, s malou toleranci -
        // nahlaseny bug "hleda zdroje porad od znova"): puvodni podminka
        // "resolvedLastChapter >= comicKMax" temer vzdy selhala, protoze resolved
        // zdroj byva o 1-2 kapitoly ZA ComicKem (agreguje vsechny skupiny), i kdyz se
        // nic nezmenilo -> refresh na siti pri kazdem otevreni. Spravna otazka neni
        // "ma zdroj vsechno co ComicK", ale "zmenil se ComicK od posledni resoluce" -
        // dokud nepribyla kapitola, zapamatovany zdroj plati a kapitoly se ctou z DB
        // bez JEDINEHO sitoveho requestu.
        val resolution = repository.getSourceResolution(manga.id)
        val comicKMax = comicKRange?.last
        if (resolution != null &&
            System.currentTimeMillis() - resolution.resolvedAt < RESOLUTION_FRESH_MS &&
            (comicKMax == null || comicKMax <= resolution.comicKLastChapter + 0.01f)
        ) {
            val localNumbers = repository.getAllChapters(resolvedManga.id)
                .englishOnlyChapters()
                .map { it.chapterNumber }
            if (rememberedSourceUsable(localNumbers, requested, comicKRange)) {
                return rememberedToCandidate(source, smanga, localNumbers)
            }
            // Zaznam cerstvy, ale lokalni data cil nepokryvaji (divoky stav typu
            // castecne smazane kapitoly) - spadne do klasicke refresh cesty nize.
        }

        val chapters = try {
            repository.refreshChapters(resolvedManga.id, smanga)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("resolver:remembered:${source.id}")
            return null
        }
        // Stejny EN gate jako selectCandidate - zapamatovany mirror by jinak mohl
        // byt "usable" diky cizojazycne verzi cilove kapitoly.
        val enChapters = chapters.filter { isEnglishChapterLanguage(it.language) }
        if (!rememberedSourceUsable(enChapters.map { it.chapterNumber }, requested, comicKRange)) return null
        // Uspech = zdroj overen jako aktualni - zaznam resoluce prodlouzit/zalozit.
        // ResolvedLast drzi skutecne maximum zdroje pro detekci "pribyla kapitola".
        upsertResolution(manga.id, resolvedManga.id, enChapters.maxOfOrNull { it.chapterNumber })
        return rememberedToCandidate(source, smanga, enChapters.map { it.chapterNumber })
    }

    /** Synteticky kandidat pro [selectCandidate] z overeneho zapamatovaneho zdroje. */
    private suspend fun rememberedToCandidate(
        source: com.haise.jiyu.source.MangaSource,
        smanga: SManga,
        chapterNumbers: List<Float>,
    ) = ResolvedCandidate(
        source = source,
        manga = smanga,
        matchedChapterCount = chapterNumbers.map { floor(it).toInt() }.distinct().size,
        hasRequestedChapter = true,
        isFavorite = source.id in settings.favoriteSourceIds.first(),
        nearestChapterDistance = 0f,
        minChapterNumber = chapterNumbers.minOrNull(),
        maxChapterNumber = chapterNumbers.maxOrNull(),
        isDirectMirror = source.id == ComicKArtSource.SOURCE_ID,
        isAggregator = source.isAggregator || source.id in ComicKChapterResolver.PRIMARY_AGGREGATOR_IDS,
        chaptersAlreadyInDb = true,
    )

    /** Zapise/obnovi source_resolution zaznam po uspesnem resolvovani/validaci. */
    private suspend fun upsertResolution(
        comickMangaId: String,
        resolvedMangaId: String,
        resolvedLastChapter: Float?,
        candidatesJson: String? = null,
    ) {
        val existing = repository.getSourceResolution(comickMangaId)
        repository.upsertSourceResolution(
            com.haise.jiyu.data.db.entity.SourceResolutionEntity(
                comickMangaId = comickMangaId,
                resolvedMangaId = resolvedMangaId,
                // "" (blank) = kandidatsky sweep pro tenhle titul jeste nikdy
                // nedobehl az do zapsani (resoluce vznikla fast-pathem);
                // EMPTY_RESULT ("none") = sweep probehl a nic nenasel. Ctecka
                // podle toho pozna, jestli ma pri otevreni sheetu doskenovat -
                // "none" drzi, "" (a dvojznacne "[]" ze starsich verzi) sweepne.
                candidatesJson = candidatesJson ?: existing?.candidatesJson ?: "",
                comicKLastChapter = comicKRange?.last ?: existing?.comicKLastChapter ?: 0f,
                resolvedLastChapter = resolvedLastChapter
                    ?: existing?.resolvedLastChapter ?: 0f,
                resolvedAt = System.currentTimeMillis(),
            )
        )
    }

    /** Rekonstrukce SManga z entity zapamatovaneho zdroje. Upsert (openPreview) null/blank
     *  hodnoty nikdy neprepisuje bohatsi ulozena metadata, takze staci pole, co entity nese. */
    private fun MangaEntity.toSManga() = SManga(
        sourceId = sourceId,
        url = url,
        title = title,
        coverUrl = coverUrl,
        description = description,
        status = status,
        author = author,
        artist = artist,
        genres = genres.split(",").filter { it.isNotBlank() },
        year = year,
        contentType = contentType,
        demographic = demographic,
        translationCompleted = translationCompleted,
        hasAnime = hasAnime,
        finalChapter = finalChapter,
        rating = rating,
        followCount = followCount,
        rank = rank,
    )

    /**
     * Připraví entitu a kapitoly kandidáta v Room bez zbytečného síťového re-fetche:
     *  - zapamatovaný zdroj (`chaptersAlreadyInDb = true`): nulová síť (`registerPreview`),
     *  - čerstvý kandidát ze sweepu (`prefetchedChapters`): nulová síť (`seedPreview`),
     *  - fallback (např. prázdná DB nebo ručně sestavený kandidát): klasický `openPreview`.
     */
    private suspend fun prepareCandidateManga(candidate: ResolvedCandidate): Pair<String, List<ChapterEntity>> {
        if (candidate.chaptersAlreadyInDb) {
            val id = repository.registerPreview(candidate.manga)
            val existing = repository.getAllChapters(id)
            if (existing.isNotEmpty()) return id to existing
        }
        val prefetched = candidate.prefetchedChapters
        if (!prefetched.isNullOrEmpty()) {
            val id = repository.seedPreview(candidate.manga, prefetched)
            val seeded = repository.getAllChapters(id)
            if (seeded.isNotEmpty()) return id to seeded
        }
        val id = repository.openPreview(candidate.manga)
        return id to repository.getAllChapters(id)
    }

    fun selectCandidate(candidate: ResolvedCandidate) {
        val target = requestedChapterNumber ?: return
        _resolving.value = true
        viewModelScope.launch {
            try {
                // Otevrit PRESNE cilovou kapitolu na zvolenem kandidatovi; kdyz ji
                // nema, zkusit dalsi kandidaty, co hasRequestedChapter hlasi (muze
                // se stat pri auto-vyberu sorted.first(), kdyz nejlepe hodnoceny
                // zdroj pozadovanou kapitolu zatim nema).
                var active = candidate
                var (mangaId, resolvedChapters) = prepareCandidateManga(active)
                var bestMatch = resolvedChapters.englishOnlyChapters()
                    .firstOrNull { abs(it.chapterNumber - target) < 0.01f }
                if (bestMatch == null) {
                    val alt = rankedCandidates().firstOrNull {
                        it.hasRequestedChapter && it.source.id != active.source.id
                    }
                    if (alt != null) {
                        active = alt
                        val prepared = prepareCandidateManga(alt)
                        mangaId = prepared.first
                        resolvedChapters = prepared.second
                        bestMatch = resolvedChapters.englishOnlyChapters()
                            .firstOrNull { abs(it.chapterNumber - target) < 0.01f }
                    }
                }
                // Cilova kapitola se vybira JEN z EN radku - comick.art mirror
                // nese vsechny jazyky a cisty minByOrNull podle cisla mohl otevrit
                // vietnamskou/cizojazycnou verzi tehoz cisla (nahlaseny bug u
                // "Coffee wo Shizuka ni"). Null jazyk projde - zdroj jazyk
                // nerozlisuje (EN zdroje uz jsou filtrovane ve sweepu).
                // PRESNA shoda (abs < 0.01), ne "nejblizsi" - minByOrNull driv
                // otevrel kap.61 pri pozadavku na 62, kdyz ji zdroj jeste nemel,
                // a setChapterFallbackTarget pak natrvalo nalinkoval Comick radek
                // kap.62 na kap.61 - odkud se uzivatel nemohl dostat ani rucne
                // (nahlaseny bug "nedostanu se za kap.61").
                if (bestMatch == null) {
                    val existsInAnotherLanguage = resolvedChapters.any { abs(it.chapterNumber - target) < 0.01f }
                    _error.value = appContext.getString(
                        if (existsInAnotherLanguage) R.string.resolver_chapter_not_in_english
                        else R.string.resolver_chapter_missing_after_select
                    )
                } else {
                    val finalChapter = resolveCompleteChapter(active, bestMatch, target)
                    // Realny zdroj (ktery appka jen tise pouziva na pozadi) se do knihovny
                    // NEPRIDAVA (viz MangaRepository.openPreview) - proto se postup cteni musi
                    // dostat zpet na SKUTECNY ComicK titul (ten uzivatel ma v knihovne), jinak by
                    // "Pokracovat ve cteni" i procenta na detailu titulu zustaly navzdy na 0 % i
                    // po precteni desitek kapitol - viz observeContinueReading (vyzaduje
                    // inLibrary = 1, ktere ComicK entita ma, ale resolvnuty realny zdroj nikdy).
                    //
                    // Nikdy tu NEOZNACUJEME kapitolu jako prectenou (drive read=true uz pri
                    // vyberu zdroje - kapitola se pocitala jako prectena hned po otevreni, i
                    // kdyz ji uzivatel zavrel na prvni strance; nahlaseny bug "jedna stranka =
                    // 100 %"). Misto toho ComicK kapitolu prelinkujeme na resolved kapitolu
                    // (fallbackChapterId) a skutecny postup/read na ni propaguje ctecka az
                    // pri cteni (viz ReaderViewModel.processPageProgress ->
                    // propagateReadProgressToLinkedChapters). updateLastReadChapter jen ukotvi
                    // "Pokracovat ve cteni" na tuto ComicK kapitolu.
                    val comicKId = comicKMangaId
                    if (comicKId != null) {
                        repository.setChapterFallbackTarget(chapterId, finalChapter.id)
                        repository.updateLastReadChapter(comicKId, chapterId)
                        // Zapamatovat zdroj, na kterem se skutecne cte (i kdyz
                        // resolveCompleteChapter presmerovalo na jineho kandidata) -
                        // pristi otevreni kapitoly titulu ho zkusi prvni misto sweepu.
                        repository.setResolvedManga(comicKId, finalChapter.mangaId)
                        // Zaznam resoluce - vitez muze byt jiny nez prvni kandidat
                        // sweepu (ruční výběr / resolveCompleteChapter přesměrování).
                        // resolvedLast drzime jen kdyz zname kapitoly finalniho
                        // zdroje (pri presmerovani na jineho kandidata nechame
                        // predchozi namerenou hodnotu).
                        val finalMax = if (finalChapter.mangaId == mangaId) {
                            resolvedChapters.englishOnlyChapters().maxOfOrNull { it.chapterNumber }
                        } else null
                        upsertResolution(comicKId, finalChapter.mangaId, finalMax)
                    }
                    _openedChapterId.value = finalChapter.id
                }
            } catch (e: Exception) {
                e.report("resolver:selectCandidate")
                _error.value = e.toFriendlyMessage()
            } finally {
                _resolving.value = false
            }
        }
    }

    /**
     * Zkontroluje, jestli ma [bestMatch] podezrele malo stranek (viz [isSuspiciouslyShort]), a
     * pokud ano, tise zkusi az 3 dalsi jiz nalezene kandidaty (viz [rankedCandidates]) - kdyz
     * nejaky ma vic stranek, appka na nej kapitolu presmeruje. Vysledek se trvale zapise (viz
     * ChapterEntity.verifiedPageCount/fallbackChapterId), takze se pri pristim otevreni teto
     * kapitoly cely tenhle proces preskoci (viz prvni vetev nize).
     */
    private suspend fun resolveCompleteChapter(candidate: ResolvedCandidate, bestMatch: ChapterEntity, target: Float): ChapterEntity {
        // Uz drive overeno - bud zustava, nebo presmerovat na drive nalezenou nahradu.
        if (bestMatch.verifiedPageCount != null) {
            val redirectId = bestMatch.fallbackChapterId
            if (redirectId != null) {
                // Revalidace presne shody - redirect drive zapsany na "nejblizsi"
                // kapitolu jineho cisla by se vracel navzdy, i kdyz skutecna cilova
                // kapitola existuje (audit #20). Spatny link smazat, dal bestMatch.
                repository.getChapter(redirectId)
                    ?.takeIf { abs(it.chapterNumber - target) < 0.01f && volumesCompatible(bestMatch.volume, it.volume) }
                    ?.let { return it }
                repository.setChapterFallbackTarget(bestMatch.id, null)
            }
            return bestMatch
        }

        // Skutecny pocet stranek puvodniho kandidata.
        val originalPages = try {
            kotlinx.coroutines.withTimeoutOrNull(FALLBACK_PAGE_CHECK_TIMEOUT_MS) {
                repository.getChapterPages(bestMatch.sourceId, bestMatch.url, candidate.manga.url)
            }
        } catch (e: Exception) {
            e.report("resolver:fallback:originalPages")
            null
        }
        if (originalPages == null) return bestMatch // network selhal/timeout - kontrola se proste neprovede, dnesni chovani

        // V poradku - zapamatovat a skoncit.
        if (!isSuspiciouslyShort(originalPages.size)) {
            repository.setVerifiedPageCount(bestMatch.id, originalPages.size, isFallback = false)
            return bestMatch
        }

        // Podezrele kratka - zkusit az 3 dalsi jiz nalezene kandidaty SOUBEZNE (driv sekvencne az 45 s).
        val alternatives = rankedCandidates().filter { it.hasRequestedChapter && it.source.id != candidate.source.id }.take(3)
        val checked = coroutineScope {
            alternatives.map { alt ->
                async {
                    try {
                        kotlinx.coroutines.withTimeoutOrNull(FALLBACK_PAGE_CHECK_TIMEOUT_MS) {
                            val (_, altChapters) = prepareCandidateManga(alt)
                            val altChapter = altChapters.firstOrNull {
                                abs(it.chapterNumber - target) < 0.01f && isEnglishChapterLanguage(it.language) &&
                                    volumesCompatible(bestMatch.volume, it.volume)
                            } ?: return@withTimeoutOrNull null
                            val altPages = repository.getChapterPages(altChapter.sourceId, altChapter.url, alt.manga.url)
                            altChapter to altPages.size
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        e.report("resolver:fallback:altPages:${alt.source.id}")
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

        // Vybrat nejlepsi (nebo zustat u puvodni).
        val better = pickBetterAlternative(originalPages.size, checked)
        return if (better == null) {
            // Na early-exit ceste (viz init{} - "hasAutoResolved") se hledani zrusi driv, nez
            // stihne najit dalsi kandidaty - kdyz checked zustalo prazdne, nevime jeste, jestli
            // opravdu neni lepsi zdroj, jen ze se zadny nestihl zkusit. Nezapisovat verifiedPageCount
            // v tomhle konkretnim pripade, aby se kontrola priste (az uz bude _candidates bohatsi)
            // zopakovala - jinak by early-exit cesta (nejcastejsi) tenhle fallback temer vzdy proste
            // vypla natrvalo hned pri prvnim pokusu (nalezeno finalnim whole-branch review).
            if (!(hasAutoResolved && checked.isEmpty())) {
                repository.setVerifiedPageCount(bestMatch.id, originalPages.size, isFallback = false)
            }
            bestMatch
        } else {
            repository.setVerifiedPageCount(bestMatch.id, originalPages.size, isFallback = false, fallbackChapterId = better.id)
            val betterPageCount = checked.first { it.first.id == better.id }.second
            repository.setVerifiedPageCount(better.id, betterPageCount, isFallback = true)
            better
        }
    }
}
