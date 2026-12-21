package com.haise.jiyu.source.elftoon

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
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
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * ElfToon (elftoon.com / elftoon.net) - Next.js CSR web, ktery zpusobil smrt
 * puvodni Themesia registrace (audit 2026-12: zadne series linky v /browse,
 * stary template parser vracel 0). Web ma ale interni JSON API, ktere samotny
 * frontend pouziva - stejny pattern jako Asura Scans:
 *
 *   GET /api/series?page=N&sort=popular|latest|rating&q=hledani&genre=slug
 *       -> {"data": [{slug,title,coverImage,status,type,genres:[{genre:{slug}}],...}],
 *           "meta": {total,page,limit,totalPages,hasMore}}
 *   GET /api/genres -> {"genres": [{name,slug,color}]}
 *
 * Detail a stranky JSON API nemaji (404 HTML), ale jsou pine SSR:
 *   detail  /series/comic/{slug}            - og:title/description/image, zanry jako
 *                                             /genres/{slug} odkazy, chapter anchory
 *   kapitola /series/comic/{slug}/chapter/{N} - prvni 3 stranky jako <img src>, ZBYLE
 *                                             v Next.js RSC payloadu (self.__next_f) -
 *                                             vsechny /uploads/series/...webp cesty se
 *                                             proto vytahuji regexem z celeho HTML.
 *
 * Poznamky:
 * - coverImage i stranky jsou relativni /uploads/... cesty -> absolutizace na base.
 * - Kapitoly mohou byt coin-lockovane (isLocked v API) - v SSR detailu lock poznat
 *   nejde spolehlive, zamcena kapitola proste vrati malo/zadne stranky.
 * - id zustava "ext:elftoon" kvuli kontinuite knihovnich zaznamu z community ery.
 */
