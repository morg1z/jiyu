package com.haise.jiyu.source.wuxiaworld

import kotlinx.coroutines.delay

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.source.fetchPagesParallel
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.novelText
import com.haise.jiyu.util.parseChapterNumber
import com.haise.jiyu.util.resolveSourceUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder

/**
 * Wuxiaworld Lite (`lite.wuxiaworld.com`) — oficiální odlehčená server-rendered
 * varianta vydavatele Wuxiaworld (Kakao) bez JS/Cloudflare výzvy. Nesouvisí se
 * scraper klonem `wuxiaworldsite` (`wuxiaworld.site`).
 *
 * Ověřená SSR struktura (2026-12-15):
 * - Katalog / hledání: `/novels?q=...&sort=popular|new|name|rating&status=ongoing|completed|hiatus&after=<cursor>`
 *   (`td.novel-cell`, `a.cover img`, `p.title a`, `p.tag`, `p.syn`, cursor v `div.pager a.next`).
 * - Detail: `/novel/{slug}` (`div.novel-head h1`, `p.muted`, `<h2>Synopsis</h2> + div.chapter-body`).
 * - Kapitoly: `<ul class="toc"><li><a href="/novel/{slug}/{ch}">...</a></li></ul>`,
 *   stránkované po 100 kapitolách přes `?toc=N` (`Page 1 of M` v `div.pager`, řazeno od nejstarší).
 * - Text kapitoly: `/novel/{slug}/{ch}` → `div#chapter-body p` (`novel://text`).
 *   Advance/VIP kapitoly vrací `<div class="notice">This chapter requires an account...</div>`
 *   bez `#chapter-body` — hlásí explicitní [SourceParseException].
 *
 * Globální hledání: **ZAPNUTO** (`includeInGlobalSearch = true`) — oficiální first-party
 * katalog s velmi rychlým server-side `/novels?q=` (~80–160 ms, ~43 KB SSR HTML, bez CF/WAF).
 */
