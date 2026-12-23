package com.haise.jiyu.source.kencomics

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * kencomics.com (Ken Scans) — anglický scanlation web, který přešel z původní
 * Astro/VComics platformy na vlastní Next.js aplikaci s čistým veřejným JSON API
 * (reverse-engineering JS chunků 2026-12, ověřeno živě z datacentra):
 *
 *  - katalog: `GET /api/v1/manga?limit=50&offset=N` — stránkování přes `offset`
 *    (`page` param ignoruje), limit capovaný na 50; `sort=popular` přepne řazení
 *    na popularity, výchozí řazení odpovídá nedávné aktivitě
 *  - hledání: `GET /api/v1/manga?limit=N&q=dotaz` — fulltext přes titulky
 *  - detail: `GET /api/v1/manga/{slug}` — description (HTML), status, type, genres
 *  - kapitoly: `GET /api/v1/manga/{slug}/chapter-nav` — id, chapter_number, is_locked
 *  - stránky: `GET /api/v1/chapters/{id}` — pole `content` s podepsanými URL
 *    (storage.kencomics.com, exp+sig query) — pořadí v poli = pořadí stránek
 *
 * Poznámky:
 *  - Referer hlavička je povinná — bez ní API občas vrací CF/HTML chybovou stránku.
 *  - `is_locked` kapitoly jsou prémiové (coins) — nevracíme je vůbec, stejně by
 *    neměly stránky.
 *  - Žánrové filtrování API veřejně neexponuje (genres= param ignoruje), proto
 *    supportsTagFilter=false — metadata žánrů se ale v detailu parsují.
 *  - chapter.url je interně API URL (`/api/v1/chapters/{id}`) — stejný vzor jako
 *    ComicK (`/chapter/{hid}`), getPageList ho tak čte přímo bez extra resolve.
 */
class KenComicsSource(
    override val id: String,
    override val name: String,
    private val baseUrl: String,
    private val client: OkHttpClient,
) : MangaSource {

    override val language = "en"
    override val homepageUrl get() = baseUrl
    override val supportsTagFilter: Boolean get() = false
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest")

    private val root get() = baseUrl.trimEnd('/')

    private fun get(url: String): String {
        // Browser-fidelity hlavicky jsou povinne: samotny Referer nestaci, WAF na
        // /api/* vyhodnocuje i sec-ch-ua/Sec-Fetch-* - bez nich (nebo po rychle
        // sekvenci requestu) vraci CF challenge 403, s nimi ciste JSON (verifikovano
        // z datacentra 2026-12-23). Stejny objev jako u CloudflareInterceptor
        // withClearance replaye.
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$root/")
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("sec-ch-ua", "\"Chromium\";v=\"120\", \"Not_A Brand\";v=\"24\"")
            .header("sec-ch-ua-mobile", "?0")
            .header("sec-ch-ua-platform", "\"Windows\"")
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Site", "same-origin")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // ─── katalog / hledání ───────────────────────────────────────────────────

    private val pageSize = 50

    private fun mangaUrl(slug: String) = "$root/manga/$slug"

    private fun parseManga(obj: JSONObject): SManga? {
        val slug = obj.optString("slug").ifBlank { return null }
        val title = obj.optString("title").ifBlank { return null }
        return SManga(
            sourceId = id,
            url = mangaUrl(slug),
            title = title,
            coverUrl = obj.optString("cover").ifBlank { null },
            status = obj.optString("status").ifBlank { null }?.replaceFirstChar { it.uppercase() },
            rating = obj.optDouble("rate").takeIf { it > 0 },
            contentType = "MANGA",
        )
    }

    private fun parseCatalog(json: String): List<SManga> =
        JSONArray(json).let { arr ->
            (0 until arr.length()).mapNotNull { parseManga(arr.getJSONObject(it)) }
                .distinctBy { it.url }
        }

    private fun catalogUrl(page: Int, query: String?, sortBy: String): String {
        val params = mutableListOf("limit=$pageSize")
        if (page > 1) params += "offset=${(page - 1) * pageSize}"
        if (!query.isNullOrBlank()) params += "q=${URLEncoder.encode(query.trim(), "UTF-8")}"
        if (sortBy == "popular") params += "sort=popular"
        return "$root/api/v1/manga?${params.joinToString("&")}"
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseCatalog(get(catalogUrl(page, null, filter.sortBy)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext getPopular(page, filter)
        try {
            parseCatalog(get(catalogUrl(page, query, filter.sortBy)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    // ─── detail ─────────────────────────────────────────────────────────────

    private fun slugFromMangaUrl(url: String): String =
        url.trimEnd('/').substringAfterLast("/")

    private fun stripHtml(html: String): String =
        html.replace(Regex("<br\\s*/?>"), "\n")
            .replace(Regex("</p>"), "\n\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&quot;", "\"").replace("&amp;", "&").replace("&#039;", "'")
            .replace("&lt;", "<").replace("&gt;", ">")
            .trim()

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            val obj = JSONObject(get("$root/api/v1/manga/${URLEncoder.encode(slug, "UTF-8")}"))
            manga.copy(
                title = obj.optString("title").ifBlank { null } ?: manga.title,
                coverUrl = obj.optString("cover").ifBlank { null } ?: manga.coverUrl,
                description = obj.optString("description").ifBlank { null }?.let { stripHtml(it) },
                status = obj.optString("status").ifBlank { null }?.replaceFirstChar { it.uppercase() } ?: manga.status,
                genres = obj.optJSONArray("genres")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }
                } ?: manga.genres,
                rating = obj.optDouble("rate").takeIf { it > 0 } ?: manga.rating,
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    // ─── kapitoly ────────────────────────────────────────────────────────────

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            val arr = JSONArray(get("$root/api/v1/manga/${URLEncoder.encode(slug, "UTF-8")}/chapter-nav"))
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.getJSONObject(i)
                // Premiové (coins) kapitoly nemají dostupné stránky - nevracet vůbec.
                if (obj.optBoolean("is_locked")) return@mapNotNull null
                val chId = obj.optLong("id").takeIf { it > 0 } ?: return@mapNotNull null
                val num = obj.optDouble("chapter_number", -1.0).takeIf { it >= 0 }?.toFloat()
                    ?: return@mapNotNull null
                val numLabel = if (num == num.toLong().toFloat()) num.toLong().toString() else num.toString()
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = "$root/api/v1/chapters/$chId",
                    name = obj.optString("title").ifBlank { null } ?: "Chapter $numLabel",
                    chapterNumber = num,
                    dateUpload = 0L,
                )
            }.distinctBy { it.chapterNumber }.sortedByDescending { it.chapterNumber }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    // ─── stránky ─────────────────────────────────────────────────────────────

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val obj = JSONObject(get(chapter.url))
            val content = obj.optJSONArray("content")
                ?: throw com.haise.jiyu.util.SourceParseException("Kapitola nemá content pole (${chapter.url})")
            val pages = (0 until content.length()).mapNotNull { i ->
                content.getString(i).ifBlank { null }
            }.distinct()
            if (pages.isEmpty()) {
                throw com.haise.jiyu.util.SourceParseException("Stránky kapitoly nenalezeny na kencomics.com (${chapter.url})")
            }
            pages.mapIndexed { i, imgUrl -> Page(i, imgUrl, imgUrl) }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }
}
