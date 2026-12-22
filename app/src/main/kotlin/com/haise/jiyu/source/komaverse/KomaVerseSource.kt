package com.haise.jiyu.source.komaverse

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
import com.haise.jiyu.util.normalizeContentType
import com.haise.jiyu.util.primaryContentType
import com.haise.jiyu.util.parseChapterNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder
import java.time.Instant

/**
 * Sdílený engine pro indonéskou SPA šablonu **KomaVerse** (např. `kumapoi.cc`
 * po přesunu z `kombatch.cc`, případně `sektedoujin.cc`). Frontend je čisté
 * React CSR bez SSR karet v HTML, ale všechny datové pohledy jsou veřejně
 * dostupné přes jednotné JSON REST API:
 *
 * - `GET /api/bootstrap` → `{genres: [{name, count}], popularToday, popularSidebar, ...}`
 * - `GET /api/latest?page=N&limit=24&q=...&genre=...&type=...&status=...` → `{items: [...], total, totalPages}`
 * - `GET /api/series/{slug}` → `{series: {...}, chapters: [{chapter_number, title, slug, published_at}]}`
 * - `GET /api/read/{slug}/{chapter_number}` → `{series, chapter: {images: [...]}}`
 *
 * Chyby HTTP a rozbitý/neočekávaný JSON se propagují jako `IOException` /
 * [SourceParseException] (žádné maskování prázdným seznamem).
 */