class WuxiaWorldSource(
    private val client: OkHttpClient,
    private val baseUrl: String = DEFAULT_BASE,
) : MangaSource {

    override val id = SOURCE_ID
    override val name = "Wuxiaworld"
    override val contentType: String get() = "NOVEL"
    override val language: String get() = "en"
    override val homepageUrl: String get() = root
    override val isAdult: Boolean get() = false
    override val includeInGlobalSearch: Boolean get() = true

    override val supportsTagFilter: Boolean get() = false
    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() = listOf("ongoing", "completed", "hiatus")
    override val supportsSortOrder: Boolean get() = true
    override val availableSorts: Set<String> get() = setOf("popular", "latest", "title", "rating")

    private val root: String get() = baseUrl.trimEnd('/')

    /**
     * Cursor stránkování `/novels?after=<id>` vázané na klíč dotazu (`paramsKey -> (page -> cursor)`).
     * Oddělená mapa per-query zabraňuje prokluzu mezi souběžným Browse a globálním hledáním.
     */
    private val cursorLock = Any()
    private val cursorPages = LinkedHashMap<String, MutableMap<Int, String>>(16, 0.75f, true)

    private suspend fun get(url: String): String {
        repeat(2) { attempt ->
            val req = Request.Builder().url(url)
                .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
                .header("Referer", "$root/")
                .build()
            var waitMs = 0L
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) return resp.body?.string().orEmpty()
                if (resp.code == 429 && attempt == 0) {
                    val waitSec = resp.header("Retry-After")?.trim()?.toLongOrNull()?.coerceIn(1L, 5L) ?: 2L
                    waitMs = waitSec * 1000L
                } else {
                    return resp.bodyOrThrow(url)
                }
            }
            if (waitMs > 0L) delay(waitMs)
        }
        throw java.io.IOException("HTTP 429 při načítání $url")
    }

    private fun buildListBaseUrl(filter: MangaFilter, query: String?): String {
        val params = mutableListOf<String>()
        query?.trim()?.takeIf { it.isNotEmpty() }?.let {
            params += "q=${URLEncoder.encode(it, "UTF-8")}"
        }
        when (filter.sortBy) {
            "latest" -> params += "sort=new"
            "title" -> params += "sort=name"
            "rating" -> params += "sort=rating"
        }
        filter.status?.trim()?.lowercase()?.takeIf { it in VALID_STATUSES }?.let {
            params += "status=$it"
        }
        return if (params.isEmpty()) "$root/novels" else "$root/novels?${params.joinToString("&")}"
    }

    private fun extractNextCursor(doc: Document): String? {
        val href = doc.selectFirst("div.pager a.next[href]")?.attr("href")?.trim()?.ifBlank { null }
            ?: return null
        val full = resolveSourceUrl(root, href)
        return full.toHttpUrlOrNull()?.queryParameter("after")?.trim()?.ifBlank { null }
    }

    internal fun parseNovelList(html: String, url: String, mustHaveItems: Boolean = false): Pair<List<SManga>, String?> {
        val doc = Jsoup.parse(html, root)
        val seen = LinkedHashSet<String>()
        val results = mutableListOf<SManga>()

        doc.select("td.novel-cell").forEach { cell ->
            val link = cell.selectFirst("p.title a[href]")
                ?: cell.selectFirst("a[href^=\"/novel/\"]")
                ?: return@forEach
            val href = link.attr("href").trim().substringBefore("?")
            if (href.isBlank()) return@forEach
            val fullUrl = normalizeNovelUrl(resolveSourceUrl(root, href))
            if (!seen.add(fullUrl)) return@forEach

            val title = link.text().trim().ifBlank { return@forEach }
            val cover = cell.selectFirst("a.cover img, img")?.lazySrc()?.let { absoluteMediaUrl(root, it) }

            val tagParts = cell.selectFirst("p.tag")?.text().orEmpty()
                .split('·')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val status = tagParts.firstOrNull()?.lowercase()?.takeIf { it in VALID_STATUSES }
            val genres = tagParts.drop(if (status != null) 1 else 0)
                .flatMap { it.split(',') }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val syn = cell.selectFirst("p.syn")?.text()?.trim()?.ifBlank { null }

            results += SManga(
                sourceId = id,
                url = fullUrl,
                title = title,
                coverUrl = cover,
                description = syn,
                status = status,
                genres = genres,
                contentType = "NOVEL",
            )
        }

        if (mustHaveItems && results.isEmpty()) {
            throw SourceParseException("Katalog Wuxiaworld Lite nenalezen (změněné HTML?)", url)
        }
        return results to extractNextCursor(doc)
    }

    private suspend fun fetchListPage(page: Int, filter: MangaFilter, query: String?): List<SManga> {
        val paramsKey = buildListBaseUrl(filter, query)
        val targetUrl = if (page <= 1) {
            paramsKey
        } else {
            val cursor = synchronized(cursorLock) { cursorPages[paramsKey]?.get(page) }
                ?: return emptyList()
            val sep = if ('?' in paramsKey) '&' else '?'
            "$paramsKey${sep}after=${URLEncoder.encode(cursor, "UTF-8")}"
        }

        val (items, nextCursor) = parseNovelList(
            html = get(targetUrl),
            url = targetUrl,
            mustHaveItems = page <= 1 && query.isNullOrBlank() && filter.status == null,
        )

        synchronized(cursorLock) {
            val map = if (page <= 1) {
                mutableMapOf<Int, String>().also { cursorPages[paramsKey] = it }
            } else {
                cursorPages.getOrPut(paramsKey) { mutableMapOf() }
            }
            if (nextCursor != null) {
                map[page + 1] = nextCursor
            } else {
                map.remove(page + 1)
            }
            while (cursorPages.size > MAX_CACHED_QUERIES) {
                val oldestKey = cursorPages.keys.firstOrNull() ?: break
                cursorPages.remove(oldestKey)
            }
        }
        return items
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        fetchListPage(page, filter, query = null)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isEmpty()) return@withContext getPopular(page, filter)
        fetchListPage(page, filter, query = q)
    }

    internal fun normalizeNovelUrl(rawUrl: String): String {
        val resolved = resolveSourceUrl(root, rawUrl).substringBefore("?").substringBefore("#").trimEnd('/')
        val parsed = resolved.toHttpUrlOrNull() ?: return resolved
        // Pokud by přišla kanonická URL z www.wuxiaworld.com, přepíšeme host na lite host.
        return if (parsed.host.equals("www.wuxiaworld.com", ignoreCase = true) ||
            parsed.host.equals("wuxiaworld.com", ignoreCase = true)
        ) {
            "$root${parsed.encodedPath.trimEnd('/')}"
        } else {
            resolved
        }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = normalizeNovelUrl(manga.url)
        val doc = Jsoup.parse(get(url), root)

        val title = doc.selectFirst("div.novel-head h1, main h1")?.text()?.trim()?.ifBlank { null }
            ?: manga.title
        val cover = doc.selectFirst("div.novel-head div.cover img, div.novel-head img")?.lazySrc()
            ?.let { absoluteMediaUrl(root, it) }
            ?: manga.coverUrl

        var status: String? = null
        var author: String? = null
        val metaLine = doc.selectFirst("div.novel-head p.muted")?.text().orEmpty()
        metaLine.split('·').map { it.trim() }.forEach { part ->
            val lower = part.lowercase()
            when {
                status == null && lower in VALID_STATUSES -> status = lower
                author == null && lower.startsWith("author:") -> {
                    author = part.substringAfter(':').trim().ifBlank { null }
                }
            }
        }

        val synopsisDiv = doc.select("main h2, h2")
            .firstOrNull { it.text().trim().equals("Synopsis", ignoreCase = true) }
            ?.nextElementSibling()
            ?.takeIf { it.hasClass("chapter-body") }
        val synopsis = synopsisDiv?.let { div ->
            val paras = div.select("p").map { cleanText(it.text()) }.filter { it.isNotEmpty() }
            if (paras.isNotEmpty()) paras.joinToString("\n\n") else cleanText(div.text()).ifBlank { null }
        } ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }

        manga.copy(
            url = url,
            title = title,
            coverUrl = cover,
            author = author ?: manga.author,
            description = synopsis ?: manga.description,
            status = status ?: manga.status,
            contentType = "NOVEL",
        )
    }

    internal fun parseTocPage(doc: Document, novelPath: String, mangaUrl: String): List<SChapter> {
        val prefix = "${novelPath.trimEnd('/')}/"
        return doc.select("ul.toc li a[href]").mapNotNull { a ->
            val rawHref = a.attr("href").trim().substringBefore("?").substringBefore("#")
            if (rawHref.isEmpty() || rawHref.startsWith("javascript", ignoreCase = true)) return@mapNotNull null
            val fullUrl = resolveSourceUrl(root, rawHref).trimEnd('/')
            val path = fullUrl.toHttpUrlOrNull()?.encodedPath ?: rawHref
            if (!path.startsWith(prefix)) return@mapNotNull null
            val slug = path.removePrefix(prefix).trim('/')
            if (slug.isEmpty() || slug.contains('/')) return@mapNotNull null

            val name = cleanText(a.text()).ifBlank { slug.replace('-', ' ') }
            val num = parseChapterNumber(name) ?: parseChapterNumber(slug) ?: 0f
            SChapter(
                sourceId = id,
                mangaUrl = mangaUrl,
                url = fullUrl,
                name = name,
                chapterNumber = num,
                dateUpload = 0L,
            )
        }
    }

    internal fun parseTotalTocPages(doc: Document): Int? {
        val pagerText = doc.selectFirst("div.pager")?.text().orEmpty()
        return PAGE_OF_REGEX.find(pagerText)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it >= 1 }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val baseNovelUrl = normalizeNovelUrl(manga.url)
        val novelPath = baseNovelUrl.toHttpUrlOrNull()?.encodedPath?.trimEnd('/')
            ?: ("/" + baseNovelUrl.substringAfter("://").substringAfter("/", "").trim('/'))

        val doc1 = Jsoup.parse(get(baseNovelUrl), root)
        val page1 = parseTocPage(doc1, novelPath, manga.url)
        val totalPages = parseTotalTocPages(doc1)
        val hasNextLink = doc1.selectFirst("div.pager a.next[href]") != null

        val allAscending = when {
            totalPages != null && totalPages > 1 -> {
                val lastPage = minOf(totalPages, MAX_TOC_PAGES)
                val rest = fetchPagesParallel(from = 2, toInclusive = lastPage, parallelism = TOC_PARALLELISM) { p ->
                    parseTocPage(Jsoup.parse(get("$baseNovelUrl?toc=$p"), root), novelPath, manga.url)
                }
                page1 + rest
            }
            totalPages == null && hasNextLink -> {
                val page1Urls = page1.mapTo(HashSet()) { it.url }
                val rest = fetchPagesBatched(firstPage = 2, maxPages = MAX_TOC_PAGES - 1, batchSize = TOC_PARALLELISM) { p ->
                    val d = Jsoup.parse(get("$baseNovelUrl?toc=$p"), root)
                    val items = parseTocPage(d, novelPath, manga.url)
                    val repeatsPage1 = items.isNotEmpty() && items.all { it.url in page1Urls }
                    val more = !repeatsPage1 && d.selectFirst("div.pager a.next[href]") != null
                    PageBatch(items = if (repeatsPage1) emptyList() else items, isLast = !more || items.isEmpty())
                }
                page1 + rest
            }
            else -> page1
        }

        // TOC na lite.wuxiaworld.com je vždy od nejstarší (toc=1) po nejnovější (toc=N);
        // reverzí zachováme přesné pořadí vydavatele včetně side-stories (nejnovější první).
        val chapters = allAscending.distinctBy { it.url }.reversed()
        if (chapters.isEmpty()) {
            throw SourceParseException("Seznam kapitol Wuxiaworld nenalezen (změněné HTML?)", baseNovelUrl)
        }
        chapters
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(root, chapter.url)
        val doc = Jsoup.parse(get(url), root)

        val body = doc.selectFirst("div#chapter-body, main div.chapter-body")
        if (body == null) {
            val notice = doc.selectFirst("div.notice")?.text()?.trim()
            if (!notice.isNullOrBlank()) {
                throw SourceParseException("Kapitola vyžaduje přihlášení / Wuxiaworld VIP ($notice)", url)
            }
            throw SourceParseException("Text kapitoly Wuxiaworld nenalezen (změněné HTML?)", url)
        }

        body.select("script, style, iframe, noscript, ins").remove()
        val paragraphs = body.select("p")
            .map { cleanText(it.text()) }
            .filter { it.isNotEmpty() }
        val text = if (paragraphs.isNotEmpty()) {
            paragraphs.joinToString("\n\n")
        } else {
            cleanText(body.novelText())
        }
        if (text.isBlank()) {
            throw SourceParseException("Text kapitoly Wuxiaworld je prázdný", url)
        }
        listOf(Page(0, text, "novel://text"))
    }

    private fun cleanText(raw: String): String = raw.replace('\u00a0', ' ').trim()

    companion object {
        const val SOURCE_ID = "wuxiaworld"
        const val DEFAULT_BASE = "https://lite.wuxiaworld.com"
        private const val MAX_TOC_PAGES = 100
        private const val TOC_PARALLELISM = 4
        private const val MAX_CACHED_QUERIES = 16
        private val VALID_STATUSES = setOf("ongoing", "completed", "hiatus")
        private val PAGE_OF_REGEX = Regex("""Page\s+\d+\s+of\s+(\d+)""", RegexOption.IGNORE_CASE)
    }
}
