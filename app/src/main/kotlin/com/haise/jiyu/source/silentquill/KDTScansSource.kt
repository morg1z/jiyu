package com.haise.jiyu.source.silentquill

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
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * KDT Scans (`silentquill.net`) — přepsáno pro Next.js App Router redesign (Fáze 2, 2026-12-15;
 * zdroj obnoven z `isBroken = true`, `id = "kdtscans"` zachováno):
 *  - katalog / vyhledávání / filtry: `/search/?page=N&q=...&status=ongoing|completed&genre=...`
 *    (24 karet/stránka v Next.js RSC payloadu `"href":"/series/{slug}/"...` + SSR fallback)
 *  - detail: `/series/{slug}/` (`h1`, `meta[name=description]`, žánry, kapitoly `a[href*=-chapter-]`)
 *  - čtečka: Next.js RSC pole `"pages":[{"url":"/img/p/..."}]` (přímé `200/image/webp` URL)
 *    s fallbackem na `POST /api/lectura` pro chráněné série.
 */
@Singleton
class KDTScansSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "kdtscans"
    override val name = "KDT Scans"
    override val homepageUrl get() = base
    override val supportsSortOrder: Boolean get() = false
    override val supportsTagFilter: Boolean get() = true
    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() = listOf("ongoing", "completed")

    private val base = "https://silentquill.net"
    private val tagListCache = TagListCache()

    private fun normalizeUrl(url: String): String = when {
        url.startsWith("/") -> "$base$url"
        url.startsWith("https://www.silentquill.net") -> url.replaceFirst("https://www.silentquill.net", base)
        url.startsWith("http://www.silentquill.net") -> url.replaceFirst("http://www.silentquill.net", base)
        url.startsWith("http://silentquill.net") -> url.replaceFirst("http://silentquill.net", base)
        else -> url
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private val rscCardRegex = Regex(
        """"href":"(/series/[^/"]+/)","className":"block".{0,260}?"src":"(/img/[^"]+)","alt":"([^"]+)"""",
    )

    private fun parseList(html: String): List<SManga> {
        val unescaped = html.replace("\\\"", "\"")
        val fromRsc = rscCardRegex.findAll(unescaped).mapNotNull { m ->
            val path = m.groupValues[1]
            val coverPath = m.groupValues[2]
            val title = unescapeJsonString(m.groupValues[3]).trim().ifBlank { return@mapNotNull null }
            SManga(
                sourceId = id,
                url = "$base$path",
                title = title,
                coverUrl = absoluteMediaUrl(base, coverPath),
                contentType = "MANGA",
            )
        }.distinctBy { it.url }.toList()
        if (fromRsc.isNotEmpty()) return fromRsc

        // SSR fallback (např. na /series/ seznamu)
        val doc = Jsoup.parse(html, base)
        return doc.select("a[href^=/series/]").mapNotNull { a ->
            val href = a.attr("href").trim()
            if (href == "/series/" || href.count { it == '/' } < 3) return@mapNotNull null
            val img = a.selectFirst("img") ?: return@mapNotNull null
            val title = a.selectFirst("span.line-clamp-2, span.font-semibold, h2, h3")?.text()?.trim()?.ifBlank { null }
                ?: img.attr("alt").trim().ifBlank { null }
                ?: return@mapNotNull null
            val cover = img.lazySrc()?.let { absoluteMediaUrl(base, it) }
            SManga(
                sourceId = id,
                url = normalizeUrl(href),
                title = title,
                coverUrl = cover,
                contentType = "MANGA",
            )
        }.distinctBy { it.url }
    }

    private fun unescapeJsonString(raw: String): String =
        runCatching { JSONObject("{\"v\":\"$raw\"}").getString("v") }.getOrDefault(raw)

    private val genreSlugRegex = Regex("""genre=([a-z0-9-]+)""")

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val html = get("$base/search/")
            val tags = genreSlugRegex.findAll(html)
                .map { it.groupValues[1] }
                .distinct()
                .sorted()
                .map { slug ->
                    val label = slug.split('-').joinToString(" ") { w ->
                        w.replaceFirstChar { it.titlecase(Locale.ENGLISH) }
                    }
                    FilterTag(id = slug, label = label)
                }
                .toList()
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun searchUrl(page: Int, query: String?, filter: MangaFilter): String {
        val params = mutableListOf<String>()
        if (page > 1) params += "page=$page"
        query?.trim()?.takeIf { it.isNotBlank() }?.let { params += "q=${URLEncoder.encode(it, "UTF-8")}" }
        filter.genres.firstOrNull()?.let { params += "genre=${URLEncoder.encode(it, "UTF-8")}" }
        filter.status?.takeIf { it == "ongoing" || it == "completed" }?.let { params += "status=$it" }
        return if (params.isEmpty()) "$base/search/" else "$base/search/?${params.joinToString("&")}"
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseList(get(searchUrl(page, null, filter)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext getPopular(page, filter)
        try {
            parseList(get(searchUrl(page, query, filter)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val url = normalizeUrl(manga.url)
            val doc = Jsoup.parse(get(url), url)
            val genres = doc.select("a[href*='genre='], a[href*='/genres/']")
                .map { it.text().trim() }
                .filter { it.isNotBlank() && it.length < 40 }
                .distinct()
            val description = doc.selectFirst("meta[name='description']")?.attr("content")?.trim()?.ifBlank { null }
            val cover = doc.selectFirst("meta[property='og:image']")?.attr("content")?.trim()?.ifBlank { null }
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title,
                coverUrl = manga.coverUrl ?: cover,
                description = description ?: manga.description,
                genres = genres.ifEmpty { manga.genres },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private val chapterNumRegex = Regex("""chapter-([\d.]+)""", RegexOption.IGNORE_CASE)

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val url = normalizeUrl(manga.url)
            val doc = Jsoup.parse(get(url), url)
            val rowLinks = doc.select("div.break-inside-avoid a[href*=-chapter-]")
            val candidates = if (rowLinks.isNotEmpty()) rowLinks else doc.select("a[href*=-chapter-]")
            candidates.mapNotNull { a ->
                val href = a.absUrl("href").trim().ifBlank { return@mapNotNull null }
                val num = chapterNumRegex.find(href)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: return@mapNotNull null
                val rawLabel = a.selectFirst("span.text-base, span.font-medium")?.text()?.trim()
                    ?: a.text().trim()
                val numLabel = if (num == num.toLong().toFloat()) num.toLong().toString() else num.toString()
                val name = rawLabel.takeIf { it.isNotBlank() && !it.equals("Start reading", true) && !it.equals("Latest", true) }
                    ?: "Chapter $numLabel"
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = href,
                    name = name,
                    chapterNumber = num,
                    dateUpload = 0L,
                )
            }.distinctBy { it.url }.sortedByDescending { it.chapterNumber }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private val rscPagesRegex = Regex(""""pages":(\[\{.*?\}\])""")
    private val chapterIdRegex = Regex(""""chapterId":(\d+)""")

    private fun fetchProtectedPages(chapterId: Int): List<String> {
        val body = JSONObject().put("chapter_id", chapterId).toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val req = Request.Builder().url("$base/api/lectura")
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .header("Origin", base)
            .post(body)
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
            val arr = json.optJSONArray("pages") ?: json.optJSONArray("images") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val item = arr.opt(i)
                val rawUrl = when (item) {
                    is JSONObject -> item.optString("url").ifBlank { item.optString("src") }
                    is String -> item
                    else -> ""
                }.trim()
                rawUrl.takeIf { it.isNotBlank() }?.let { absoluteMediaUrl(base, it) }
            }
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val url = normalizeUrl(chapter.url)
            val html = get(url)
            val unescaped = html.replace("\\\"", "\"")
            val inlineMatch = rscPagesRegex.find(unescaped)?.groupValues?.get(1)
            val urls = if (inlineMatch != null) {
                val arr = runCatching { JSONArray(inlineMatch) }.getOrNull()
                if (arr != null) {
                    (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.optString("url")?.trim()?.takeIf { it.isNotBlank() }
                            ?.let { absoluteMediaUrl(base, it) }
                    }
                } else emptyList()
            } else emptyList()

            val finalUrls = urls.ifEmpty {
                val cid = chapterIdRegex.find(unescaped)?.groupValues?.get(1)?.toIntOrNull()
                if (cid != null) fetchProtectedPages(cid) else emptyList()
            }
            if (finalUrls.isEmpty()) {
                throw SourceParseException("Stránky kapitoly nenalezeny na silentquill.net ($url)")
            }
            finalUrls.mapIndexed { i, imgUrl -> Page(i, imgUrl, imgUrl) }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }
}
