package com.haise.jiyu.source.arabtoons

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.fetchPagesParallel
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.parseChapterDate
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * ArabToons (`arabtoons.net`) — přepsáno z rozbitého Madara (`/manga/page/1/` → 404)
 * na čisté JSON REST API nového Nuxt + Laravel backendu (Fáze 2, 2026-12-15;
 * `id = "ext:arabtoons"` zachováno pro kontinuitu knihovny):
 *  - katalog: `GET /api/browse?page=N` (s volitelným `genres[]={id}`), nejnovější `GET /api/latest_releases?page=N`
 *  - žánry: `GET /api/browse/genres`
 *  - vyhledávání: `GET /api/manga/search?query={q}`
 *  - detail + kapitoly: `GET /api/manga/{slug}` (+ případné stránkování `/api/manga/{id}/chapters?page=N`)
 *  - stránky kapitoly: `GET /api/manga/{slug}/{chapterSlug}` → `/storage/mangas/{mangaDir}/{chapterDir}/{name}`
 */
class ArabToonsSource(
    override val id: String = "ext:arabtoons",
    override val name: String = "ArabToons",
    private val baseUrl: String = "https://arabtoons.net",
    private val client: OkHttpClient,
    private val inGlobalSearch: Boolean = false,
) : MangaSource {

    private val root get() = baseUrl.trimEnd('/')

    override val language: String get() = "ar"
    override val isAdult: Boolean get() = true
    override val homepageUrl get() = root
    override val includeInGlobalSearch: Boolean get() = inGlobalSearch
    override val supportsTagFilter: Boolean get() = true
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest", "title")

    private val tagListCache = TagListCache()

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "application/json")
            .header("Referer", "$root/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun coverUrl(raw: String?): String? {
        val clean = raw?.trim()?.ifBlank { null } ?: return null
        return when {
            clean.startsWith("http://") || clean.startsWith("https://") -> clean
            clean.startsWith("/") -> "$root$clean"
            else -> "$root/storage/covers/lg/$clean"
        }
    }

    private fun slugFromMangaUrl(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return if ("/manga/" in clean) {
            clean.substringAfter("/manga/").substringBefore('/')
        } else {
            clean.substringAfterLast('/')
        }
    }

    private fun slugsFromChapterUrl(chapterUrl: String, fallbackMangaUrl: String): Pair<String, String>? {
        val clean = chapterUrl.substringBefore('?').substringBefore('#').trimEnd('/')
        val after = if ("/manga/" in clean) clean.substringAfter("/manga/") else clean.trimStart('/')
        val parts = after.split('/').filter { it.isNotBlank() }
        return when {
            parts.size >= 2 -> parts[0] to parts[1]
            parts.size == 1 -> {
                val ms = slugFromMangaUrl(fallbackMangaUrl)
                if (ms.isNotBlank()) ms to parts[0] else null
            }
            else -> null
        }
    }

    private fun mapStatus(code: Int): String? = when (code) {
        1 -> "ongoing"
        2 -> "completed"
        3 -> "hiatus"
        4 -> "cancelled"
        else -> null
    }

    private fun mapType(code: Int): String = when (code) {
        1 -> "MANGA"
        2 -> "MANHWA"
        3 -> "MANHUA"
        else -> "MANGA"
    }

    private fun parseItemsArray(arr: JSONArray): List<SManga> =
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val slug = o.optString("slug").trim().ifBlank { return@mapNotNull null }
            val title = o.optString("title").trim().ifBlank { return@mapNotNull null }
            SManga(
                sourceId = id,
                url = "$root/manga/$slug",
                title = title,
                coverUrl = coverUrl(o.optString("cover")),
                description = o.optString("description").trim().ifBlank { null },
                status = mapStatus(o.optInt("status", -1)),
                contentType = mapType(o.optInt("type", -1)),
            )
        }.distinctBy { it.url }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val data = JSONObject(get("$root/api/browse/genres")).optJSONArray("data") ?: JSONArray()
            val tags = (0 until data.length()).mapNotNull { i ->
                val o = data.optJSONObject(i) ?: return@mapNotNull null
                val value = o.optInt("value", -1).takeIf { it >= 0 } ?: return@mapNotNull null
                val label = o.optString("label").trim().ifBlank { return@mapNotNull null }
                FilterTag(id = value.toString(), label = label)
            }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val params = mutableListOf("page=${page.coerceAtLeast(1)}")
            val (sort, direction) = when (filter.sortBy) {
                "latest" -> "last_chapter_published_at" to "desc"
                "title" -> "title" to "asc"
                else -> "views_count" to "desc"
            }
            params += "sort=$sort"
            params += "direction=$direction"
            filter.genres.forEach { g -> params += "genres[]=${URLEncoder.encode(g, "UTF-8")}" }
            val url = "$root/api/browse?${params.joinToString("&")}"
            val data = JSONObject(get(url)).optJSONObject("data")
            val items = data?.optJSONArray("items") ?: return@withContext emptyList()
            parseItemsArray(items)
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) return@withContext getPopular(page, filter)
        if (query.isBlank()) return@withContext getPopular(page, filter)
        if (page > 1) return@withContext emptyList()
        try {
            val q = URLEncoder.encode(query.trim(), "UTF-8")
            val rootObj = JSONObject(get("$root/api/manga/search?query=$q"))
            val arr = rootObj.optJSONArray("data")
                ?: rootObj.optJSONObject("data")?.optJSONArray("items")
                ?: return@withContext emptyList()
            parseItemsArray(arr)
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            if (slug.isBlank()) return@withContext manga
            val data = JSONObject(get("$root/api/manga/${URLEncoder.encode(slug, "UTF-8")}")).optJSONObject("data")
            val d = data?.optJSONObject("mangaDetails") ?: return@withContext manga
            val genres = d.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.optString("name")?.trim()?.ifBlank { null }
                }
            }.orEmpty()
            val alt = d.optString("alternativeTitle").trim()
                .takeIf { it.isNotBlank() }
                ?.split(Regex("""[,;/\n]+"""))
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                .orEmpty()
            manga.copy(
                title = d.optString("title").trim().ifBlank { null } ?: manga.title,
                coverUrl = coverUrl(d.optString("cover")) ?: manga.coverUrl,
                description = d.optString("description").trim().ifBlank { null } ?: manga.description,
                author = d.optString("author").trim().ifBlank { null } ?: manga.author,
                artist = d.optString("artist").trim().ifBlank { null } ?: manga.artist,
                status = mapStatus(d.optInt("status", -1)) ?: manga.status,
                contentType = mapType(d.optInt("type", -1)),
                genres = genres.ifEmpty { manga.genres },
                year = d.optInt("releaseYear", 0).takeIf { it > 0 } ?: manga.year,
                alternateTitles = alt.ifEmpty { manga.alternateTitles },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private fun parseChaptersArray(arr: JSONArray, mangaUrl: String, slug: String): List<SChapter> =
        (0 until arr.length()).mapNotNull { i ->
            val ch = arr.optJSONObject(i) ?: return@mapNotNull null
            val chSlug = ch.optString("slug").trim().ifBlank { return@mapNotNull null }
            val num = ch.optDouble("number", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
                ?: chSlug.toFloatOrNull()
                ?: return@mapNotNull null
            val numLabel = if (num == num.toLong().toFloat()) num.toLong().toString() else num.toString()
            val chTitle = ch.optString("title").trim().takeIf { it.isNotBlank() && it != "null" }
            val name = if (chTitle != null) "Chapter $numLabel - $chTitle" else "Chapter $numLabel"
            SChapter(
                sourceId = id,
                mangaUrl = mangaUrl,
                url = "$root/manga/$slug/$chSlug",
                name = name,
                chapterNumber = num,
                dateUpload = parseChapterDate(ch.optString("date").ifBlank { null }),
            )
        }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val slug = slugFromMangaUrl(manga.url)
            if (slug.isBlank()) return@withContext emptyList()
            val data = JSONObject(get("$root/api/manga/${URLEncoder.encode(slug, "UTF-8")}")).optJSONObject("data")
                ?: return@withContext emptyList()
            val mangaId = data.optJSONObject("mangaDetails")?.optInt("id", -1) ?: -1
            val chaptersObj = data.optJSONObject("chapters")
            val firstItems = chaptersObj?.optJSONArray("items")
            val all = mutableListOf<SChapter>()
            if (firstItems != null) {
                all += parseChaptersArray(firstItems, manga.url, slug)
            }
            val lastPage = chaptersObj?.optInt("lastPage", 1)
                ?: chaptersObj?.optJSONObject("pagination")?.optInt("lastPage", 1)
                ?: 1
            if (mangaId > 0 && lastPage > 1) {
                // Paralelně v dávkách po 4 (známe lastPage z první odpovědi)
                all += fetchPagesParallel(from = 2, toInclusive = lastPage.coerceAtMost(30), parallelism = 4) { p ->
                    val pageData = JSONObject(get("$root/api/manga/$mangaId/chapters?page=$p")).optJSONObject("data")
                    val arr = pageData?.optJSONArray("items") ?: return@fetchPagesParallel emptyList()
                    parseChaptersArray(arr, manga.url, slug)
                }
            }
            all.distinctBy { it.url }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val (slug, chSlug) = slugsFromChapterUrl(chapter.url, chapter.mangaUrl)
                ?: throw SourceParseException("Neplatná URL kapitoly ArabToons: ${chapter.url}")
            val url = "$root/api/manga/${URLEncoder.encode(slug, "UTF-8")}/${URLEncoder.encode(chSlug, "UTF-8")}"
            val data = JSONObject(get(url)).optJSONObject("data")
                ?: throw SourceParseException("ArabToons API nevrátilo data kapitoly ($url)")
            val mangaDir = data.optString("mangaDir").trim()
            val chapterDir = data.optString("chapterDir").trim()
            val images = data.optJSONArray("images")
            val pages = if (images != null && mangaDir.isNotBlank() && chapterDir.isNotBlank()) {
                (0 until images.length()).mapNotNull { i ->
                    val name = images.optJSONObject(i)?.optString("name")?.trim()?.ifBlank { null }
                        ?: return@mapNotNull null
                    val imgUrl = "$root/storage/mangas/$mangaDir/$chapterDir/$name"
                    Page(i, imgUrl, imgUrl)
                }
            } else emptyList()
            if (pages.isEmpty()) {
                if (data.optBoolean("restricted", false) || data.optDouble("price", 0.0) > 0.0) {
                    throw SourceParseException("Kapitola je zamčená (ArabToons)")
                }
                throw SourceParseException("Stránky kapitoly nenalezeny ($url)")
            }
            pages
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }
}
