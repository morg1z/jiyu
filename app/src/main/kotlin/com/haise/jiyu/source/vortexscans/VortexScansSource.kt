package com.haise.jiyu.source.vortexscans

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.source.fetchPagesParallel
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.normalizeContentType
import com.haise.jiyu.util.parseChapterDate
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * vortexscans.org - veřejné JSON REST API na `api.vortexscans.org`:
 *  - katalog / vyhledávání / filtry: `GET /api/query?page=N&perPage=20&view=archive&orderBy=totalViews|updatedAt&searchTerm=...`
 *  - žánry: `GET /api/genres`
 *  - detail série: `GET /api/post?postSlug={slug}`
 *  - seznam kapitol (stránkovaný): `GET /api/chapters?postId={id}&skip=N&take=100&order=desc`
 *  - stránky kapitoly: `GET /api/chapter?mangaslug={slug}&chapterslug={chapterSlug}`
 *
 * Přechod na čisté REST API (Fáze 2, 2026-12-15) odstraňuje závislost na
 * HTML šabloně a 307 redirect smyčkách na `?tab=chapters`, přidává skutečné
 * server-side vyhledávání (`searchTerm=`) i řazení (`totalViews` vs `updatedAt`)
 * a zachovává kompatibilitu URL formátu `/series/{slug}` a `/series/{slug}/{chapterSlug}`.
 */
