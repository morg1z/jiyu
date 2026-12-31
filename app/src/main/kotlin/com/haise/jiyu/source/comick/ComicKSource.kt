package com.haise.jiyu.source.comick

import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.ChapterFeedWatermark
import com.haise.jiyu.source.ChapterFetchMode
import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.IncrementalChapterContext
import com.haise.jiyu.source.IncrementalChapterResult
import com.haise.jiyu.source.IncrementalChapterSource
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SGroup
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.interceptor.CloudflareInterceptor
import com.haise.jiyu.util.executeCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Zdroj napojený na veřejné REST API ComicK (https://api.comick.dev - dřívější
 * api.comick.fun je mrtvá doména, endpoint pro detail/kapitoly je teď pod
 * "/comic/" místo "/manga/").
 *
 * ComicK poskytuje veřejné API bez nutnosti klíče a explicitně povoluje
 * jeho využití třetími stranami. Pokrývá přes 100 000 titulů (manga,
 * manhwa, manhua) s překlady do desítek jazyků.
 *
 * Klíčové entity v API:
 *  - slug  = URL-friendly název ("one-piece"), používá se v adrese mangy
 *  - hid   = hash ID ("abc123"), používá se pro kapitoly a stránky
 */
/**
 * ComicK `content_rating` hodnoty, které bereme jako 18+ (resolver pro ně
 * nepáruje ne-adult zdroje a API detail jim data nevrací). Sdílené mezi
 * [ComicKSource] (filtrování výsledků) a [ComicKChapterResolver].
 */
internal val ADULT_COMICK_CONTENT_RATINGS = setOf("erotica", "pornographic")

