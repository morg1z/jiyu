package com.haise.jiyu.source.ranobescom

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.util.novelText
import com.haise.jiyu.util.parseChapterDate
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.util.Locale

/**
 * Zdroj pro ranobes.com (DLE engine, jiný markup než ranobes.net - žádný `__DATA__`).
 * Archiv `/ranobe/page/{N}/` s kartami `article.story`, kapitoly na `/chapters/{slug}/`
 * (slug = slug novely bez číselného id prefixu), text kapitoly `#arrticle`.
 * Žánry `/cloud/genre/{název}/` (cyrilice), search POST `index.php?do=search`.
 */
class RanobesComSource(
    override val id: String = "ext:ranobescom",
    override val name: String = "Ranobes.com",
    private val baseUrl: String = "https://ranobes.com",
    private val client: OkHttpClient,
    private val inGlobalSearch: Boolean = false,
) : MangaSource {

    private val root get() = baseUrl.trimEnd('/')

    override val contentType = "NOVEL"
    override val homepageUrl get() = baseUrl
    override val language get() = "ru"
    override val includeInGlobalSearch get() = inGlobalSearch
    override val supportsTagFilter get() = true
    override val supportsSortOrder get() = false

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun parseListing(doc: Document): List<SManga> =
        doc.select("article.story").mapNotNull { item ->
            val link = item.selectFirst("h2.title a") ?: return@mapNotNull null
            val href = link.attr("href").ifBlank { return@mapNotNull null }
            // Cover je jako background-image na figure.cover
            val styleCover = item.selectFirst("figure.cover")?.attr("style")
                ?.substringAfter("url(", "")?.substringBefore(")")?.trim('"', '\'', ' ')
            SManga(
                sourceId = id,
                url = href,
                title = link.text().trim(),
                coverUrl = styleCover?.takeIf { it.isNotBlank() }?.let { resolveSourceUrl(baseUrl, it) },
                contentType = "NOVEL",
            )
        }.distinctBy { it.url }

    private fun genreUrl(name: String, page: Int): String {
        val enc = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        return "$root/tags/genre/$enc/" + if (page > 1) "page/$page/" else ""
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val url = if (filter.genres.isNotEmpty()) genreUrl(filter.genres.first(), page)
                else "$root/ranobe/" + if (page > 1) "page/$page/" else ""
            parseListing(Jsoup.parse(get(url)))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (filter.genres.isNotEmpty()) {
                return@withContext parseListing(Jsoup.parse(get(genreUrl(filter.genres.first(), page))))
            }
            // DLE fulltext search - POST index.php?do=search
            val body = FormBody.Builder()
                .add("do", "search").add("subaction", "search")
                .add("story", query)
                .add("search_start", ((page - 1).coerceAtLeast(0)).toString())
                .add("full_search", "0").add("result_from", "1")
                .build()
            val req = Request.Builder().url("$root/index.php?do=search").post(body)
                .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
                .build()
            val html = client.newCall(req).execute().use { it.bodyOrThrow("$root/index.php?do=search") }
            parseListing(Jsoup.parse(html))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            // Katalog žánrů se přesunul z /cloud/genre/ na /tags/genre/ (Fáze 2, 2026-12-15);
            // držíme fallback na /cloud/genre/ pro kompatibilitu.
            val tags = parseGenresFromPath("/tags/genre/").ifEmpty { parseGenresFromPath("/cloud/genre/") }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun parseGenresFromPath(prefix: String): List<FilterTag> {
        val doc = runCatching { Jsoup.parse(get("$root$prefix")) }.getOrNull() ?: return emptyList()
        return doc.select("a[href*='$prefix']").mapNotNull { a ->
            val rawSlug = a.attr("href").substringAfter(prefix).trim('/')
                .substringBefore('/').ifBlank { null } ?: return@mapNotNull null
            val slug = runCatching { java.net.URLDecoder.decode(rawSlug, "UTF-8") }.getOrDefault(rawSlug)
                .trim().ifBlank { return@mapNotNull null }
            val label = a.selectFirst(".title, h3, h5")?.text()?.trim()?.ifBlank { null }
                ?: a.text().trim().ifBlank { slug }
            FilterTag(id = slug, label = label)
        }.distinctBy { it.id }.sortedBy { it.label }
    }

    /** Numerické ID novely z URL titulu - "/ranobe/659867-foo.html" → "659867". */
    private fun bookId(mangaUrl: String): String? =
        Regex("/ranobe/(\\d+)-").find(mangaUrl)?.groupValues?.get(1)

    /** Slug novely z URL titulu - "/ranobe/640842-sevens.html" → "sevens". */
    private fun titleSlug(mangaUrl: String): String? =
        Regex("/ranobe/\\d+-([a-z0-9-]+)\\.html").find(mangaUrl)?.groupValues?.get(1)

    /**
     * Archiv kapitol nově používá numerické bookId (`/chapters/659867/`) s daty v `window.__DATA__`
     * JSON objektu; starší slug cesta zůstává jako fallback.
     */
    private fun chaptersKey(doc: Document, mangaUrl: String): String? {
        val idFromLink = doc.select("a[href*='/chapters/']")
            .mapNotNull { Regex("/chapters/([^/]+)/").find(it.attr("href"))?.groupValues?.get(1) }
            .firstOrNull { key ->
                val bid = bookId(mangaUrl)
                val slug = titleSlug(mangaUrl)
                (bid != null && key == bid) || (slug != null && (slug.startsWith(key) || key.startsWith(slug)))
            }
        return idFromLink ?: bookId(mangaUrl) ?: titleSlug(mangaUrl)
    }

    /** Vytáhne vybalancovaný JSON objekt z `window.__DATA__ = {...}`. */
    private fun extractWindowData(html: String): JSONObject? {
        val idx = html.indexOf("window.__DATA__")
        if (idx < 0) return null
        val start = html.indexOf('{', idx)
        if (start < 0) return null
        var depth = 0
        var inString = false
        var i = start
        while (i < html.length) {
            val c = html[i]
            if (inString) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return runCatching { JSONObject(html.substring(start, i + 1)) }.getOrNull()
                        }
                    }
                }
            }
            i++
        }
        return null
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(baseUrl, manga.url)))
            manga.copy(
                title = doc.selectFirst("h1.title")?.ownText()?.trim() ?: manga.title,
                description = doc.selectFirst(".r-fullstory .moreless, .r-fullstory-content, .fullstory")
                    ?.text()?.trim()
                    ?: doc.selectFirst("meta[property='og:description']")?.attr("content"),
                status = doc.selectFirst("a[href*='/tags/status-trs/'], a[href*='/cloud/status-trs/']")?.text()?.trim(),
                year = doc.selectFirst("a[href*='/tags/year/'], a[href*='/cloud/year/']")?.text()?.trim()?.toIntOrNull(),
                coverUrl = doc.selectFirst(".r-fullstory figure.cover, figure.cover")?.attr("style")
                    ?.substringAfter("url(", "")?.substringBefore(")")?.trim('"', '\'', ' ')
                    ?.takeIf { it.isNotBlank() }?.let { resolveSourceUrl(baseUrl, it) } ?: manga.coverUrl,
                contentType = "NOVEL",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val mangaAbsUrl = resolveSourceUrl(baseUrl, manga.url)
            val key = bookId(mangaAbsUrl) ?: run {
                val detailDoc = Jsoup.parse(get(mangaAbsUrl))
                chaptersKey(detailDoc, mangaAbsUrl)
            } ?: return@withContext emptyList()
            // Sekvenční stránkování místo paralelního fetchPagesBatched: ranobes.com nasazuje
            // burst anti-bot bránu při souběžných dotazech na /chapters/{id}/page/N/.
            // Brána je objemová i pro SEKVENČNí rychlé dotazy (live audit 2026-12-23 chytil
            // 429 s Retry-After 284s po burstu detail+paginace) - proto jittered delay mezi
            // stránkami a per-page runCatching: výpadek stránky N+1 nesmí zahodit už posbírané
            // kapitoly (dřív jediná chyba uprostřed smyčky znamenala prázdný seznam celého titulu).
            val chapters = mutableListOf<Triple<String, String, Long>>()
            for (page in 1..60) {
                val url = "$root/chapters/$key/" + if (page > 1) "page/$page/" else ""
                if (page > 1) delay(350L + (0..350L).random())
                val html = try { get(url) } catch (e: Exception) { e.rethrowIfControl(); break }
                val data = extractWindowData(html)
                if (data != null && data.has("chapters")) {
                    val arr = data.optJSONArray("chapters")
                    val items = if (arr != null) {
                        (0 until arr.length()).mapNotNull { idx ->
                            val o = arr.optJSONObject(idx) ?: return@mapNotNull null
                            val href = o.optString("link").trim().ifBlank { return@mapNotNull null }
                            val title = o.optString("title").trim()
                            val date = parseChapterDate(
                                o.optString("date").trim().ifBlank { o.optString("showDate").trim() },
                                Locale.forLanguageTag("ru"),
                            )
                            Triple(href, title, date)
                        }
                    } else emptyList()
                    chapters += items
                    val pagesCount = data.optInt("pages_count", 1).coerceAtLeast(1)
                    if (items.isEmpty() || page >= pagesCount) break
                } else {
                    val doc = Jsoup.parse(html)
                    val items = doc.select(".cat_block.cat_line a, .cat_line a").mapNotNull { a ->
                        val href = a.attr("href").trim().ifBlank { return@mapNotNull null }
                        if (href == "chapter.link") return@mapNotNull null
                        val title = a.selectFirst(".title")?.text()?.trim()
                            ?: a.attr("title").trim().ifBlank { a.text().trim() }
                        Triple(
                            href,
                            title,
                            parseChapterDate(
                                a.selectFirst("small")?.text(),
                                Locale.forLanguageTag("ru"),
                            ),
                        )
                    }
                    chapters += items
                    if (items.isEmpty() || doc.select("a[href*='/chapters/$key/page/${page + 1}']").isEmpty()) break
                }
            }
            // Fallback čísla/názvu závisí na pozici v celém seznamu - přečísluje se
            // až po složení všech dávek v původním pořadí.
            chapters.mapIndexed { i, (href, title, date) ->
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = href,
                    name = title.ifBlank { "Глава ${i + 1}" },
                    // "Том 1. Глава 2" - první číslo je svazek, číslo kapitoly je poslední.
                    chapterNumber = Regex("[\\d.,]+").findAll(title).lastOrNull()?.value
                        ?.replace(',', '.')?.toFloatOrNull()
                        ?: (i + 1).toFloat(),
                    dateUpload = date,
                )
            }.distinctBy { it.url }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(baseUrl, chapter.url)))
            val content = doc.selectFirst("#arrticle") ?: return@withContext emptyList()
            content.select("script, style, iframe, ins, .pc-adv, .adsbygoogle, form").remove()
            val text = content.novelText()
            if (text.isBlank()) emptyList() else listOf(Page(0, text, "novel://text"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
