package com.haise.jiyu.source.comick

import com.haise.jiyu.data.repository.isEnglishChapterLanguage
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.isSameContentGroup
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.util.normalizeMangaTitle
import com.haise.jiyu.util.report
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.floor

/** Jeden nalezený reálný zdroj, který ComicK titul také má. */
data class ResolvedCandidate(
    val source: MangaSource,
    val manga: SManga,
    val matchedChapterCount: Int,
    val hasRequestedChapter: Boolean,
    val isFavorite: Boolean,
    // Vzdalenost nejblizsiho dostupneho cisla kapitoly od pozadovaneho - null, kdyz
    // se pozadovane cislo vubec neresi (requestedChapterNumber == null). Bez tohohle
    // by automaticky vyber (viz SourceResolverViewModel) mohl sahnout po zdroji s
    // nejvic kapitolami celkem, i kdyz uz preklad davno skoncil daleko pred cilem
    // (nebo teprve zacal az od nejake pozdejsi kapitoly) - "nejvic kapitol" totiz
    // nerika nic o tom, KDE presne ty kapitoly jsou.
    val nearestChapterDistance: Float? = null,
    /** Nejnižší a nejvyšší číslo kapitoly, kterou zdroj u titulu má - null = neznámé. Z rozsahu se pozná zdroj, který
     * má jen pár kapitol (nebo jen začátek/konec), i když je jeho počet kapitol "dost velký". */
    val minChapterNumber: Float? = null,
    val maxChapterNumber: Float? = null,
    /** Kandidát nalezený deterministickým probe stejného slugu na comick.art mirroru
     * (ne fuzzy hledáním názvu) - sdílený slug = potvrzeně stejná série. Mirror nese
     * stejné skupinové verze jako ComicK, proto pro early-exit stačí kvalitní brány
     * (požadovaná kapitola + kompletnost + rozsah) bez podmínky oblíbený/skupina. */
    val isDirectMirror: Boolean = false,
    /** true = obecný multi-group agregátor (Comix, Weeb Central, MangaFire, MangaDex, ...).
     * Pokud pro titul nemáme zdroj překladatelské skupiny ani oblíbený zdroj, kompletní
     * agregátor vyhraje okamžitý early-exit před prohledáváním desítek nesouvisejících scanlací. */
    val isAggregator: Boolean = false,
    /** Už stažený seznam kapitol ze sweepu/probu - `SourceResolverViewModel` je přes
     * `MangaRepository.seedPreview` zapíše rovnou do DB bez druhého síťového `getChapterList`. */
    val prefetchedChapters: List<SChapter>? = null,
    /** true = kapitoly zapamatovaného zdroje už jsou v Room DB (fast-path bez sítě). */
    val chaptersAlreadyInDb: Boolean = false,
)

/**
 * Křížové vyhledání skutečného, čitelného zdroje pro ComicK titul (ComicK sám
 * jen katalogizuje, reálné stránky kapitol nikdy neposkytuje - viz design doc
 * "Sub-projekt 3"). Zužuje kandidáty podle typu obsahu, hledá živě paralelně,
 * porovnává normalizovaný název a cachuje výsledek na úrovni titulu (jen
 * v paměti, po dobu běhu appky - viz design doc "Cache rozsah").
 */
