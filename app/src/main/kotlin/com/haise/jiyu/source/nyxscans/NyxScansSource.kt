package com.haise.jiyu.source.nyxscans

import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.util.normalizeContentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * nyxscans.com - bespoke Next.js web, NE Madara/WordPress. Frontend fetchuje data
 * primo z verejne pristupneho JSON API na subdomene "api.nyxscans.com" (nalezeno
 * primo v HTML jako `window.__API_URL__`, overeno zive) - appka jde primo na API
 * misto HTML scrapovani (Vzor A jako MangaDexSource), zadna autentizace netreba.
 *
 * Vypis "GET /api/posts?page=N&perPage=20&searchTerm=..." vraci `{posts:[...],
 * novelPosts:[...], totalCount, novelTotalCount}` - "searchTerm" FUNKCNI server-side
 * (overeno zive - ruzne dotazy vraci ruzne, spravne filtrovane sady napric strankami),
 * ale "totalCount" v odpovedi je vzdy CELKOVY pocet vsech titulu bez ohledu na filtr
 * (chyba/nedodelek API, overeno zive) - appka ho proto ignoruje a konec strankovani
 * pozna jen podle prazdneho seznamu. Bez "searchTerm" vraci vychozi razeni webu
 * (nejnovejsi aktivita napřed, pripnute tituly navrch).
 *
 * Detail "GET /api/post/public?postSlug={slug}" -> `{post:{...}, firstChapter,
 * lastChapter, totalChapterCount}` (parametr je "postSlug", NE "slug" - overeno
 * zive, jinak 400). Popis je HTML v "postContent" (Jsoup na text), zanry
 * `"genres":[{id,name,color}]`.
 *
 * Seznam kapitol "GET /api/post/chapters?postSlug={slug}" -> proste pole objektu,
 * jiz serazene od nejstarsi po nejnovejsi (overeno zive). Zamcene kapitoly za mincemi
 * maji "isLocked":true/"isAccessible":false, ale porad se vraci v seznamu (appka je
 * necha byt, jen jejich getPageList vrati prazdno).
 *
 * Zadne API pro obrazky stranek kapitoly nebylo nalezeno (neni v zadnem JS bundlu
 * pro cist stranku) - stranky kapitoly jsou misto toho primo server-rendered v HTML
 * detailu kapitoly jako `storage.nyxscans.com/.../page-{cislo}_...` (overeno zive),
 * appka je proto pro tenhle jeden krok scrapuje regexem misto API volani. Zamcene
 * kapitoly maji v HTML jen nahledovy obrazek serie (ne skutecne stranky) - ten
 * regex diky pevnemu vzoru "page-" v nazvu souboru prirozene neodchyti.
 */
