package com.haise.jiyu.source.asurascans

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
import org.json.JSONObject
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Asura Scans - cely zdroj jedouci pres interni JSON API webu (api.asurascans.com),
 * ktere samotna Astro stranka pouziva pro data. API je bez Cloudflare (overeno
 * zive 2026-12-12), zatimco HTML detail/kapitoly jsou za CF Turnstile - scraping
 * HTML tak byl v praxi nepouzitelny (uzivatel nahlasil "Asura nefunguje").
 *
 * Overene endpointy (zive):
 *   GET /api/series?page=N&sort=popular|rating|latest&q=hledani&genre=slug&status=&type=
 *       -> {"data": [{slug,title,cover,public_url,...}], "meta": {total,per_page}}
 *   GET /api/series/{slug}          -> {"series": {...vsechna metadata...}}
 *   GET /api/series/{slug}/chapters -> {"data": [{number,slug,page_count,published_at,...}]} (vse najednou)
 *   GET /api/series/{slug}/chapters/{number} -> {"data": {"chapter": {"pages": [{url,width,height}]}}} (chapter zanoreny pod data!)
 *
 * Slug funguje ve vsech endpointech i bez hash pripony, takze stare knihovni
 * zaznamy (z /series/ nebo asuracomic.net ery) se chte-nechte znovu rozjedou
 * bez nutnosti reimportu.
 */
@Singleton
class AsuraScansSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "asurascans"
    override val name = "Asura Scans"
    override val supportsSortOrder: Boolean get() = true
    override val homepageUrl get() = "https://asurascans.com"
    private val base = "https://asurascans.com"
    private val apiBase = "https://api.asurascans.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", base)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // ── Slug pomocne ─────────────────────────────────────────────────────────
    // manga.url je vzdy "/comics/{slug}-{hash}" (public_url z API), ale v knihovne
    // mohou byt starsi tvary ("/series/{slug}", plne URL, slug bez hashe) - API
    // prijima vsechny, staci z url vydolovat posledni cast cesty bez "comics/series".
    private fun mangaSlug(mangaUrl: String): String {
        val path = mangaUrl.substringAfter("asurascans.com").substringAfter("asuracomic.net")
        return path.trimEnd('/')
            .removePrefix("/comics/").removePrefix("/series/")
            .substringBefore("/").ifBlank { path.removePrefix("/") }
    }

    private fun chapterApiSlug(mangaUrl: String, chapterUrl: String): Pair<String, String> {
        val slug = mangaSlug(mangaUrl)
        val num = chapterUrl.substringAfterLast("/chapter/").trimEnd('/')
        return slug to num
    }

    // ── Filtry ───────────────────────────────────────────────────────────────
    private val tagListCache = TagListCache()

    override val supportsTagFilter: Boolean get() = true

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val json = JSONObject(get("$apiBase/api/genres"))
            val arr = json.optJSONArray("data") ?: return@withContext emptyList()
            val tags = (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val slug = o.optString("slug").ifBlank { return@mapNotNull null }
                val name = o.optString("name").ifBlank { return@mapNotNull null }
                FilterTag(id = slug, label = name)
            }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() =
        listOf("ongoing", "completed", "hiatus", "cancelled")
    override val availableComicTypes: List<FilterTag> get() = listOf(
        FilterTag(id = "manga", label = "Manga"),
        FilterTag(id = "manhwa", label = "Manhwa"),
        FilterTag(id = "manhua", label = "Manhua"),
    )

    private val statusValues = mapOf(
        "ongoing" to "ongoing", "completed" to "completed",
        "hiatus" to "hiatus", "cancelled" to "dropped",
    )
    private val siteTypes = setOf("manga", "manhwa", "manhua")

    private fun apiSeriesUrl(page: Int, filter: MangaFilter, query: String?, sort: String?): String = buildString {
        // API stránkuje přes OFFSET, parametr "page" tiše ignoruje a vrací pořád první
        // stránku (ověřeno živě 2026-12-13: page=1 a page=2 vrátí identická data,
        // offset=20/40 správně další stránky). Per-page je fixních 20.
        append("$apiBase/api/series?offset=").append((page - 1).coerceAtLeast(0) * 20)
        if (sort != null) append("&sort=").append(sort)
        if (!query.isNullOrBlank()) append("&q=").append(URLEncoder.encode(query, "UTF-8"))
        filter.genres.firstOrNull()?.let { append("&genre=").append(URLEncoder.encode(it, "UTF-8")) }
        statusValues[filter.status]?.let { append("&status=").append(it) }
        filter.comicTypes.firstOrNull()?.takeIf { it in siteTypes }?.let { append("&type=").append(it) }
    }

    private fun parseApiSeries(body: String): List<SManga> {
        val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val href = o.optString("public_url").ifBlank { return@mapNotNull null }
            val title = o.optString("title").ifBlank { return@mapNotNull null }
            val cover = o.optString("cover").ifBlank { null }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover)
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseApiSeries(get(apiSeriesUrl(page, filter, query = null, sort = if (filter.sortBy == "latest") "latest" else "popular")))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }


    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseApiSeries(get(apiSeriesUrl(page, filter, query = query, sort = null)))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject(get("$apiBase/api/series/${mangaSlug(manga.url)}"))
            val s = json.optJSONObject("series") ?: return@withContext manga
            val genresArr = s.optJSONArray("genres")
            val genres = if (genresArr != null) (0 until genresArr.length()).mapNotNull { i ->
                genresArr.optJSONObject(i)?.optString("name")?.ifBlank { null }
            } else emptyList()
            manga.copy(
                title = s.optString("title").ifBlank { manga.title },
                coverUrl = s.optString("cover").ifBlank { manga.coverUrl },
                description = s.optString("description").ifBlank { null },
                genres = genres,
                author = s.optString("author").ifBlank { null },
                artist = s.optString("artist").ifBlank { null },
                status = s.optString("status").lowercase().ifBlank { null },
                contentType = when (s.optString("type").uppercase()) {
                    "MANHWA" -> "MANHWA"
                    "MANHUA" -> "MANHUA"
                    "NOVEL" -> "NOVEL"
                    else -> "MANGA"
                },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val slug = mangaSlug(manga.url)
            val json = JSONObject(get("$apiBase/api/series/$slug/chapters"))
            val arr = json.optJSONArray("data") ?: return@withContext emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val num = o.optDouble("number", Double.NaN)
                if (num.isNaN()) return@mapNotNull null
                val numStr = if (num == num.toLong().toDouble()) num.toLong().toString() else num.toString()
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = "${manga.url.trimEnd('/')}/chapter/$numStr",
                    name = "Chapter $numStr",
                    chapterNumber = num.toFloat(),
                    dateUpload = parseIsoDate(o.optString("published_at")),
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val (slug, num) = chapterApiSlug(chapter.mangaUrl, chapter.url)
            if (slug.isBlank() || num.isBlank()) return@withContext emptyList()
            val json = JSONObject(get("$apiBase/api/series/$slug/chapters/$num"))
            val ch = json.optJSONObject("data")?.optJSONObject("chapter") ?: return@withContext emptyList()
            val pages = ch.optJSONArray("pages") ?: return@withContext emptyList()
            (0 until pages.length()).mapNotNull { i ->
                val p = pages.getJSONObject(i)
                val url = p.optString("url").ifBlank { return@mapNotNull null }
                Page(i, url, url)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun parseIsoDate(raw: String): Long {
        if (raw.isBlank()) return 0L
        return try {
            java.time.Instant.parse(raw).toEpochMilli()
        } catch (_: Exception) {
            try {
                java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
            } catch (_: Exception) { 0L }
        }
    }
}