@Singleton
class ComicKChapterResolver @Inject constructor(
    private val sourceManager: SourceManager,
    private val settings: SettingsRepository,
    private val comicKSource: ComicKSource,
) {
    private data class CachedCandidate(
        val source: MangaSource,
        val manga: SManga,
        val chapters: List<SChapter>,
        val isDirectMirror: Boolean = false,
    )

    /**
     * Položka cache s časem vzniku - potřebné pro TTL negativních výsledků (SRC-4).
     * [complete] = sweep doběhl do konce (JIYU-14): částečný seznam z early-exit cancelu
     * je sice reálný, ale NESMÍ platit session-long - později prohledané zdroje (v sweep
     * pořadí) by se nikdy neobjevily, takže potenciálně kvalitnější zdroj zůstal navždy
     * blokován. Částečný záznam má vlastní kratší TTL, po kterém se sweep zkusí znovu.
     */
    private class CacheEntry(val candidates: List<CachedCandidate>, val createdAtMs: Long, val complete: Boolean)

    // Ohranicena LRU cache - appka za dobu behu muze projit desitky/stovky ComicK titulu, bez
    // stropu by mapa rostla neomezene po celou dobu behu procesu (stejny audit nalez jako
    // ThrottleInterceptor.semaphores v AppModule.kt). Schvalne NE android.util.LruCache - ten
    // je v lokalnich JVM unit testech jen stub (isReturnDefaultValues v build.gradle.kts z nej
    // dela tichy no-op), coz by rozbilo testy, ktere cachovani primo overuji (viz
    // ComicKChapterResolverTest). LinkedHashMap s access-order=true + removeEldestEntry je
    // stejna LRU sémantika, ale čistý JDK, funguje shodně v testu i za běhu appky.
    private val cache = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>): Boolean =
                size > MAX_CACHED_TITLES
        },
    )

    /**
     * JIYU-14: sdílení in-flight dotazů - dva souběžné resolve stejného titulu (např. auto-open
     * + uživatel klikl na resolver) dřív spustily dva identické ~8-16 s sweepy paralelně a oba
     * plnily síť. Striped locks: 16 zámků podle hashe klíče - kolize jen zřídka serializuje
     * nesouvisející tituly, růst mapy mutexů je ohraničený konstantou. Čekající caller po
     * uvolnění zámku znovu čte cache a typicky ji najde plnou - sweep se nespustí dvakrát.
     */
    private val inflightLocks = Array(16) { kotlinx.coroutines.sync.Mutex() }
    private fun inflightLockFor(key: String) = inflightLocks[(key.hashCode() and Int.MAX_VALUE) % inflightLocks.size]

    /** Čas se v testech nahrazuje (simulace vypršení negativní cache). */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /**
     * Vrátí už stažený seznam kapitol z paměťové cache pro kombinaci `(comicKMangaId, sourceId)`,
     * pokud je záznam ještě platný — čtečka při přepnutí zdroje pak nemusí znovu stahovat celý
     * chapter list ze sítě.
     */
    fun getCachedChapters(comicKMangaId: String, sourceId: String): List<SChapter>? {
        val cached = cache.get(comicKMangaId) ?: return null
        val ttl = when {
            cached.candidates.isEmpty() -> NEGATIVE_CACHE_TTL_MS
            cached.complete -> Long.MAX_VALUE
            else -> PARTIAL_CACHE_TTL_MS
        }
        if (nowMs() - cached.createdAtMs >= ttl) return null
        return cached.candidates.firstOrNull { it.source.id == sourceId }?.chapters?.takeIf { it.isNotEmpty() }
    }

    /**
     * Stejné jako dřívější `findCandidates`, jen misto cekani na uplne vsechny zdroje najednou
     * (awaitAll) emituje kazdeho kandidata hned, jak ho najde - viz [searchAndFetchStreaming].
     * Cachovany vysledek (druhe a dalsi otevreni stejneho titulu) se posle vsechen naraz, tam
     * uz neni na co cekat.
     *
     * @param comicKMangaId klíč pro cache (Room id ComicK manga entity)
     * @param comicKMangaUrl url ComicK manga entity - použije se pro dotažení alternativních
     *   názvů a content_rating (viz [ComicKSource.getTitleInfo]), protože `comicKTitle` sám
     *   o sobě často nesedí s tím, jak titul jmenují ostatní zdroje (viz [searchAndFetchStreaming]).
     * @param requestedChapterNumber null = zajímá nás jen "existuje vůbec zdroj", jinak
     *   se navíc spočítá [ResolvedCandidate.hasRequestedChapter] pro tohle konkrétní číslo.
     */
    fun findCandidatesFlow(
        comicKMangaId: String,
        comicKMangaUrl: String,
        comicKTitle: String,
        comicKContentType: String,
        requestedChapterNumber: Float?,
        priorityGroupTokens: List<String> = emptyList(),
    ): Flow<ResolvedCandidate> = channelFlow {
        val favorites = settings.favoriteSourceIds.first()
        cache.get(comicKMangaId)?.let { cached ->
            // TTL podle stavu zaznamu (JIYU-14):
            // - pozitivni COMPLETE: session-long (sweep dobehl, nic lepsiho se neziska),
            // - pozitivni PARTIAL: kratsi TTL - zaznam vznikl early-exit cancelem, pozdeji
            //   prohledane zdroje se nikdy nezviditelnily a mohou byt kvalitnejsi,
            // - negativni (prazdny): nejkratsi TTL (SRC-4) - transientni vypadek nesmi
            //   blokovat titul jako "zadny zdroj to nema".
            val ttl = when {
                cached.candidates.isEmpty() -> NEGATIVE_CACHE_TTL_MS
                cached.complete -> Long.MAX_VALUE
                else -> PARTIAL_CACHE_TTL_MS
            }
            if (nowMs() - cached.createdAtMs < ttl) {
                cached.candidates.forEach { send(toResolvedCandidate(it, favorites, requestedChapterNumber)) }
                return@channelFlow
            }
            cache.remove(comicKMangaId)
        }
        inflightLockFor(comicKMangaId).withLock {
        // Re-check pod zámkem (JIYU-14 in-flight sdílení): souběžný caller, který čekal na
        // zámek, tu typicky najde právě doplněnou cache a sweep se nespustí podruhé.
        cache.get(comicKMangaId)?.let { cached ->
            val ttl = when {
                cached.candidates.isEmpty() -> NEGATIVE_CACHE_TTL_MS
                cached.complete -> Long.MAX_VALUE
                else -> PARTIAL_CACHE_TTL_MS
            }
            if (nowMs() - cached.createdAtMs < ttl) {
                cached.candidates.forEach { send(toResolvedCandidate(it, favorites, requestedChapterNumber)) }
                return@channelFlow
            }
            cache.remove(comicKMangaId)
        }
        val found = java.util.Collections.synchronizedList(mutableListOf<CachedCandidate>())
        try {
            searchAndFetchStreaming(comicKMangaUrl, comicKTitle, comicKContentType, priorityGroupTokens, favorites) { candidate ->
            // Dedupe podle source.id: comick.art muze prijit dvakrat - z probe faze 0
            // (slug, isDirectMirror) i z bezneho sweepu (title-search, kdyz mirror ma
            // titul pod jinym slugem). Prvni emise vyhrava a je to vzdy probe -
            // sweep (faze 2) se pousti az po probeJob.join(), viz searchAndFetchStreamingInternal.
            val isNew = synchronized(found) {
                if (found.none { it.source.id == candidate.source.id }) {
                    found.add(candidate)
                    true
                } else false
            }
            if (isNew) send(toResolvedCandidate(candidate, favorites, requestedChapterNumber))
            }
        } catch (e: CancellationException) {
            // Early-exit zrusi sweep uprostred (searchJob?.cancel v resolveru) - bez
            // tohohle catch se posbirani kandidati zahodi a dalsi otevreni plati
            // ~8-16 s sweep znovu (audit #14). Cachujeme jen NEPRAZDNY dilci vysledek:
            // overeni kandidati jsou realni; prazdny `found` pri cancelu neni dukazem
            // negativniho vysledku (sweep nemusel dobehnout ani k prvnimu zdroji).
            if (found.isNotEmpty()) cache.put(comicKMangaId, CacheEntry(found.toList(), nowMs(), complete = false))
            throw e
        }
        // I prazdny vysledek se cachuje (negativni cache) - bez tohohle drahe cross-source
        // hledani přes VŠECHNY zdroje probíhalo znovu při každém otevření titulu bez shody,
        // ne jen jednou (audit nalez). Negativni polozka ale ma TTL, viz cteni vyse.
        cache.put(comicKMangaId, CacheEntry(found.toList(), nowMs(), complete = true))
        }
    }

    private fun toResolvedCandidate(c: CachedCandidate, favorites: Set<String>, requestedChapterNumber: Float?): ResolvedCandidate {
        // floor(), ne primy distinct(chapterNumber): nektere zdroje (napr. MangaPark) delci
        // jeden "logicky" preklad na vic zapisu s cisly X, X.1, X.2 - bez floor() by to
        // v pomeru vypadalo jako "242/209 kapitol" (vic nez 100 %), overeno zive na
        // MangaPark API pro Solo Leveling. floor() je stejna transformace jako u
        // SourceResolverViewModel.totalComicKChapters, takze pomer zustava srovnatelny.
        //
        // Statistiky se pocitaji JEN z EN radku - comick.art mirror nese vsechny
        // jazyky a cizojazycna verze cilove kapitoly by jinak ohlasila
        // hasRequestedChapter=true (early-exit/auto-open na necitlivy jazyk -
        // nahlaseny bug u "Coffee wo Shizuka ni") a nafoukla kompletnost.
        val enChapters = c.chapters.filter { isEnglishChapterLanguage(it.language) }
        return ResolvedCandidate(
            source = c.source,
            manga = c.manga,
            matchedChapterCount = enChapters.map { floor(it.chapterNumber).toInt() }.distinct().size,
            hasRequestedChapter = requestedChapterNumber == null ||
                enChapters.any { abs(it.chapterNumber - requestedChapterNumber) < 0.01f },
            isFavorite = c.source.id in favorites,
            nearestChapterDistance = requestedChapterNumber?.let { target ->
                enChapters.minOfOrNull { abs(it.chapterNumber - target) }
            },
            minChapterNumber = enChapters.minOfOrNull { it.chapterNumber },
            maxChapterNumber = enChapters.maxOfOrNull { it.chapterNumber },
            isDirectMirror = c.isDirectMirror,
            isAggregator = isAggregatorSource(c.source),
            prefetchedChapters = c.chapters,
        )
    }

    /**
     * `comicKTitle` je jen JEDEN z ComicK titulu md_titles - u řady titulů to není ten, pod
     * kterým ho eviduje většina ostatních zdrojů (např. ComicK primárně eviduje Solo Leveling
     * pod "I am the only the one who levels up", "Solo Leveling" je md_titles položka s
     * `is_default: true`). Bez alternativních názvů by přesná shoda selhala úplně, i když
     * reálný zdroj existuje. Dotažení alt. názvů (+ content_rating, viz níže) je jen jeden
     * extra request navíc (ne za zdroj), a pokud selže, spadneme zpátky na `comicKTitle`
     * samotný a titul se pro jistotu bere jako POTENCIÁLNĚ adult (viz `titleInfoFetchFailed`
     * níže) - opačný předpoklad by transientní výpadek requestu proměnil v trvalé tiché
     * vynechání adult zdrojů.
     *
     * `onFound` se voláva souběžně z více zdrojů najednou (semafor pouští až 5 zaráz) - volající
     * ([findCandidatesFlow] přes `channelFlow.send`) musí umět bezpečně přijímat souběžná volání.
     */
    private suspend fun searchAndFetchStreaming(
        comicKMangaUrl: String,
        comicKTitle: String,
        comicKContentType: String,
        priorityGroupTokens: List<String>,
        favorites: Set<String>,
        onFound: suspend (CachedCandidate) -> Unit,
    ) {
        // Hromadne prohledavani desitek zdroju najednou nema interaktivni Cloudflare vyzvu
        // prekazet uzivateli dialogem od zdroje, ktery zrovna nehleda - zdroj, co potrebuje
        // skutecnou CAPTCHU, se proste preskoci jako nedostupny pro tenhle pokus. Potlaceni
        // je scope-bound na korutinu sweepu (InteractiveChallengePolicy ThreadLocal) -
        // soubezne prime prochazeni zdroje uzivatelem ve foregroundu tim neni nikdy
        // dotceno (driv globalni flag, audit SRC-2).
        InteractiveChallengePolicy.suppressed {
            searchAndFetchStreamingInternal(comicKMangaUrl, comicKTitle, comicKContentType, priorityGroupTokens, favorites, onFound)
        }
    }

    private suspend fun searchAndFetchStreamingInternal(
        comicKMangaUrl: String,
        comicKTitle: String,
        comicKContentType: String,
        priorityGroupTokens: List<String>,
        favorites: Set<String>,
        onFound: suspend (CachedCandidate) -> Unit,
    ) = coroutineScope {
        val semaphore = Semaphore(SWEEP_CONCURRENCY)
        // Fáze 0: přímý slug-probe comick.art mirroru - běží hned od t=0 souběžně s
        // getTitleInfo. Pokud existují preferované skupinové zdroje (fáze 1 - např. Asura),
        // rozběhnou se HNED po titleInfo paralelně s probeJob (nečekají až 5 s na pomalý
        // mirror, když skupina stejně vyhrává tier-1). Fáze 2 (rest) startuje až po dokončení
        // OBOU (probeJob + priority), takže bez nainstalované skupiny mirror stále vyhraje
        // early-exit ještě před rozjetím zbytku zdrojů a dedupe comick.art vždy vyhraje probe.
        val probeJob = launch {
            probeComicKArtMirror(comicKMangaUrl, comicKTitle, comicKContentType, onFound)
        }
        var titleInfoFetchFailed = false
        val titleInfo = try {
            comicKSource.getTitleInfo(comicKMangaUrl)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("comick:resolver:titleInfo")
            titleInfoFetchFailed = true
            ComicKTitleInfo(alternateTitles = emptyList(), contentRating = null)
        }
        val alternateTitles = titleInfo.alternateTitles
        // Selhani requestu neznamena, ze titul NENI adult - jen ze to nevime. Radeji
        // prohledat i adult zdroje navic (levne - presna shoda nazvu je stejne odfiltruje),
        // nez aby transientni sitovy vypadek navzdy tise vyradil adult zdroje pro adult
        // titul (nahlaseny bug). Skutecne bezpecny non-adult vysledek z API (contentRating
        // == null, ale request USPEL) se timhle nemeni.
        val isAdultTitle = titleInfoFetchFailed || isAdultRating(titleInfo.contentRating)
        // Potvrzeny adult titul (rating primo z API) - odlisuje se od "nevim" stavu
        // (fetch selhal), protoze jen potvrzene adult tituly se prohledavaji VYHRADNE
        // v adult zdrojich (uzivatelsky pozadavek); u neznameho ratingu se pro jistotu
        // hleda vsude, aby transientni vypadek nesmzal zdroje ne-adult titulu.
        val isConfirmedAdult = isAdultRating(titleInfo.contentRating)
        val normalizedTargets = (alternateTitles + comicKTitle).map { normalizeMangaTitle(it) }.toSet()
        // Dotaz se zkousi postupne se vsemi nazvy titulu, ne jen s prvnim altem - zdroj
        // muze titul evidovat pod jinou alternativou, se kterou prvni query nic nenajde
        // (audit SRC-3). Poradi zachovava drivejsi prioritu (prvni alt = default nazev,
        // pak ostatni alty, nakonec comicKTitle); strop MAX_QUERY_TITLES a per-source
        // timeout drzi cenu sweepu stejnou jako driv.
        val queryTitles = (alternateTitles + comicKTitle)
            .filter { it.isNotBlank() }
            .distinctBy { normalizeMangaTitle(it) }
            .take(MAX_QUERY_TITLES)
        val eligible = sourceManager.getAllForCrossSourceSearch()
            // Vyradit rozbite/mrtve zdroje (!it.isBroken - stejne jako CrossSourceSearch):
            // bez toho sweep marnil sloty semaforu a az 8 s timeouty na ~25 mrtvych domenach.
            .filter { it.id != "comick" && it.includeInGlobalSearch && !it.isBroken && isSameContentGroup(it.contentType, comicKContentType) }
            // Ne-adult ComicK titul nikdy neprohledává isAdult zdroje (i kdyz je uzivatel
            // globalne povolil v Nastaveni). Potvrzeny adult titul se prohledava JEN
            // v adult zdrojich + comick.art mirror (patri do "18+ sady" - mirror nese
            // stejna data jako ComicK vcetne adult titulu a uz bezi jako faze 0, tedy
            // prvni). Neznamy rating (fetch selhal) = konzervativne vsechny zdroje.
            // Zamerne nezavisle na SourceManager.getAll()/showAdultSources - viz
            // getAllForCrossSourceSearch.
            .filter { src ->
                when {
                    !isAdultTitle -> !src.isAdult
                    isConfirmedAdult -> src.isAdult || src.id == com.haise.jiyu.source.comickart.ComicKArtSource.SOURCE_ID
                    else -> true
                }
            }
            // Hledá se jen v anglických zdrojích: ComicK je anglický katalog, překlad do jiného jazyka (ru, pt, es...)
            // by při otevření kapitoly dal titul, který uživatel nemůže číst, a zbytečně by zatěžoval hledání.
            .filter { isSearchLanguage(it.language) }
        // Vícevrstvé fáze prohledávání (nejvyšší pravděpodobnost a kvalita nejdřív):
        //  - Fáze 0 + 1 (souběžně): přímý slug-probe `comick.art` + vlastní zdroje
        //    překladatelské skupiny titulu (skupiny shodné v 1.–3. a posledních 2 kapitolách).
        //  - Fáze 2a: oblíbené zdroje uživatele (pokud nějaké má).
        //  - Fáze 2b: obecné agregátory (Comix, Weeb Central, MangaFire, MangaDex, Mangapill,
        //    Comizy, MangaKatana...) — když pro skupinu nemáme vlastní zdroj, agregátory
        //    titul najdou nejrychleji a spustí okamžitý early-exit bez prohledávání desítek
        //    cizích single-group scanlací.
        //  - Fáze 3: ostatní zdroje jako záchranná síť pro obskurní tituly.
        val (priority, restRaw) = eligible.partition {
            it.id != com.haise.jiyu.source.comickart.ComicKArtSource.SOURCE_ID &&
                matchesGroupSource(it.name, priorityGroupTokens)
        }
        val (favoriteRestRaw, nonFavoriteRest) = restRaw.partition { it.id in favorites }
        val favoriteRest = favoriteRestRaw.sortedBy { aggregatorRank(it) }
        val (aggregatorsRaw, otherSources) = nonFavoriteRest.partition { isAggregatorSource(it) }
        val aggregators = aggregatorsRaw.sortedBy { aggregatorRank(it) }

        suspend fun searchSource(source: MangaSource) {
            semaphore.withPermit {
                try {
                    withTimeoutOrNull(8_000) {
                        var match: SManga? = null
                        for (query in queryTitles) {
                            val results = source.search(query, 1, MangaFilter())
                            match = results.firstOrNull { normalizeMangaTitle(it.title) in normalizedTargets }
                            if (match != null) break
                        }
                        match?.let { m -> onFound(CachedCandidate(source, m, source.getChapterList(m))) }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: com.haise.jiyu.source.SourceRateLimitedException) {
                    // Zdroj je docasne omezeny (429) - proste se pro tenhle titul preskoci,
                    // ostatni zdroje bezi dal a nema to jit do Crashlytics jako chyba.
                } catch (e: Exception) {
                    e.report("comick:resolver:${source.id}")
                }
            }
        }

        // Fáze 0 (comick.art mirror probe) + Fáze 1 (preferované skupinové zdroje) běží paralelně.
        val priorityJobs = priority.map { source -> launch { searchSource(source) } }
        probeJob.join()
        priorityJobs.forEach { it.join() }

        // Fáze 2a: oblíbené zdroje uživatele (pokud existují).
        if (favoriteRest.isNotEmpty()) {
            favoriteRest.map { source -> launch { searchSource(source) } }.forEach { it.join() }
        }

        // Fáze 2b: obecné agregátory v pořadí podle spolehlivosti/pokrytí (Comix, Weeb Central, ...).
        if (aggregators.isNotEmpty()) {
            aggregators.map { source -> launch { searchSource(source) } }.forEach { it.join() }
        }

        // Fáze 3: ostatní zdroje jako záchranná síť.
        if (otherSources.isNotEmpty()) {
            otherSources.map { source -> launch { searchSource(source) } }.forEach { it.join() }
        }
    }

    /**
     * Fáze 0 - deterministický probe comick.art mirroru. Mirror má vlastní DB se
     * sdíleným `slug` titulu (hid se NESDÍLÍ - viz ComicKArtSource doc), takže
     * stačí zkusit jeho chapter-list pro stejný slug: žádné fuzzy hledání názvu,
     * žádný search request. Kapitoly navíc nesou stejné skupinové verze jako
     * ComicK, takže match názvu není potřeba vůbec - slug je jednoznačný.
     *
     * Prázdný seznam kapitol / jakákoli chyba = mirror titul nemá → tiše přeskočit
     * (normální sweep přes ostatní zdroje poběží dál). `onFound` se volá z
     * paralelní coroutiny - volající musí zvládat souběžná volání (viz výše).
     */
    private suspend fun probeComicKArtMirror(
        comicKMangaUrl: String,
        comicKTitle: String,
        comicKContentType: String,
        onFound: suspend (CachedCandidate) -> Unit,
    ) {
        try {
            val slug = comicKMangaUrl.substringAfterLast("/").ifBlank { return }
            val source = sourceManager.getAllForCrossSourceSearch()
                .find { it.id == com.haise.jiyu.source.comickart.ComicKArtSource.SOURCE_ID && it.includeInGlobalSearch && !it.isBroken }
                ?.takeIf { isSameContentGroup(it.contentType, comicKContentType) }
                ?: return
            val manga = SManga(
                sourceId = source.id,
                url = "${source.homepageUrl ?: com.haise.jiyu.source.comickart.ComicKArtSource.DEFAULT_BASE}/comic/$slug",
                title = comicKTitle,
                coverUrl = null,
            )
            val chapters = withTimeoutOrNull(MIRROR_PROBE_TIMEOUT_MS) { source.getChapterList(manga) } ?: return
            if (chapters.isEmpty()) return
            onFound(CachedCandidate(source, manga, chapters, isDirectMirror = true))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            e.report("comick:resolver:mirror")
        }
    }

    /** Anglický zdroj ("en", "en-US"...). */
    private fun isSearchLanguage(language: String): Boolean = language.lowercase().startsWith("en")

    /** "erotica"/"pornographic" = 18+ na ComicK škále (stejná škála jako MangaDex/MangaFire content_rating filtr), "safe"/"suggestive"/null = ne. */
    private fun isAdultRating(contentRating: String?): Boolean = contentRating in ADULT_CONTENT_RATINGS

    private fun isAggregatorSource(source: MangaSource): Boolean =
        source.isAggregator || source.id in AGGREGATOR_RANK_BY_ID

    private fun aggregatorRank(source: MangaSource): Int =
        AGGREGATOR_RANK_BY_ID[source.id] ?: if (source.isAggregator) PRIMARY_AGGREGATOR_IDS.size else Int.MAX_VALUE

    internal companion object {
        /** Zdroj skupiny = normalizovaný název zdroje obsahuje normalizovaný token skupiny (nebo naopak). */
        fun matchesGroupSource(sourceName: String, tokens: List<String>): Boolean {
            if (tokens.isEmpty()) return false
            val name = sourceName.lowercase().filter { it.isLetterOrDigit() }
            return name.isNotEmpty() && tokens.any { name.contains(it) || it.contains(name) }
        }

        /**
         * Hlavní obecné agregátory seřazené podle rychlosti, spolehlivosti a šířky katalogu.
         * Pokud pro překladatelskou skupinu titulu nemáme vlastní zdroj (nebo jí chybí kapitoly),
         * hledá se přednostně zde (fáze 2b) před desítkami jedno-skupinových scanlation webů.
         */
        val PRIMARY_AGGREGATOR_IDS: List<String> = listOf(
            "comickart",
            "comix",
            "weebcentral",
            "mangafire",
            "mangadex",
            "mangapill",
            "comizy",
            "mangakatana",
            "mangak",
            "likemanga",
            "mangacloud",
            "fanfox",
            "mangatown",
            "mangahome",
            "mangafreak",
            "mangaread",
            "manhuahot",
            "manhuabuddy",
            "manhuanext",
            "mangasushi",
            "linkmanga",
            "mangadotnet",
            "mangack",
            "mangacherri",
            "mangamikan",
            "projectsuki",
            // 18+ agregátory (uplatní se jen pro potvrzené adult tituly):
            "toonily",
            "manhwatop",
            "manhuaplus",
            "manga18fx",
            "manga18club",
            "manhwabuddy",
            "manhwasusu",
            "manhwa210",
            "hentai20",
            "toongod",
            "webtooni",
            "mangadistrict",
            "manhwa18today",
            "manhwaden",
            "pornhwaz",
            "mangagg",
            "cocomic",
        )

        private val AGGREGATOR_RANK_BY_ID: Map<String, Int> =
            PRIMARY_AGGREGATOR_IDS.withIndex().associate { (index, id) -> id to index }

        val ADULT_CONTENT_RATINGS = ADULT_COMICK_CONTENT_RATINGS
        const val MAX_CACHED_TITLES = 128
        /** Kolik ruznych nazvu titulu se na jeden zdroj zkusi jako dotaz (viz SRC-3). */
        const val MAX_QUERY_TITLES = 4
        /** TTL negativniho (prazdneho) vysledku sweepu - po jejim vyprseni se titul zkusi znovu (SRC-4). */
        const val NEGATIVE_CACHE_TTL_MS = 10 * 60 * 1000L

        /**
         * TTL castecneho (early-exit cancelem vznikleho) pozitivniho zaznamu - viz JIYU-14.
         * 30 minut: dost na to, aby se pri cteni serie v jedne session nepotupne resweepovalo
         * (resoluce titulu si stejne pamatuje zdroj, viz RESOLUTION_FRESH_MS), ale dost kratke,
         * aby se pozdeji prohledane zdroje mohly objevit pri pristim resolveni.
         */
        const val PARTIAL_CACHE_TTL_MS = 30 * 60 * 1000L
        /** Timeout fáze 0 (comick.art slug probe) - probe teď GATEuje start sweepu
         * (comick.art = vzdy prvni zdroj, viz searchAndFetchStreamingInternal), takze
         * jeho strop je zaroven nejhorsi zpozdeni zbytku hledani pri visicim mirroru.
         * 5s (kratsi nez per-source 8s): jeden request, zdravy mirror odpovi za <2s. */
        const val MIRROR_PROBE_TIMEOUT_MS = 5_000L
        /** Počet souběžně prohledávaných zdrojů (různé hosty, ThrottleInterceptor drží per-host limit). */
        const val SWEEP_CONCURRENCY = 8
    }
}
