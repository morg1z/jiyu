package com.haise.jiyu.source.hidamarisou

import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.Jsoup
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import com.haise.jiyu.util.novelText

/**
 * hidamarisoutranslations.com - obycejny WordPress blog (NE manga tema), kazda
 * WP kategorie = jedna prekladana light novel serie (overeno zive: 19 kategorii,
 * napr. "Isekai walking" ma 778 prispevku = kapitol). Appka proto mapuje kategorii
 * na SManga a jednotlive prispevky v ni na SChapter - NOVEL typ obsahu.
 *
 * Web ma zapnute standardni WP REST API (`/wp-json/wp/v2/...`), pouzite misto
 * HTML scrapovani (Vzor A jako MangaDexSource) - `/categories` vraci cisty seznam
 * serii vcetne poctu kapitol, `/posts?categories={id}` vraci kapitoly vcetne
 * `content.rendered` (HTML text kapitoly), overeno zive na kategorii "big-ship".
 * `manga.url` je primo REST endpoint "$base/wp-json/wp/v2/posts?categories=$id"
 * (ne HTML stranka), aby getChapterList nemusel znovu hledat ID kategorie.
 */
@Singleton
class HidamarisouTranslationsSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "hidamarisou"
    override val name = "Hidamarisou Translations"
    override val supportsSortOrder: Boolean get() = false
    override val contentType = "NOVEL"
    override val homepageUrl get() = base
    override val supportsTagFilter: Boolean get() = false // web nema zanrovou/tagovou taxonomii
    private val base = "https://hidamarisoutranslations.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun decodeHtmlEntities(text: String): String = Jsoup.parse(text).text()

    private data class PageCoverInfo(
        val tokens: Set<String>,
        val coverUrl: String,
        val links: Set<String>,
    )

    @Volatile private var cachedCovers: Map<Int, String>? = null

    private fun tokenize(text: String): Set<String> =
        Regex("[a-z0-9]+").findAll(text.lowercase(Locale.US)).map { it.value }.toSet()

    private fun normalizeLink(url: String): String =
        url.trim().substringBefore('#').substringBefore('?').trimEnd('/')

    private fun isUsableCover(url: String): Boolean {
        if (!url.startsWith("http")) return false
        val lower = url.lowercase(Locale.US)
        return !lower.contains("s.w.org/") && !lower.contains("gravatar.com/") &&
            !lower.contains("/emoji") && !lower.contains("smilies")
    }

    /**
     * HidamarisouTranslations nepoužívá WP Featured Image na příspěvcích, ale pro
     * jednotlivé série udržuje TOC stránky (`/wp-json/wp/v2/pages`), které obsahují
     * skutečné obálky knih (`<img>`) i odkazy na kapitoly.
     *
     * Spárování kategorií -> obálek je 100 % deterministické:
     * 1. Shoda všech tokenů názvu/slugu kategorie v titulu/slugu TOC stránky.
     * 2. Pro zbývající nespárované kategorie (např. `isekai-walking` -> `walking-in-another-world`)
     *    přesná shoda permalinku prvního příspěvku kategorie s odkazy uvnitř TOC stránky.
     */
    private suspend fun resolveCategoryCovers(
        categories: List<Triple<Int, String, String>>,
    ): Map<Int, String> {
        cachedCovers?.let { return it }
        val pages = try {
            val arr = JSONArray(get("$base/wp-json/wp/v2/pages?per_page=100&_fields=slug,title,content"))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val html = o.optJSONObject("content")?.optString("rendered").orEmpty()
                if (html.isBlank()) return@mapNotNull null
                val doc = Jsoup.parse(html, base)
                val cover = doc.select("img[src]").firstNotNullOfOrNull { img ->
                    img.attr("abs:src").trim().ifBlank { img.attr("src").trim() }.takeIf(::isUsableCover)
                } ?: return@mapNotNull null
                val slug = o.optString("slug")
                val title = decodeHtmlEntities(o.optJSONObject("title")?.optString("rendered").orEmpty())
                val links = doc.select("a[href]").mapNotNull { a ->
                    a.attr("abs:href").takeIf { it.startsWith("http") }?.let(::normalizeLink)
                }.toSet()
                PageCoverInfo(tokens = tokenize("$slug $title"), coverUrl = cover, links = links)
            }
        } catch (e: Exception) {
            e.rethrowIfControl()
            return emptyMap()
        }

        val covers = HashMap<Int, String>()
        val usedPages = HashSet<PageCoverInfo>()
        val unmatched = mutableListOf<Triple<Int, String, String>>()

        for (cat in categories) {
            val (catId, name, slug) = cat
            val catTokens = tokenize("$name $slug")
            val match = pages.firstOrNull { page ->
                catTokens.isNotEmpty() && catTokens.all { it in page.tokens }
            }
            if (match != null) {
                covers[catId] = match.coverUrl
                usedPages += match
            } else {
                unmatched += cat
            }
        }

        val remainingPages = pages.filter { it !in usedPages && it.links.isNotEmpty() }
        if (unmatched.isNotEmpty() && remainingPages.isNotEmpty()) {
            coroutineScope {
                for (batch in unmatched.take(8).chunked(4)) {
                    batch.map { (catId, _, _) ->
                        async {
                            try {
                                val arr = JSONArray(
                                    get("$base/wp-json/wp/v2/posts?categories=$catId&per_page=1&orderby=date&order=asc&_fields=link")
                                )
                                val link = arr.optJSONObject(0)?.optString("link")
                                    ?.takeIf { it.startsWith("http") }?.let(::normalizeLink)
                                    ?: return@async null
                                val page = remainingPages.firstOrNull { link in it.links } ?: return@async null
                                catId to page.coverUrl
                            } catch (e: Exception) {
                                e.rethrowIfControl()
                                null
                            }
                        }
                    }.awaitAll().filterNotNull().forEach { (catId, coverUrl) ->
                        covers[catId] = coverUrl
                    }
                }
            }
        }

        cachedCovers = covers
        return covers
    }

    private fun categoryToManga(id: Int, name: String, count: Int, coverUrl: String?): SManga = SManga(
        sourceId = this.id,
        url = "$base/wp-json/wp/v2/posts?categories=$id",
        title = decodeHtmlEntities(name),
        coverUrl = coverUrl,
        lastChapter = count.toFloat(),
    )

    private suspend fun fetchCategories(): List<SManga> {
        val json = JSONArray(get("$base/wp-json/wp/v2/categories?per_page=100&orderby=count&order=desc&_fields=id,name,slug,count"))
        val raw = (0 until json.length()).mapNotNull { i ->
            val o = json.optJSONObject(i) ?: return@mapNotNull null
            val slug = o.optString("slug")
            val count = o.optInt("count")
            if (slug == "uncategorized" || count <= 0) return@mapNotNull null
            Triple(o.optInt("id"), o.optString("name"), slug) to count
        }
        val covers = resolveCategoryCovers(raw.map { it.first })
        return raw.map { (meta, count) ->
            categoryToManga(meta.first, meta.second, count, covers[meta.first])
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (page > 1) return@withContext emptyList()
            fetchCategories()
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (page > 1) return@withContext emptyList()
            fetchCategories().filter { it.title.contains(query, ignoreCase = true) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = manga

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            // WP REST mimo rozsah vrátí 400 - chyba/krátká stránka = konec.
            // Počet čísel se po obrácení stejně přepočítá, mezitím stačí placeholder.
            val chapters = fetchPagesBatched(maxPages = 20) { page ->
                val json = try {
                    JSONArray(get("${manga.url}&per_page=100&page=$page&_fields=id,date,link,title"))
                } catch (e: Exception) { e.rethrowIfControl(); return@fetchPagesBatched PageBatch(emptyList(), isLast = true) }
                val items = (0 until json.length()).mapNotNull { i ->
                    val o = json.optJSONObject(i) ?: return@mapNotNull null
                    o.optString("link").ifBlank { return@mapNotNull null }
                    val title = decodeHtmlEntities(o.optJSONObject("title")?.optString("rendered").orEmpty())
                        .ifBlank { "Post ${o.optInt("id")}" }
                    SChapter(
                        sourceId = id, mangaUrl = manga.url,
                        url = "$base/wp-json/wp/v2/posts/${o.optInt("id")}",
                        name = title, chapterNumber = 0f,
                        dateUpload = parseIsoDate(o.optString("date")),
                    )
                }
                PageBatch(items, isLast = json.length() < 100)
            }
            // WP REST vraci od nejnovejsiho - appka chce od nejstarsiho pro spravne
            // cislovani kapitol, proto se seznam otoci a precisluje.
            chapters.reversed().mapIndexed { idx, c -> c.copy(chapterNumber = (idx + 1).toFloat()) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun parseIsoDate(iso: String): Long = try {
        java.time.LocalDateTime.parse(iso)
            .atZone(java.time.ZoneOffset.UTC)
            .toInstant().toEpochMilli()
    } catch (e: Exception) { e.rethrowIfControl(); System.currentTimeMillis() }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val json = org.json.JSONObject(get("${chapter.url}?_fields=content"))
            val html = json.optJSONObject("content")?.optString("rendered").orEmpty()
            val text = Jsoup.parse(html).body().let { c -> c.novelText().ifBlank { c.text().trim() } }
            if (text.isBlank()) emptyList() else listOf(Page(0, text, "novel://text"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