class KomaVerseSource(
    override val id: String,
    override val name: String,
    private val baseUrl: String,
    private val client: OkHttpClient,
    private val languageOverride: String = "id",
    private val contentTypeOverride: String = "MANGA",
    private val isAdultOverride: Boolean = false,
    private val inGlobalSearch: Boolean = false,
    override val isBroken: Boolean = false,
    override val brokenReason: String? = null,
) : MangaSource {

    override val language: String get() = languageOverride
    override val contentType: String get() = contentTypeOverride
    override val isAdult: Boolean get() = isAdultOverride
    override val includeInGlobalSearch: Boolean get() = inGlobalSearch
    override val homepageUrl: String get() = root

    // /api/latest podporuje filtrovani (genre/status/type/q) a strankovani,
    // ale parametr sort server ignoruje (overeno zive na kumapoi.cc 2026-12-15).
    override val supportsSortOrder: Boolean get() = false
    override val supportsTagFilter: Boolean get() = true
    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() = listOf("ongoing", "completed")
    override val availableComicTypes: List<FilterTag> get() = listOf(
        FilterTag("Manga", "Manga"),
        FilterTag("Manhwa", "Manhwa"),
        FilterTag("Manhua", "Manhua"),
        FilterTag("Doujinshi", "Doujinshi"),
    )

    private val root: String get() = baseUrl.trimEnd('/')
    private val tagListCache = TagListCache()

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "application/json, */*;q=0.8")
            .header("Referer", "$root/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun parseJsonObject(body: String, url: String): JSONObject = try {
        JSONObject(body)
    } catch (_: JSONException) {
        throw SourceParseException("Odpověď KomaVerse API není platný JSON", url)
    }

    internal fun extractSlug(mangaUrl: String): String {
        val trimmed = mangaUrl.trim()
        val path = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed.substringAfter("://").substringAfter("/", "")
        } else {
            trimmed
        }
        return path.trim('/')
            .removePrefix("series/")
            .removePrefix("manga/")
            .removePrefix("komik/")
            .substringBefore('/')
            .trim()
    }

    private fun statusParam(status: String?): String? = when (status?.lowercase()) {
        "ongoing" -> "Ongoing"
        "completed" -> "Completed"
        else -> null
    }

    private fun listUrl(page: Int, filter: MangaFilter, query: String? = null): String = buildString {
        append("$root/api/latest?page=$page&limit=$PAGE_SIZE")
        if (!query.isNullOrBlank()) append("&q=${URLEncoder.encode(query.trim(), "UTF-8")}")
        filter.genres.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
            append("&genre=${URLEncoder.encode(it, "UTF-8")}")
        }
        statusParam(filter.status)?.let {
            append("&status=${URLEncoder.encode(it, "UTF-8")}")
        }
        filter.comicTypes.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
            append("&type=${URLEncoder.encode(it, "UTF-8")}")
        }
    }

    internal fun parseSeriesList(body: String, url: String): List<SManga> {
        val obj = parseJsonObject(body, url)
        val arr = obj.optJSONArray("items")
            ?: throw SourceParseException("Chybí pole 'items' v KomaVerse odpovědi", url)
        return (0 until arr.length()).mapNotNull { i ->
            val item = arr.optJSONObject(i) ?: return@mapNotNull null
            val slug = item.optString("slug").trim().ifBlank { return@mapNotNull null }
            val title = item.optString("title").trim().ifBlank { return@mapNotNull null }
            val cover = item.optString("cover_image").trim().ifBlank { null }
                ?.let { absoluteMediaUrl(root, it) }
            val typeRaw = item.optString("type").trim()
            SManga(
                sourceId = id,
                url = "/series/$slug",
                title = title,
                coverUrl = cover,
                status = item.optString("status").trim().lowercase().ifBlank { null },
                contentType = normalizeContentType(typeRaw, default = primaryContentType(contentTypeOverride)),
            )
        }
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val url = "$root/api/bootstrap"
        val obj = parseJsonObject(get(url), url)
        val arr = obj.optJSONArray("genres")
            ?: throw SourceParseException("Chybí pole 'genres' v KomaVerse /api/bootstrap", url)
        val tags = (0 until arr.length()).mapNotNull { i ->
            val g = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = g.optString("name").trim().ifBlank { return@mapNotNull null }
            FilterTag(id = name, label = name)
        }.distinctBy { it.id }
        if (tags.isEmpty()) throw SourceParseException("Prázdný seznam žánrů v KomaVerse", url)
        tagListCache.put(tags)
        tags
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = listUrl(page, filter)
        parseSeriesList(get(url), url)
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext getPopular(page, filter)
        val url = listUrl(page, filter, query = q)
        parseSeriesList(get(url), url)
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val slug = extractSlug(manga.url)
        if (slug.isBlank()) throw SourceParseException("Neplatný slug série: ${manga.url}", manga.url)
        val url = "$root/api/series/${encodePathSegment(slug)}"
        val obj = parseJsonObject(get(url), url)
        val s = obj.optJSONObject("series")
            ?: throw SourceParseException("Chybí objekt 'series' v KomaVerse detailu", url)
        val genres = s.optString("genres").split(",")
            .map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val altTitles = s.optString("alt_title").split("/", ",", ";")
            .map { it.trim() }.filter { it.isNotBlank() }
        val author = s.optString("author").trim().takeIf { it.isNotBlank() && it != "-" && !it.equals("N/A", ignoreCase = true) }
        val artist = s.optString("artist").trim().takeIf { it.isNotBlank() && it != "-" && !it.equals("N/A", ignoreCase = true) }
        manga.copy(
            title = s.optString("title").trim().ifBlank { manga.title },
            coverUrl = s.optString("cover_image").trim().ifBlank { null }?.let { absoluteMediaUrl(root, it) }
                ?: manga.coverUrl,
            description = s.optString("synopsis").trim().takeIf { it.isNotBlank() },
            status = s.optString("status").trim().lowercase().ifBlank { manga.status },
            author = author,
            artist = artist,
            genres = genres.ifEmpty { manga.genres },
            alternateTitles = altTitles.ifEmpty { manga.alternateTitles },
            contentType = normalizeContentType(s.optString("type"), default = manga.contentType),
            rating = s.optDouble("rating").takeIf { !it.isNaN() && it > 0.0 },
        )
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val slug = extractSlug(manga.url)
        if (slug.isBlank()) throw SourceParseException("Neplatný slug série: ${manga.url}", manga.url)
        val url = "$root/api/series/${encodePathSegment(slug)}"
        val obj = parseJsonObject(get(url), url)
        val arr = obj.optJSONArray("chapters")
            ?: throw SourceParseException("Chybí pole 'chapters' v KomaVerse detailu", url)
        (0 until arr.length()).mapNotNull { i ->
            val c = arr.optJSONObject(i) ?: return@mapNotNull null
            val chapNumRaw = c.optString("chapter_number").trim().ifBlank { return@mapNotNull null }
            val title = c.optString("title").trim().ifBlank { "Chapter $chapNumRaw" }
            val num = parseChapterNumber(chapNumRaw) ?: parseChapterNumber(title) ?: 0f
            val date = c.optString("published_at").trim().let(::parseIsoDate)
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = "/read/$slug/$chapNumRaw",
                name = title,
                chapterNumber = num,
                dateUpload = date,
            )
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val (slug, chapNumRaw) = extractReadPair(chapter)
        val url = "$root/api/read/${encodePathSegment(slug)}/${encodePathSegment(chapNumRaw)}"
        val obj = parseJsonObject(get(url), url)
        val chObj = obj.optJSONObject("chapter")
            ?: throw SourceParseException("Chybí objekt 'chapter' v KomaVerse čtečce", url)
        val arr = chObj.optJSONArray("images")
            ?: throw SourceParseException("Chybí pole 'images' v KomaVerse čtečce", url)
        val pages = (0 until arr.length()).mapNotNull { i ->
            val raw = arr.optString(i).trim().ifBlank { return@mapNotNull null }
            val abs = absoluteMediaUrl(root, raw) ?: return@mapNotNull null
            Page(i, abs, abs)
        }
        if (pages.isEmpty()) {
            throw SourceParseException("Kapitola neobsahuje žádné obrázky", url)
        }
        pages
    }

    private fun extractReadPair(chapter: SChapter): Pair<String, String> {
        val clean = chapter.url.trim().substringAfter("://").let {
            if (chapter.url.startsWith("http")) "/" + it.substringAfter("/", "") else chapter.url.trim()
        }
        val readBody = clean.trim('/').removePrefix("read/")
        val slash = readBody.indexOf('/')
        if (slash > 0) {
            val slug = readBody.substring(0, slash)
            val chap = readBody.substring(slash + 1).removePrefix("chapter-")
            if (slug.isNotBlank() && chap.isNotBlank()) return slug to chap
        }
        val fallbackSlug = extractSlug(chapter.mangaUrl)
        val fallbackChap = Regex("""chapter-([^/]+)$""", RegexOption.IGNORE_CASE)
            .find(clean.trim('/'))?.groupValues?.get(1)
            ?: chapter.chapterNumber.let { if (it % 1f == 0f) it.toInt().toString() else it.toString() }
        if (fallbackSlug.isBlank()) {
            throw SourceParseException("Nelze určit slug/kapitolu z URL: ${chapter.url}", chapter.url)
        }
        return fallbackSlug to fallbackChap
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun parseIsoDate(iso: String): Long = try {
        if (iso.isBlank()) 0L else Instant.parse(iso).toEpochMilli()
    } catch (_: Exception) {
        0L
    }

    companion object {
        private const val PAGE_SIZE = 24
    }
}
