package com.haise.jiyu.source.manhuatop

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
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.normalizeContentType
import com.haise.jiyu.util.parseChapterDate
import com.haise.jiyu.util.parseChapterNumber
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * ManhuaTop (`manhuatop.org`) — přepsáno z rozbitého Madara (`/manhua/page/1/?m_orderby=views` → 422)
 * na nový Next.js App Router + JSON discovery API (Fáze 2, 2026-12-15; `id = "ext:topmanhua"`
 * i URL cesta `/manhua/{slug}/` zachovány pro kontinuitu knihovny):
 *  - katalog / žánr / vyhledávání: `GET /api/discovery?path={encoded /series/?...}` (24 položek/stránka)
 *  - žánry: `GET /api/genres?page=N` (`terms[{id, slug, name}]`)
 *  - detail: SSR HTML `/manhua/{slug}/` (`h1`, `dl.metadata-list`, synopsis)
 *  - kapitoly: stránkovaný SSR HTML `/manhua/{slug}/?tab=chapters&chapter_page=N` (`article.chapter-item`)
 *  - čtečka: SSR HTML `div.reader-content figure.reader-image img` (`s3.manhuatop.org`)
 */
class ManhuaTopSource(
    override val id: String = "ext:topmanhua",
    override val name: String = "ManhuaTop",
    private val baseUrl: String = "https://manhuatop.org",
    private val client: OkHttpClient,
    private val inGlobalSearch: Boolean = false,
) : MangaSource {

    private val root get() = baseUrl.trimEnd('/')

    override val contentType: String get() = "MANGA"
    override val language: String get() = "en"
    override val homepageUrl get() = root
    override val includeInGlobalSearch: Boolean get() = inGlobalSearch
    override val supportsSortOrder: Boolean get() = false
    override val supportsTagFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    private fun get(url: String, acceptJson: Boolean = false): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$root/")
            .apply { if (acceptJson) header("Accept", "application/json") }
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun normalizeStatus(raw: String?): String? = when (raw?.trim()?.lowercase()) {
        "on-going", "ongoing" -> "ongoing"
        "end", "completed", "complete" -> "completed"
        "on-hold", "hiatus" -> "hiatus"
        "canceled", "cancelled", "dropped" -> "cancelled"
        else -> raw?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
    }

    private fun discoveryUrl(seriesPathWithQuery: String): String =
        "$root/api/discovery?path=${URLEncoder.encode(seriesPathWithQuery, "UTF-8")}"

    private fun parseDiscoveryJson(body: String): List<SManga> {
        val items = JSONObject(body).optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            val o = items.optJSONObject(i) ?: return@mapNotNull null
            val path = o.optString("path").trim().ifBlank {
                o.optString("slug").trim().takeIf { it.isNotBlank() }?.let { "/manhua/$it/" }
            } ?: return@mapNotNull null
            val title = o.optString("title").trim().ifBlank { return@mapNotNull null }
            val cover = o.optString("thumbnail").trim().ifBlank { null }?.let { absoluteMediaUrl(root, it) }
            val type = normalizeContentType(o.optString("mangaType").ifBlank { null }, default = "MANHUA")
            SManga(
                sourceId = id,
                url = resolveSourceUrl(root, path),
                title = title,
                coverUrl = cover,
                description = o.optString("excerpt").trim().ifBlank { null },
                status = normalizeStatus(o.optString("status").ifBlank { null }),
                contentType = type,
            )
        }.distinctBy { it.url }
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val acc = linkedMapOf<String, String>()
            for (p in 1..10) {
                val obj = JSONObject(get("$root/api/genres?page=$p", acceptJson = true))
                val terms = obj.optJSONArray("terms") ?: break
                for (i in 0 until terms.length()) {
                    val t = terms.optJSONObject(i) ?: continue
                    val termId = t.optString("id").trim().ifBlank { continue }
                    val name = t.optString("name").trim().ifBlank { continue }
                    acc.putIfAbsent(termId, name)
                }
                if (!obj.optBoolean("hasMore", false) || terms.length() == 0) break
            }
            val tags = acc.map { (tid, label) -> FilterTag(id = tid, label = label) }
                .sortedBy { it.label.lowercase() }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val params = mutableListOf("page=${page.coerceAtLeast(1)}")
            filter.genres.firstOrNull()?.let { params += "genre=${URLEncoder.encode(it, "UTF-8")}" }
            val path = "/series/?${params.joinToString("&")}"
            parseDiscoveryJson(get(discoveryUrl(path), acceptJson = true))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty() && query.isBlank()) return@withContext getPopular(page, filter)
        if (query.isBlank()) return@withContext getPopular(page, filter)
        try {
            val q = URLEncoder.encode(query.trim(), "UTF-8")
            val path = "/series/?q=$q&page=${page.coerceAtLeast(1)}"
            val viaApi = runCatching { parseDiscoveryJson(get(discoveryUrl(path), acceptJson = true)) }.getOrNull()
            if (!viaApi.isNullOrEmpty()) return@withContext viaApi

            // SSR fallback na /search/?q=
            val doc = Jsoup.parse(get("$root/search/?q=$q&page=${page.coerceAtLeast(1)}"), root)
            doc.select("a.cover-link[href*=/manhua/]").mapNotNull { a ->
                val href = a.absUrl("href").trim().ifBlank { return@mapNotNull null }
                val title = a.attr("aria-label").trim()
                    .ifBlank { a.selectFirst("img")?.attr("alt")?.removeSuffix(" cover")?.trim().orEmpty() }
                    .ifBlank { return@mapNotNull null }
                val cover = a.selectFirst("img")?.lazySrc()?.let { absoluteMediaUrl(root, it) }
                SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = "MANHUA")
            }.distinctBy { it.url }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun metadataValue(doc: Document, label: String): String? =
        doc.select("dl.metadata-list dt").firstOrNull { it.text().trim().equals(label, ignoreCase = true) }
            ?.nextElementSibling()?.text()?.trim()?.takeIf { it.isNotBlank() && !it.equals("Not available", true) }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val url = resolveSourceUrl(root, manga.url)
            val doc = Jsoup.parse(get(url), url)
            val genres = doc.select("dd.genre-chips a, dd.genre-chips span")
                .map { it.text().trim() }
                .filter { it.isNotBlank() && !it.equals("Not available", true) }
                .distinct()
            val desc = doc.selectFirst(".detail-synopsis p, .synopsis-content, [itemprop=description]")?.text()?.trim()?.ifBlank { null }
                ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
            val cover = doc.selectFirst("meta[property='og:image']")?.attr("content")?.trim()?.ifBlank { null }
            val typeText = metadataValue(doc, "Type")
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title,
                coverUrl = manga.coverUrl ?: cover,
                description = desc ?: manga.description,
                author = metadataValue(doc, "Author") ?: manga.author,
                artist = metadataValue(doc, "Artist") ?: manga.artist,
                genres = genres.ifEmpty { manga.genres },
                year = metadataValue(doc, "Release")?.toIntOrNull() ?: manga.year,
                contentType = normalizeContentType(typeText, default = manga.contentType),
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val baseDetailUrl = resolveSourceUrl(root, manga.url).substringBefore('?').trimEnd('/') + "/"
            val chapters = fetchPagesBatched(maxPages = 40) { page ->
                val url = if (page <= 1) {
                    "${baseDetailUrl}?tab=chapters"
                } else {
                    "${baseDetailUrl}?tab=chapters&chapter_page=$page"
                }
                val doc = Jsoup.parse(get(url), url)
                val items = doc.select("article.chapter-item a[href]").mapNotNull { a ->
                    val href = a.absUrl("href").trim().ifBlank { return@mapNotNull null }
                    val name = a.selectFirst("strong")?.text()?.trim()?.ifBlank { null }
                        ?: a.text().trim().ifBlank { return@mapNotNull null }
                    val num = parseChapterNumber(name)
                        ?: Regex("""chapter-([\d.]+)""", RegexOption.IGNORE_CASE).find(href)?.groupValues?.get(1)?.toFloatOrNull()
                        ?: 0f
                    val dateRaw = a.selectFirst("time")?.let { it.attr("dateTime").ifBlank { it.attr("datetime") }.ifBlank { it.text() } }
                    SChapter(
                        sourceId = id,
                        mangaUrl = manga.url,
                        url = href,
                        name = name,
                        chapterNumber = num,
                        dateUpload = parseChapterDate(dateRaw),
                    )
                }
                val hasNext = doc.select("a[href*='chapter_page=${page + 1}']").isNotEmpty()
                PageBatch(items, isLast = items.isEmpty() || !hasNext)
            }
            chapters.distinctBy { it.url }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val url = resolveSourceUrl(root, chapter.url)
            val doc = Jsoup.parse(get(url), url)
            val imgs = doc.select("div.reader-content figure.reader-image img, div.reader-content img")
                .mapNotNull { img ->
                    img.lazySrc()?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                        ?.let { absoluteMediaUrl(root, it) }
                }
                .distinct()
            if (imgs.isEmpty()) {
                throw SourceParseException("Stránky kapitoly nenalezeny na manhuatop.org ($url)")
            }
            imgs.mapIndexed { i, imgUrl -> Page(i, imgUrl, imgUrl) }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }
}