@Singleton
class ComicKSource @Inject constructor(
    private val client: OkHttpClient,
    private val settings: SettingsRepository,
) : MangaSource, IncrementalChapterSource {

    override val id   = "comick"
    override val name = "ComicK"
    override val homepageUrl get() = "https://comick.io"

    private val apiBase   = "https://api.comick.dev"
    private val coverBase = "https://meo.comick.pictures"

    // In-memory cache pro /genre - stejny seznam pro celou appku po celou dobu behu,
    // nema smysl ho stahovat znovu pri kazdem otevreni filtru (stejny vzor jako
    // ComicKChapterResolver).
    // @Volatile - cti/zapisuje se z withContext(Dispatchers.IO) bloku, ktere mohou bezet na
    // ruznych vlaknech; bez toho neni zaruceno, ze zapis z jednoho vlakna uvidi cteni z jineho.
    @Volatile private var cachedGenres: List<ComicKGenreOption>? = null
    private val genreMutex = Mutex()

    /**
     * In-memory LRU cache `slug -> hid` (JIYU-109/116): ušetří opakovaný `/comic/{slug}`
     * dotaz při každém dalším refreshi kapitol téhož titulu v rámci běhu appky.
     * Při 404 na `/comic/{hid}/chapters` se záznam zneplatní a znovu vyřeší z `/comic/{slug}`.
     */
    private val slugHidCache = com.haise.jiyu.util.boundedLruMap<String, String>(MAX_CACHED_HIDS)

    private class TimedJson(val json: JSONObject, val fetchedAtMs: Long)
    private class TimedSearch(val results: List<SManga>, val fetchedAtMs: Long)
    private class TopCacheEntry(
        val rawJson: JSONObject,
        val fetchedAtMs: Long,
        @Volatile var parsed: Pair<Boolean, TopFeed>? = null,
    )

    /**
     * Krátkodobá LRU cache surové `/comic/{slug}` odpovědi + striped in-flight zámky:
     * při otevření titulu a následném otevření kapitoly / komentářů / doporučení dříve
     * běžely až 5–7× identické `GET /comic/{slug}` dotazy (detail, chapter hid, resolver
     * titleInfo, každá stránka komentářů, doporučení). Sdílená cache s 5min TTL a in-flight
     * sloučením je stáhne právě jednou. Ukládají se jen validní odpovědi s neprázdným
     * `comic.hid`, takže testovací stub `"{}"` se nikdy nezacachuje.
     */
    private val comicDetailCache = com.haise.jiyu.util.boundedLruMap<String, TimedJson>(MAX_CACHED_DETAILS)
    private val detailLocks = Array(16) { Mutex() }

    /** Krátkodobá LRU cache pro [searchAdvanced] (2 min, jen neprázdné výsledky) - urychlí návrat z detailu, přepínání filtrů i znovuspouštění dotazů z historie. */
    private val searchCache = com.haise.jiyu.util.boundedLruMap<String, TimedSearch>(MAX_CACHED_SEARCHES)
    private val searchLocks = Array(16) { Mutex() }

    private val topMutex = Mutex()

    /** Čas v ms - nahraditelný v unit testech pro deterministické ověření TTL. */
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** Strop délky stránkovací smyčky kapitol - `internal var` pro deterministické unit testy timeoutu. */
    @Volatile internal var chapterListTimeoutMs: Long = CHAPTER_LIST_TIMEOUT_MS

    // ─── Vyhledávání & browse ────────────────────────────────────────────────

    override val supportsTagFilter: Boolean get() = true
    // /v1.0/search aplikuje status/from/to server-side (stejne ciselniky jako
    // ComicKSearchFilters, overeno zive v searchAdvanced).
    override val supportsStatusFilter: Boolean get() = true
    override val supportsYearFilter: Boolean get() = true

    /**
     * [getAvailableTags] pro obecný filtr - znovupoužívá stejný živě dotažený a
     * kešovaný seznam jako [getGenreList] (napříč všemi "group" - Genre/Theme/
     * Format/...), jen namapovaný na [FilterTag]. Ověřeno živě 2026-09-04:
     * `/v1.0/search?genres={slug}` filtruje podle slugu bez ohledu na jeho group
     * (funguje stejně pro "isekai" i "reincarnation", i když ten druhý má group
     * "Theme", ne "Genre") - `&genres[]=` proto stačí použít pro všechny vybrané
     * hodnoty, samostatný `&tags=` param navíc nepotřebujeme.
     */
    // JIYU-64: backend aplikuje vsechny vybrane polozky rozmeru najednou (overeno v sestaveni URL/query)
    override val supportsMultiSelectFilters: Boolean get() = true

    override suspend fun getAvailableTags(): List<FilterTag> =
        getGenreList().map { FilterTag(id = it.slug, label = it.name) }.sortedBy { it.label }

    private fun StringBuilder.appendGenreFilter(filter: MangaFilter) {
        filter.genres.forEach { append("&genres=${URLEncoder.encode(it, "UTF-8")}") }
    }

    // /v1.0/search status=1-4 (stejne ciselniky jako searchAdvanced - overeno
    // zive) a from/to pro rok vydani.
    private fun StringBuilder.appendStatusYearFilter(filter: MangaFilter) {
        when (filter.status) {
            "ongoing" -> append("&status=1")
            "completed" -> append("&status=2")
            "hiatus" -> append("&status=4")
        }
        filter.year?.takeIf { it > 0 }?.let { append("&from=$it&to=$it") }
    }

    /**
     * Výchozí vyloučení 18+ titulů, když má uživatel 18+ zdroje vypnuté. Bez tohohle
     * `/v1.0/search` vrací i erotica/pornographic položky (v top-follow stránce ~13 %),
     * které pak nejdou otevřít - API detail pro ně nevrací data a resolver pro
     * ne-adult titul hledá jen v ne-adult zdrojích. Opakovaný parametr content_rating
     * se chová jako OR (ověřeno živě), takže "safe"+"suggestive" vyloučí jen skutečně
     * 18+ a suggestive tituly zůstanou.
     * Explicitní `content_rating` od uživatele (filtr sheet) má přednost - viz volající.
     */
    private suspend fun StringBuilder.appendAdultFilter() {
        if (!settings.showAdultSources.first()) {
            append("&content_rating=safe&content_rating=suggestive")
        }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> =
        withContext(Dispatchers.IO) {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = buildString {
                append("$apiBase/v1.0/search?q=$q&limit=20&page=$page")
                appendGenreFilter(filter)
                appendStatusYearFilter(filter)
                appendAdultFilter()
            }
            parseComicList(getArray(url))
        }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> =
        withContext(Dispatchers.IO) {
            val sort = when (filter.sortBy) {
                "latest" -> "uploaded"
                "rating" -> "rating"
                "title"  -> "title"
                else     -> "follow"
            }
            val url = buildString {
                append("$apiBase/v1.0/search?sort=$sort&limit=20&page=$page")
                appendGenreFilter(filter)
                appendStatusYearFilter(filter)
                appendAdultFilter()
            }
            parseComicList(getArray(url))
        }

    /**
     * Kompletni taxonomie zanru/tagu z `/genre` - "group" pole rozlisuje "Genre"
     * (zanry v uzsim smyslu) od ostatnich skupin (Format/Theme/Content Warning/...),
     * ktere appka zobrazuje jako "Tagy" - stejne rozdeleni, jake ma ComicKuv vlastni
     * filtr. Overeno zive 2026-08-14, viz [searchAdvanced].
     */
    suspend fun getGenreList(): List<ComicKGenreOption> = withContext(Dispatchers.IO) {
        cachedGenres?.let { return@withContext it }
        genreMutex.withLock {
            cachedGenres?.let { return@withLock it }
            val arr = getArray("$apiBase/genre")
            val result = (0 until arr.length()).mapNotNull { i ->
                val obj = arr.getJSONObject(i)
                val name = obj.optString("name").ifBlank { return@mapNotNull null }
                val slug = obj.optString("slug").ifBlank { return@mapNotNull null }
                ComicKGenreOption(name = name, slug = slug, group = obj.optString("group").ifBlank { "Genre" })
            }
            if (result.isNotEmpty()) cachedGenres = result
            result
        }
    }

    /**
     * Rozsirene hledani se vsemi filtry, ktere `/v1.0/search` podporuje - overeno
     * zive proti kazdemu parametru zvlast (uzivatelsky pozadavek "vsechny filtry
     * co ma ComicK"): genres/excludes/tags/excluded_tags (slug retezce, opakovatelne
     * pro AND), demographic (1-4, opakovatelne), country (jp/kr/cn/others,
     * opakovatelne), status (1-4), content_rating (safe/suggestive/erotica),
     * minimum (min. pocet kapitol), from/to (rok vydani).
     */
    suspend fun searchAdvanced(
        page: Int,
        filters: ComicKSearchFilters,
        bypassCache: Boolean = false,
    ): List<SManga> =
        withContext(Dispatchers.IO) {
            val sort = when (filters.sortBy) {
                "latest"         -> "uploaded"
                "rating"         -> "rating"
                "average_rating" -> "average_rating"
                "title"          -> "title"
                else             -> "follow"
            }
            val trimmedQuery = filters.query.trim()
            val url = buildString {
                append("$apiBase/v1.0/search?sort=$sort&limit=20&page=$page")
                if (trimmedQuery.isNotBlank()) append("&q=${URLEncoder.encode(trimmedQuery, "UTF-8")}")
                filters.genres.forEach { append("&genres=${URLEncoder.encode(it, "UTF-8")}") }
                filters.excludeGenres.forEach { append("&excludes=${URLEncoder.encode(it, "UTF-8")}") }
                filters.tags.forEach { append("&tags=${URLEncoder.encode(it, "UTF-8")}") }
                filters.excludeTags.forEach { append("&excluded_tags=${URLEncoder.encode(it, "UTF-8")}") }
                filters.demographics.forEach { append("&demographic=$it") }
                filters.countries.forEach { append("&country=${URLEncoder.encode(it, "UTF-8")}") }
                filters.status?.let { append("&status=$it") }
                if (filters.contentRating != null) {
                    append("&content_rating=${URLEncoder.encode(filters.contentRating, "UTF-8")}")
                } else {
                    // Uzivatel rating nevybral - aplikuj vychozi vylouceni 18+ podle nastaveni.
                    appendAdultFilter()
                }
                filters.minChapters?.let { append("&minimum=$it") }
                filters.yearFrom?.let { append("&from=$it") }
                filters.yearTo?.let { append("&to=$it") }
            }
            if (!bypassCache) {
                synchronized(searchCache) { searchCache[url] }
                    ?.takeIf { nowMs() - it.fetchedAtMs < SEARCH_CACHE_TTL_MS }
                    ?.let { return@withContext it.results }
            }
            searchLockFor(url).withLock {
                if (!bypassCache) {
                    synchronized(searchCache) { searchCache[url] }
                        ?.takeIf { nowMs() - it.fetchedAtMs < SEARCH_CACHE_TTL_MS }
                        ?.let { return@withLock it.results }
                }
                val parsed = parseComicList(getArray(url))
                if (parsed.isNotEmpty()) {
                    synchronized(searchCache) { searchCache[url] = TimedSearch(parsed, nowMs()) }
                }
                parsed
            }
        }

    // ─── Detail mangy ────────────────────────────────────────────────────────

    /**
     * Doplní popis a stav vydávání.
     * manga.url je ve formátu "$apiBase/comic/{slug}".
     */
    override suspend fun getMangaDetails(manga: SManga): SManga =
        withContext(Dispatchers.IO) {
            val slug = manga.url.substringAfterLast("/")
            val json = fetchComicDetailJson(
                slug = slug,
                notFoundMessage = NOT_FOUND_DETAIL_MESSAGE,
            )
            val comic = json.getJSONObject("comic")

            val desc = comic.optString("desc").ifBlank { null }
            val status = when (comic.optInt("status", -1)) {
                1    -> "Vychází"
                2    -> "Dokončeno"
                3    -> "Zrušeno"
                4    -> "Přerušeno"
                else -> null
            }
            val year = comic.optInt("year", 0).takeIf { it > 0 }

            val authors = json.optJSONArray("authors")
            val author = if (authors != null && authors.length() > 0) {
                val firstAuthor = authors.getJSONObject(0)
                if (firstAuthor.isNull("name")) null else firstAuthor.optString("name").ifBlank { null }
            } else null

            val genres = mutableListOf<String>()
            // Skutecne misto zanru v /comic/{slug} odpovedi: comic.md_comic_md_genres[]
            // -> .md_genres { name, slug, group }. Top-level "genres"/"tags" pole tam
            // neni (overeno zive) - driv se proto zanry z Comicku nikdy nenacetly.
            // "demographic" group preskakujeme - ma vlastni SManga.demographic pole;
            // zbytek (genre/theme/format) nechavame - Comick je pocita do "Favorite
            // Genres" cloudu taky (Long Strip, Full Color, Web Comic...).
            val joinArr = comic.optJSONArray("md_comic_md_genres")
            if (joinArr != null) {
                for (i in 0 until joinArr.length()) {
                    val g = joinArr.optJSONObject(i)?.optJSONObject("md_genres") ?: continue
                    if (g.optString("group") == "demographic") continue
                    g.optString("name").takeIf { it.isNotBlank() && it !in genres }?.let { genres.add(it) }
                }
            }
            val tagsArr = json.optJSONArray("genres") ?: json.optJSONArray("tags")
            if (tagsArr != null) {
                for (i in 0 until tagsArr.length()) {
                    val obj = tagsArr.optJSONObject(i)
                    // isNull() guard: stejny zavedeny bug jako jinde v tomhle souboru.
                    val name = if (obj != null) {
                        if (obj.isNull("name")) null else obj.optString("name").ifBlank { null }
                    } else {
                        tagsArr.optString(i).ifBlank { null }
                    }
                    if (name != null && name !in genres) genres.add(name)
                }
            }

            // final_chapter/final_volume/demographic/translation_completed/has_anime umi ComicK
            // vracet jako JSON null (ne jako chybejici klic) - stejny bug jako u vol/title vyse,
            // proto isNull() guardy misto primeho optString()/optBoolean() s defaultem.
            val demographic = if (json.isNull("demographic")) null else json.optString("demographic").ifBlank { null }
            val translationCompleted = if (comic.has("translation_completed") && !comic.isNull("translation_completed")) comic.optBoolean("translation_completed") else null
            val hasAnime = if (comic.has("has_anime") && !comic.isNull("has_anime")) comic.optBoolean("has_anime") else null
            val finalChapterRaw = if (comic.isNull("final_chapter")) null else comic.optString("final_chapter").ifBlank { null }
            val finalVolumeRaw = if (comic.isNull("final_volume")) null else comic.optString("final_volume").ifBlank { null }
            val finalChapter = finalChapterRaw?.let { chap ->
                if (finalVolumeRaw != null) "Svazek $finalVolumeRaw, kapitola $chap" else "Kapitola $chap"
            }

            // bayesian_rating je na rozdil od user_follow_count/follow_rank STRING v JSON
            // ("9.19"), proto isNull() guard + optString misto optDouble (viz zavedeny
            // org.json optString-na-JSON-null bug - stejny pattern jako u demographic vyse).
            val rating = if (comic.isNull("bayesian_rating")) null else comic.optString("bayesian_rating").toDoubleOrNull()
            val followCount = comic.optInt("user_follow_count", 0).takeIf { it > 0 }
            val rank = comic.optInt("follow_rank", 0).takeIf { it > 0 }

            // md_titles - stejne pole, ktere getTitleInfo() pouziva pro cross-source parovani,
            // tady jen bereme vsechny nazvy krome toho, co uz appka pouziva jako hlavni titul.
            // Detailni endpoint ma md_titles taky - prepocteme zobrazovany nazev,
            // aby se do knihovny propasl anglicky nazev i u titulu ulozeneho
            // jeste s japonskym (refreshMangaDetails title zpetne prepise).
            val displayTitle = preferredTitle(comic) ?: manga.title

            val altTitlesArr = comic.optJSONArray("md_titles")
            val alternateTitles = mutableListOf<String>()
            if (altTitlesArr != null) {
                for (i in 0 until altTitlesArr.length()) {
                    val t = altTitlesArr.optJSONObject(i) ?: continue
                    val titleText = if (t.isNull("title")) null else t.optString("title").ifBlank { null }
                    if (titleText != null && titleText != displayTitle) alternateTitles.add(titleText)
                }
            }

            manga.copy(
                title       = displayTitle,
                description = desc,
                status      = status,
                author      = author,
                genres      = genres,
                year        = year,
                contentType = contentTypeFromCountry(comic.optString("country")),
                countryOfOrigin = comic.optString("country").takeIf { it.isNotBlank() },
                demographic = demographic,
                translationCompleted = translationCompleted,
                hasAnime = hasAnime,
                finalChapter = finalChapter,
                rating = rating,
                followCount = followCount,
                rank = rank,
                alternateTitles = alternateTitles.distinct().take(8),
            )
        }

    /**
     * ComicK titulu vrátí seznam alternativních (anglických/přepsaných) názvů, nejdřív
     * ten "is_default" - viz [ComicKChapterResolver], který jinak proti ostatním zdrojům
     * hledá jen podle `comic.title`, což u řady titulů (např. Solo Leveling → ComicK
     * primárně eviduje pod "I am the only the one who levels up", "Solo Leveling" je jen
     * jeden z `md_titles`, ale s `is_default: true`) selže úplně - žádný zdroj nenajde,
     * i když ho reálně máme.
     *
     * Vrací i `content_rating` ("safe"/"suggestive"/"erotica"/"pornographic" - stejná
     * škála, jakou MangaDex/MangaFire zdroje používají pro svůj vlastní safe/suggestive
     * filtr) ze STEJNÉ odpovědi, aby [ComicKChapterResolver] mohl rozhodnout o zahrnutí
     * isAdult zdrojů per titul bez dalšího requestu navíc.
     */
    suspend fun getTitleInfo(mangaUrl: String): ComicKTitleInfo =
        withContext(Dispatchers.IO) {
            val slug = mangaUrl.substringAfterLast("/")
            val json = fetchComicDetailJson(slug = slug)
            val comic = json.getJSONObject("comic")

            val fallbackTitle = if (comic.isNull("title")) null else comic.optString("title").ifBlank { null }
            val titlesArr = comic.optJSONArray("md_titles")
            val alternates = mutableListOf<Triple<String, String, Boolean>>() // title, lang, isDefault
            if (titlesArr != null) {
                for (i in 0 until titlesArr.length()) {
                    val t = titlesArr.optJSONObject(i) ?: continue
                    val lang = t.optString("lang")
                    if (lang !in ROMANIZED_LANGS) continue
                    val title = if (t.isNull("title")) null else t.optString("title").ifBlank { null }
                    if (title != null) alternates.add(Triple(title, lang, t.optBoolean("is_default", false)))
                }
            }
            // Anglictina prvni - ostatni zdroje (MangaDex, MangaFire, ...) hledame podle
            // EN nazvu; is_default byva ja-ro romanizace, ktera by se jinak dostala na
            // prvni misto a EN nazev by se na hledani nemusel dostat vubec. Uvnitr
            // stejneho jazyka vede is_default.
            val ordered = alternates
                .sortedWith(compareByDescending<Triple<String, String, Boolean>> { it.second == "en" }
                    .thenByDescending { it.third })
                .map { it.first }
            val contentRating = if (comic.isNull("content_rating")) null else comic.optString("content_rating").ifBlank { null }
            ComicKTitleInfo(
                alternateTitles = (ordered + listOfNotNull(fallbackTitle)).distinct(),
                contentRating = contentRating,
            )
        }

    /**
     * Vrátí metadata překladatelské skupiny + seznam titulů, které přeložila
     * (viz [Sub-projekt 4 v design docu]). `comics[]` v odpovědi má stejný
     * tvar jako položky `/v1.0/search`, proto se parsuje stejnou [parseComicList].
     */
    suspend fun getGroup(slug: String): GroupInfo =
        withContext(Dispatchers.IO) {
            val json = getObject("$apiBase/group/$slug")
            val group = json.optJSONObject("group") ?: JSONObject()
            GroupInfo(
                // isNull() guard: stejny zavedeny bug jako jinde v tomhle souboru.
                title = if (group.isNull("title")) slug else group.optString("title").ifBlank { slug },
                followCount = group.optInt("follow_count", 0),
                chapterCount = group.optInt("chapter_count", 0),
                comics = parseComicList(json.optJSONArray("comics") ?: JSONArray()),
            )
        }

    /**
     * Vsechny historicke obalky titulu (vsechny svazky, vcetne starsich/fanouskovskych
     * uploadu) - viz uzivatelsky pozadavek "galerie obalek jako na ComicK webu".
     *
     * ComicKovo vlastni API (`apiBase`) tohle NEMA - "md_covers" v odpovedi `/comic/{slug}`
     * vraci jen JEDNU aktualni obalku na svazek. Overeno zive: cela galerie je ve
     * skutecnosti data z MangaDexu, ktere ComicK jen zobrazuje na strance
     * `comick.io/comic/{slug}/cover` (jednotne cislo - "/covers" 404uje). ComicKovo API
     * navic nikde neuvadi MangaDex ID titulu primo (proverovano v poli `links`), takze se
     * musi vytahnout regexem z te HTML stranky - az pak jde zavolat MangaDexi VEREJNE,
     * dokumentovane Cover Art API pro cisty strukturovany seznam.
     *
     * Zamerne jen pro ComicK: pro jine zdroje by se MangaDex ID muselo hledat fuzzy
     * shodou nazvu, coz nese realne riziko spatneho parovani u podobnych/obecnych nazvu.
     */
    suspend fun getCoverGallery(mangaUrl: String): List<SCover> = withContext(Dispatchers.IO) {
        try {
            val slug = mangaUrl.substringAfterLast("/")
            val coverPageUrl = "$homepageUrl/comic/$slug/cover"
            val html = requestBuilder(coverPageUrl).build().let { req ->
                client.newCall(req).executeCancellable { it.bodyOrThrow(coverPageUrl) }
            }
            val mangaDexId = Regex("""uploads\.mangadex\.org/covers/([a-f0-9-]{36})/""")
                .find(html)?.groupValues?.get(1) ?: return@withContext emptyList()

            val json = getObject("https://api.mangadex.org/cover?manga[]=$mangaDexId&limit=100")
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            (0 until data.length()).mapNotNull { i ->
                val attrs = data.getJSONObject(i).optJSONObject("attributes") ?: return@mapNotNull null
                val fileName = attrs.optString("fileName").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                SCover(
                    // isNull() guard: org.json.optString() na poli s JSON hodnotou null (ne
                    // chybejicim poli) vraci doslovny retezec "null", ne prazdny string.
                    volume = if (attrs.isNull("volume")) null else attrs.optString("volume").ifBlank { null },
                    imageUrl = "https://uploads.mangadex.org/covers/$mangaDexId/$fileName",
                )
            }.sortedByDescending { it.volume?.toFloatOrNull() ?: -1f }
        } catch (e: Exception) { e.rethrowIfControl();
            emptyList()
        }
    }

    /**
     * Komentáře pod titulem (uživatelský požadavek "stáhnout k sobě ComicK komentáře") -
     * jen ke čtení, appka nemá napojený ComicK účet potřebný pro psaní nových. Ověřeno
     * živě: `GET /comment/comic/{hid}?page=N` vrací `{comments, total, remaining}`, kde
     * `remaining > 0` = jsou další stránky. Odpovědi (`content`/`parsed`) obsahují syrové
     * HTML (`<br>`, `<p>`, entity jako `&#x26;`) - Jsoup ho převádí na čistý text, appka
     * nikde jinde HTML nevykresluje. Odpovědi jsou navíc jen jednu úroveň vnořené
     * (`other_comments` na kořenovém komentáři) - stejně jako to ukazuje ComicK web.
     */
    suspend fun getComments(mangaUrl: String, page: Int): ComicKCommentsPage =
        withContext(Dispatchers.IO) {
            val slug = mangaUrl.substringAfterLast("/")
            val json = withResolvedHid(slug) { hid ->
                getObject("$apiBase/comment/comic/$hid?page=$page")
            }
            val arr = json.optJSONArray("comments") ?: JSONArray()
            ComicKCommentsPage(
                comments = (0 until arr.length()).mapNotNull { i -> commentFromJson(arr.getJSONObject(i)) },
                total = json.optInt("total", 0),
                hasMore = json.optInt("remaining", 0) > 0,
            )
        }

    private fun commentFromJson(json: JSONObject): ComicKComment? {
        val id = json.optLong("id", -1L).takeIf { it >= 0 } ?: return null
        // isNull() guard: stejny zavedeny bug jako jinde v tomhle souboru - bez nej by
        // explicitni JSON null u "parsed" vratil doslovny text "null" misto fallbacku na "content".
        val rawText = if (json.isNull("parsed")) json.optString("content") else json.optString("parsed").ifBlank { json.optString("content") }
        val identities = json.optJSONObject("identities")
        val traits = identities?.optJSONObject("traits")
        val repliesArr = json.optJSONArray("other_comments") ?: JSONArray()
        return ComicKComment(
            id = id,
            content = Jsoup.parse(rawText).text(),
            username = traits?.optString("username")?.trim()?.ifBlank { null } ?: "?",
            avatarUrl = traits?.optString("gravatar")?.ifBlank { null },
            upCount = json.optInt("up_count", 0),
            downCount = json.optInt("down_count", 0),
            createdAt = parseIso(json.optString("created_at")),
            replies = (0 until repliesArr.length()).mapNotNull { i -> commentFromJson(repliesArr.getJSONObject(i)) },
        )
    }

    /**
     * "Reader-picked" doporučení podobných titulů (uživatelský požadavek "stáhnout k sobě
     * ComicK Recommendations"). Ověřeno živě: `GET /comic/{hid}/recommendations` vrací ploché
     * pole `[{up, down, total, relates: {...}}]`, kde `relates` má stejný tvar jako položka
     * z `/v1.0/search` - proto jde znovupoužít [comicFromJson]. Řazeno podle `up` sestupně,
     * stejně jako to ukazuje ComicK web (počet palců nahoru u každé karty).
     */
    suspend fun getRecommendations(mangaUrl: String): List<ComicKRecommendation> =
        withContext(Dispatchers.IO) {
            val slug = mangaUrl.substringAfterLast("/")
            val arr = withResolvedHid(slug) { hid ->
                getArray("$apiBase/comic/$hid/recommendations")
            }
            (0 until arr.length()).mapNotNull { i ->
                val item = arr.getJSONObject(i)
                val relates = item.optJSONObject("relates") ?: return@mapNotNull null
                val manga = comicFromJson(relates) ?: return@mapNotNull null
                ComicKRecommendation(manga = manga, upCount = item.optInt("up", 0))
            }.sortedByDescending { it.upCount }
        }

    // Kešujeme raw JSON (s TTL a in-flight sloučením) + memoizovaný TopFeed pro aktuální
    // `hideAdult` flag: přepnutí showAdultSources se projeví okamžitě bez stahování 3 MB
    // JSONu, a opakované otevření Home/"Zobrazit vše" neparsuje 3 MB JSON znovu.
    @Volatile private var cachedTopEntry: TopCacheEntry? = null

    /**
     * ComicK domovská data (Sub-projekt: Home Feed) - jeden request vrátí data
     * pro všech 5 sekcí naráz (~3 MB), proto se cachuje s TTL [TOP_CACHE_TTL_MS]
     * a sdílí in-flight stažení - Home i "zobrazit vše" obrazovky sdílí jedno stažení
     * i parsování, [forceRefresh] umožní uživateli čerstvé dotažení při retry.
     */
    suspend fun getTop(forceRefresh: Boolean = false): TopFeed =
        withContext(Dispatchers.IO) {
            // /top parametr content_rating neprijima - stejny 18+ default jako
            // appendAdultFilter() musime udelat klientsky nad raw JSON polem.
            val hideAdult = !settings.showAdultSources.first()
            if (!forceRefresh) {
                cachedTopEntry?.takeIf { nowMs() - it.fetchedAtMs < TOP_CACHE_TTL_MS }?.let { entry ->
                    entry.parsed?.takeIf { it.first == hideAdult }?.let { return@withContext it.second }
                }
            }
            topMutex.withLock {
                val existing = if (!forceRefresh) {
                    cachedTopEntry?.takeIf { nowMs() - it.fetchedAtMs < TOP_CACHE_TTL_MS }
                } else null
                if (existing != null) {
                    existing.parsed?.takeIf { it.first == hideAdult }?.let { return@withLock it.second }
                    val reparsed = parseTopFeed(existing.rawJson, hideAdult)
                    existing.parsed = hideAdult to reparsed
                    return@withLock reparsed
                }
                val json = getObject("$apiBase/top")
                val feed = parseTopFeed(json, hideAdult)
                cachedTopEntry = TopCacheEntry(json, nowMs(), hideAdult to feed)
                feed
            }
        }

    private fun parseTopFeed(json: JSONObject, hideAdult: Boolean): TopFeed {
        fun parseFeed(arr: JSONArray?): List<SManga> {
            arr ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val item = arr.optJSONObject(i) ?: return@mapNotNull null
                if (hideAdult && item.optString("content_rating") in ADULT_COMICK_CONTENT_RATINGS) {
                    return@mapNotNull null
                }
                comicFromJson(item)
            }
        }
        val windows = listOf("7", "30", "90")
        fun windowMap(key: String): Map<String, List<SManga>> {
            val obj = json.optJSONObject(key) ?: JSONObject()
            return windows.associateWith { w -> parseFeed(obj.optJSONArray(w)) }
        }
        return TopFeed(
            recentlyAdded     = parseFeed(json.optJSONArray("news")),
            completed         = parseFeed(json.optJSONArray("completions")),
            popularNew        = windowMap("topFollowNewComics"),
            mostRecentPopular = windowMap("topFollowComics"),
            recentReviews     = parseReviewList(json.optJSONArray("recentReviews") ?: JSONArray()),
        )
    }

    /**
     * Feed posledních nahraných kapitol napříč VŠEMI tituly (Updates tab) -
     * na rozdíl od [getTop] se nekešuje, každé přepnutí `order` nebo scroll
     * dolů je nový request. `limit` parametr API spolehlivě neomezuje počet
     * položek (ověřeno živě) - konec seznamu pozná appka jen podle prázdné
     * odpovědi, ne podle magického čísla.
     */
    /**
     * "Preferences" filtr z uzivatelskeho pozadavku (Type/Demographic/Mature Content,
     * presne jako ma ComicK vlastni Preferences stranka) - overeno zive, ze /chapter
     * tyhle parametry v query stringu tise IGNORUJE (jedina vyjimka je content_rating,
     * ale ten filtrujeme tady stejne kvuli jednotne logice pro vsechny 3 sekce), takze
     * se filtruje az tady nad uz stazenou strankou dat, ktera md_comics uz obsahuji.
     */
    suspend fun getUpdates(order: String, page: Int): List<ChapterUpdate> =
        getUpdatesPage(order, page).items

    /**
     * Stejné jako [getUpdates], ale odlišuje skutečný konec feedu ze serveru (`arr.length() == 0`)
     * od stránky vyprázdněné klientským filtrem (Preferences) - bez toho přísný filtr na
     * country/demographic předčasně zabil nekonečné scrollování na první vyfiltrované stránce.
     */
    suspend fun getUpdatesPage(order: String, page: Int): ChapterUpdatesPage =
        withContext(Dispatchers.IO) {
            // Updates feed je EN-only (ctecka EN kapitoly filtruje vsude jinde) - driv se
            // lang= odvozoval ze settings.sourceLanguage, coz je OCR/prekladove nastaveni,
            // takze uzivatel s cestinou mel feed trvale prazdny (audit #21).
            val langCode = "en"
            val allowedCountries = settings.comickUpdatesCountries.first()
            val allowedDemographics = settings.comickUpdatesDemographics.first()
            val matureFlags = settings.comickUpdatesMatureFlags.first()
            val arr = getArray("$apiBase/chapter?lang=$langCode&order=$order&page=$page")
            val rawCount = arr.length()
            val items = (0 until rawCount).mapNotNull { i ->
                val json = arr.getJSONObject(i)
                val comicJson = json.optJSONObject("md_comics") ?: return@mapNotNull null

                val countryKey = comicJson.optString("country").let { if (it in setOf("jp", "kr", "cn")) it else "others" }
                if (countryKey !in allowedCountries) return@mapNotNull null
                val demographicKey = comicJson.optInt("demographic", 0).toString()
                if (demographicKey !in allowedDemographics) return@mapNotNull null
                // isNull() guard: stejny zavedeny bug jako u demographic/final_chapter jinde v
                // tomhle souboru - org.json.optString() na poli s JSON hodnotou null vraci
                // doslovny "null" MISTO defaultni hodnoty, ne az kdyz klic chybi uplne.
                val contentRating = if (comicJson.isNull("content_rating")) "safe" else comicJson.optString("content_rating", "safe")
                val violenceRating = if (comicJson.isNull("violence_rating")) "none" else comicJson.optString("violence_rating", "none")
                val isBlockedMature =
                    (contentRating == "suggestive" && "suggestive" !in matureFlags) ||
                        (contentRating == "erotica" && "adult" !in matureFlags) ||
                        (violenceRating == "graphic" && "violence" !in matureFlags)
                if (isBlockedMature) return@mapNotNull null

                val comic = comicFromJson(comicJson) ?: return@mapNotNull null
                val chapter = chapterFromJson(json, comic.url) ?: return@mapNotNull null
                ChapterUpdate(
                    chapter = chapter,
                    comic = comic,
                    upCount = json.optInt("up_count", 0),
                    commentCount = json.optInt("comment_count", 0),
                )
            }
            ChapterUpdatesPage(items = items, hasMoreRaw = rawCount > 0)
        }

    private fun parseReviewList(arr: JSONArray): List<ReviewItem> =
        (0 until arr.length()).mapNotNull { i -> reviewFromJson(arr.getJSONObject(i)) }

    private fun reviewFromJson(json: JSONObject): ReviewItem? {
        val content = json.optString("content").ifBlank { return null }
        val comicJson = json.optJSONObject("md_comics") ?: return null
        val comic = comicFromJson(comicJson) ?: return null
        val title = if (json.isNull("title")) null else json.optString("title").ifBlank { null }
        val authorName = json.optJSONObject("identities")
            ?.optJSONObject("traits")
            ?.optString("username")
            ?.ifBlank { null }
        return ReviewItem(title = title, content = content, authorName = authorName, comic = comic)
    }

    // ─── Kapitoly ────────────────────────────────────────────────────────────

    /**
     * Stáhne kompletní seznam kapitol NAPŘÍČ VŠEMI JAZYKY (ne jen jedním).
     * Zpětně kompatibilní vstup přes [MangaSource] — vždy provede full scan
     * (pro inkrementální refresh s watermarkem volá [MangaRepository.refreshChapters]
     * přímo [getChapterListIncremental]).
     *
     * Dřív se filtrovalo přes `lang=` podle SettingsRepository.sourceLanguage - to je ale
     * nastavení PŘEKLADOVÉ funkce (z jakého jazyka OCR čte text), s katalogem kapitol ComicK
     * nemá nic společného. Efekt: titul, jehož překlad do zvoleného jazyka (výchozí "en")
     * zaostává za originálem, měl v appce synchronizovaný jen zlomek svých kapitol - "celkem
     * kapitol" (viz LibraryScreen.progressPercentFor - počítá UNIKÁTNÍ čísla kapitol napříč
     * všemi jazyky, duplicity už řeší SQL GROUP BY) tak vycházelo směšně nízké/špatné (např.
     * "100 % přečteno" u kapitoly 1 z titulu, který má ve skutečnosti 150+ kapitol - nahlásil
     * uživatel). Bez filtru appka vidí VŠECHNA existující čísla kapitol bez ohledu na jazyk
     * překladu (skutečné čtení stejně vždy jde přes zvlášť vyhledaný reálný zdroj, ne přímo
     * přes ComicK - viz ReaderViewModel.loadChapter, blokuje sourceId=="comick").
     */
    override suspend fun getChapterList(manga: SManga): List<SChapter> =
        getChapterListIncremental(
            manga = manga,
            context = IncrementalChapterContext(
                knownChaptersByUrl = emptyMap(),
                forceFullScan = true,
            ),
        ).chapters

    /**
     * Bezpečný hybridní inkrementální fetch kapitol ComicK (JIYU-109/116).
     *
     * V běžném refreshi (čerstvý safety-net watermark < 7 dnů a lokální kapitoly v DB):
     *  - pokud je znám `comickHid` (z DB nebo LRU cache), přeskočí se `/comic/{slug}` dotaz
     *    (s automatickým 404 fallbackem zpět na `/comic/{slug}`),
     *  - stáhne se nejdřív JEN 1. stránka (`/comic/{hid}/chapters?page=1&limit=60`),
     *  - politika [ComicKIncrementalPolicy] ověří směr řazení, vrcholové číslo, absenci
     *    in-place přečíslování, dostatečný trailing streak známých kapitol a shodu pole
     *    `total` -> při shodě bezpečný early-exit (1 request místo desítek),
     *  - při jakékoli anomálii (hluboký backfill indikovaný `total`, zrušení kapitoly,
     *    pokles hlavy, přečíslování, otočené řazení nebo překročení 5 inkrementálních stránek)
     *    se plynule eskaluje do paralelního dávkového full scanu zbývajících stránek.
     *
     * Periodický safety-net full scan (výchozí 7 dnů) kryje i zbývající hrany bez `total`
     * nebo se simultánním smazáním + backfillem s nulovou čistou změnou počtu.
     */
    override suspend fun getChapterListIncremental(
        manga: SManga,
        context: IncrementalChapterContext,
    ): IncrementalChapterResult = withContext(Dispatchers.IO) {
        val startedAtMs = System.currentTimeMillis()
        val plan = ComicKIncrementalPolicy.decideInitialPlan(
            knownChapterCount = context.knownChaptersByUrl.size,
            watermark = context.watermark,
            nowMs = context.nowMs,
            forceFullScan = context.forceFullScan,
        )
        if (plan != ComicKIncrementalPolicy.InitialFetchPlan.INCREMENTAL) {
            return@withContext runFullScan(
                manga = manga,
                context = context,
                startedAtMs = startedAtMs,
                mode = ChapterFetchMode.SCHEDULED_FULL_SCAN,
            )
        }

        val slug = manga.url.substringAfterLast("/")
        val (hid, page1) = fetchFirstPageWithHidResolution(slug, manga.url, context.knownRemoteId)

        // Prázdná 1. stránka nad existující DB = podezřelá odpověď (dočasný výpadek / DMCA):
        // nic nemažeme a stávající watermark zachováme beze změny.
        if (page1.rawCount == 0) {
            return@withContext IncrementalChapterResult(
                chapters = emptyList(),
                mode = ChapterFetchMode.INCREMENTAL_REACHED_END,
                isComplete = context.knownChaptersByUrl.isEmpty(),
                updatedWatermark = null,
                pagesFetched = 1,
            )
        }

        val collected = ArrayList<SChapter>(page1.chapters)
        var pagesFetched = 1
        val page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1.chapters)
        val page1TopChapter = ComicKIncrementalPolicy.maxPositiveChapterNumber(page1.chapters)
        val observedRemoteTotal = page1.remoteTotal

        // Krátký titul (< 60 kapitol): 1. stránka je zároveň celý archiv -> platný full scan.
        if (page1.isLast) {
            return@withContext IncrementalChapterResult(
                chapters = collected,
                mode = ChapterFetchMode.INCREMENTAL_REACHED_END,
                isComplete = true,
                updatedWatermark = ChapterFeedWatermark(
                    lastFullScanAt = context.nowMs,
                    lastRemoteTotal = observedRemoteTotal,
                    lastRemoteTopChapter = page1TopChapter,
                    lastRemotePage1Fingerprint = page1Fingerprint,
                ),
                pagesFetched = pagesFetched,
            )
        }

        val session = ComicKIncrementalPolicy.IncrementalSessionState(
            knownChaptersByUrl = context.knownChaptersByUrl,
            watermark = context.watermark,
            observedRemoteTotal = observedRemoteTotal,
            page1Fingerprint = page1Fingerprint,
            page1TopChapter = page1TopChapter,
        )

        var evaluation = session.evaluatePage(page1.page, page1.chapters)
        var nextPage = 2
        var reachedLastPage = false
        var timedOut = false

        while (evaluation.decision == ComicKIncrementalPolicy.IncrementalPageDecision.CONTINUE_INCREMENTAL &&
            nextPage <= ComicKIncrementalPolicy.MAX_INCREMENTAL_PAGES
        ) {
            val remainingMs = chapterListTimeoutMs - (System.currentTimeMillis() - startedAtMs)
            if (remainingMs <= 0L) {
                timedOut = true
                break
            }
            val pageData = withTimeoutOrNull(remainingMs) {
                fetchChapterPage(hid, manga.url, nextPage)
            }
            if (pageData == null) {
                timedOut = true
                break
            }
            pagesFetched++
            collected += pageData.chapters
            if (pageData.isLast) {
                reachedLastPage = true
                break
            }
            evaluation = session.evaluatePage(pageData.page, pageData.chapters)
            nextPage++
        }

        if (timedOut) {
            return@withContext IncrementalChapterResult(
                chapters = collected,
                mode = ChapterFetchMode.ESCALATED_FULL_SCAN,
                isComplete = false,
                updatedWatermark = null,
                pagesFetched = pagesFetched,
            )
        }

        if (reachedLastPage) {
            return@withContext IncrementalChapterResult(
                chapters = collected,
                mode = ChapterFetchMode.INCREMENTAL_REACHED_END,
                isComplete = true,
                updatedWatermark = ChapterFeedWatermark(
                    lastFullScanAt = context.nowMs,
                    lastRemoteTotal = observedRemoteTotal,
                    lastRemoteTopChapter = page1TopChapter,
                    lastRemotePage1Fingerprint = page1Fingerprint,
                ),
                pagesFetched = pagesFetched,
            )
        }

        if (evaluation.decision == ComicKIncrementalPolicy.IncrementalPageDecision.EARLY_EXIT) {
            // Early-exit: safety-net timestamp `lastFullScanAt` se NEPOSOUVÁ (periodický
            // full scan zůstává naplánován), ale aktualizujeme pozorovanou hlavu/total.
            val prevFullScanAt = context.watermark?.lastFullScanAt ?: 0L
            return@withContext IncrementalChapterResult(
                chapters = collected,
                mode = ChapterFetchMode.INCREMENTAL_EARLY_EXIT,
                isComplete = true,
                updatedWatermark = ChapterFeedWatermark(
                    lastFullScanAt = prevFullScanAt,
                    lastRemoteTotal = observedRemoteTotal ?: context.watermark?.lastRemoteTotal,
                    lastRemoteTopChapter = page1TopChapter ?: context.watermark?.lastRemoteTopChapter,
                    lastRemotePage1Fingerprint = page1Fingerprint ?: context.watermark?.lastRemotePage1Fingerprint,
                ),
                pagesFetched = pagesFetched,
            )
        }

        finishFullScanFrom(
            hid = hid,
            mangaUrl = manga.url,
            alreadyCollected = collected,
            alreadyPagesFetched = pagesFetched,
            firstPageToFetch = nextPage,
            page1Total = observedRemoteTotal,
            page1TopChapter = page1TopChapter,
            page1Fingerprint = page1Fingerprint,
            context = context,
            startedAtMs = startedAtMs,
            mode = ChapterFetchMode.ESCALATED_FULL_SCAN,
        )
    }

    private suspend fun runFullScan(
        manga: SManga,
        context: IncrementalChapterContext,
        startedAtMs: Long,
        mode: ChapterFetchMode,
    ): IncrementalChapterResult {
        val slug = manga.url.substringAfterLast("/")
        val (hid, page1) = fetchFirstPageWithHidResolution(slug, manga.url, context.knownRemoteId)

        if (page1.rawCount == 0) {
            val emptyIsValidBaseline = context.knownChaptersByUrl.isEmpty()
            return IncrementalChapterResult(
                chapters = emptyList(),
                mode = mode,
                isComplete = emptyIsValidBaseline,
                updatedWatermark = if (emptyIsValidBaseline) {
                    ChapterFeedWatermark(
                        lastFullScanAt = context.nowMs,
                        lastRemoteTotal = page1.remoteTotal,
                        lastRemoteTopChapter = null,
                        lastRemotePage1Fingerprint = null,
                    )
                } else {
                    null
                },
                pagesFetched = 1,
            )
        }

        val page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1.chapters)
        val page1TopChapter = ComicKIncrementalPolicy.maxPositiveChapterNumber(page1.chapters)

        if (page1.isLast) {
            return IncrementalChapterResult(
                chapters = page1.chapters,
                mode = mode,
                isComplete = true,
                updatedWatermark = ChapterFeedWatermark(
                    lastFullScanAt = context.nowMs,
                    lastRemoteTotal = page1.remoteTotal,
                    lastRemoteTopChapter = page1TopChapter,
                    lastRemotePage1Fingerprint = page1Fingerprint,
                ),
                pagesFetched = 1,
            )
        }

        return finishFullScanFrom(
            hid = hid,
            mangaUrl = manga.url,
            alreadyCollected = ArrayList(page1.chapters),
            alreadyPagesFetched = 1,
            firstPageToFetch = 2,
            page1Total = page1.remoteTotal,
            page1TopChapter = page1TopChapter,
            page1Fingerprint = page1Fingerprint,
            context = context,
            startedAtMs = startedAtMs,
            mode = mode,
        )
    }

    private suspend fun finishFullScanFrom(
        hid: String,
        mangaUrl: String,
        alreadyCollected: ArrayList<SChapter>,
        alreadyPagesFetched: Int,
        firstPageToFetch: Int,
        page1Total: Int?,
        page1TopChapter: Float?,
        page1Fingerprint: String?,
        context: IncrementalChapterContext,
        startedAtMs: Long,
        mode: ChapterFetchMode,
    ): IncrementalChapterResult {
        val remainingMaxPages = (MAX_CHAPTER_PAGES - (firstPageToFetch - 1)).coerceAtLeast(0)
        var pagesFetched = alreadyPagesFetched
        var reachedLastPage = false

        val finishedBeforeTimeout = if (remainingMaxPages == 0) {
            true
        } else {
            val remainingTimeoutMs = chapterListTimeoutMs - (System.currentTimeMillis() - startedAtMs)
            if (remainingTimeoutMs <= 0L) {
                false
            } else {
                // Pokud API vrátilo `total`, omezíme batchSize na zbývající očekávaný počet
                // stránek (1..4), abychom neposílali zbytečné spekulativní prázdné requesty za
                // koncem krátkých 2-4stránkových titulů. Pokud by `total` bylo podhodnocené,
                // fetchPagesBatched pokračuje dál dokud nedorazí skutečné `isLast = true`.
                val batchSize = page1Total?.takeIf { it > 0 }?.let { total ->
                    val estimatedPagesToConfirmEnd = (total / ComicKIncrementalPolicy.PAGE_SIZE) + 1
                    (estimatedPagesToConfirmEnd - firstPageToFetch + 1).coerceIn(1, 4)
                } ?: 4
                // Casovy strop na CELOU smycku navic ke stropu poctu stranek vyse -
                // onBatch plni `alreadyCollected` inkrementalne v poradi stranek, takze
                // ani pri timeoutu nezahodime doted stazene stranky (audit #5).
                withTimeoutOrNull(remainingTimeoutMs) {
                    fetchPagesBatched<ComicKChapterPage>(
                        firstPage = firstPageToFetch,
                        maxPages = remainingMaxPages,
                        batchSize = batchSize,
                        onBatch = { batch ->
                            for (pageData in batch) {
                                alreadyCollected += pageData.chapters
                                pagesFetched++
                                if (pageData.isLast) reachedLastPage = true
                            }
                        },
                    ) { page ->
                        val pageData = fetchChapterPage(hid, mangaUrl, page)
                        PageBatch(listOf(pageData), isLast = pageData.isLast)
                    }
                    true
                } != null
            }
        }

        val isComplete = finishedBeforeTimeout && reachedLastPage
        return IncrementalChapterResult(
            chapters = alreadyCollected,
            mode = mode,
            isComplete = isComplete,
            updatedWatermark = if (isComplete) {
                ChapterFeedWatermark(
                    lastFullScanAt = context.nowMs,
                    lastRemoteTotal = page1Total,
                    lastRemoteTopChapter = page1TopChapter,
                    lastRemotePage1Fingerprint = page1Fingerprint,
                )
            } else {
                null
            },
            pagesFetched = pagesFetched,
        )
    }

    private suspend fun fetchFirstPageWithHidResolution(
        slug: String,
        mangaUrl: String,
        knownRemoteId: String?,
    ): Pair<String, ComicKChapterPage> {
        val fastHid = knownRemoteId?.takeIf { it.isNotBlank() }
            ?: synchronized(slugHidCache) { slugHidCache[slug] }
        if (fastHid != null) {
            try {
                val page1 = fetchChapterPage(fastHid, mangaUrl, page = 1)
                synchronized(slugHidCache) { slugHidCache[slug] = fastHid }
                return fastHid to page1
            } catch (e: HttpStatusIOException) {
                if (e.code != 404) throw e
                // Zastaralý / neshodný hint nebo cache HID -> zneplatnit a přeložit přes /comic/{slug}.
                synchronized(slugHidCache) { slugHidCache.remove(slug) }
                synchronized(comicDetailCache) { comicDetailCache.remove(slug) }
            }
        }
        val hid = fetchHidBySlug(slug, bypassCache = fastHid != null)
        val page1 = fetchChapterPage(hid, mangaUrl, page = 1)
        return hid to page1
    }

    private suspend fun fetchHidBySlug(slug: String, bypassCache: Boolean = false): String {
        val detailJson = fetchComicDetailJson(
            slug = slug,
            notFoundMessage = NOT_FOUND_DETAIL_MESSAGE,
            bypassCache = bypassCache,
        )
        val hid = detailJson.getJSONObject("comic").getString("hid")
        if (hid.isNotBlank()) {
            synchronized(slugHidCache) { slugHidCache[slug] = hid }
        }
        return hid
    }

    private suspend fun <T> withResolvedHid(slug: String, block: suspend (String) -> T): T {
        val cachedHid = synchronized(slugHidCache) { slugHidCache[slug] }
        if (cachedHid != null) {
            try {
                return block(cachedHid)
            } catch (e: HttpStatusIOException) {
                if (e.code != 404) throw e
                synchronized(slugHidCache) { slugHidCache.remove(slug) }
                synchronized(comicDetailCache) { comicDetailCache.remove(slug) }
                val freshHid = fetchHidBySlug(slug, bypassCache = true)
                if (freshHid == cachedHid) throw e
                return block(freshHid)
            }
        }
        val hid = fetchHidBySlug(slug)
        return block(hid)
    }

    private fun detailLockFor(slug: String) =
        detailLocks[(slug.hashCode() and Int.MAX_VALUE) % detailLocks.size]

    private fun searchLockFor(key: String) =
        searchLocks[(key.hashCode() and Int.MAX_VALUE) % searchLocks.size]

    private suspend fun fetchComicDetailJson(
        slug: String,
        notFoundMessage: String? = null,
        bypassCache: Boolean = false,
    ): JSONObject {
        if (!bypassCache) {
            synchronized(comicDetailCache) { comicDetailCache[slug] }
                ?.takeIf { nowMs() - it.fetchedAtMs < DETAIL_CACHE_TTL_MS }
                ?.let { return it.json }
        }
        return detailLockFor(slug).withLock {
            if (!bypassCache) {
                synchronized(comicDetailCache) { comicDetailCache[slug] }
                    ?.takeIf { nowMs() - it.fetchedAtMs < DETAIL_CACHE_TTL_MS }
                    ?.let { return@withLock it.json }
            }
            val json = getObject("$apiBase/comic/$slug", notFoundMessage = notFoundMessage)
            val comic = json.optJSONObject("comic")
            val hid = if (comic != null && !comic.isNull("hid")) {
                comic.optString("hid").takeIf { it.isNotBlank() }
            } else null
            if (hid != null) {
                synchronized(slugHidCache) { slugHidCache[slug] = hid }
                synchronized(comicDetailCache) { comicDetailCache[slug] = TimedJson(json, nowMs()) }
            }
            json
        }
    }

    private data class ComicKChapterPage(
        val page: Int,
        val chapters: List<SChapter>,
        val rawCount: Int,
        val remoteTotal: Int?,
        val isLast: Boolean,
    )

    private suspend fun fetchChapterPage(hid: String, mangaUrl: String, page: Int): ComicKChapterPage {
        val pageSize = ComicKIncrementalPolicy.PAGE_SIZE
        val url = "$apiBase/comic/$hid/chapters?page=$page&limit=$pageSize"
        val json = getObject(url)
        val arr = json.optJSONArray("chapters")
        val rawCount = arr?.length() ?: 0
        val items = arr?.let { a ->
            (0 until a.length()).mapNotNull { i -> chapterFromJson(a.getJSONObject(i), mangaUrl) }
        }.orEmpty()
        val remoteTotal = if (json.has("total") && !json.isNull("total")) {
            json.optInt("total", -1).takeIf { it >= 0 }
        } else {
            null
        }
        // Méně výsledků než pageSize (nebo chybějící pole) = poslední stránka.
        return ComicKChapterPage(
            page = page,
            chapters = items,
            rawCount = rawCount,
            remoteTotal = remoteTotal,
            isLast = rawCount < pageSize,
        )
    }

    // ─── Stránky kapitoly ────────────────────────────────────────────────────

    /**
     * Stáhne seznam stránek kapitoly.
     * chapter.url je ve formátu "$apiBase/chapter/{hid}".
     * Obrázky jsou hostované na meo.comick.pictures/{b2key}.
     */
    override suspend fun getPageList(chapter: SChapter): List<Page> =
        withContext(Dispatchers.IO) {
            val chHid = chapter.url.substringAfterLast("/")
            val json = getObject("$apiBase/chapter/$chHid")
            val images = json.getJSONObject("chapter").getJSONArray("md_images")

            (0 until images.length()).map { i ->
                val img = images.getJSONObject(i)
                val b2key = img.getString("b2key")
                val imageUrl = "$coverBase/$b2key"
                Page(index = i, url = imageUrl, imageUrl = imageUrl)
            }
        }

    // ─── Privátní pomocné funkce ─────────────────────────────────────────────

    /**
     * api.comick.dev je za Cloudflare a bez prohlížečového User-Agentu vrací 403
     * "Just a moment..." (WAF pravidlo na základě UA, ne skutečná JS výzva) - zjištěno
     * auditem 2026-07-27. S touhle hlavičkou requesty prochází bez CloudflareInterceptor
     * (rychlejší a spolehlivější než čekat na jeho WebView-based řešení výzvy).
     */
    private fun requestBuilder(url: String) = Request.Builder().url(url)
        .header("User-Agent", CloudflareInterceptor.CHROME_UA)

    // IOException, ne check()/IllegalStateException - RetryInterceptor (AppModule.kt) chyta
    // jen IOException, takze IllegalStateException tenhle retry uplne obejde (nahlaseno v auditu).
    // executeCancellable: zrusene vyhledavani / timeout okamzite zrusi i OkHttp socket a uvolni permit.
    private suspend fun getArray(url: String): JSONArray {
        val request = requestBuilder(url).build()
        return client.newCall(request).executeCancellable { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw HttpStatusIOException(response.code, "ComicK API chyba ${response.code}: $url")
            }
            JSONArray(body)
        }
    }

    private class HttpStatusIOException(val code: Int, message: String) : java.io.IOException(message)

    private suspend fun getObject(url: String, notFoundMessage: String? = null): JSONObject {
        val request = requestBuilder(url).build()
        return client.newCall(request).executeCancellable { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw HttpStatusIOException(
                    code = response.code,
                    message = if (response.code == 404 && notFoundMessage != null) notFoundMessage else "ComicK API chyba ${response.code}: $url",
                )
            }
            JSONObject(body)
        }
    }

    /** Převede jeden objekt z výsledků hledání na SManga. */
    private fun parseComicList(arr: JSONArray): List<SManga> =
        (0 until arr.length()).mapNotNull { i -> comicFromJson(arr.getJSONObject(i)) }

    /**
     * Jeden komiks z `/v1.0/search`, `/group/{slug}`'s `comics[]`, i `/top`'s
     * `news`/`completions`/`topFollowNewComics`/`topFollowComics` - všechny mají
     * stejný tvar položky, proto jedna sdílená funkce.
     */
    private fun comicFromJson(comic: JSONObject): SManga? {
        val title = preferredTitle(comic) ?: return null
        val slug  = comic.optString("slug").ifBlank { return null }

        // Titulní obrázek: první položka md_covers s neprázdným b2key
        val coverUrl = comic.optJSONArray("md_covers")
            ?.let { covers ->
                (0 until covers.length()).firstNotNullOfOrNull { j ->
                    covers.getJSONObject(j).optString("b2key").ifBlank { null }
                }
            }
            ?.let { b2key -> "$coverBase/$b2key" }

        // isNull() guard: stejny zavedeny bug jako u demographic/final_chapter jinde v tomhle
        // souboru - org.json.optString() na poli s JSON hodnotou null vraci doslovny "null".
        val lastChapter = if (comic.isNull("last_chapter")) null else comic.optDouble("last_chapter").takeIf { !it.isNaN() }?.toFloat()

        // md_titles jdou i do alternateTitles - cross-katalog parovani (relink,
        // verifyContentType) je potrebuje: ComicKuv zobrazovany nazev se casto lisi
        // od nazvu na zdrojovem webu ("99 Reinforced Wood Stick" vs "+99 Reinforced
        // Wooden Stick") a bez alt title se presna normalizovana shoda nenajde.
        val titlesArr = comic.optJSONArray("md_titles")
        val alternateTitles = mutableListOf<String>()
        if (titlesArr != null) {
            for (i in 0 until titlesArr.length()) {
                val t = titlesArr.optJSONObject(i) ?: continue
                val name = if (t.isNull("title")) null else t.optString("title").ifBlank { null }
                if (name != null && name != title) alternateTitles.add(name)
            }
        }

        return SManga(
            sourceId    = id,
            url         = "$apiBase/comic/$slug",
            title       = title,
            coverUrl    = coverUrl,
            contentType = contentTypeFromCountry(comic.optString("country")),
            countryOfOrigin = comic.optString("country").takeIf { it.isNotBlank() },
            lastChapter = lastChapter,
            alternateTitles = alternateTitles.distinct().take(8),
        )
    }

    /**
     * Vybere zobrazovany nazev titulu. Pole "title" u listovych odpovedi (/top, /v1.0/search,
     * md_comics v /chapter) byva v ORIGINALNIM pismu (japonsky/korejsky - overeno zive, napr.
     * "探索者イリアスは人見知り..."), proto preferujeme anglicky nazev z md_titles:
     *
     * 1) lang=="en" s is_default (oficialni anglicky nazev - "The Top Dungeon Farmer")
     * 2) prvni lang=="en" (fanouskovsky anglicky nazev)
     * 3) is_default v romanizovanych jazycich (co ComicK web ukazuje, kdyz EN neexistuje)
     * 4) prvni romanizovany
     * 5) puvodni "title" (fallback, kdyz md_titles chybi - napr. md_comics v /chapter
     *    muze mit jen title/slug/md_covers)
     */
    private fun preferredTitle(comic: JSONObject): String? {
        val primary = if (comic.isNull("title")) null else comic.optString("title").ifBlank { null }
        val titles = comic.optJSONArray("md_titles") ?: return primary
        var enDefault: String? = null
        var en: String? = null
        var romajiDefault: String? = null
        var romaji: String? = null
        for (i in 0 until titles.length()) {
            val t = titles.optJSONObject(i) ?: continue
            if (t.isNull("title")) continue
            val name = t.optString("title").ifBlank { continue }
            val isDefault = t.optBoolean("is_default", false)
            when (t.optString("lang")) {
                "en" -> if (isDefault) enDefault = name else if (en == null) en = name
                in ROMANIZED_LANGS -> if (isDefault) romajiDefault = name else if (romaji == null) romaji = name
            }
        }
        return enDefault ?: en ?: romajiDefault ?: romaji ?: primary
    }

    /** ComicK nema vlastni "contentType" pole - odvozujeme ho z puvodu (jp/kr/cn).
     * Zbytek (vc. Comick "others" bucketu) pada na MANGA zamerne: contentType ridi
     * cross-source resolver (isSameContentGroup) a OTHER by tituly nikdy nevyresolvovalo.
     * internal kvuli testu. */
    internal fun contentTypeFromCountry(country: String): String = when (country) {
        "jp"  -> "MANGA"
        "kr"  -> "MANHWA"
        "cn"  -> "MANHUA"
        else  -> "MANGA"
    }

    /** Převede jeden objekt kapitoly na SChapter, nebo null pokud chybí hid. */
    private fun chapterFromJson(json: JSONObject, mangaUrl: String): SChapter? {
        val chHid = json.optString("hid").ifBlank { return null }
        val chap  = if (json.isNull("chap")) "0" else json.optString("chap", "0").ifBlank { "0" }
        // ComicK API vraci "vol"/"title" jako JSON null (ne jako chybejici klic) -
        // org.json.optString() na JSONObject.NULL vraci doslovny retezec "null",
        // proto je nutne nejdriv zkontrolovat isNull(), ne az .ifBlank {}.
        val vol   = if (json.isNull("vol")) null else json.optString("vol").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
        val title = if (json.isNull("title")) null else json.optString("title").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }

        val chapterNum = chap.toFloatOrNull() ?: 0f
        val name = buildString {
            if (vol != null) append("Vol.$vol ")
            append("Ch.$chap")
            if (!title.isNullOrBlank()) append(" – $title")
        }

        val groups = parseGroups(json)

        return SChapter(
            sourceId        = id,
            mangaUrl        = mangaUrl,
            url             = "$apiBase/chapter/$chHid",
            name            = name,
            chapterNumber   = chapterNum,
            dateUpload      = parseIso(json.optString("created_at")),
            volume          = vol,
            scanlationGroup = groups.joinToString(", ") { it.name }.ifBlank { null },
            groups          = groups,
            // ComicK vraci jednu logickou kapitolu per jazyk ("en", "pt-br", ...) -
            // bez zachovani jazyka se v detailu michaly duplicity (audit: uzivatel
            // hlasil stejnou kapitolu anglicky i portugalsky vedle sebe).
            language        = if (json.isNull("lang")) null else json.optString("lang").ifBlank { null },
        )
    }

    /**
     * "group_name" je autoritativní seznam jmen/pořadí skupin u kapitoly.
     * "md_chapters_groups" ho jen doplňuje o slug a hezčí zobrazovací jméno, ale
     * ověřeno živě na API: může být kratší, nebo úplně `[]`, i když group_name
     * prázdné není (např. smazaná/anonymizovaná skupina u starší kapitoly).
     * Párujeme podle indexu; chybějící index = jen jméno z group_name bez slugu.
     *
     * Stejný bug jako u vol/title v [chapterFromJson]: "group_name[i]" i
     * "md_groups.title"/"md_groups.slug" umí ComicK vracet jako JSON null, proto
     * isNull() guard před optString() i tady. internal kvůli testu.
     */
    internal fun parseGroups(json: JSONObject): List<SGroup> {
        val names = json.optJSONArray("group_name") ?: return emptyList()
        val mdGroups = json.optJSONArray("md_chapters_groups")
        return (0 until names.length()).map { i ->
            val rawName = if (names.isNull(i)) "" else names.optString(i)
            val mdGroup = mdGroups?.optJSONObject(i)?.optJSONObject("md_groups")
            SGroup(
                name = mdGroup?.takeIf { !it.isNull("title") }?.optString("title")?.ifBlank { null } ?: rawName,
                slug = mdGroup?.takeIf { !it.isNull("slug") }?.optString("slug")?.ifBlank { null },
            )
        }
    }

    private fun parseIso(iso: String): Long = try {
        java.time.Instant.parse(iso).toEpochMilli()
    } catch (e: Exception) { e.rethrowIfControl();
        // 0L, ne now() - stejna konvence jako u vsech ostatnich zdroju v appce (DemonicScans,
        // MangaDex, MangaWorld, ...). now() by poskozene/neparsovatelne datum udelalo tise
        // "nejnovejsi" misto "nejstarsi/nezname" (nahlaseny bug).
        0L
    }

    private companion object {
        /** Přepsané/anglické varianty md_titles - jiné skripty (ar, bn, ...) k porovnání s ostatními zdroji nejsou k ničemu. */
        val ROMANIZED_LANGS = setOf("en", "ja-ro", "ko-ro", "zh-ro", "zh-hk-ro", "ru-ro")

        /** Viz komentář u [getChapterList] - celkový strop na stránkovací smyčku. */
        const val CHAPTER_LIST_TIMEOUT_MS = 60_000L

        /** Strop počtu stránek (500 × 60 = 30 000 kapitol) proti nekonečnému stránkování. */
        const val MAX_CHAPTER_PAGES = 500

        /** Velikost in-memory LRU cache `slug -> hid`. */
        const val MAX_CACHED_HIDS = 1024

        /** Velikost a TTL in-memory LRU cache pro `/comic/{slug}` (5 min). */
        const val MAX_CACHED_DETAILS = 128
        const val DETAIL_CACHE_TTL_MS = 5L * 60 * 1000L

        /** Velikost a TTL in-memory LRU cache pro `searchAdvanced` (2 min). */
        const val MAX_CACHED_SEARCHES = 64
        const val SEARCH_CACHE_TTL_MS = 2L * 60 * 1000L

        /** TTL pro `/top` feed (15 min) - po expiraci nebo při forceRefresh se stáhne čerstvý. */
        const val TOP_CACHE_TTL_MS = 15L * 60 * 1000L

        const val NOT_FOUND_DETAIL_MESSAGE =
            "ComicK tenhle titul přes veřejné API neposkytuje (časté u 18+ obsahu)"
    }
}