@Singleton
class VortexScansSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "vortexscans"
    override val name = "Vortex Scans"
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest")
    override val homepageUrl get() = base
    private val base = "https://vortexscans.org"
    private val apiBase = "https://api.vortexscans.org"

    override val supportsTagFilter: Boolean get() = true
    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() =
        listOf("ongoing", "completed", "hiatus", "cancelled")
    override val availableComicTypes: List<FilterTag> get() = listOf(
        FilterTag(id = "MANGA", label = "Manga"),
        FilterTag(id = "MANHWA", label = "Manhwa"),
        FilterTag(id = "MANHUA", label = "Manhua"),
    )

    private val tagListCache = TagListCache()

    private val statusValues = mapOf(
        "ongoing" to "ONGOING",
        "completed" to "COMPLETED",
        "hiatus" to "HIATUS",
        "cancelled" to "DROPPED",
    )
    private val siteTypes = setOf("MANGA", "MANHWA", "MANHUA")

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .header("Origin", base)
            .header("Accept", "application/json, text/plain, */*")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun normalizeStatus(raw: String?): String? = when (raw?.trim()?.uppercase()) {
        "ONGOING" -> "ongoing"
        "COMPLETED" -> "completed"
        "HIATUS" -> "hiatus"
        "DROPPED", "CANCELLED", "CANCELED" -> "cancelled"
        else -> raw?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
    }

    private fun slugFromMangaUrl(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return if ("/series/" in clean) {
            clean.substringAfter("/series/").substringBefore('/')
        } else {
            clean.substringAfterLast('/')
        }
    }

    private fun slugsFromChapterUrl(chapterUrl: String, fallbackMangaUrl: String): Pair<String, String>? {
        val clean = chapterUrl.substringBefore('?').substringBefore('#').trimEnd('/')
        val afterSeries = if ("/series/" in clean) clean.substringAfter("/series/") else clean.trimStart('/')
        val parts = afterSeries.split('/').filter { it.isNotBlank() }
        return when {
            parts.size >= 2 -> parts[0] to parts[1]
            parts.size == 1 -> {
                val mangaSlug = slugFromMangaUrl(fallbackMangaUrl)
                if (mangaSlug.isNotBlank()) mangaSlug to parts[0] else null
            }
            else -> null
        }
    }

    private fun queryUrl(page: Int, filter: MangaFilter, searchTerm: String? = null): String = buildString {
        append("$apiBase/api/query?page=").append(page.coerceAtLeast(1)).append("&perPage=20&view=archive")
        val orderBy = if (filter.sortBy == "latest") "updatedAt" else "totalViews"
        append("&orderBy=").append(orderBy)
        searchTerm?.trim()?.takeIf { it.isNotBlank() }?.let {
            append("&searchTerm=").append(URLEncoder.encode(it, "UTF-8"))
        }
        filter.genres.firstOrNull()?.let { append("&genreIds=").append(URLEncoder.encode(it, "UTF-8")) }
        statusValues[filter.status]?.let { append("&seriesStatus=").append(it) }
        filter.comicTypes.firstOrNull()?.takeIf { it in siteTypes }?.let { append("&seriesType=").append(it) }
    }

    private fun parseQueryList(json: String): List<SManga> {
        val posts = JSONObject(json).optJSONArray("posts") ?: return emptyList()
        return (0 until posts.length()).mapNotNull { i ->
            val p = posts.optJSONObject(i) ?: return@mapNotNull null
            // API vraci i textove novely (isNovel=true), ktere nemaji obrazkove stranky.
            if (p.optBoolean("isNovel", false)) return@mapNotNull null
            val slug = p.optString("slug").trim().ifBlank { return@mapNotNull null }
            val title = p.optString("postTitle").trim().ifBlank { return@mapNotNull null }
            val cover = p.optString("featuredImage").trim().ifBlank { null }
            val type = normalizeContentType(p.optString("seriesType").ifBlank { null }, default = "MANHWA")
            val status = normalizeStatus(p.optString("seriesStatus").ifBlank { null })
            SManga(
                sourceId = id,
                url = "/series/$slug",
                title = title,
                coverUrl = cover,
                status = status,
                contentType = type,
            )
        }.distinctBy { it.url }
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val json = JSONArray(get("$apiBase/api/genres"))
            val tags = (0 until json.length()).mapNotNull { i ->
                val o = json.optJSONObject(i) ?: return@mapNotNull null
                val genreId = o.optInt("id", -1).takeIf { it >= 0 } ?: return@mapNotNull null
                val label = o.optString("name").trim().ifBlank { return@mapNotNull null }
                FilterTag(id = genreId.toString(), label = label)
            }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseQueryList(get(queryUrl(page, filter)))
        } catch (e: Exception) {
            e.rethrowIfControl()
            throw e
        }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext getPopular(page, filter)
        try {
            parseQueryList(get(queryUrl(page, filter, searchTerm = query)))
        } catch (e: Exception) {
            e.rethrowIfControl()
            throw e
        }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            if (slug.isBlank()) return@withContext manga
            val root = JSONObject(get("$apiBase/api/post?postSlug=${URLEncoder.encode(slug, "UTF-8")}"))
            val post = root.optJSONObject("post") ?: return@withContext manga
            val rawDesc = post.optString("postContent").trim()
            val desc = rawDesc.takeIf { it.isNotBlank() }?.let { Jsoup.parse(it).text().trim() }?.ifBlank { null }
            val genres = post.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapNotNull { idx ->
                    arr.optJSONObject(idx)?.optString("name")?.trim()?.ifBlank { null }
                }
            }.orEmpty()
            val altTitles = post.optString("alternativeTitles").trim()
                .takeIf { it.isNotBlank() }
                ?.split(Regex("""[,;/\n]+"""))
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                .orEmpty()
            manga.copy(
                title = post.optString("postTitle").trim().ifBlank { null } ?: manga.title,
                coverUrl = post.optString("featuredImage").trim().ifBlank { null } ?: manga.coverUrl,
                description = desc ?: manga.description,
                genres = genres.ifEmpty { manga.genres },
                author = post.optString("author").trim().ifBlank { null } ?: manga.author,
                artist = post.optString("artist").trim().ifBlank { null } ?: manga.artist,
                status = normalizeStatus(post.optString("seriesStatus").ifBlank { null }) ?: manga.status,
                contentType = normalizeContentType(post.optString("seriesType").ifBlank { null }, default = manga.contentType),
                alternateTitles = altTitles.ifEmpty { manga.alternateTitles },
            )
        } catch (e: Exception) {
            e.rethrowIfControl()
            manga
        }
    }

    private fun parseChaptersArray(arr: JSONArray, mangaUrl: String, slug: String): List<SChapter> =
        (0 until arr.length()).mapNotNull { i ->
            val ch = arr.optJSONObject(i) ?: return@mapNotNull null
            val chSlug = ch.optString("slug").trim().ifBlank { return@mapNotNull null }
            val num = ch.optDouble("number", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
                ?: Regex("""chapter-([0-9.]+)""").find(chSlug)?.groupValues?.get(1)?.toFloatOrNull()
                ?: return@mapNotNull null
            val numLabel = if (num == num.toLong().toFloat()) num.toLong().toString() else num.toString()
            val chTitle = ch.optString("title").trim()
            val name = if (chTitle.isNotBlank()) "Chapter $numLabel - $chTitle" else "Chapter $numLabel"
            val dateUpload = parseChapterDate(ch.optString("createdAt").ifBlank { null })
            SChapter(
                sourceId = id,
                mangaUrl = mangaUrl,
                url = "/series/$slug/$chSlug",
                name = name,
                chapterNumber = num,
                dateUpload = dateUpload,
            )
        }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            if (slug.isBlank()) return@withContext emptyList()
            val postJson = JSONObject(get("$apiBase/api/post?postSlug=${URLEncoder.encode(slug, "UTF-8")}"))
            val post = postJson.optJSONObject("post") ?: return@withContext emptyList()
            val postId = post.optInt("id", -1)
            val totalCount = postJson.optInt("totalChapterCount", 0)
            val embedded = post.optJSONArray("chapters")

            if (postId < 0) {
                return@withContext embedded?.let { parseChaptersArray(it, manga.url, slug) }
                    ?.distinctBy { it.url }.orEmpty()
            }

            if (embedded != null && embedded.length() > 0 && (totalCount <= 0 || embedded.length() >= totalCount)) {
                return@withContext parseChaptersArray(embedded, manga.url, slug).distinctBy { it.url }
            }

            val pageSize = 100
            // Paralelně v dávkách po 4: pokud API vrátí totalChapterCount, známe přesný
            // počet stránek předem; jinak fallback přes fetchPagesBatched se zastavením na krátké stránce.
            val all = if (totalCount > 0) {
                val totalPages = ((totalCount + pageSize - 1) / pageSize).coerceIn(1, 50)
                fetchPagesParallel(from = 0, toInclusive = totalPages - 1, parallelism = 4) { pageIdx ->
                    val skip = pageIdx * pageSize
                    val resp = JSONObject(get("$apiBase/api/chapters?postId=$postId&skip=$skip&take=$pageSize&order=desc"))
                    val arr = resp.optJSONObject("post")?.optJSONArray("chapters")
                        ?: resp.optJSONArray("chapters")
                        ?: return@fetchPagesParallel emptyList()
                    parseChaptersArray(arr, manga.url, slug)
                }
            } else {
                fetchPagesBatched(firstPage = 0, maxPages = 50, batchSize = 4) { pageIdx ->
                    val skip = pageIdx * pageSize
                    val resp = JSONObject(get("$apiBase/api/chapters?postId=$postId&skip=$skip&take=$pageSize&order=desc"))
                    val arr = resp.optJSONObject("post")?.optJSONArray("chapters")
                        ?: resp.optJSONArray("chapters")
                        ?: return@fetchPagesBatched PageBatch(emptyList(), isLast = true)
                    val items = parseChaptersArray(arr, manga.url, slug)
                    PageBatch(items, isLast = arr.length() < pageSize)
                }
            }
            all.distinctBy { it.url }
        } catch (e: Exception) {
            e.rethrowIfControl()
            throw e
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val (mangaSlug, chapterSlug) = slugsFromChapterUrl(chapter.url, chapter.mangaUrl)
                ?: throw SourceParseException("Neplatná URL kapitoly: ${chapter.url}")
            // /api/chapter je nove za tokenizovanou ochranou (HTTP 403
            // "Open this chapter on the website", overeno live 2026-12-23 - stejna
            // platforma jako Nyx Scans, rollout na obou webech). Stranky se ctou ze
            // server-renderovaneho HTML ctecky: img tagy page-0001..NNNN v ctenarskem
            // poradi na storage.vortexscans.org.
            val url = "$base/series/$mangaSlug/$chapterSlug"
            val html = get(url)
            // Soubory stranek jsou /upload/series/{slug}/{hash}/... - nazev se lisi
            // titul od titulu (postupna CDN migrace): NNN.webp zero-padded ciselne,
            // image_{dim}_{hex8}.webp (reality-quest, overeno na zarizeni 2026-12-23),
            // page-0001_01_{ts}-{rand}.webp na sesterske nyxscans platforme.
            // Regex pokryva vsechny tvary; poradi = prvni vyskyt v server-rendered HTML
            // (u reality-quest odpovida alt="...Page N" poradi 1..233).
            val pageImgRegex = Regex(
                """<img[^>]+src="(https://storage\.vortexscans\.org/+upload/series/[^"]+?/(?:page-\d[\d_\-]*|image_\d+_[0-9a-fA-F]{8}|\d[\d_\-]*)\.(?:webp|jpg|png))""""
            )
            val legacyImgRegex = Regex("""<img[^>]+src="(https://storage\.vortexscans\.org/[^"]*page-[^"]+)"""")
            val urls = (pageImgRegex.findAll(html) + legacyImgRegex.findAll(html))
                .map { it.groupValues[1].replace("&amp;", "&") }
                .distinct()
                .toList()
            if (urls.isEmpty()) {
                // Zamcene kapitoly maji jen nahledovy obrazek serie a "Cost to Unlock".
                val locked = html.contains("Cost to Unlock") || html.contains("cost to unlock")
                if (locked) {
                    throw SourceParseException("Kapitola je zamčená za mincemi (Vortex Scans)")
                }
                throw SourceParseException("Stránky kapitoly nenalezeny (Vortex Scans HTML: $url)")
            }
            urls.mapIndexed { idx, imgUrl -> Page(idx, imgUrl, imgUrl) }
        } catch (e: Exception) {
            e.rethrowIfControl()
            throw e
        }
    }
}
