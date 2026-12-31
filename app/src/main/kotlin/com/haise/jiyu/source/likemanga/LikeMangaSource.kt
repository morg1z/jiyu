package com.haise.jiyu.source.likemanga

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
import com.haise.jiyu.util.parseChapterNumber
import com.haise.jiyu.util.resolveSourceUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * LikeManga → **Mgread.io** (overeno zive 2026-12-15: `likemanga.ink` 301-presmerovava
 * primo na `https://mgread.io/`, stejny provozovatel, obrazky i driv bezely na `*.mgread.io`).
 *
 * Web presel na WordPress sablonu `init-manga` (UIkit):
 * - Popularni: `/manga-ranking/` (`/manga-ranking/page/N/`) — karty `div.manga-item-grid`
 * - Nejnovejsi: `/recently-updated/` (`/recently-updated/page/N/`) — karty `div.manga-item-grid`
 * - Zanrovy filtr: `/advanced-filter/?genre[]={slug}&paged=N` — karty `div.manga-item-details`
 * - Hledani: `/?s={query}&post_type=manga` (`/page/N/?s={query}&post_type=manga`) — `.blog-block article`
 * - Detail: `/manga/{slug}/` (`h1#manga-title[data-id]`, `#manga-description`, `data-im-share-card` JSON)
 * - Kapitoly: REST API `GET /wp-json/initmanga/v1/chapters?manga_id={id}&paged={N}&per_page=100`
 * - Stranky: `div#chapter-content img` (`data-original-src` prednostne pred `src`, SVG placeholdery ignorovany)
 */