/** Výsledek [ComicKSource.getTitleInfo] - alternativní názvy pro cross-source hledání + content_rating pro adult filtr. */
data class ComicKTitleInfo(
    val alternateTitles: List<String>,
    val contentRating: String?,
)

/** Výsledek [ComicKSource.getGroup] - metadata skupiny + tituly, které přeložila. */
data class GroupInfo(
    val title: String,
    val followCount: Int,
    val chapterCount: Int,
    val comics: List<SManga>,
)

/** Jedna obálka ze seznamu [ComicKSource.getCoverGallery] - svazek může být neznámý (staré/fan uploady). */
data class SCover(
    val volume: String?,
    val imageUrl: String,
)

/** Jedna položka z [ComicKSource.getGenreList] - `group` "Genre" = žánr, cokoliv jiného = tag. */
data class ComicKGenreOption(
    val name: String,
    val slug: String,
    val group: String,
)

/** Vstup pro [ComicKSource.searchAdvanced] - viz komentář u funkce pro ověřené hodnoty parametrů. */
data class ComicKSearchFilters(
    val query: String = "",
    val genres: List<String> = emptyList(),
    val excludeGenres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val excludeTags: List<String> = emptyList(),
    val demographics: List<Int> = emptyList(),
    val countries: List<String> = emptyList(),
    val status: Int? = null,
    val contentRating: String? = null,
    val minChapters: Int? = null,
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    val sortBy: String = "follow",
) {
    val isActive: Boolean
        get() = genres.isNotEmpty() || excludeGenres.isNotEmpty() ||
            tags.isNotEmpty() || excludeTags.isNotEmpty() ||
            demographics.isNotEmpty() || countries.isNotEmpty() ||
            status != null || contentRating != null ||
            minChapters != null || yearFrom != null || yearTo != null
}

