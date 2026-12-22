package com.haise.jiyu.source.naver

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.fetchPagesParallel
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.util.resolveSourceUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Naver Webtoon (comic.naver.com) - korejsky RAW zdroj, prvni v katalogu pro hangul OCR
 * vetev (C4). Na rozdil od aggregtoru jde o oficialni platformu - kapitoly zdarma jsou
 * legitimni obsah, placene (`charge=true`) a adult/overene vekem tituly se filtruji ven
 * (bez loginu by stejne nic vratily).
 *
 * Web samotny je dnes JS SPA shell, ale pod nim zije interni JSON API, ktere SPA sama
 * pouziva - vsechny endpointy overene zive 2026-12-22 bez anti-bot vrstvy (desktop UA
 * + Referer staci):
 *
 * - `GET /api/webtoon/titlelist/weekday?order=view` - cely aktivni katalog jednim
 *   JSONem (~325kB): mapa den-v-tednu -> tituly (titleId, titleName, author,
 *   thumbnailUrl, starScore, viewCount, adult, finish). Klient strankuje sam.
 * - `GET /api/webtoon/titlelist/genre?genre=X&order=view&page=N` - zanrovy vypis,
 *   server-side strankovany po 25. Neplatny klic vraci HTTP 500 (overeno proti
 *   garbage klici) - platne klice jsou v [GENRES] a jejich mapovani na korejske
 *   nazvy je extrahovane z curationTagList realnych titulu (romance = PURE!).
 * - `GET /api/search/webtoon?keyword=X&page=N` - fulltext (nazev i synopse),
 *   strankovany po 10 (overena nulova kolize stranek).
 * - `GET /api/article/list/info?titleId=X` - metadata titulu: synopsis,
 *   communityArtists (ARTIST_WRITER/ARTIST_PAINTER), curationTagList (zanry),
 *   finished/rest flagy, favoriteCount.
 * - `GET /api/article/list?titleId=X&page=N` - seznam kapitol, FIXNE 20/stranku
 *   (pageSize parametr server ignoruje - overeno), totalPages v pageInfo; u titulu
 *   se stovkami kapitol se tah paralelne (fetchPagesParallel). `charge=true` polozky
 *   jsou placene a vynechaji se.
 * - `GET /webtoon/detail?titleId=X&no=N` - viewer je plne server-renderovany,
 *   stranky jako prime `<img id="content_image_I" src="...">` na CDN
 *   image-comic.pstatic.net.
 *
 * Obrazky maji hotlink ochranu: bez `Referer: https://comic.naver.com/` vraci CDN 403
 * (overeno zive) - resi se globalne v AppModule.hotlinkReferers, ne tady.
 */
