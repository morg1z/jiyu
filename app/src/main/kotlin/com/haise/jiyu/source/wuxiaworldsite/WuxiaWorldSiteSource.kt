package com.haise.jiyu.source.wuxiaworldsite

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * WuxiaWorld.Site (`wuxiaworld.site`) — web presel z WordPress Madara
 * (`/novels-list/page/1/?m_orderby=views` vracelo 404) na server-rendered Next.js
 * App Router (overeno zive 2026-12-15):
 *
 * - Katalog: `/novels-list?page=N&sortBy=rating|createdAt&sortOrder=desc` (+ `&search=...`)
 * - Detail: `/novel/{slug}` (`h1`, `a[href^="/novels-list?author="]`, `meta[name=description]`)
 * - Kapitoly: `/novel/{slug}/chapters?page=N` (strankovano po 50 kapitolach v SSR HTML)
 * - Text kapitoly: `/novel/{slug}/{chapter-slug}` -> `div.content-rendered p` (`novel://text`)
 *
 * `id` zustava `"wuxiaworldsite"` kvuli kontinuite existujicich knihovnich zaznamu.
 */
class WuxiaWorldSiteSource(
    private val client: OkHttpClient,
    private val baseUrl: String = "https://wuxiaworld.site",
) : MangaSource {

    override val id = "wuxiaworldsite"
    override val name = "Wuxiaworld.site"
    override val contentType: String get() = "NOVEL"
    override val homepageUrl: String get() = root
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest")
    override val supportsTagFilter: Boolean get() = false

    private val root: String get() = baseUrl.trimEnd('/')

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$root/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun decodeNextImage(img: Element?): String? {
        val raw = img?.attr("src")?.trim()?.ifBlank { null }
            ?: img?.attr("srcset")?.substringBefore(",")?.trim()?.substringBefore(" ")?.ifBlank { null }
            ?: return null
        if (raw.contains("/_next/image") && raw.contains("url=")) {
            val encoded = raw.substringAfter("url=").substringBefore("&")
            val decoded = try {
                URLDecoder.decode(encoded, "UTF-8")
            } catch (_: Exception) {
                ""
            }
            if (decoded.isNotBlank()) return absoluteMediaUrl(root, decoded)
        }
        return if (raw.startsWith("data:")) null else absoluteMediaUrl(root, raw)
    }

    internal fun parseNovelList(html: String, url: String, mustHaveItems: Boolean = false): List<SManga> {
        val doc = Jsoup.parse(html)
        val results = LinkedHashMap<String, SManga>()
        doc.select("a[href^=\"/novel/\"]").forEach { a ->
            val href = a.attr("href").trim().substringBefore("?")
            val segments = href.trim('/').split('/')
            if (segments.size != 2 || segments[0] != "novel") return@forEach
            val fullUrl = "$root$href"
            if (results.containsKey(fullUrl)) return@forEach
            val card = a.parent()
            val title = a.attr("aria-label").trim().ifBlank { null }
                ?: card?.selectFirst("h3, h2")?.text()?.trim()?.ifBlank { null }
                ?: a.text().trim().ifBlank { null }
                ?: return@forEach
            val img = a.selectFirst("img") ?: card?.selectFirst("img")
            results[fullUrl] = SManga(
                sourceId = id,
                url = fullUrl,
                title = title,
                coverUrl = decodeNextImage(img),
                contentType = "NOVEL",
            )
        }
        if (mustHaveItems && results.isEmpty()) {
            throw SourceParseException("Katalog WuxiaWorld.Site nenalezen (změněné HTML?)", url)
        }
        return results.values.toList()
    }

    private fun listUrl(page: Int, filter: MangaFilter, query: String? = null): String = buildString {
        val sortBy = if (filter.sortBy == "latest") "createdAt" else "rating"
        append("$root/novels-list?page=$page&sortBy=$sortBy&sortOrder=desc")
        if (!query.isNullOrBlank()) {
            append("&search=").append(URLEncoder.encode(query.trim(), "UTF-8"))
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = listUrl(page, filter)
        parseNovelList(get(url), url, mustHaveItems = page <= 1)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext getPopular(page, filter)
        val url = listUrl(page, filter, query = q)
        parseNovelList(get(url), url, mustHaveItems = false)
    }

    private fun novelBaseUrl(mangaUrl: String): String {
        val resolved = resolveSourceUrl(root, mangaUrl).trimEnd('/')
        return resolved.substringBefore("?")
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = novelBaseUrl(manga.url)
        val doc = Jsoup.parse(get(url))
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title
        val author = doc.selectFirst("a[href^=\"/novels-list?author=\"]")?.text()?.trim()?.ifBlank { null }
        val metaDesc = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
        val status = Regex("""\b(ongoing|completed|hiatus|dropped)\b""", RegexOption.IGNORE_CASE)
            .find(metaDesc.orEmpty())?.groupValues?.get(1)?.lowercase()
        val cover = doc.select("img").firstOrNull {
            val s = it.attr("src") + " " + it.attr("srcset")
            s.contains("cdn.wuxiaworld.site") || s.contains("wp-content/uploads")
        }?.let(::decodeNextImage) ?: manga.coverUrl
        val alt = doc.selectFirst("h1 + p")?.text()?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("by ", ignoreCase = true) }
        manga.copy(
            title = title,
            coverUrl = cover,
            author = author ?: manga.author,
            description = metaDesc ?: manga.description,
            status = status ?: manga.status,
            alternateTitles = alt?.let { listOf(it) } ?: manga.alternateTitles,
            contentType = "NOVEL",
        )
    }

    internal fun parseChaptersPage(doc: Document, novelPath: String, mangaUrl: String): List<SChapter> {
        val prefix = "${novelPath.trimEnd('/')}/"
        return doc.select("a[href^=\"$prefix\"]").mapNotNull { a ->
            val href = a.attr("href").trim().substringBefore("?")
            val slug = href.removePrefix(prefix).trim('/')
            if (slug.isBlank() || slug == "chapters" || slug.contains('/')) return@mapNotNull null
            val rawText = a.text().trim()
            val num = parseChapterNumber(slug) ?: parseChapterNumber(rawText) ?: 0f
            val name = rawText.ifBlank { slug.replace('-', ' ') }
            SChapter(
                sourceId = id,
                mangaUrl = mangaUrl,
                url = "$root$href",
                name = name,
                chapterNumber = num,
                dateUpload = 0L,
            )
        }.distinctBy { it.url }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val baseNovelUrl = novelBaseUrl(manga.url)
        val novelPath = "/" + baseNovelUrl.substringAfter("://").substringAfter("/", "").trim('/')
        // Nejdriv nacteme prvni stranku — kratke novely (<50 kapitol) tak usetri
        // zbytecne paralelni dotazy a zaroven nehrozi race condition pri klampovani
        // stranky 2 zpet na stranku 1.
        val page1 = parseChaptersPage(Jsoup.parse(get("$baseNovelUrl/chapters?page=1")), novelPath, manga.url)
        val page1Urls = page1.mapTo(HashSet()) { it.url }
        val all = if (page1.size < 50) {
            page1
        } else {
            val rest = fetchPagesBatched(firstPage = 2, maxPages = 80) { pageNum ->
                val items = parseChaptersPage(Jsoup.parse(get("$baseNovelUrl/chapters?page=$pageNum")), novelPath, manga.url)
                // Pokud server pri prekroceni rozsahu vrati zpet 1. stranku, zastavime.
                val repeatsPage1 = items.isNotEmpty() && items.all { it.url in page1Urls }
                PageBatch(
                    items = if (repeatsPage1) emptyList() else items,
                    isLast = repeatsPage1 || items.size < 50,
                )
            }
            page1 + rest
        }
        val chapters = all.distinctBy { it.url }.sortedByDescending { it.chapterNumber }
        if (chapters.isEmpty()) {
            throw SourceParseException("Seznam kapitol WuxiaWorld.Site nenalezen (změněné HTML?)", baseNovelUrl)
        }
        chapters
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(root, chapter.url)
        val doc = Jsoup.parse(get(url))
        val paragraphs = doc.select("div.content-rendered p")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
        val text = paragraphs.joinToString("\n\n").trim()
        if (text.isBlank()) {
            throw SourceParseException("Text kapitoly WuxiaWorld.Site nenalezen (změněné HTML?)", url)
        }
        listOf(Page(0, text, "novel://text"))
    }
}
