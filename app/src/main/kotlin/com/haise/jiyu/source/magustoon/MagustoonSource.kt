package com.haise.jiyu.source.magustoon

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
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.normalizeContentType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Magustoon (`magustoon.org`) — presel ze stareho Astro HTML na Angular SSR
 * napojeny na verejne REST JSON API `https://api.magustoon.org/api/v1`
 * (overeno zive 2026-12-15; stare `img[data-reader-page-image]` i `itemprop=*`
 * zmizely a `/series?page=2` v SSR vracelo duplicitni stranku 1):
 *
 * - Listing: `GET /api/v1/series?page=N&perPage=20&sort=popular|latest|alphabetical&genre={slug}`
 * - Hledani: `GET /api/v1/series/search?q={query}&page=N&perPage=20`
 * - Zanry:   `GET /api/v1/series/genres` -> `[{id, name, slug}]`
 * - Detail:  `GET /api/v1/series/{slug}`
 * - Kapitoly: `GET /api/v1/series/{slug}/chapters?page=N&perPage=100`
 * - Stranky: `GET /api/v1/series/{slug}/chapters/{chapterSlug}` -> `images[{url, order}]`
 */
@Singleton
class MagustoonSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "magustoon"
    override val name = "Magustoon"
    override val contentType = "MANHWA"
    override val homepageUrl get() = base
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest", "title")
    override val supportsTagFilter: Boolean get() = true

    private val base = "https://magustoon.org"
    private val api = "https://api.magustoon.org/api/v1"
    private val tagListCache = TagListCache()

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "application/json, */*;q=0.8")
            .header("Referer", "$base/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun parseJsonObject(body: String, url: String): JSONObject = try {
        JSONObject(body)
    } catch (_: JSONException) {
        throw SourceParseException("Odpověď Magustoon API není platný JSON", url)
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    internal fun extractSeriesSlug(mangaUrl: String): String {
        val clean = mangaUrl.trim().let {
            if (it.startsWith("http://") || it.startsWith("https://")) {
                it.substringAfter("://").substringAfter("/", "")
            } else it
        }
        return clean.trim('/').removePrefix("series/").substringBefore('/').trim()
    }

    private fun mangaFromJson(o: JSONObject): SManga? {
        val slug = o.optString("slug").trim().ifBlank { return null }
        val title = o.optString("title").trim().ifBlank { return null }
        val cover = o.optString("cover").trim().ifBlank { null }
        val status = o.optString("status").trim().lowercase().ifBlank { null }
        val type = normalizeContentType(o.optString("type").trim().ifBlank { null }, default = "MANHWA")
        return SManga(
            sourceId = id,
            url = "/series/$slug",
            title = title,
            coverUrl = cover,
            status = status,
            contentType = type,
        )
    }

    private fun parseSeriesList(body: String, url: String): List<SManga> {
        val root = parseJsonObject(body, url)
        val arr = root.optJSONArray("data")
            ?: throw SourceParseException("Chybí pole 'data' v Magustoon API", url)
        return (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(::mangaFromJson) }
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val url = "$api/series/genres"
        val arr = try {
            JSONArray(get(url))
        } catch (_: JSONException) {
            throw SourceParseException("Neplatný JSON žánrů Magustoon API", url)
        }
        val tags = (0 until arr.length()).mapNotNull { i ->
            val g = arr.optJSONObject(i) ?: return@mapNotNull null
            val slug = g.optString("slug").trim().ifBlank { return@mapNotNull null }
            val label = g.optString("name").trim().ifBlank { slug }
            FilterTag(id = slug, label = label)
        }.distinctBy { it.id }
        if (tags.isEmpty()) throw SourceParseException("Prázdný seznam žánrů Magustoon", url)
        tagListCache.put(tags)
        tags
    }

    private fun sortParam(filter: MangaFilter): String = when (filter.sortBy) {
        "latest" -> "latest"
        "title" -> "alphabetical"
        else -> "popular"
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = buildString {
            append("$api/series?page=$page&perPage=20&sort=${sortParam(filter)}")
            filter.genres.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                append("&genre=${URLEncoder.encode(it, "UTF-8")}")
            }
        }
        parseSeriesList(get(url), url)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext getPopular(page, filter)
        if (filter.genres.isNotEmpty()) return@withContext getPopular(page, filter)
        val url = "$api/series/search?q=${URLEncoder.encode(q, "UTF-8")}&page=$page&perPage=20"
        parseSeriesList(get(url), url)
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val slug = extractSeriesSlug(manga.url)
        if (slug.isBlank()) throw SourceParseException("Neplatný slug série: ${manga.url}", manga.url)
        val url = "$api/series/${encodePathSegment(slug)}"
        val o = parseJsonObject(get(url), url)
        val genres = o.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                val item = arr.opt(i)
                when (item) {
                    is JSONObject -> item.optString("name").trim().ifBlank { null }
                    is String -> item.trim().ifBlank { null }
                    else -> null
                }
            }
        }.orEmpty()
        val altTitles = o.optString("alternativeTitles")
            .takeUnless { o.isNull("alternativeTitles") }
            ?.split("\n", "/", ";")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        val rating = o.optJSONObject("stats")?.optDouble("averageRating")?.takeIf { !it.isNaN() && it > 0.0 }
        manga.copy(
            title = o.optString("title").trim().ifBlank { manga.title },
            coverUrl = o.optString("cover").takeUnless { o.isNull("cover") }?.trim()?.ifBlank { null } ?: manga.coverUrl,
            description = o.optString("description").takeUnless { o.isNull("description") }?.trim()?.ifBlank { null },
            author = o.optString("author").takeUnless { o.isNull("author") }?.trim()?.ifBlank { null },
            artist = o.optString("artist").takeUnless { o.isNull("artist") }?.trim()?.ifBlank { null },
            status = o.optString("status").takeUnless { o.isNull("status") }?.trim()?.lowercase()?.ifBlank { null } ?: manga.status,
            contentType = normalizeContentType(o.optString("type").trim().ifBlank { null }, default = manga.contentType),
            genres = genres.ifEmpty { manga.genres },
            alternateTitles = altTitles.ifEmpty { manga.alternateTitles },
            rating = rating ?: manga.rating,
        )
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val slug = extractSeriesSlug(manga.url)
        if (slug.isBlank()) throw SourceParseException("Neplatný slug série: ${manga.url}", manga.url)
        val chapters = fetchPagesBatched(maxPages = 50) { pageNum ->
            val url = "$api/series/${encodePathSegment(slug)}/chapters?page=$pageNum&perPage=100"
            val root = parseJsonObject(get(url), url)
            val arr = root.optJSONArray("data")
                ?: throw SourceParseException("Chybí pole 'data' v seznamu kapitol Magustoon", url)
            val totalPages = root.optInt("totalPages", pageNum)
            val items = (0 until arr.length()).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                val chapSlug = c.optString("slug").trim().ifBlank { return@mapNotNull null }
                val num = c.optDouble("number").takeIf { !it.isNaN() }?.toFloat()
                    ?: Regex("""([\d.]+)""").find(chapSlug)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: return@mapNotNull null
                val extraTitle = c.optString("title").takeUnless { c.isNull("title") }?.trim().orEmpty()
                val numLabel = if (num % 1f == 0f) num.toInt().toString() else num.toString()
                val name = if (extraTitle.isNotBlank()) "Chapter $numLabel: $extraTitle" else "Chapter $numLabel"
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = "/series/$slug/$chapSlug",
                    name = name,
                    chapterNumber = num,
                    dateUpload = parseIsoDate(c.optString("createdAt")),
                )
            }
            PageBatch(items, isLast = items.isEmpty() || pageNum >= totalPages)
        }.distinctBy { it.url }.sortedByDescending { it.chapterNumber }
        if (chapters.isEmpty()) {
            throw SourceParseException("Seznam kapitol Magustoon je prázdný", manga.url)
        }
        chapters
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val clean = chapter.url.trim().let {
            if (it.startsWith("http://") || it.startsWith("https://")) {
                it.substringAfter("://").substringAfter("/", "")
            } else it
        }.trim('/').removePrefix("series/")
        val slash = clean.indexOf('/')
        val seriesSlug = if (slash > 0) clean.substring(0, slash) else extractSeriesSlug(chapter.mangaUrl)
        val chapterSlug = if (slash > 0) clean.substring(slash + 1) else clean
        if (seriesSlug.isBlank() || chapterSlug.isBlank()) {
            throw SourceParseException("Neplatná URL kapitoly Magustoon: ${chapter.url}", chapter.url)
        }
        val url = "$api/series/${encodePathSegment(seriesSlug)}/chapters/${encodePathSegment(chapterSlug)}"
        val o = parseJsonObject(get(url), url)
        val arr = o.optJSONArray("images")
            ?: throw SourceParseException("Chybí pole 'images' v kapitole Magustoon API", url)
        val pages = (0 until arr.length()).mapNotNull { i ->
            val img = arr.optJSONObject(i) ?: return@mapNotNull null
            val imgUrl = img.optString("url").trim().ifBlank { return@mapNotNull null }
            val order = img.optInt("order", i)
            order to imgUrl
        }.sortedBy { it.first }
            .mapIndexed { idx, (_, imgUrl) -> Page(idx, imgUrl, imgUrl) }
        if (pages.isEmpty()) {
            val reason = if (o.optBoolean("requiresPurchase") || (!o.optBoolean("isFree", true) && o.optInt("price", 0) > 0)) {
                "Kapitola vyžaduje odemčení mincemi (Magustoon)"
            } else {
                "Stránky kapitoly nenalezeny (Magustoon API)"
            }
            throw SourceParseException(reason, url)
        }
        pages
    }

    private fun parseIsoDate(iso: String?): Long = try {
        if (iso.isNullOrBlank()) 0L else Instant.parse(iso.trim()).toEpochMilli()
    } catch (_: Exception) {
        0L
    }
}