@Singleton
class NaverWebtoonSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "naver"
    override val name = "Naver Webtoon (KR)"
    override val contentType = "MANHWA"
    override val language = "ko"
    override val homepageUrl get() = base

    // Katalog nema smysluplne "nejnovetsi" razeni (weekday endpoint je jedna nemenna
    // mnozina razena popularitou) - prepinac Popularni/Nejnovejsi by lhal.
    override val supportsSortOrder: Boolean get() = false

    private val base = "https://comic.naver.com"

    private fun get(url: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .header("Accept-Language", "ko")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // ---- Katalog (weekday blob) -------------------------------------------------------------
    // Cely aktivni katalog je jeden ~325kB JSON, ktery se hodi cachovat - prochazeni
    // po strankach by jinak opakovalo ten samy velky fetch pro kazdou stranku.
    // TTL 30min: novy denni update titulu stejne nespolkne (klicove je viewCount razeni).

    private data class CatalogCache(val fetchedAt: Long, val titles: List<SManga>)

    private val catalogMutex = Mutex()
    private var catalogCache: CatalogCache? = null

    private suspend fun catalogTitles(): List<SManga> {
        catalogMutex.withLock {
            val now = System.currentTimeMillis()
            catalogCache?.takeIf { now - it.fetchedAt < CATALOG_TTL_MS }?.let { return it.titles }
            val json = JSONObject(get("$base/api/webtoon/titlelist/weekday?order=view"))
            val map = json.optJSONObject("titleListMap") ?: return emptyList()
            val byId = LinkedHashMap<Int, SManga>()
            for (day in map.keys().asSequence().toList()) {
                val arr = map.optJSONArray(day) ?: continue
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    val title = mangaFromCatalogJson(t) ?: continue
                    val key = t.optInt("titleId")
                    // Titul se vyskytuje jen pod jednim dnem, ale dedup pro jistotu
                    // (razeni: prvni vyskyt v poradi iterace - nize se prestehuje podle viewCount).
                    byId.putIfAbsent(key, title)
                }
            }
            val sorted = byId.values.sortedByDescending { it.followCount ?: 0 }
            catalogCache = CatalogCache(now, sorted)
            return sorted
        }
    }

    private fun mangaFromCatalogJson(t: JSONObject): SManga? {
        if (t.optBoolean("adult")) return null
        val titleId = t.optInt("titleId").takeIf { it > 0 } ?: return null
        val name = t.optString("titleName").ifBlank { return null }
        return SManga(
            sourceId = id,
            url = "/webtoon/list?titleId=$titleId",
            title = name,
            coverUrl = t.optString("thumbnailUrl").ifBlank { null },
            author = t.optString("author").ifBlank { null },
            status = if (t.optBoolean("finish")) "Complete" else "Ongoing",
            rating = t.optDouble("starScore").takeIf { !it.isNaN() && it > 0 }?.let { it / 2.0 },
            // viewCount neni follow - ale jako proxy pro popularitni razeni katalogu
            // slouzi dobre (followCount se jinud u katalogu nenaplnuje, semanticke
            // zneuziti je zdokumentovane tady, ne skryte).
            followCount = t.optLong("viewCount").toInt(),
            contentType = "MANHWA",
            countryOfOrigin = "kr",
        )
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (filter.genres.isNotEmpty()) {
                return@withContext genreListing(filter.genres.first(), page)
            }
            val all = catalogTitles()
            val from = (page - 1) * CATALOG_PAGE_SIZE
            if (from >= all.size) emptyList() else all.drop(from).take(CATALOG_PAGE_SIZE)
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun genreListing(genre: String, page: Int): List<SManga> {
        val json = JSONObject(get("$base/api/webtoon/titlelist/genre?genre=$genre&order=view&page=$page"))
        val arr = json.optJSONArray("titleList") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { mangaFromCatalogJson(it) }
        }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext getPopular(page, filter)
        if (filter.genres.isNotEmpty()) return@withContext getPopular(page, filter)
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val json = JSONObject(get("$base/api/search/webtoon?keyword=$q&page=$page"))
            val arr = json.optJSONArray("searchList") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val t = arr.optJSONObject(i) ?: return@mapNotNull null
                // nineteen = adult overeni na cteni kapitol - bez loginu mrtve tituly.
                if (t.optBoolean("adult") || t.optBoolean("nineteen")) return@mapNotNull null
                val titleId = t.optInt("titleId").takeIf { it > 0 } ?: return@mapNotNull null
                val name = t.optString("titleName").ifBlank { return@mapNotNull null }
                SManga(
                    sourceId = id,
                    url = "/webtoon/list?titleId=$titleId",
                    title = name,
                    coverUrl = t.optString("thumbnailUrl").ifBlank { null },
                    author = t.optString("displayAuthor").ifBlank { null },
                    description = t.optString("synopsis").ifBlank { null },
                    status = if (t.optBoolean("finished")) "Complete" else "Ongoing",
                    contentType = "MANHWA",
                    countryOfOrigin = "kr",
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val titleId = titleIdFrom(manga.url) ?: return@withContext manga
        try {
            val json = JSONObject(get("$base/api/article/list/info?titleId=$titleId"))
            val artists = json.optJSONArray("communityArtists")
            var writer: String? = null
            var painter: String? = null
            if (artists != null) {
                for (i in 0 until artists.length()) {
                    val a = artists.optJSONObject(i) ?: continue
                    val types = a.optJSONArray("artistTypeList")
                    val typesStr = (0 until (types?.length() ?: 0)).joinToString(",") { types.optString(it) }
                    val nm = a.optString("name").ifBlank { null } ?: continue
                    if ("ARTIST_WRITER" in typesStr && writer == null) writer = nm
                    if ("ARTIST_PAINTER" in typesStr && painter == null) painter = nm
                }
            }
            val genres = mutableListOf<String>()
            val tags = json.optJSONArray("curationTagList")
            if (tags != null) {
                for (i in 0 until tags.length()) {
                    val tag = tags.optJSONObject(i) ?: continue
                    val urlPath = tag.optString("urlPath")
                    if ("genre=" in urlPath) {
                        tag.optString("tagName").ifBlank { null }?.let { genres.add(it) }
                    }
                }
            }
            manga.copy(
                description = json.optString("synopsis").ifBlank { null } ?: manga.description,
                author = writer ?: manga.author,
                artist = painter,
                genres = genres.ifEmpty { manga.genres },
                status = when {
                    json.optBoolean("finished") -> "Complete"
                    json.optBoolean("rest") -> "Hiatus"
                    else -> "Ongoing"
                },
                contentType = "MANHWA",
                countryOfOrigin = "kr",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    // ---- Kapitoly ---------------------------------------------------------------------------
    // Fixnich 20/stranku (pageSize server ignoruje - overeno zive), u Tower of God
    // (653 kapitol = 33 stranek) by sekvencni smycka stala 33 RTT - proto paralelni
    // davka pres celou znamou vysku (totalPages vi prvni stranka z pageInfo).

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val titleId = titleIdFrom(manga.url) ?: return@withContext emptyList()
        try {
            val first = fetchChapterPage(titleId, 1, manga.url)
            val totalPages = first.second
            val rest = if (totalPages > 1) {
                fetchPagesParallel(2, totalPages, parallelism = 4) { p ->
                    fetchChapterPage(titleId, p, manga.url).first
                }
            } else emptyList()
            first.first + rest
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    /** Vrati (kapitoly stranky, celkovy pocet stranek podle pageInfo). */
    private fun fetchChapterPage(titleId: Int, page: Int, mangaUrl: String): Pair<List<SChapter>, Int> {
        val json = JSONObject(get("$base/api/article/list?titleId=$titleId&page=$page"))
        val totalPages = json.optJSONObject("pageInfo")?.optInt("totalPages") ?: 1
        val arr = json.optJSONArray("articleList") ?: return emptyList<SChapter>() to totalPages
        // Lokalni instance kvuli thread-safety SimpleDateFormatu (paralelni fetch).
        val dateFormat = SimpleDateFormat("yy.MM.dd", Locale.US)
        val chapters = (0 until arr.length()).mapNotNull { i ->
            val a = arr.optJSONObject(i) ?: return@mapNotNull null
            // Placene kapitoly (charge) bez loginu nic nevrati - vynechat.
            if (a.optBoolean("charge")) return@mapNotNull null
            val no = a.optInt("no").takeIf { it > 0 } ?: return@mapNotNull null
            val subtitle = a.optString("subtitle").ifBlank { "Episode $no" }
            val date = a.optString("serviceDateDescription")
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { dateFormat.parse(it)?.time }.getOrNull() } ?: 0L
            SChapter(
                sourceId = id,
                mangaUrl = mangaUrl,
                url = "/webtoon/detail?titleId=$titleId&no=$no",
                name = subtitle,
                // `no` je monotonne rostouci per-titul id - bezpecnejsi razeni nez
                // volumeNo (u trailerovych prispevku se od no lisi, semantika mlceniva).
                chapterNumber = no.toFloat(),
                dateUpload = date,
            )
        }
        return chapters to totalPages
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, chapter.url)))
            doc.select("img[id^=content_image_]").mapIndexedNotNull { i, img ->
                val src = img.attr("src").takeIf { it.startsWith("http") } ?: return@mapIndexedNotNull null
                Page(i, src, src)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // Zanry jsou extrahovane z curationTagList realnych titulu napric katalogem
    // (vzorek ~50 titulu, 2026-12-22) + probe overenim endpointu (200 = validni,
    // 500 = nevalidni - overeno proti garbage klici). Klic PURE je romance (로맨스)!
    // SPORTS endpoint odpovida, jen se nevyskytoval ve vzorku top titulu.
    override suspend fun getAvailableTags(): List<FilterTag> = GENRES

    private fun titleIdFrom(url: String): Int? =
        Regex("""titleId=(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()

    private companion object {
        const val CATALOG_PAGE_SIZE = 30
        const val CATALOG_TTL_MS = 30 * 60 * 1000L

        val GENRES = listOf(
            FilterTag("ACTION", "Action"),
            FilterTag("PURE", "Romance"),
            FilterTag("FANTASY", "Fantasy"),
            FilterTag("DRAMA", "Drama"),
            FilterTag("COMIC", "Comedy"),
            FilterTag("THRILL", "Thriller"),
            FilterTag("DAILY", "Slice of life"),
            FilterTag("HISTORICAL", "Martial arts / Historical"),
            FilterTag("SPORTS", "Sports"),
        )
    }
}
