package com.haise.jiyu.source.nhentai

import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.util.boundedLruMap
import com.haise.jiyu.util.executeCancellable
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * nhentai vyřadilo starou API (`/api/galleries/...`, `/api/gallery/{id}`) ve
 * prospěch v2 (`/api/v2/...`, viz https://nhentai.net/api/v2/docs). Rozdíl
 * oproti staré verzi:
 *  - listing endpointy (popular/search) vrací "ploché" pole bez title objektu
 *    (jen english_title/japanese_title) a jen tag_ids (ne celé tag objekty)
 *  - detail endpoint (/galleries/{id}) pořád vrací bohatou strukturu
 *    (title.english/japanese/pretty, plné tag objekty, "pages" pole s
 *    hotovou cestou k souboru včetně přípony - žádné mapování "t" typu na
 *    příponu jako dřív)
 *  - obálky/thumbnaily fungují jen na t.nhentai.net, i.nhentai.net je jen
 *    pro plné stránky galerie
 */
@Singleton
class NhentaiSource @Inject constructor(
    private val client: OkHttpClient,
) : MangaSource {

    override val id = "nhentai"
    override val name = "nhentai"
    override val isAdult = true
    override val homepageUrl get() = "https://nhentai.net"

    private val apiBase   = "https://nhentai.net/api/v2"
    private val imgBase   = "https://i.nhentai.net"
    private val thumbBase = "https://t.nhentai.net"

    // /api/v2/tags/{tag_type}: "category" (3 polozky), "language" (~desitka)
    // a "tag" - plna tagova taxonomie ~4700 polozek, strankovana po 120 a
    // razena podle poctu pouziti (overeno zive: strana 1 = big breasts,
    // sole female, group...). Tahame jen TAG_TOP_PAGES nejuzitecnejsich stranek
    // - dlouhy ocas tagu s pouzitim <10k stejne nikoho nezajima a kazda dalsi
    // stranka je dalsi request. Query syntax "tag:slug" funguje v /api/v2/search
    // stejne jako "category:manga"/"language:english" (overeno zive).
    override val supportsTagFilter: Boolean get() = true
    override val supportsMultiSelectFilters: Boolean get() = true
    override val supportsExcludeTags: Boolean get() = true

    private val tagListCache = TagListCache()
    private val galleryCacheLock = Any()
    private val galleryCache = boundedLruMap<String, Pair<Long, JSONObject>>(GALLERY_CACHE_MAX)

    private suspend fun fetchTagType(tagType: String, pages: Int = 1): List<FilterTag> {
        val out = mutableListOf<FilterTag>()
        for (page in 1..pages) {
            val json = fetch("$apiBase/tags/$tagType?page=$page")
            val result = json.optJSONArray("result") ?: break
            for (i in 0 until result.length()) {
                val obj = result.getJSONObject(i)
                val slug = obj.optString("slug").ifBlank { continue }
                val name = obj.optString("name").ifBlank { continue }
                // "tag" je vychozi typ - suffix jen u vedlejsich, at seznam ctu jako na webu.
                val label = if (tagType == "tag") name else "$name (${tagType})"
                out += FilterTag(id = "$tagType:$slug", label = label)
            }
            if (result.length() == 0) break
        }
        return out
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val tags = (fetchTagType("category") + fetchTagType("language") +
                fetchTagType("tag", TAG_TOP_PAGES)).distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    // nhentai v2 podporuje plné stránkování pro nejnovější (/galleries?page=N) i pro
    // všechny populární pohledy přes /search?query=*&sort=...&page=N (all-time ~27k
    // stránek, dnes/týden/měsíc po 20 stránkách = 500 galerií; shoda s Kotatsu + měsíc).
    override val availableSorts: Set<String>
        get() = setOf("popular", "popular_today", "popular_week", "popular_month", "latest")

    private fun sortParam(sortBy: String): String = when (sortBy) {
        "latest" -> "date"
        "popular_today" -> "popular-today"
        "popular_week" -> "popular-week"
        "popular_month" -> "popular-month"
        else -> "popular"
    }

    private suspend fun fetch(url: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "https://nhentai.net")
            .header("Accept", "application/json")
            .build()
        val body = client.newCall(req).executeCancellable { it.bodyOrThrow(url) }.ifBlank { "{}" }
        // popular/search vraci bud primo pole, nebo {"result": [...]}; zabalime pole do objektu.
        return if (body.trimStart().startsWith("[")) JSONObject().put("result", JSONArray(body))
        else JSONObject(body)
    }

    private suspend fun fetchGalleryDetail(galleryId: String): JSONObject {
        val now = System.currentTimeMillis()
        synchronized(galleryCacheLock) {
            galleryCache[galleryId]?.takeIf { now - it.first < GALLERY_CACHE_TTL_MS }?.let { return it.second }
        }
        val json = fetch("$apiBase/galleries/$galleryId")
        if (json.has("id") || json.optJSONArray("pages") != null) {
            synchronized(galleryCacheLock) { galleryCache[galleryId] = System.currentTimeMillis() to json }
        }
        return json
    }

    /** nhentai query syntax `artist:"..."` - stejny jako tag:slug, jen jiny namespace.
     * Uvozovky kvuli vice-slovnym jmenum ("laliberte" x "shiba x inu"). */
    override fun authorSearchQuery(author: String): String =
        "artist:\"${author.trim().replace("\"", "")}\""

    /** Fallback pro klik na tag z detailu mimo top 360 tagu (nebo kdyz selze getAvailableTags). */
    override fun tagSearchQuery(tag: String): String =
        "tag:\"${tag.trim().replace("\"", "")}\""

    private fun buildFilterTerms(filter: MangaFilter): List<String> =
        filter.genres + filter.excludeGenres.map { "-$it" }

    /** Listing (popular/search) - jen ploche pole, bez plnych tag objektu. */
    private fun listItemToSManga(obj: JSONObject): SManga {
        val thumb = obj.optString("thumbnail").ifBlank { null }
        val title = obj.optString("english_title").ifBlank { null }
            ?: obj.optString("japanese_title").ifBlank { null }
            ?: "ID: ${obj.optInt("id")}"
        return SManga(
            sourceId    = id,
            url         = "/gallery/${obj.optInt("id")}",
            title       = title,
            coverUrl    = thumb?.let { "$thumbBase/$it" },
            contentType = "MANGA",
        )
    }

    private fun parseList(json: JSONObject): List<SManga> {
        val result = json.optJSONArray("result") ?: return emptyList()
        return (0 until result.length()).map { listItemToSManga(result.getJSONObject(it)) }
    }

    private fun detailToSManga(json: JSONObject): SManga? {
        val galleryId = json.optInt("id", 0)
        if (galleryId <= 0) return null
        val titleObj = json.optJSONObject("title")
        val title = titleObj?.optString("english")?.takeIf { it.isNotBlank() }
            ?: titleObj?.optString("pretty")?.takeIf { it.isNotBlank() }
            ?: titleObj?.optString("japanese")?.takeIf { it.isNotBlank() }
            ?: "ID: $galleryId"
        val coverPath = json.optJSONObject("cover")?.optString("path")?.takeIf { it.isNotBlank() }
            ?: json.optJSONObject("thumbnail")?.optString("path")?.takeIf { it.isNotBlank() }
        return SManga(
            sourceId    = id,
            url         = "/gallery/$galleryId",
            title       = title,
            coverUrl    = coverPath?.let { "$thumbBase/$it" },
            contentType = "MANGA",
        )
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        // nhentai query syntax umi vic tagu najednou ("tag:a tag:b -tag:c" = AND / NOT) - drive
        // se aplikoval jen prvni vybrany a exclude se ignorovalo.
        val terms = buildFilterTerms(filter)
        if (terms.isNotEmpty()) {
            val q = URLEncoder.encode(terms.joinToString(" "), "UTF-8")
            return@withContext parseList(fetch("$apiBase/search?query=$q&sort=${sortParam(filter.sortBy)}&page=$page"))
        }
        // "/galleries/popular" NENÍ stránkovaný výpis (vrací pevně 5 položek bez `page`).
        // Nejnovější jdou přes "/galleries?page=N" (plný chronologický katalog),
        // všechny populární pohledy (all-time / today / week / month) jdou přes
        // "/search?query=*&sort=...&page=N" se skutečným stránkováním (shodné s Kotatsu).
        if (filter.sortBy == "latest") {
            return@withContext parseList(fetch("$apiBase/galleries?page=$page"))
        }
        parseList(fetch("$apiBase/search?query=*&sort=${sortParam(filter.sortBy)}&page=$page"))
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        val terms = buildFilterTerms(filter)
        val sort = sortParam(filter.sortBy)
        if (terms.isNotEmpty()) {
            val tagQuery = terms.joinToString(" ")
            val combined = if (trimmed.isNotEmpty()) "$trimmed $tagQuery" else tagQuery
            val q = URLEncoder.encode(combined, "UTF-8")
            return@withContext parseList(fetch("$apiBase/search?query=$q&sort=$sort&page=$page"))
        }
        if (trimmed.isBlank()) return@withContext getPopular(page, filter)

        // Přímé vyhledání podle číselného kódu galerie (např. "227910" nebo "#227910"):
        // /api/v2/search pro holé ID vrací 0 výsledků, zatímco /api/v2/galleries/{id}
        // najde přesnou galerii okamžitě (Kotatsu parita).
        val directMatch = if (page == 1 && NUMERIC_GALLERY_ID_REGEX.matches(trimmed)) {
            val digits = trimmed.removePrefix("#")
            try {
                detailToSManga(fetchGalleryDetail(digits))
            } catch (e: Exception) {
                e.rethrowIfControl()
                null
            }
        } else {
            null
        }

        val q = URLEncoder.encode(trimmed, "UTF-8")
        val searchResults = try {
            parseList(fetch("$apiBase/search?query=$q&sort=$sort&page=$page"))
        } catch (e: Exception) {
            e.rethrowIfControl()
            if (directMatch != null) emptyList() else throw e
        }
        if (directMatch == null) return@withContext searchResults
        (listOf(directMatch) + searchResults).distinctBy { it.url }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val galleryId = manga.url.substringAfterLast("/")
        val json = fetchGalleryDetail(galleryId)

        val titleObj = json.optJSONObject("title")
        val title = titleObj?.optString("english")?.takeIf { it.isNotBlank() }
            ?: titleObj?.optString("pretty")?.takeIf { it.isNotBlank() }
            ?: titleObj?.optString("japanese")?.takeIf { it.isNotBlank() }
            ?: manga.title
        val cover = json.optJSONObject("cover")?.optString("path")?.takeIf { it.isNotBlank() }
            ?.let { "$thumbBase/$it" } ?: manga.coverUrl

        val tagsArr = json.optJSONArray("tags") ?: JSONArray()
        val tagObjs = (0 until tagsArr.length()).map { tagsArr.getJSONObject(it) }
        val byType  = tagObjs.groupBy { it.optString("type") }
        val artist  = byType["artist"]?.firstOrNull()?.optString("name")
        val genres  = byType["tag"]?.map { it.optString("name") }?.filter { it.isNotBlank() } ?: emptyList()

        val desc = buildString {
            byType["parody"]?.let    { append("Parody: ${it.joinToString { t -> t.optString("name") }}\n") }
            byType["character"]?.let { append("Characters: ${it.joinToString { t -> t.optString("name") }}\n") }
            byType["language"]?.let  { append("Language: ${it.joinToString { t -> t.optString("name") }}\n") }
            byType["category"]?.let  { append("Category: ${it.joinToString { t -> t.optString("name") }}\n") }
            append("Pages: ${json.optInt("num_pages")}")
        }.trim()

        manga.copy(title = title, coverUrl = cover, description = desc, author = artist, genres = genres.take(15))
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        listOf(
            SChapter(
                sourceId        = id,
                mangaUrl        = manga.url,
                url             = manga.url,
                name            = manga.title,
                chapterNumber   = 1f,
                dateUpload      = 0L,
            )
        )
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val galleryId = chapter.url.substringAfterLast("/")
        val json = fetchGalleryDetail(galleryId)
        val pages = json.optJSONArray("pages") ?: return@withContext emptyList()
        (0 until pages.length()).map { i ->
            val path = pages.getJSONObject(i).optString("path")
            val url = "$imgBase/$path"
            Page(i, url, url)
        }
    }

    private companion object {
        /** Kolik stranek /api/v2/tags/tag tahat do pickru (120 tagu/strana, razeno
         * podle poctu pouziti) - 3 stranky = 360 nejcastejsich tagu, zbytek je
         * long-tail, ktery v chipovem pickeru nikoho nezajima. */
        const val TAG_TOP_PAGES = 3
        const val GALLERY_CACHE_MAX = 16
        const val GALLERY_CACHE_TTL_MS = 5L * 60 * 1000
        val NUMERIC_GALLERY_ID_REGEX = Regex("^#?\\d{1,8}$")
    }
}