@Singleton
class ElfToonSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "ext:elftoon"
    override val name = "Elftoon"
    override val language = "en"
    override val homepageUrl get() = base
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest", "rating")

    private val base = "https://elftoon.com"

    // /uploads/* na elftoon.com 301-presmerovava na elftoon.net (overeno zive) -
    // media skladujeme rovnou na .net a setrime redirect na kazde strance/obalce.
    private val mediaBase = "https://elftoon.net"

    private val tagListCache = TagListCache()

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // ── Listing / search (JSON API) ──────────────────────────────────────────

    private fun apiSeriesUrl(page: Int, filter: MangaFilter, query: String?, sort: String?): String = buildString {
        append("$base/api/series?page=").append(page)
        if (sort != null) append("&sort=").append(sort)
        if (!query.isNullOrBlank()) append("&q=").append(URLEncoder.encode(query, "UTF-8"))
        filter.genres.firstOrNull()?.let { append("&genre=").append(URLEncoder.encode(it, "UTF-8")) }
    }

    private fun parseApiSeries(body: String): List<SManga> {
        val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val slug = o.optString("urlSlug").ifBlank { o.optString("slug") }.ifBlank { return@mapNotNull null }
            val title = o.optString("title").ifBlank { return@mapNotNull null }
            val cover = o.optString("coverImage").ifBlank { null }?.let {
                if (it.startsWith("http")) it else "$mediaBase$it"
            }
            SManga(sourceId = id, url = "/series/comic/$slug", title = title, coverUrl = cover)
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val sort = filter.sortBy?.takeIf { it in availableSorts } ?: "popular"
            parseApiSeries(get(apiSeriesUrl(page, filter, query = null, sort = sort)))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseApiSeries(get(apiSeriesUrl(page, filter, query = query, sort = null)))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // ── Tagy ─────────────────────────────────────────────────────────────────

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val arr = JSONObject(get("$base/api/genres")).optJSONArray("genres") ?: return@withContext emptyList()
            val tags = (0 until arr.length()).mapNotNull { i ->
                val g = arr.optJSONObject(i) ?: return@mapNotNull null
                val slug = g.optString("slug").ifBlank { return@mapNotNull null }
                FilterTag(id = slug, label = g.optString("name").ifBlank { slug })
            }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    // ── Detail (SSR HTML) ────────────────────────────────────────────────────

    private fun mangaSlug(mangaUrl: String): String {
        val path = mangaUrl.substringAfter("elftoon.com").substringAfter("elftoon.net")
        return path.trimEnd('/').removePrefix("/series/comic/").substringBefore("/")
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val html = get("$base${mangaUrlPath(manga.url)}")
            val doc = Jsoup.parse(html, base)
            val genres = doc.select("a[href^=/genres/]").mapNotNull {
                it.text().trim().ifBlank { null }
            }.distinct()
            // Status/typ jsou renderovane v specifickych chipech (overeno zive):
            // status text bezprostredne za </svg> uvnitr spanu, typ v data-kind chipu.
            val status = STATUS_REGEX.find(html)?.groupValues?.get(1)?.lowercase()
            manga.copy(
                title = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.ifBlank { null } ?: manga.title,
                coverUrl = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null } ?: manga.coverUrl,
                description = doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.ifBlank { null },
                genres = genres,
                status = status,
                contentType = when (TYPE_REGEX.find(html)?.groupValues?.get(1)?.trim()?.uppercase()) {
                    "MANHWA" -> "MANHWA"
                    "MANHUA" -> "MANHUA"
                    "NOVEL" -> "NOVEL"
                    else -> manga.contentType
                },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private fun mangaUrlPath(mangaUrl: String): String =
        if (mangaUrl.startsWith("http")) mangaUrl.substringAfter("elftoon.com").substringAfter("elftoon.net") else mangaUrl

    // ── Kapitoly (SSR HTML anchory) ──────────────────────────────────────────

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get("$base${mangaUrlPath(manga.url)}"), base)
            doc.select("a[href*=/chapter/]").mapNotNull { a ->
                val href = a.attr("href")
                if (!href.contains("/series/comic/")) return@mapNotNull null
                val numStr = href.trimEnd('/').substringAfterLast("/chapter/").substringBefore("?").ifBlank { return@mapNotNull null }
                val num = numStr.toFloatOrNull() ?: return@mapNotNull null
                Triple(href.substringBefore("?"), numStr, num)
            }.distinctBy { it.first }.sortedByDescending { it.third }.map { (href, numStr, num) ->
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = href,
                    name = "Chapter $numStr",
                    chapterNumber = num,
                    dateUpload = 0L,
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // ── Stranky (SSR img + RSC payload) ──────────────────────────────────────

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val html = get(if (chapter.url.startsWith("http")) chapter.url else "$base${chapter.url}")
            // Vsechny /uploads/series/...p{NNNN}-hash.webp cesty - v HTML jsou jak
            // v prvnich <img src>, tak zbyvajici v RSC payloadu (self.__next_f).
            // Regex celesi oboje; razeni podle cisla stranky, deduplikace.
            PAGE_URL_REGEX.findAll(html)
                .map { it.groupValues[1] to (it.groupValues[2].toIntOrNull() ?: 0) }
                .distinctBy { it.first }
                .sortedBy { it.second }
                .toList()
                .mapIndexed { index, pair ->
                    val abs = if (pair.first.startsWith("http")) pair.first else "$mediaBase${pair.first}"
                    Page(index, abs, abs)
                }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    companion object {
        private val PAGE_URL_REGEX = Regex("""(/uploads/series/[^"'\\\s&]+?/p(\d{4})-[0-9a-f]+\.webp)""")
        private val STATUS_REGEX = Regex("""</svg>\s*(Ongoing|Completed|Hiatus|Dropped)</span>""")
        private val TYPE_REGEX = Regex("""data-kind="[^"]*"[^>]*>\s*([^<]{2,20}?)\s*</span>""")
    }
}
