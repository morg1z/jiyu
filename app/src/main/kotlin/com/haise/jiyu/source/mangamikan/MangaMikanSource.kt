package com.haise.jiyu.source.mangamikan

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.parseChapterNumber
import com.haise.jiyu.util.resolveSourceUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * MangaMikan (`mangamikan.com`) — server-rendered sablona, 2026-12 redesign
 * (overeno zive 2026-12-15):
 * - Listing (`/browse?sort=...&page=...&genre=...&status=...&q=...`): karty
 *   `article.card` (`a.card__cover`, `h3.card__title a`, `img[src]`)
 * - Detail (`/title/{slug}`): `h1`, `.book__alt`, `.book__credit` (status · By Author · year),
 *   `nav[aria-label=Genres] a.chip`, `.clamp p` (synopsis)
 * - Kapitoly: `li[data-chapter-row]` -> `a[href]`, `.chapterlist__name`, `time[datetime]`
 * - Stranky (`/read/{id}`): `img[data-page]` (`src="/mangas/{id}/pNNNN.webp"`)
 */
@Singleton
class MangaMikanSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "mangamikan"
    override val name = "MangaMikan"
    override val homepageUrl get() = base
    private val base = "https://mangamikan.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP_124)
            .header("Referer", "$base/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun parseCard(article: Element): SManga? {
        val titleLink = article.selectFirst("h3.card__title a[href]")
            ?: article.selectFirst("h3 a[href]")
            ?: article.selectFirst("a.card__cover[href]")
            ?: return null
        val href = titleLink.attr("href").trim().ifBlank { return null }
        val img = article.selectFirst("a.card__cover img, img")
        val title = titleLink.text().trim().ifBlank {
            img?.attr("alt")?.trim()?.removePrefix("Cover of ").orEmpty()
        }.ifBlank { return null }
        val cover = img?.lazySrc()?.let { absoluteMediaUrl(base, it) }
        return SManga(
            sourceId = id,
            url = resolveSourceUrl(base, href),
            title = title,
            coverUrl = cover,
            contentType = "MANGA",
        )
    }

    override val supportsTagFilter: Boolean get() = true
    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val url = "$base/browse"
        val doc = Jsoup.parse(get(url))
        val tags = doc.select("select[name=genre] option[value]").mapNotNull { opt ->
            val value = opt.attr("value").trim().ifBlank { return@mapNotNull null }
            val label = opt.text().trim().ifBlank { return@mapNotNull null }
            FilterTag(id = value, label = label)
        }.distinctBy { it.id }
        if (tags.isEmpty()) throw SourceParseException("Seznam žánrů MangaMikan nenalezen", url)
        tagListCache.put(tags)
        tags
    }

    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() = listOf("ongoing", "completed", "hiatus")
    override val availableSorts: Set<String> get() = setOf("popular", "latest", "title")

    private val sortValues = mapOf(
        "latest" to "updated",
        "popular" to "popular",
        "title" to "title",
    )
    private val siteStatuses = setOf("ongoing", "completed", "hiatus")

    private fun browseUrl(page: Int, filter: MangaFilter, query: String? = null): String {
        val sort = sortValues[filter.sortBy] ?: "popular"
        val sb = StringBuilder("$base/browse?sort=$sort&page=$page")
        filter.genres.firstOrNull()?.let { sb.append("&genre=").append(URLEncoder.encode(it, "UTF-8")) }
        filter.status?.takeIf { it in siteStatuses }?.let { sb.append("&status=").append(it) }
        query?.let { sb.append("&q=").append(URLEncoder.encode(it, "UTF-8")) }
        return sb.toString()
    }

    private fun parseBrowse(html: String, url: String, mustHaveGrid: Boolean): List<SManga> {
        val doc = Jsoup.parse(html)
        val cards = doc.select("article.card").ifEmpty { doc.select("article.collection-book") }
        if (mustHaveGrid && cards.isEmpty() && doc.selectFirst(".grid[data-view-target]") == null) {
            throw SourceParseException("Výpis MangaMikan nenalezen (změněné HTML?)", url)
        }
        return cards.mapNotNull(::parseCard).distinctBy { it.url }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = browseUrl(page, filter)
        val unfilteredFirst = page <= 1 && filter.genres.isEmpty() && filter.status == null
        parseBrowse(get(url), url, mustHaveGrid = unfilteredFirst)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext getPopular(page, filter)
        val url = browseUrl(page, filter, q)
        parseBrowse(get(url), url, mustHaveGrid = false)
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, manga.url)
        val doc = Jsoup.parse(get(url))
        val creditParts = doc.selectFirst("p.book__credit")?.text()?.split("·")
            ?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val status = creditParts.firstOrNull { it.lowercase() in setOf("ongoing", "completed", "hiatus", "cancelled") }
            ?.lowercase()
        val author = creditParts.firstOrNull { it.startsWith("By ", ignoreCase = true) }
            ?.removePrefix("By ")?.removePrefix("by ")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("p.collection-creator")?.text()?.trim()?.removePrefix("By ")?.trim()?.ifBlank { null }
        val year = creditParts.firstOrNull { it.length == 4 && it.all(Char::isDigit) }?.toIntOrNull()
        val altTitles = doc.selectFirst("p.book__alt")?.text()?.split(";", "/")
            ?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val description = doc.selectFirst("div.clamp[data-clamp], p.collection-synopsis")?.text()?.trim()?.ifBlank { null }
        val genres = doc.select("nav[aria-label=Genres] a.chip, .collection-book-tags a")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        manga.copy(
            title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title,
            description = description ?: manga.description,
            genres = genres.ifEmpty { manga.genres },
            author = author ?: manga.author,
            status = status ?: manga.status,
            year = year ?: manga.year,
            alternateTitles = altTitles.ifEmpty { manga.alternateTitles },
        )
    }

    private fun parseDateAttr(timeEl: Element?, fallbackEpochSec: String?): Long {
        val dt = timeEl?.attr("datetime")?.trim().orEmpty()
        if (dt.isNotBlank()) {
            try {
                return OffsetDateTime.parse(dt).toInstant().toEpochMilli()
            } catch (_: Exception) {
                // fall through
            }
        }
        return fallbackEpochSec?.toLongOrNull()?.times(1000L) ?: 0L
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, manga.url)
        val doc = Jsoup.parse(get(url))
        val rows = doc.select("li[data-chapter-row]")
        val chapters = if (rows.isNotEmpty()) {
            rows.mapNotNull { li ->
                val a = li.selectFirst("a[href]") ?: return@mapNotNull null
                val href = a.attr("href").trim().ifBlank { return@mapNotNull null }
                val name = li.selectFirst(".chapterlist__name")?.text()?.trim().orEmpty()
                    .ifBlank { a.text().trim() }
                    .ifBlank { return@mapNotNull null }
                val num = parseChapterNumber(name) ?: 0f
                val date = parseDateAttr(li.selectFirst("time[datetime]"), li.attr("data-created-at"))
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = resolveSourceUrl(base, href),
                    name = name,
                    chapterNumber = num,
                    dateUpload = date,
                )
            }
        } else {
            doc.select("a[data-chapter-row]").mapNotNull { a ->
                val href = a.attr("href").trim().ifBlank { return@mapNotNull null }
                val name = a.selectFirst(".chapter-arsenal__name strong")?.text()
                    ?.replace(Regex("\\s*NEW CHAPTER\\s*$"), "")?.trim()
                    ?: a.text().trim().ifBlank { return@mapNotNull null }
                val num = parseChapterNumber(name) ?: 0f
                val date = parseDateAttr(a.selectFirst("time[datetime]"), a.attr("data-created-at"))
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = resolveSourceUrl(base, href),
                    name = name,
                    chapterNumber = num,
                    dateUpload = date,
                )
            }
        }.distinctBy { it.url }
        if (chapters.isEmpty()) {
            throw SourceParseException("Seznam kapitol MangaMikan nenalezen (změněné HTML?)", url)
        }
        chapters
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, chapter.url)
        val doc = Jsoup.parse(get(url))
        val pages = doc.select("img[data-page]").mapIndexedNotNull { i, img ->
            val src = img.lazySrc()?.let { absoluteMediaUrl(base, it) } ?: return@mapIndexedNotNull null
            Page(i, src, src)
        }
        if (pages.isEmpty()) {
            throw SourceParseException("Stránky kapitoly MangaMikan nenalezeny (změněné HTML?)", url)
        }
        pages
    }
}