@Singleton
class NyxScansSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "nyxscans"
    override val name = "Nyx Scans"
    override val supportsSortOrder: Boolean get() = false
    override val homepageUrl get() = base
    override val supportsTagFilter: Boolean get() = true
    private val base = "https://nyxscans.com"
    private val api = "https://api.nyxscans.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun mangaFromJson(o: JSONObject): SManga? {
        val slug = o.optString("slug").ifBlank { return null }
        val title = o.optString("postTitle").ifBlank { return null }
        val genres = o.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("name")?.trim()?.ifBlank { null } }
        } ?: emptyList()
        return SManga(
            sourceId = id, url = "/series/$slug", title = title,
            coverUrl = o.optString("featuredImage").ifBlank { null },
            status = o.optString("seriesStatus").ifBlank { null }?.lowercase(),
            contentType = if (o.optBoolean("isNovel")) "NOVEL" else normalizeContentType(o.optString("seriesType"), default = "MANHWA"),
            genres = genres,
            rating = if (o.has("averageRating")) o.optDouble("averageRating").takeIf { !it.isNaN() } else null,
        )
    }

    private fun parseListJson(json: String, url: String): List<SManga> {
        val o = try {
            JSONObject(json)
        } catch (_: org.json.JSONException) {
            throw SourceParseException("Neplatný JSON z Nyx Scans API", url)
        }
        val arr = o.optJSONArray("posts")
            ?: throw SourceParseException("Chybí pole 'posts' v Nyx Scans API", url)
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { mangaFromJson(it) } }
    }

    // Zanry: "GET /api/genres" vraci [{id,name,color}] - ale zadny query parametr
    // pro server-side filtrovani podle zanru na /api/posts se nepotvrdil
    // (genreIds/genres/genreId/genre vraci identicke, nefiltrovane sady - overeno
    // zive). Kazdy post v listingu ale nese "genres":[{id,name}] primo v JSON,
    // takze se filtruje LOKALNE: FilterTag.id = nazev zanru a getPopular pri
    // vybranych zanrech skenuje katalog a sbira tituly, co maji VSECHNY z nich
    // (AND - jako faceted filter), dokud nema dost pro pozadovanou stranku
    // (strop 40 serverovych stranek).
    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val tags = try {
            val arr = JSONArray(get("$api/api/genres"))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").trim().ifBlank { return@mapNotNull null }
                FilterTag(id = name, label = name)
            }.distinctBy { it.id }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
        tagListCache.put(tags)
        tags
    }

    private suspend fun fetchPostsPage(p: Int, searchTerm: String?): List<SManga> {
        val suffix = if (searchTerm.isNullOrBlank()) "" else "&searchTerm=" + URLEncoder.encode(searchTerm.trim(), "UTF-8")
        val url = "$api/api/posts?page=$p&perPage=20$suffix"
        return parseListJson(get(url), url)
    }

    private suspend fun fetchFilteredByGenres(page: Int, wanted: Set<String>, searchTerm: String?): List<SManga> {
        val perPage = 20
        val needed = page * perPage
        val matched = mutableListOf<SManga>()
        var p = 1
        var scanned = 0
        while (matched.size < needed && scanned < 40) {
            val items = fetchPostsPage(p, searchTerm)
            if (items.isEmpty()) break
            matched += items.filter { m -> m.genres.containsAll(wanted) }
            p++
            scanned++
        }
        return matched.drop((page - 1) * perPage).take(perPage)
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) {
            return@withContext fetchFilteredByGenres(page, filter.genres.toSet(), null)
        }
        fetchPostsPage(page, null)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) {
            return@withContext fetchFilteredByGenres(page, filter.genres.toSet(), query.ifBlank { null })
        }
        if (query.isBlank()) return@withContext getPopular(page, filter)
        fetchPostsPage(page, query.trim())
    }

    private fun slugFromMangaUrl(mangaUrl: String) = mangaUrl.removePrefix("/series/")

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            val root = JSONObject(get("$api/api/post/public?postSlug=$slug"))
            val p = root.optJSONObject("post") ?: return@withContext manga
            val genres = p.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.optString("name")?.trim()?.ifBlank { null } }
            } ?: manga.genres
            val descriptionHtml = p.optString("postContent")
            manga.copy(
                title = p.optString("postTitle").ifBlank { manga.title },
                coverUrl = p.optString("featuredImage").ifBlank { null } ?: manga.coverUrl,
                description = if (descriptionHtml.isBlank()) null else Jsoup.parse(descriptionHtml).text().trim().ifBlank { null },
                status = p.optString("seriesStatus").ifBlank { null }?.lowercase() ?: manga.status,
                author = p.optString("author").ifBlank { null },
                artist = p.optString("artist").ifBlank { null },
                genres = genres,
                contentType = if (p.optBoolean("isNovel")) "NOVEL" else normalizeContentType(p.optString("seriesType").ifBlank { null }, default = "MANHWA"),
                alternateTitles = p.optString("alternativeTitles").ifBlank { null }?.let { listOf(it.trim()) } ?: manga.alternateTitles,
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private fun parseIsoDate(iso: String): Long = try {
        Instant.parse(iso).toEpochMilli()
    } catch (e: Exception) { e.rethrowIfControl(); 0L }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            val arr = JSONArray(get("$api/api/post/chapters?postSlug=$slug"))
            (0 until arr.length()).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                val chapterSlug = c.optString("slug").ifBlank { return@mapNotNull null }
                val num = c.optDouble("number").takeIf { !it.isNaN() }?.toFloat() ?: return@mapNotNull null
                val title = c.optString("title").ifBlank { null }
                SChapter(
                    sourceId = id, mangaUrl = manga.url, url = "/series/$slug/$chapterSlug",
                    name = title ?: "Chapter $num",
                    chapterNumber = num,
                    dateUpload = parseIsoDate(c.optString("createdAt")),
                )
            }.sortedByDescending { it.chapterNumber }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // Stranky kapitoly se nove nacitaji primo z JSON API (overeno zive 2026-12-15:
    // HTML stranka /series/{slug}/{chapter} vraci 307/prazdno a CDN se prestehoval
    // ze storage.nyxscans.com na media.nyxscans.com).
    // GET /api/chapter?mangaslug={slug}&chapterslug={cslug} -> {chapter: {images: [{url, order}]}}
    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val cleanPath = chapter.url.substringAfter("://").let {
            if (chapter.url.startsWith("http")) "/" + it.substringAfter("/", "") else chapter.url
        }.trim('/').removePrefix("series/")
        val slash = cleanPath.indexOf('/')
        val mangaSlug = if (slash > 0) cleanPath.substring(0, slash) else slugFromMangaUrl(chapter.mangaUrl).trim('/')
        val chapterSlug = if (slash > 0) cleanPath.substring(slash + 1) else cleanPath
        if (mangaSlug.isBlank() || chapterSlug.isBlank()) {
            throw SourceParseException("Nelze určit slug mangy/kapitoly: ${chapter.url}", chapter.url)
        }
        // /api/chapter endpoint je nově za tokenizovanou ochranou (HTTP 403
        // "Open this chapter on the website", overeno live 2026-12-23) - ani
        // Referer/Origin nepomuze. Stranky se proto ctou ze server-renderovaneho
        // HTML ctecky, kam je web stejne vklada v ctenarskem poradi (img tagy
        // page-0001..page-NNNN, prvni vyskyt = poradi renderu).
        val url = "$base/series/$mangaSlug/$chapterSlug"
        val html = get(url)
        // CDN se presunul ze storage.nyxscans.com na media.nyxscans.com a soubory
        // stranek jsou /upload/series/{slug}/{hash}/N.webp s ciselynmi jmeny BEZ
        // page- prefixu (overeno zive 2026-12-23 na nekolika seriich; stary page-
        // vzor nechavame jako fallback pro archiv). Seradi se v poradi prvniho
        // vyskytu v server-renderovanem HTML - odpovida ctenarskemu poradi.
        // POZOR - nazvy souboru se lisi titul od titulu (postupna migrace CDN):
        //  a) page-0001_01_{timestamp}-{rand}.webp  (aktualni nyx, napr. baby-wildcat)
        //  b) NNN.webp / NNNN.webp                  (ciselne, transitional)
        //  c) image_{dim}_{hex8}.webp               (aktualni vortex reality-quest)
        // Regex pokryva vsechny tri plus legacy page-0001.webp; ciselne/cover
        // UUID soubory nechyteji, protoze hex-uuid v sobe vzdy ma pismena a
        // filename-match vyzaduje souvislou cislicovou/pomlckovou runu koncici
        // primo priponou.
        val pageImgRegex = Regex(
            """<img[^>]+src="(https://(?:media|storage)\.nyxscans\.com/+upload/series/[^"]+?/(?:page-\d[\d_\-]*|image_\d+_[0-9a-fA-F]{8}|\d[\d_\-]*)\.(?:webp|jpg|png))""""
        )
        val legacyImgRegex = Regex("""<img[^>]+src="(https://storage\.nyxscans\.com/[^"]*page-[^"]+)"""")
        val urls = (pageImgRegex.findAll(html) + legacyImgRegex.findAll(html))
            .map { it.groupValues[1].replace("&amp;", "&") }
            .distinct()
            .toList()
        if (urls.isEmpty()) {
            // Zamcene kapitoly (coin/time lock) maji v HTML jen nahledovy obrazek
            // serie a text "Cost to Unlock" - zadne page-* stranky.
            val locked = html.contains("Cost to Unlock") || html.contains("cost to unlock")
            val reason = if (locked) "Kapitola je zamčená (Nyx Scans)" else "Stránky kapitoly nenalezeny (Nyx Scans HTML)"
            throw SourceParseException(reason, url)
        }
        urls.mapIndexed { idx, imgUrl -> Page(idx, imgUrl, imgUrl) }
    }
}
