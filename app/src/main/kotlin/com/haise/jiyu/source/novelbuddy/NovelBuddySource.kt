package com.haise.jiyu.source.novelbuddy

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
 * Seznam kapitol se u dlouhých sérií (1000+ kapitol) nedotahuje ze
 * server-renderované detail stránky (ta obsahuje jen posledních ~50), ale
 * z interního REST API `api.novelbuddy.me/titles/{id}/chapters` - endpoint
 * objeven přes Chrome DevTools Network tab (curl/statická analýza JS
 * bundlu to nešly najít, protože klientský kód je v lazy-loaded chunku).
 * Titulní "id" (krátký hash typu "VYPGVZ8z") appka nemá kde jinde vzít
 * než z API samotného, proto se ukládá zakódovaný v SManga.url za "::".
 */
@Singleton
class NovelBuddySource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "novelbuddy"
    override val name = "NovelBuddy"
    override val contentType = "NOVEL"
    override val homepageUrl get() = base
    private val base = "https://novelbuddy.me"
    private val api = "https://api.novelbuddy.me"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun encodeUrl(path: String, titleId: String) = "$path::$titleId"
    private fun pathOf(mangaUrl: String) = mangaUrl.substringBefore("::")
    private fun titleIdOf(mangaUrl: String) = mangaUrl.substringAfter("::", "")

    private fun parseItems(json: String): List<SManga> {
        val items = JSONObject(json).optJSONObject("data")?.optJSONArray("items") ?: JSONArray()
        return (0 until items.length()).mapNotNull { i ->
            val o = items.getJSONObject(i)
            val titleId = o.optString("id").ifBlank { return@mapNotNull null }
            val path = o.optString("url").ifBlank { return@mapNotNull null }
            val name = o.optString("name").ifBlank { return@mapNotNull null }
            SManga(
                sourceId = id,
                url = encodeUrl(path, titleId),
                title = name,
                coverUrl = o.optString("cover").ifBlank { null },
                description = o.optString("summary").ifBlank { null }?.let { Jsoup.parse(it).text() },
                status = mapStatus(o.optString("status")),
                genres = o.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.getJSONObject(it).optString("name") } } ?: emptyList(),
                contentType = "NOVEL",
            )
        }
    }

    private fun mapStatus(raw: String?): String? = when (raw?.lowercase()) {
        "ongoing" -> "Ongoing"
        "completed" -> "Completed"
        null, "" -> null
        else -> raw
    }

    override val supportsTagFilter: Boolean get() = true

    // /genres je lehky dedikovany endpoint (~45 polozek, overeno zive) s id/name/slug -
    // filtrovani vypisu pak bere "slug" (parametr "genres" na /titles/search, overeno
    // zive: genres=action a genres=romance vraci uplne odlisne, neprekryvajici se sady).
    private val tagListCache = TagListCache()

    // JIYU-64: backend aplikuje vsechny vybrane polozky rozmeru najednou (overeno v sestaveni URL/query)
    override val supportsMultiSelectFilters: Boolean get() = true

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val items = JSONObject(get("$api/genres")).optJSONObject("data")?.optJSONArray("items") ?: JSONArray()
            val tags = (0 until items.length()).mapNotNull { i ->
                val o = items.getJSONObject(i)
                val slug = o.optString("slug").ifBlank { return@mapNotNull null }
                val name = o.optString("name").ifBlank { return@mapNotNull null }
                FilterTag(id = slug, label = name)
            }.sortedBy { it.label }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun StringBuilder.appendGenreFilter(filter: MangaFilter) {
        if (filter.genres.isNotEmpty()) append("&genres=${filter.genres.joinToString(",")}")
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        // Bez "sort" API vraci stejne poradi jako "sort=latest"/"sort=newest" (overeno
        // zivě, identicke vysledky) - vychozi chovani uz JE "Nejnovejsi", explicitni
        // "sort=views" pro Popularni dava prokazatelne jiny (skutecne popularni) seznam.
        val sortParam = if (filter.sortBy == "latest") "" else "&sort=views"
        val url = buildString {
            append("$api/titles/search?page=$page&limit=24$sortParam")
            appendGenreFilter(filter)
        }
        try { parseItems(get(url)) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = buildString {
                append("$api/titles/search?page=$page&limit=24&q=$q")
                appendGenreFilter(filter)
            }
            parseItems(get(url))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val titleId = titleIdOf(manga.url).ifBlank { return@withContext manga }
            val t = JSONObject(get("$api/titles/$titleId")).optJSONObject("data")?.optJSONObject("title") ?: return@withContext manga
            manga.copy(
                title = t.optString("name").ifBlank { manga.title },
                coverUrl = t.optString("cover").ifBlank { manga.coverUrl },
                description = t.optString("summary").ifBlank { null }?.let { Jsoup.parse(it).text() },
                status = mapStatus(t.optString("status")) ?: manga.status,
                genres = t.optJSONArray("genres")?.let { g -> (0 until g.length()).map { g.getJSONObject(it).optString("name") } } ?: manga.genres,
                contentType = "NOVEL",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val titleId = titleIdOf(manga.url).ifBlank { return@withContext emptyList() }
            val chapters = JSONObject(get("$api/titles/$titleId/chapters"))
                .optJSONObject("data")?.optJSONArray("chapters") ?: JSONArray()
            (0 until chapters.length()).map { i ->
                val c = chapters.getJSONObject(i)
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = c.optString("url"),
                    name = cleanChapterName(c.optString("name")).ifBlank { "Chapter" },
                    chapterNumber = c.optDouble("number", 0.0).toFloat(),
                    dateUpload = parseDate(c.optString("updated_at")),
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    /**
     * API slepě předřazuje "Chapter " i když uložený název už ho obsahuje
     * ("Chapter Chapter ch-au-4: ..."), a AU/epilog side-kapitoly mají místo
     * názvu slug ("ch-au-4:", "aw:", "ep:") před dvojtečkou. Zkolabujeme
     * zdvojený prefix a u slug názvů použijeme lidskou část za dvojtečkou.
     * "Chapter 5: The Beginning" se nemění - před dvojtečkou je číslo, ne slug.
     */
    private fun cleanChapterName(raw: String): String {
        val collapsed = raw.replace(Regex("^(?:Chapter\\s+)+", RegexOption.IGNORE_CASE), "Chapter ")
        val m = Regex("^Chapter\\s+[a-z][a-z0-9-]*:\\s+(.+)$", RegexOption.IGNORE_CASE).find(collapsed)
        return m?.groupValues?.get(1)?.trim()?.ifBlank { null } ?: collapsed
    }

    private fun parseDate(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        return try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.ENGLISH).parse(text)?.time ?: 0L
        } catch (e: Exception) { e.rethrowIfControl(); 0L }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get("$base${pathOf(chapter.url)}"))
            val text = doc.select("div.novel-tts-content p:not([class])").joinToString("\n\n") { it.text() }
            if (text.isBlank()) emptyList() else listOf(Page(0, text, "novel://text"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
