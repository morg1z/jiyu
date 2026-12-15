package com.haise.jiyu.source.mangaworld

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
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * MangaWorld (IT) — domena se prestehovala z `www.mangaworld.mx` (drive `.ac`)
 * na `https://www.mangaworld.me` a web prosel redesignem HTML (overeno zive 2026-12-15):
 * - Archivni karty: `article.archive-card` (`h3.card-title a`, `a.card-cover img`)
 * - Detail: `h1.manga-title`, `.manga-cover img`, `p.manga-plot`, `.manga-info`
 * - Kapitoly: `ul.ch-list li.ch-row a.ch` (`.ch-name`, `.ch-date`)
 * - Ctecka: vsechny stranky kapitoly jsou primo v DOM jako `img.reader-page`
 *   (`img[data-reader-image]`) se skutecnymi URL vcetne smisenych pripon `.jpg`/`.png`
 *   — uz neni treba hadat priponu podle prvni stranky.
 */
@Singleton
class MangaWorldSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "mangaworld"
    override val name = "MangaWorld (IT)"
    override val contentType: String get() = "MANGA"
    override val language = "it"
    override val homepageUrl get() = base
    private val base = "https://www.mangaworld.me"

    internal fun normalizeUrl(url: String): String {
        val trimmed = url.trim()
        val migrated = LEGACY_DOMAIN_REGEX.replace(trimmed, base)
        return when {
            migrated.startsWith("http://") || migrated.startsWith("https://") -> migrated
            migrated.startsWith("/") -> "$base$migrated"
            else -> "$base/$migrated"
        }
    }

    private fun get(url: String): Document {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .build()
        val html = client.newCall(req).execute().use { it.bodyOrThrow(url) }
        return Jsoup.parse(html)
    }

    internal fun parseList(doc: Document, url: String, mustHaveContainer: Boolean = false): List<SManga> {
        val cards = doc.select("article.archive-card")
        if (mustHaveContainer && cards.isEmpty() && doc.selectFirst(".archive-grid") == null) {
            throw SourceParseException("Archiv MangaWorld nenalezen (změněné HTML?)", url)
        }
        return cards.mapNotNull { el ->
            val link = el.selectFirst("h3.card-title a") ?: el.selectFirst("a.card-cover") ?: return@mapNotNull null
            val title = el.selectFirst("h3.card-title a")?.text()?.trim().orEmpty()
                .ifBlank { link.attr("title").trim() }
                .ifBlank { link.text().trim() }
                .ifBlank { return@mapNotNull null }
            val href = link.attr("href").trim().ifBlank { return@mapNotNull null }
            val cover = el.selectFirst("a.card-cover img, img")?.lazySrc()?.let { absoluteMediaUrl(base, it) }
            SManga(sourceId = id, url = normalizeUrl(href), title = title, coverUrl = cover)
        }
    }

    private fun statusParam(status: String?): String = when (status) {
        "ongoing" -> "ongoing"
        "completed" -> "completed"
        "hiatus" -> "paused"
        else -> ""
    }

    override val availableComicTypes: List<FilterTag> get() = listOf(
        FilterTag(id = "manga", label = "Manga"),
        FilterTag(id = "manhwa", label = "Manhwa"),
        FilterTag(id = "manhua", label = "Manhua"),
        FilterTag(id = "oneshot", label = "One-shot"),
        FilterTag(id = "doujinshi", label = "Doujinshi"),
    )
    private val siteTypes = setOf("manga", "manhwa", "manhua", "oneshot", "doujinshi")

    private fun archiveUrl(page: Int, filter: MangaFilter, sort: String? = null, genre: String? = null, keyword: String? = null): String = buildString {
        append("$base/archive?page=$page")
        sort?.let { append("&sort=$it") }
        genre?.let { append("&genre=${URLEncoder.encode(it, "UTF-8")}") }
        keyword?.let { append("&keyword=${URLEncoder.encode(it, "UTF-8")}") }
        statusParam(filter.status).takeIf { it.isNotEmpty() }?.let { append("&status=$it") }
        filter.comicTypes.firstOrNull()?.takeIf { it in siteTypes }?.let { append("&type=$it") }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = if (filter.genres.isNotEmpty()) {
            archiveUrl(page, filter, genre = filter.genres.first())
        } else {
            archiveUrl(page, filter, sort = if (filter.sortBy == "latest") "newest" else "most_read")
        }
        val unfilteredFirst = page <= 1 && filter.genres.isEmpty() && filter.status == null && filter.comicTypes.isEmpty()
        parseList(get(url), url, mustHaveContainer = unfilteredFirst)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = if (filter.genres.isNotEmpty()) {
            archiveUrl(page, filter, genre = filter.genres.first())
        } else {
            archiveUrl(page, filter, keyword = query)
        }
        parseList(get(url), url, mustHaveContainer = false)
    }

    override val supportsTagFilter: Boolean get() = true
    override val supportsStatusFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val url = "$base/archive"
        val doc = get(url)
        val fromFilter = doc.select("#filter-genre li label").mapNotNull { label ->
            val slug = label.selectFirst("input[name=genre]")?.attr("value")?.trim().orEmpty()
                .ifBlank { return@mapNotNull null }
            val text = label.selectFirst(".check-label")?.text()?.trim().orEmpty()
                .ifBlank { label.text().trim() }
                .ifBlank { return@mapNotNull null }
            FilterTag(id = slug, label = text)
        }
        val tags = (fromFilter.ifEmpty {
            doc.select("a[href*=\"archive?genre=\"]").mapNotNull { a ->
                val slug = a.attr("href").substringAfter("genre=").substringBefore("&").trim()
                    .ifBlank { return@mapNotNull null }
                val label = a.text().trim().ifBlank { return@mapNotNull null }
                FilterTag(id = slug, label = label)
            }
        }).distinctBy { it.id }
        if (tags.isEmpty()) throw SourceParseException("Seznam žánrů MangaWorld nenalezen", url)
        tagListCache.put(tags)
        tags
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = normalizeUrl(manga.url)
        val doc = get(url)
        // Omezime vyber metadat na hlavni .manga-info sekci, abychom nechytali
        // vsech 36 zanru z rozbalovaciho menu v navigacni liste (#dd-genres).
        val infoScope = doc.selectFirst(".manga-info") ?: doc
        val genres = infoScope.select("a[href*=\"archive?genre=\"]")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()
        manga.copy(
            title = infoScope.selectFirst("h1.manga-title, h1")?.text()?.trim()?.ifBlank { null } ?: manga.title,
            coverUrl = doc.selectFirst(".manga-cover img, div.thumb img")?.lazySrc()
                ?.let { absoluteMediaUrl(base, it) } ?: manga.coverUrl,
            description = doc.selectFirst("p.manga-plot")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() },
            status = infoScope.selectFirst("a[href*=\"archive?status=\"]")?.text()?.trim()?.takeIf { it.isNotBlank() },
            author = infoScope.selectFirst("a[href*=\"archive?author=\"]")?.text()?.trim()?.takeIf { it.isNotBlank() },
            artist = infoScope.selectFirst("a[href*=\"archive?artist=\"]")?.text()?.trim()?.takeIf { it.isNotBlank() },
            genres = genres,
        )
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val url = normalizeUrl(manga.url)
        val doc = get(url)
        val links = doc.select("ul.ch-list li.ch-row a.ch")
        if (links.isEmpty() && doc.selectFirst("[data-chapters-list], ul.ch-list") == null) {
            throw SourceParseException("Seznam kapitol MangaWorld nenalezen (změněné HTML?)", url)
        }
        links.mapNotNull { a ->
            val href = a.attr("href").trim().ifBlank { return@mapNotNull null }
            val name = a.selectFirst(".ch-name")?.text()?.trim().orEmpty()
                .ifBlank { a.text().trim() }
            val num = parseChapterNumber(name)
                ?: Regex("""(\d+(?:\.\d+)?)""").find(name)?.groupValues?.get(1)?.toFloatOrNull()
                ?: 0f
            val dateText = a.selectFirst(".ch-date")?.text()?.trim()
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = normalizeUrl(href),
                name = name.ifBlank { "Capitolo $num" },
                chapterNumber = num,
                dateUpload = parseItalianDate(dateText),
            )
        }
    }

    private fun parseItalianDate(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        return try {
            SimpleDateFormat("dd MMMM yyyy", Locale.ITALIAN).parse(text.trim())?.time ?: 0L
        } catch (e: Exception) {
            e.rethrowIfControl()
            0L
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val url = normalizeUrl(chapter.url)
        val doc = get(url)
        val readerImgs = doc.select("img.reader-page, img[data-reader-image]")
        val pages = readerImgs.mapIndexedNotNull { idx, img ->
            val src = img.lazySrc()?.let { absoluteMediaUrl(base, it) } ?: return@mapIndexedNotNull null
            Page(idx, src, src)
        }
        if (pages.isEmpty()) {
            throw SourceParseException("Stránky kapitoly nenalezeny na MangaWorld (změněné HTML?)", url)
        }
        pages
    }

    companion object {
        private val LEGACY_DOMAIN_REGEX = Regex("""^https?://(?:www\.)?mangaworld\.(?:mx|ac)(?=/|$)""", RegexOption.IGNORE_CASE)
    }
}
