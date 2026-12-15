package com.haise.jiyu.source.woopread

import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

/**
 * WoopRead (woopread.com) - textovy light-novel web, vlastni Next.js
 * (App Router) frontend, nikdy nebyl Madara.
 *
 * Seznam kapitol NENI v DOM jako <a href> (App Router streamuje data jako
 * React Server Component payload - escapovany JSON schovany v <script>
 * chuncích, ne v klasickych atributech). Misto Jsoup selektoru se proto
 * parsuje primo regexem z syrove odpovedi (`{"title":"...","slug":"...",
 * "publishDate":"..."}` vzor, po odstraneni escapovani zpetnych lomitek).
 */
@Singleton
class WoopReadSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "woopread"
    override val name = "WoopRead"
    override val contentType: String get() = "NOVEL"
    override val homepageUrl get() = base
    override val supportsTagFilter: Boolean get() = true
    private val base = "https://woopread.com"

    private val tagListCache = TagListCache()

    private fun getRaw(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun get(url: String): Document = Jsoup.parse(getRaw(url))

    private fun coverFromSrcSet(img: Element): String? {
        val srcSet = img.attr("srcset").ifBlank { return img.attr("src").let { absoluteMediaUrl(base, it) } }
        val firstEntry = srcSet.substringBefore(",").trim().substringBefore(" ")
        val encoded = firstEntry.substringAfter("url=", "").substringBefore("&").ifBlank { return null }
        return try { URLDecoder.decode(encoded, "UTF-8") } catch (e: Exception) { e.rethrowIfControl(); null }
    }

    private fun parseList(doc: Document): List<SManga> {
        val results = LinkedHashMap<String, SManga>()
        // Browse karty: <a href="/series/{slug}"><img .../><h3>Title</h3></a>
        // Search karty (redesign 2026-12): <div><img .../></div><div><h2><a href="/series/{slug}">Title</a></h2></div>
        doc.select("a[href^=\"/series/\"]")
            .filterNot { it.attr("href").contains("/chapter-") }
            .forEach { a ->
                val href = a.attr("href").trim().ifBlank { return@forEach }
                if (results.containsKey(href)) return@forEach
                val directImg = a.selectFirst("img")
                val cardImg = directImg
                    ?: a.parent()?.parent()?.selectFirst("img")
                    ?: a.parents().firstOrNull { it.selectFirst("img") != null && it.select("a[href^=\"/series/\"]").size <= 2 }?.selectFirst("img")
                val title = a.selectFirst("h3, h2")?.text()?.trim()?.ifBlank { null }
                    ?: a.text().trim().ifBlank { null }
                    ?: directImg?.attr("alt")?.removePrefix("Cover image for ")?.trim()?.ifBlank { null }
                    ?: return@forEach
                if (cardImg == null && a.parent()?.tagName()?.lowercase() !in setOf("h2", "h3")) return@forEach
                results[href] = SManga(
                    sourceId = id,
                    url = "$base$href",
                    title = title,
                    coverUrl = cardImg?.let(::coverFromSrcSet),
                    contentType = "NOVEL",
                )
            }
        return results.values.toList()
    }

    // "/api/genres" vraci prostou JSON radu nazvu zanru. Server-side filtr
    // neexistuje ("/api/novels" zadny zanrovy parametr nebere, "/search?genres="
    // ignoruje), proto se filtruje lokalne pres "/api/novels" - cely katalog
    // je ~83 titulu, takze se stahne par stranek JSONu.
    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val arr = JSONArray(getRaw("$base/api/genres"))
            val tags = (0 until arr.length())
                .mapNotNull { arr.optString(it).trim().ifBlank { null } }
                .sorted()
                .map { FilterTag(id = it, label = it) }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun novelFromJson(o: JSONObject): SManga? {
        val slug = o.optString("slug").trim().ifBlank { return null }
        val title = o.optString("title").trim().ifBlank { return null }
        return SManga(
            sourceId = id,
            url = "$base/series/$slug",
            title = title,
            coverUrl = o.optString("cover").trim().ifBlank { null },
            genres = o.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).trim().ifBlank { null } }
            } ?: emptyList(),
            contentType = "NOVEL",
        )
    }

    private suspend fun fetchAllNovels(): List<SManga> {
        // Krátká stránka (<20) = konec - dávky po 4 souběžně.
        val out = fetchPagesBatched(maxPages = 10) { page ->
            val arr = JSONObject(getRaw("$base/api/novels?page=$page").ifBlank { "{}" })
                .optJSONArray("novels")
            val items = arr?.let { a ->
                (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { novelFromJson(it) } }
            }.orEmpty()
            PageBatch(items, isLast = (arr?.length() ?: 0) < 20)
        }
        return out.distinctBy { it.url }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val sortBy = if (filter.sortBy == "latest") "New" else "Popular"
        if (filter.genres.isEmpty()) {
            val url = "$base/browse?sortBy=$sortBy&page=$page"
            val list = parseList(get(url))
            if (page <= 1 && list.isEmpty()) {
                throw SourceParseException("Katalog WoopRead nenalezen (změněné HTML?)", url)
            }
            list
        } else {
            if (page > 1) emptyList() else fetchAllNovels()
                .filter { it.genres.containsAll(filter.genres) }
        }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = URLEncoder.encode(query, "UTF-8")
        val results = parseList(get("$base/search?q=$q&page=$page"))
        if (filter.genres.isEmpty() || results.isEmpty()) results else {
            val genresByUrl = fetchAllNovels().associate { it.url to it.genres }
            results.filter { genresByUrl[it.url]?.containsAll(filter.genres) == true }
        }
    }

    private fun labelValue(doc: Document, label: String): String? =
        doc.select("span").firstOrNull { it.text().trim().trimEnd(':').equals(label, ignoreCase = true) }
            ?.nextElementSibling()?.text()?.trim()

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = get(manga.url)
            val genresSibling = doc.select("span").firstOrNull { it.text().trim() == "Genres:" }?.nextElementSibling()
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim() ?: manga.title,
                description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() },
                author = labelValue(doc, "Author"),
                status = labelValue(doc, "Status"),
                genres = genresSibling?.select("a")?.map { it.text().trim() }?.filter { it.isNotBlank() } ?: emptyList(),
                contentType = "NOVEL",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    // Web v 2026-12 pridal mezi "slug" a "publishDate" pole "groupId"/"groupNumber"
    // (napr. {"id":"...","title":"Chapter 1","number":1,"slug":"chapter-1","groupId":null,"groupNumber":null,"publishDate":"..."}).
    // Tolerujeme libovolna mezilehla pole uvnitr stejneho JSON objektu ([^{}]*?).
    private val chapterEntryRegex = Regex(
        "\"title\":\"([^\"]*)\",\"number\":(\\d+(?:\\.\\d+)?),\"slug\":\"([^\"]*)\",[^{}]*?\"publishDate\":\"([^\"]*)\""
    )

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val raw = getRaw(manga.url).replace("\\\"", "\"")
        val chapters = chapterEntryRegex.findAll(raw).mapNotNull { m ->
            val (title, numberStr, slug, publishDate) = m.destructured
            if (slug.isBlank()) return@mapNotNull null
            val num = Regex("""(\d+(?:\.\d+)?)""").find(slug)?.groupValues?.get(1)?.toFloatOrNull()
                ?: Regex("""(\d+(?:\.\d+)?)""").find(title)?.groupValues?.get(1)?.toFloatOrNull()
                ?: numberStr.toFloatOrNull() ?: 0f
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = "${manga.url.trimEnd('/')}/$slug",
                name = title.ifBlank { "Chapter $num" },
                chapterNumber = num,
                dateUpload = parseIsoDate(publishDate),
            )
        }.distinctBy { it.url }.toList()
        if (chapters.isEmpty()) {
            throw SourceParseException("Seznam kapitol WoopRead nenalezen (změněný RSC payload?)", manga.url)
        }
        chapters
    }

    private fun parseIsoDate(text: String): Long = try {
        Instant.parse(text).toEpochMilli()
    } catch (e: Exception) { e.rethrowIfControl(); 0L }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val doc = get(chapter.url)
        // Redesign 2026-12: odstavce uvnitr [data-paragraph-index] jsou <div class="text-pretty">
        // misto <p>; drzime fallback i na starsi <p> strukturu.
        val nodes = doc.select("div[id^=chapter-] [data-paragraph-index] .text-pretty")
            .ifEmpty { doc.select("div[id^=chapter-] [data-paragraph-index]") }
            .ifEmpty { doc.select("div[id^=chapter-] p") }
        val text = nodes.map { it.text().trim() }.filter { it.isNotBlank() }.joinToString("\n\n").trim()
        if (text.isBlank()) {
            throw SourceParseException("Text kapitoly WoopRead nenalezen (změněné HTML?)", chapter.url)
        }
        listOf(Page(0, text, "novel://text"))
    }
}
