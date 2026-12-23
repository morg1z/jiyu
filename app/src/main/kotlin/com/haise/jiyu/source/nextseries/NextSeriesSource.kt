package com.haise.jiyu.source.nextseries

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.normalizeContentType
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
 * Genericky zdroj pro sdilenou Next.js sablonu s cestami "/series/comic/{slug}" -
 * potvrzeno zive na Drake Scans (drakecomic.net), Kayn Scans (kaynscans.com) a
 * DivaScans (divascans.org).
 *
 * Oprava 2026-12-15:
 * - Obalky uz nelezi na `/uploads/series/{slug}/cover.webp` (vraci 404 na kaynscans.com),
 *   ale pod `/uploads/api/{hash}.webp` zabalene v `/_next/image?url=...` uvnitr `img[src]`
 *   / `img[srcset]` — dekodujeme skutecnou URL obalky z `<img>` a puvodni cestu drzime jen
 *   jako posledni fallback.
 * - Chyby HTTP a prazdny katalog na nefiltrovanem page 1 se propaguji jako `IOException` /
 *   [SourceParseException] (zadne maskovani prazdnym seznamem).
 */
class NextSeriesSource(
    override val id: String,
    override val name: String,
    private val baseUrl: String,
    private val client: OkHttpClient,
    override val contentType: String = "MANHWA",
) : MangaSource {
    override val supportsSortOrder: Boolean get() = false
    override val supportsTagFilter: Boolean get() = false
    override val homepageUrl get() = baseUrl
    private val base get() = baseUrl.trimEnd('/')

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private val slugFromHref = Regex("""^/series/comic/([a-zA-Z0-9-]+)""")

    internal fun extractCoverUrl(img: Element?, slug: String): String {
        val raw = img?.attr("src")?.trim()?.ifBlank { null }
            ?: img?.attr("srcset")?.substringBefore(",")?.trim()?.substringBefore(" ")?.ifBlank { null }
        if (raw != null && raw.contains("/_next/image") && raw.contains("url=")) {
            val encoded = raw.substringAfter("url=").substringBefore("&")
            val decoded = try {
                URLDecoder.decode(encoded, "UTF-8")
            } catch (_: Exception) {
                ""
            }
            if (decoded.isNotBlank()) {
                absoluteMediaUrl(base, decoded)?.let { return it }
            }
        }
        if (raw != null && !raw.startsWith("data:") && !raw.contains("/_next/image")) {
            absoluteMediaUrl(base, raw)?.let { return it }
        }
        return "$base/uploads/series/$slug/cover.webp"
    }

    internal fun parseList(html: String, url: String, mustHaveItems: Boolean = false): List<SManga> {
        val doc = Jsoup.parse(html)
        val items = doc.select("a[href^=/series/comic/]").mapNotNull { a ->
            val href = a.attr("href")
            if (href.contains("/chapter/")) return@mapNotNull null
            val slug = slugFromHref.find(href)?.groupValues?.get(1) ?: return@mapNotNull null
            val img = a.selectFirst("img[alt]") ?: a.selectFirst("img")
            val title = img?.attr("alt")?.trim()?.ifBlank { null }
                ?: a.selectFirst("h2, h3, span")?.text()?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            SManga(
                sourceId = id,
                url = "/series/comic/$slug",
                title = title,
                coverUrl = extractCoverUrl(img, slug),
                contentType = contentType,
            )
        }.distinctBy { it.url }
        if (mustHaveItems && items.isEmpty()) {
            throw SourceParseException("Katalog NextSeries nenalezen (změněné HTML?)", url)
        }
        return items
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = "$base/series?page=$page"
        parseList(get(url), url, mustHaveItems = page <= 1)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext getPopular(page, filter)
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$base/series?search=$q&page=$page"
        parseList(get(url), url, mustHaveItems = false)
    }

    private val genreRegex = Regex(""""genre":\[([^]]*)\]""")
    private val descriptionRegex = Regex(""""description":"((?:[^"\\]|\\.)*)"""")

    private fun statValue(doc: Document, label: String): String? =
        doc.select("span").firstOrNull { it.text().trim().equals(label, ignoreCase = true) }
            ?.nextElementSibling()?.text()?.trim()?.ifBlank { null }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val html = get(resolveSourceUrl(base, manga.url))
        val doc = Jsoup.parse(html)
        val genres = genreRegex.find(html)?.groupValues?.get(1)
            ?.split(",")?.map { it.trim().trim('"') }?.filter { it.isNotBlank() } ?: manga.genres
        val description = descriptionRegex.find(html)?.groupValues?.get(1)
            ?.replace("\\n", "\n")?.replace("\\\"", "\"")?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:description], meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
        manga.copy(
            title = doc.select("h1").firstOrNull { it.className() != "noscript-title" }
                ?.text()?.trim()?.ifBlank { null } ?: manga.title,
            description = description ?: manga.description,
            genres = genres,
            status = statValue(doc, "Status")?.lowercase() ?: manga.status,
            contentType = normalizeContentType(statValue(doc, "Type"), default = contentType),
        )
    }

    private val chapterUrlRegex = Regex("""^/series/comic/[a-zA-Z0-9-]+/chapter/(\d+(?:\.\d+)?)""")

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, manga.url)
        val doc = Jsoup.parse(get(url))
        val chapters = doc.select("a[href*=/chapter/]").mapNotNull { a ->
            val href = a.attr("href")
            val num = chapterUrlRegex.find(href)?.groupValues?.get(1)?.toFloatOrNull()
                ?: return@mapNotNull null
            val numLabel = if (num % 1f == 0f) num.toInt().toString() else num.toString()
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = href.substringBefore("?"),
                name = "Chapter $numLabel",
                chapterNumber = num,
                dateUpload = 0L,
            )
        }.distinctBy { it.chapterNumber }.sortedByDescending { it.chapterNumber }
        if (chapters.isEmpty()) {
            throw SourceParseException("Seznam kapitol NextSeries nenalezen (změněné HTML?)", url)
        }
        chapters
    }

    private val pageObjRegex = Regex("""\\+"pageNumber\\+":(\d+)[^{}]*?\\+"imageUrl\\+":\\+"([^\\"]+)""")
    private val pageImageRegex = Regex("""/uploads/series/[a-zA-Z0-9-]+/(?:c?[a-zA-Z0-9-]+)/p[-a-zA-Z0-9]*\.webp""")

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, chapter.url)
        val html = get(url)
        val fromPayload: List<String> = pageObjRegex.findAll(html)
            .mapNotNull { m ->
                val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                num to m.groupValues[2]
            }
            .distinctBy { it.first }
            .sortedBy { it.first }
            .map { it.second }
            .toList()
        val paths: List<String> = fromPayload.ifEmpty {
            pageImageRegex.findAll(html).map { it.value }.distinct().toList()
        }
        if (paths.isEmpty()) {
            // Premium early-access redakce (overeno live 2026-12-23 na divascans.org):
            // zamcene kapitoly maji v payloadu page objekty s isRedacted=true a imageUrl=""
            // - nespletl si s parser driftem. Starsi kapitoly jedou normalne.
            // Escapovani uvozovek v RSC payloadu kolisa (0..N backslashes) - regex
            // s nula-nebo-vice backslashi pokryje plain JSON i zanoreny flight format.
            val redacted = Regex("""\\*"isRedacted\\*"\s*:\s*true""").containsMatchIn(html)
            if (redacted) {
                throw SourceParseException(
                    "Kapitola je na webu zamčená (premium early-access) - stránky se odemknou až po uvolnění zdarma",
                    url,
                )
            }
            throw SourceParseException("Stránky kapitoly NextSeries nenalezeny (změněný RSC payload?)", url)
        }
        paths.mapIndexed { i, path ->
            val abs = if (path.startsWith("http")) path else "$base$path"
            Page(i, abs, abs)
        }
    }
}