/** Výsledek [ComicKSource.getTop] - data pro ComicK domovskou obrazovku (5 sekcí). Klíče map jsou "7"/"30"/"90" (dny). */
data class TopFeed(
    val recentlyAdded: List<SManga>,
    val completed: List<SManga>,
    val popularNew: Map<String, List<SManga>>,
    val mostRecentPopular: Map<String, List<SManga>>,
    val recentReviews: List<ReviewItem>,
)

/** Jedna recenze z `/top`'s `recentReviews[]` - `title` může chybět (recenze bez nadpisu). */
data class ReviewItem(
    val title: String?,
    val content: String,
    val authorName: String?,
    val comic: SManga,
)

/** Jedna položka z [ComicKSource.getUpdates] - kapitola + komiks, kterému patří, + počty lajků/komentářů. */
data class ChapterUpdate(
    val chapter: SChapter,
    val comic: SManga,
    val upCount: Int,
    val commentCount: Int,
)

/** Stránka výsledku [ComicKSource.getUpdatesPage] - [hasMoreRaw] říká, zda server vrátil neprázdnou stránku před klientským filtrem. */
data class ChapterUpdatesPage(
    val items: List<ChapterUpdate>,
    val hasMoreRaw: Boolean,
)

/** Jedna stránka výsledku [ComicKSource.getComments] - `hasMore` řídí "Načíst další". */
data class ComicKCommentsPage(
    val comments: List<ComicKComment>,
    val total: Int,
    val hasMore: Boolean,
)

/** Jedno doporučení z [ComicKSource.getRecommendations] - `upCount` je počet palců nahoru, co má na ComicK webu. */
data class ComicKRecommendation(
    val manga: SManga,
    val upCount: Int,
)

/** Jeden komentář pod titulem - `replies` jsou jen jednu úroveň vnořené, stejně jako na ComicK webu. */
data class ComicKComment(
    val id: Long,
    val content: String,
    val username: String,
    val avatarUrl: String?,
    val upCount: Int,
    val downCount: Int,
    val createdAt: Long,
    val replies: List<ComicKComment>,
)
