package com.haise.jiyu.source.novelhall

import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.util.absoluteMediaUrl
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Novelhall (novelhall.com) - adult/mixed zdroj (viz audit z 2026-07-17:
 * vetsina "Recommend" titulu na homepage je explicitni NTR/incest obsah).
 * Pridano az na vyslovne uzivatelovo prani jako soucast "adult davky" -
 * neaplikuje se zadny content-rating filtr, protoze web zadny neposkytuje.
 *
 * Server-rendered custom web. Kapitoly jsou kompletne vypsane primo na
 * detailni strance (zadne strankovani), text kapitoly pouziva <br> misto
 * <p> pro oddeleni odstavcu, proto vlastni html->text prevod misto
 * proste Element.text() (ktere by <br> ignorovalo a slepilo odstavce
 * dohromady).
 */
@Singleton
class NovelHallSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "novelhall"
    override val name = "Novelhall"
    override val contentType: String get() = "NOVEL"
    override val isAdult = true
    override val homepageUrl get() = base
    private val base = "https://www.novelhall.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // Navigacni "dropdown-menu" (pritomne na kazde strance vc. homepage) obsahuje
    // seznam zanru jako odkazy /genre/{slug}/. Od redizajnu webu (overeno zive
    // 2026-12-23) pouzivaji zebricky (/rank/power/, /rank/latest/), zanrove archivy
    // (/genre/{slug}/{page}/) i vyhledavani (/search?q=...) jednotnou karetni
    // strukturu <article class="novel-card"> vcetne prime obalky v kazde karte.
    private val tagListCache = TagListCache()

    override val supportsTagFilter: Boolean get() = true

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/"))
            val tags = doc.select("ul.dropdown-menu a[href^=/genre/]").mapNotNull { a ->
                val href = a.attr("href")
                val slug = href.removePrefix("/genre/").removeSuffix("/").ifBlank { null } ?: return@mapNotNull null
                val label = a.text().trim().ifBlank { return@mapNotNull null }
                FilterTag(id = slug, label = label)
            }.distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun genreUrl(slug: String, page: Int) =
        if (page <= 1) "$base/genre/$slug/" else "$base/genre/$slug/$page/"

    private fun parseNovelCards(html: String): List<SManga> {
        val doc = Jsoup.parse(html)
        val cards = doc.select("article.novel-card").mapNotNull { card ->
            val link = card.selectFirst("h2.novel-card-title a[href], a.novel-card-cover[href]")
                ?: return@mapNotNull null
            val href = link.attr("href").trim().ifBlank { return@mapNotNull null }
            val title = link.text().trim()
                .ifBlank { link.attr("title").trim() }
                .ifBlank { link.attr("aria-label").trim() }
                .ifBlank { return@mapNotNull null }
            val cover = card.selectFirst("a.novel-card-cover img[src], img[src]")
                ?.attr("src")?.trim()?.takeIf { it.isNotBlank() }
                ?.let { absoluteMediaUrl(base, it) }
            val author = card.selectFirst("span.novel-card-author")?.text()?.trim()?.ifBlank { null }
            val status = card.selectFirst("span.status-pill")?.text()?.trim()?.ifBlank { null }
            SManga(
                sourceId = id,
                url = href,
                title = title,
                coverUrl = cover,
                author = author,
                status = status,
                contentType = "NOVEL",
            )
        }
        if (cards.isNotEmpty()) return cards
        // Fallback pro doporuceni na homepage (div.section1 ul > li)
        val section = doc.selectFirst("div.section1 ul") ?: return emptyList()
        return section.select("> li").mapNotNull { li ->
            val h2a = li.selectFirst("div.book-info h2 a") ?: return@mapNotNull null
            val href = h2a.attr("href").trim().ifBlank { return@mapNotNull null }
            val title = h2a.text().trim().ifBlank { return@mapNotNull null }
            val cover = li.selectFirst("div.book-img img[src]")?.attr("src")?.trim()
                ?.takeIf { it.isNotBlank() }?.let { absoluteMediaUrl(base, it) }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = "NOVEL")
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val genre = filter.genres.firstOrNull()
            if (genre != null) {
                return@withContext parseNovelCards(get(genreUrl(genre, page)))
            }
            // Puvodni /ranking.html a /lastupdate.html presmerovavaji na /rank/power/
            // a /rank/latest/ (a /ranking-2.html vraci 404). Strankovani je /rank/{slug}/{page}/
            // (stranky 1-2 po 50 kartach, stranka 3+ vraci 404 -> prazdny seznam).
            val slug = if (filter.sortBy == "latest") "latest" else "power"
            val url = if (page <= 1) "$base/rank/$slug/" else "$base/rank/$slug/$page/"
            parseNovelCards(get(url))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (filter.genres.isNotEmpty()) {
                return@withContext parseNovelCards(get(genreUrl(filter.genres.first(), page)))
            }
            // /search?q=... ignoruje &page=2 (vraci identickou stranku 1 - overeno zive).
            if (page > 1) return@withContext emptyList()
            val q = URLEncoder.encode(query, "UTF-8")
            parseNovelCards(get("$base/search?q=$q"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun extractTagValue(tags: List<Element>, prefix: String): String? {
        val text = tags.firstOrNull { it.ownText().contains(prefix) }?.ownText() ?: return null
        val after = when {
            text.contains("：") -> text.substringAfter("：")
            text.contains(":") -> text.substringAfter(":")
            else -> return null
        }
        return after.trim().ifBlank { null }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            val bookInfo = doc.selectFirst("div.book-info")
            val tags = bookInfo?.select("div.booktag span.blue").orEmpty()
            // ownText() (ne text()) protoze span.blue u Author muze obsahovat
            // skryty <p style="display:none"> s hit-counter cislem jako
            // vnoreny element - Jsoup ho na rozdil od prohlizece
            // nerespektuje a .text() by ho zahrnul do vysledku.
            val author = extractTagValue(tags, "Author")
            val status = extractTagValue(tags, "Status")
            val description = bookInfo?.selectFirst("span.js-close-wrap")?.text()
                ?.removeSuffix("back<<")?.trim()?.ifBlank { null }
                ?: bookInfo?.selectFirst("span.js-open-wrap")?.text()
                    ?.removeSuffix("more>>")?.trim()?.ifBlank { null }
            val genres = bookInfo?.select("div.booktag a.red")?.map { it.text().trim() } ?: emptyList()
            val cover = (doc.selectFirst("div.book-img img[src]") ?: bookInfo?.selectFirst("img[src]"))
                ?.attr("src")?.trim()?.takeIf { it.isNotBlank() }?.let { absoluteMediaUrl(base, it) }

            manga.copy(
                title = bookInfo?.selectFirst("h1")?.text()?.trim() ?: manga.title,
                coverUrl = cover ?: manga.coverUrl,
                author = author,
                status = status,
                description = description,
                genres = genres,
                contentType = "NOVEL",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private fun parseChapterAnchors(doc: org.jsoup.nodes.Document): List<Element> =
        doc.select("div#morelist li a").ifEmpty { doc.select("div.book-catalog li a") }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            val anchors = mutableListOf<Element>()
            anchors += parseChapterAnchors(doc)
            // Delsi novely (>500 kapitol) strankuji katalog pres #catalog-ranges
            // (odkazy /{slug}/chapters/2/, /chapters/3/, ...). Kratke novely maji
            // #catalog-ranges prazdne, takze nevznikaji zadne extra requesty.
            val extraRangeUrls = doc.select("div#catalog-ranges a.catalog-range-btn:not(.active)[href]")
                .mapNotNull { it.attr("href").trim().ifBlank { null } }
                .distinct()
                .take(20)
            for (rangeHref in extraRangeUrls) {
                try {
                    val rangeDoc = Jsoup.parse(get(resolveSourceUrl(base, rangeHref)))
                    anchors += parseChapterAnchors(rangeDoc)
                } catch (e: Exception) {
                    e.rethrowIfControl()
                }
            }
            anchors.mapIndexedNotNull { i, a ->
                val href = a.attr("href").trim().ifBlank { return@mapIndexedNotNull null }
                val title = a.text().trim().ifBlank { "Chapter ${i + 1}" }
                val num = Regex("""\d+(?:\.\d+)?""").find(title)?.value?.toFloatOrNull() ?: (i + 1).toFloat()
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = href,
                    name = title,
                    chapterNumber = num,
                    dateUpload = 0L,
                )
            }.distinctBy { it.url }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // Element.text() ignoruje <br> (nevklada zalomeni), takze odstavce
    // oddelene jen <br><br> misto <p> by se slepily do jedne zdi textu -
    // proto rucni prochazeni uzlu s prevodem <br> na "\n".
    private fun htmlToText(el: Element): String {
        val sb = StringBuilder()
        fun walk(node: Node) {
            when (node) {
                is TextNode -> sb.append(node.text())
                is Element -> {
                    if (node.tagName() == "br") sb.append("\n") else node.childNodes().forEach(::walk)
                }
            }
        }
        el.childNodes().forEach(::walk)
        return sb.toString().replace(Regex("\n{3,}"), "\n\n").trim()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, chapter.url)))
            val container = doc.selectFirst("div#htmlContent") ?: return@withContext emptyList()
            val text = htmlToText(container)
            if (text.isBlank()) emptyList() else listOf(Page(0, text, "novel://text"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