@Singleton
class LikeMangaSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "likemanga"
    override val name = "LikeManga"
    override val homepageUrl get() = base
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest")
    override val supportsTagFilter: Boolean get() = true
    override val supportsMultiSelectFilters: Boolean get() = true

    private val base = "https://mgread.io"
    private val tagListCache = TagListCache()

    internal fun normalizeUrl(url: String): String {
        val migrated = LEGACY_DOMAIN_REGEX.replace(url.trim(), base)
        return resolveSourceUrl(base, migrated)
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP_124)
            .header("Referer", "$base/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val url = "$base/advanced-filter/"
        val doc = Jsoup.parse(get(url))
        val tags = buildList {
            doc.select("input[name=genre[]][value]").forEach { input ->
                val slug = input.attr("value").trim().ifBlank { return@forEach }
                val label = input.parent()?.text()?.trim()?.ifBlank { null }
                    ?: slug.replace('-', ' ').replaceFirstChar { it.uppercaseChar() }
                add(FilterTag(id = slug, label = label))
            }
            if (isEmpty()) {
                doc.select("select[name=genre[]] option[value]").forEach { opt ->
                    val slug = opt.attr("value").trim().ifBlank { return@forEach }
                    val label = opt.text().trim().ifBlank { slug }
                    add(FilterTag(id = slug, label = label))
                }
            }
        }.distinctBy { it.id }
        if (tags.isEmpty()) throw SourceParseException("Seznam žánrů Mgread.io nenalezen", url)
        tagListCache.put(tags)
        tags
    }

    private fun parseCardElement(el: Element): SManga? {
        val headingLink = el.selectFirst("h2 a.uk-link-heading[href]")
            ?: el.selectFirst("h3 a.uk-link-heading[href]")
            ?: el.selectFirst("h2 a[href*=/manga/]")
            ?: el.selectFirst("a[href*=/manga/]")
            ?: return null
        val href = headingLink.attr("href").trim().ifBlank { return null }
        val img = el.selectFirst("img")
        val title = headingLink.text().trim().ifBlank {
            img?.attr("alt")?.trim()
                ?.removePrefix("Cover image of ")
                ?.removePrefix("Illustration: ")
                .orEmpty()
        }.ifBlank { return null }
        val cover = img?.let { extractRealImgSrc(it) }
        return SManga(
            sourceId = id,
            url = normalizeUrl(href),
            title = title,
            coverUrl = cover,
            contentType = "MANGA",
        )
    }

    private fun extractRealImgSrc(img: Element): String? {
        val candidates = listOf(
            img.attr("data-original-src"),
            img.attr("data-src"),
            img.attr("data-lazy-src"),
            img.attr("src"),
        )
        for (raw in candidates) {
            val trimmed = raw.trim()
            if (trimmed.isBlank() || trimmed.startsWith("data:")) continue
            return absoluteMediaUrl(base, trimmed)
        }
        return null
    }

    internal fun parseListing(html: String, url: String, mustHaveItems: Boolean): List<SManga> {
        val doc = Jsoup.parse(html)
        val gridCards = doc.select("div.manga-item-grid, div.manga-item-details")
        val items = if (gridCards.isNotEmpty()) {
            gridCards.mapNotNull(::parseCardElement)
        } else {
            doc.select(".blog-block article").mapNotNull(::parseCardElement)
        }.distinctBy { it.url }
        if (mustHaveItems && items.isEmpty()) {
            throw SourceParseException("Výpis titulů Mgread.io nenalezen (změněné HTML?)", url)
        }
        return items
    }

    private fun genreFilterUrl(genres: List<String>, page: Int): String = buildString {
        append("$base/advanced-filter/?")
        genres.forEachIndexed { idx, slug ->
            if (idx > 0) append('&')
            append("genre%5B%5D=").append(URLEncoder.encode(slug, "UTF-8"))
        }
        append("&paged=").append(page)
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) {
            val url = genreFilterUrl(filter.genres, page)
            return@withContext parseListing(get(url), url, mustHaveItems = false)
        }
        val slug = if (filter.sortBy == "latest") "recently-updated" else "manga-ranking"
        val url = if (page <= 1) "$base/$slug/" else "$base/$slug/page/$page/"
        parseListing(get(url), url, mustHaveItems = page <= 1)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) {
            return@withContext getPopular(page, filter)
        }
        val q = query.trim()
        if (q.isBlank()) return@withContext getPopular(page, filter)
        val encoded = URLEncoder.encode(q, "UTF-8")
        val url = if (page <= 1) "$base/?s=$encoded&post_type=manga" else "$base/page/$page/?s=$encoded&post_type=manga"
        parseListing(get(url), url, mustHaveItems = false)
    }

    private fun extractShareCardJson(doc: Document): JSONObject? {
        val raw = doc.selectFirst("[data-im-share-card]")?.attr("data-im-share-card")?.trim()
            ?.takeIf { it.startsWith("{") } ?: return null
        return try {
            JSONObject(raw)
        } catch (_: JSONException) {
            null
        }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = normalizeUrl(manga.url)
        val doc = Jsoup.parse(get(url))
        val share = extractShareCardJson(doc)

        val genresFromDom = doc.select("a[href*=/genre/]").mapNotNull { a ->
            a.text().trim().ifBlank { null }
        }.distinct()
        val genresFromShare = share?.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).trim().ifBlank { null } }
        }.orEmpty()
        val genres = genresFromShare.ifEmpty { genresFromDom }

        val title = doc.selectFirst("h1#manga-title, h1")?.text()?.trim()?.ifBlank { null }
            ?: share?.optString("title")?.trim()?.ifBlank { null }
            ?: manga.title
        val cover = share?.optString("cover_raw")?.trim()?.ifBlank { null }?.let { absoluteMediaUrl(base, it) }
            ?: doc.selectFirst(".manga-cover img, img.image-3-4")?.let(::extractRealImgSrc)
            ?: manga.coverUrl
        val description = doc.selectFirst("#manga-description")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: share?.optString("desc")?.trim()?.takeIf { it.isNotBlank() }
        val status = share?.optString("status")?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: manga.status
        val altRaw = doc.selectFirst("#comic-othername")?.text()?.trim()
            ?: share?.optString("alt")?.trim().orEmpty()
        val altTitles = altRaw.split("/").map { it.trim() }.filter { it.isNotBlank() }
        val rating = share?.optJSONObject("rating")?.optDouble("value")?.takeIf { !it.isNaN() && it > 0.0 }
        val contentType = genres.firstNotNullOfOrNull {
            when (it.lowercase()) {
                "manhwa" -> "MANHWA"
                "manhua" -> "MANHUA"
                else -> null
            }
        } ?: when (share?.optString("type")?.trim()?.lowercase()) {
            "novel" -> "NOVEL"
            else -> "MANGA"
        }

        manga.copy(
            title = title,
            coverUrl = cover,
            description = description,
            genres = genres,
            status = status,
            alternateTitles = altTitles.ifEmpty { manga.alternateTitles },
            rating = rating ?: manga.rating,
            contentType = contentType,
        )
    }

    internal fun extractMangaId(doc: Document, html: String): String? {
        doc.selectFirst("h1#manga-title[data-id]")?.attr("data-id")?.trim()?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            ?.let { return it }
        doc.selectFirst("[data-post-id]")?.attr("data-post-id")?.trim()?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
            ?.let { return it }
        WP_MANGA_ID_REGEX.find(html)?.groupValues?.get(1)?.let { return it }
        return null
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val mangaUrl = normalizeUrl(manga.url).trimEnd('/')
        val html = get("$mangaUrl/")
        val doc = Jsoup.parse(html)
        val mangaId = extractMangaId(doc, html)
            ?: throw SourceParseException("ID mangy nenalezeno na detailu Mgread.io", mangaUrl)

        val chapters = fetchPagesBatched(maxPages = 100) { pageNum ->
            val apiUrl = "$base/wp-json/initmanga/v1/chapters?manga_id=$mangaId&paged=$pageNum&per_page=100"
            val obj = try {
                JSONObject(get(apiUrl))
            } catch (_: JSONException) {
                throw SourceParseException("Neplatný JSON ze seznamu kapitol Mgread.io", apiUrl)
            }
            val arr = obj.optJSONArray("items")
                ?: throw SourceParseException("Chybí pole 'items' v REST odpovědi Mgread.io", apiUrl)
            val totalPages = obj.optInt("total_pages", pageNum)
            val items = (0 until arr.length()).mapNotNull { i ->
                val c = arr.optJSONObject(i) ?: return@mapNotNull null
                val slug = c.optString("slug").trim().ifBlank { return@mapNotNull null }
                val numRaw = c.opt("number")?.toString()?.trim().orEmpty()
                val num = numRaw.toFloatOrNull() ?: parseChapterNumber(slug) ?: 0f
                val extraTitle = if (c.isNull("title")) "" else c.optString("title").trim().takeUnless { it.equals("null", ignoreCase = true) }.orEmpty()
                val displayName = buildString {
                    append("Chapter ")
                    append(if (numRaw.isNotBlank()) numRaw else num.toString())
                    if (extraTitle.isNotBlank()) append(": ").append(extraTitle)
                }
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = "$mangaUrl/$slug/",
                    name = displayName,
                    chapterNumber = num,
                    dateUpload = parseMysqlDate(c.optString("created_at")),
                )
            }
            PageBatch(items, isLast = items.isEmpty() || pageNum >= totalPages)
        }
        if (chapters.isEmpty()) {
            throw SourceParseException("Seznam kapitol Mgread.io je prázdný", mangaUrl)
        }
        chapters
    }

    private fun parseMysqlDate(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(text.trim())?.time ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val url = normalizeUrl(chapter.url)
        val doc = Jsoup.parse(get(url))
        val container = doc.selectFirst("#chapter-content")
        val imgs = container?.select("img") ?: doc.select("div.page-chapter img")
        val pages = imgs.mapNotNull { img ->
            extractRealImgSrc(img)
        }.mapIndexed { idx, imgUrl ->
            Page(idx, imgUrl, imgUrl)
        }
        if (pages.isEmpty()) {
            throw SourceParseException("Stránky kapitoly nenalezeny na Mgread.io (změněné HTML?)", url)
        }
        pages
    }

    companion object {
        private val LEGACY_DOMAIN_REGEX = Regex("""^https?://(?:www\.)?likemanga\.ink(?=/|$)""", RegexOption.IGNORE_CASE)
        private val WP_MANGA_ID_REGEX = Regex("""wp-json/wp/v2/manga/(\d+)""")
    }
}
