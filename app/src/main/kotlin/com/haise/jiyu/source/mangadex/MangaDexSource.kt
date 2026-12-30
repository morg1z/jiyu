package com.haise.jiyu.source.mangadex

import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.LanguageMap
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.fetchPagesParallel
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * org.json vraci pro JSON `null` hodnoty z optString() doslovny retezec "null"
 * (JSONObject.NULL.toString()), ne prazdny string ani Kotlin null - MangaDex
 * API vraci "title": null u vetsiny kapitol bez vlastniho nazvu, takze naivni
 * optString(...).ifBlank{} tenhle pripad nikdy nezachyti.
 */
private fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

/**
 * Zdroj napojený na veřejné REST API MangaDexu (https://api.mangadex.org).
 * Slouží jako referenční příklad zdroje - žádný scraping HTML, čistě JSON API.
 *
 * Další zdroje (jiné scan stránky) se dělají stejným způsobem: implementuješ
 * MangaSource a místo JSON API tam bude typicky Jsoup parsování HTML.
 */
@Singleton
class MangaDexSource @Inject constructor(
    private val client: OkHttpClient,
    private val settings: SettingsRepository,
) : MangaSource {

    override val id = "mangadex"
    override val name = "MangaDex"
    override val homepageUrl get() = "https://mangadex.org"
    override val isAggregator: Boolean get() = true

    private val apiBase = "https://api.mangadex.org"

    // Strop paralelních offsetových stránek chapter feedu (viz getChapterList).
    private val MAX_PAGE_INDEX = 50
    private val coverBase = "https://uploads.mangadex.org/covers"

    override val supportsTagFilter: Boolean get() = true
    override val supportsExcludeTags: Boolean get() = true
    // API umí &status[]= a &year= - jediný zdroj, kde jsou tyhle filtry ověřené.
    override val supportsStatusFilter: Boolean get() = true
    override val supportsYearFilter: Boolean get() = true

    // /manga/tag je staticky seznam (~90 polozek), ktery se pri behu appky nemeni -
    // stacit ho dotahnout jednou a v pameti sdilet mezi vsemi otevrenimi Filtru.
    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val json = get("$apiBase/manga/tag")
            val data = json.optJSONArray("data") ?: return@withContext emptyList()
            val tags = (0 until data.length()).mapNotNull { i ->
                val tag = data.getJSONObject(i)
                val attrs = tag.optJSONObject("attributes") ?: return@mapNotNull null
                val name = attrs.optJSONObject("name")?.optString("en")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                FilterTag(id = tag.getString("id"), label = name)
            }.sortedBy { it.label }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun StringBuilder.appendGenreFilter(filter: MangaFilter) {
        filter.genres.forEach { append("&includedTags[]=${java.net.URLEncoder.encode(it, "UTF-8")}") }
        (filter.excludeGenres + filter.excludeTags).distinct().forEach {
            append("&excludedTags[]=${java.net.URLEncoder.encode(it, "UTF-8")}")
        }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val offset = (page - 1) * 20
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val url = buildString {
            append("$apiBase/manga?title=$encodedQuery&limit=20&offset=$offset&includes[]=cover_art")
            filter.status?.let { append("&status[]=$it") }
            filter.year?.takeIf { it > 0 }?.let { append("&year=$it") }
            appendGenreFilter(filter)
            appendSortParam(filter.sortBy)
        }
        parseMangaList(get(url))
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val offset = (page - 1) * 20
        val url = buildString {
            append("$apiBase/manga?limit=20&offset=$offset&includes[]=cover_art")
            append("&contentRating[]=safe&contentRating[]=suggestive")
            filter.status?.let { append("&status[]=$it") }
            filter.year?.takeIf { it > 0 }?.let { append("&year=$it") }
            appendGenreFilter(filter)
            appendSortParam(filter.sortBy)
        }
        parseMangaList(get(url))
    }

    private fun StringBuilder.appendSortParam(sortBy: String) {
        when (sortBy) {
            "latest"  -> append("&order[updatedAt]=desc")
            "rating"  -> append("&order[rating]=desc")
            "title"   -> append("&order[title]=asc")
            else      -> append("&order[followedCount]=desc")
        }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val mangaId = manga.url.substringAfterLast("/")
        val json = get("$apiBase/manga/$mangaId?includes[]=cover_art&includes[]=author&includes[]=artist")
        val data = json.getJSONObject("data")
        mangaFromData(data) ?: manga
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val mangaId = manga.url.substringAfterLast("/")
        val limit = 100
        // Katalogový jazyk je zvláštní nastavení (mangadex_chapter_language) -
        // OCR sourceLanguage sem nesahá (audit SET-5, vzor viz ComicKSource.getChapterList).
        val langCode = LanguageMap.toMangaDexCode(settings.mangadexChapterLanguage.first())
        fun feedUrl(offset: Int) = "$apiBase/manga/$mangaId/feed" +
            "?translatedLanguage[]=$langCode&order[chapter]=desc&limit=$limit&offset=$offset" +
            "&contentRating[]=safe&contentRating[]=suggestive&includes[]=scanlation_group" +
            // Bez kapitol, které na MangaDexu nemají stránky (jen odkaz na web vydavatele nebo stažené na
            // žádost) - ve čtečce by vždy skončily chybou "kapitolu se nepodařilo načíst" (audit SRC-03).
            "&includeEmptyPages=0" +
            // Placené kapitoly u vydavatele mívají místo prázdna jednu náhradní stránku "EXTERNAL CHAPTER",
            // takže je předchozí filtr pustí (např. všech 216 u Sono Bisque Doll).
            "&includeExternalUrl=0"
        fun parse(json: JSONObject): List<SChapter> {
            val results = json.optJSONArray("data") ?: return emptyList()
            return (0 until results.length()).mapNotNull { i ->
                chapterFromData(results.getJSONObject(i), manga.url)
            }
        }
        // První stránka nese "total" - zbývající offsety lze stáhnout souběžně
        // (u titulu s 1000+ kapitolami = ~10 RTT místo ~10 serializovaných).
        val first = get(feedUrl(0))
        val total = first.optInt("total", 0)
        val firstBatch = parse(first)
        val lastIndex = ((total - 1) / limit).coerceAtLeast(0)
        // Strop offsetových stránek - nesmyslný/chybový "total" nesmí roztáhnout
        // paralelní fan-out do stovky requestů (50 * 100 = 5000 kapitol je strop).
        firstBatch + fetchPagesParallel(1, minOf(lastIndex, MAX_PAGE_INDEX)) { idx ->
            parse(get(feedUrl(idx * limit)))
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val chapterId = chapter.url.substringAfterLast("/")
        val json = get("$apiBase/at-home/server/$chapterId")
        val baseUrl = json.getString("baseUrl")
        val chapterData = json.getJSONObject("chapter")
        val hash = chapterData.getString("hash")
        val files = chapterData.getJSONArray("data")
        (0 until files.length()).map { i ->
            val filename = files.getString(i)
            val imageUrl = "$baseUrl/data/$hash/$filename"
            Page(index = i, url = imageUrl, imageUrl = imageUrl)
        }
    }

    // -- Pomocné funkce ----------------------------------------------------

    private fun get(url: String): JSONObject {
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            // IOException, ne IllegalStateException - RetryInterceptor (AppModule.kt) chyta
            // jen IOException, takze IllegalStateException tenhle retry uplne obejde (nahlaseno v auditu).
            if (!response.isSuccessful) {
                throw java.io.IOException("MangaDex API chyba ${response.code}: $url")
            }
            return JSONObject(body)
        }
    }

    private fun parseMangaList(json: JSONObject): List<SManga> {
        val results = json.optJSONArray("data") ?: return emptyList()
        return (0 until results.length()).mapNotNull { i ->
            mangaFromData(results.getJSONObject(i))
        }
    }

    private fun mangaFromData(data: JSONObject): SManga? {
        val mangaId = data.getString("id")
        val attributes = data.getJSONObject("attributes")
        val titleObj = attributes.getJSONObject("title")
        val title = titleObj.optString("en", titleObj.keys().asSequence().firstOrNull()?.let { titleObj.getString(it) } ?: "Bez názvu")
        val descriptionObj = attributes.optJSONObject("description")
        val description = descriptionObj?.optString("en")
        val status = attributes.optString("status")
        val year = attributes.optInt("year", 0).takeIf { it > 0 }
        val originalLanguage = attributes.optString("originalLanguage", "")
        val contentType = when (originalLanguage) {
            "ko" -> "MANHWA"
            "zh", "zh-hk" -> "MANHUA"
            else -> "MANGA"
        }

        val genres = mutableListOf<String>()
        val tagsArray = attributes.optJSONArray("tags")
        if (tagsArray != null) {
            for (i in 0 until tagsArray.length()) {
                val tag = tagsArray.getJSONObject(i)
                val group = tag.optJSONObject("attributes")?.optString("group")
                if (group == "genre") {
                    tag.optJSONObject("attributes")?.optJSONObject("name")?.optString("en")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { genres.add(it) }
                }
            }
        }

        var coverFileName: String? = null
        var author: String? = null
        var artist: String? = null
        val relationships = data.optJSONArray("relationships")
        if (relationships != null) {
            for (i in 0 until relationships.length()) {
                val rel = relationships.getJSONObject(i)
                when (rel.optString("type")) {
                    "cover_art"  -> coverFileName = rel.optJSONObject("attributes")?.optStringOrNull("fileName")
                    "author"     -> if (author == null) author = rel.optJSONObject("attributes")?.optStringOrNull("name")
                    "artist"     -> if (artist == null) artist = rel.optJSONObject("attributes")?.optStringOrNull("name")
                }
            }
        }
        val coverUrl = coverFileName?.let { "$coverBase/$mangaId/$it.256.jpg" }

        return SManga(
            sourceId = id,
            url = "$apiBase/manga/$mangaId",
            title = title,
            coverUrl = coverUrl,
            countryOfOrigin = originalLanguage.ifBlank { null },
            description = description,
            status = status,
            author = author,
            artist = artist,
            genres = genres,
            year = year,
            contentType = contentType,
        )
    }

    private fun chapterFromData(data: JSONObject, mangaUrl: String): SChapter? {
        val chapterId = data.getString("id")
        val attributes = data.getJSONObject("attributes")
        val chapterNumber = attributes.optString("chapter", "0").toFloatOrNull() ?: 0f
        val title = attributes.optStringOrNull("title") ?: "Kapitola $chapterNumber"
        val dateUpload = attributes.optString("publishAt")
        val volume = attributes.optString("volume").ifBlank { null }

        var scanlationGroup: String? = null
        val relationships = data.optJSONArray("relationships")
        if (relationships != null) {
            for (i in 0 until relationships.length()) {
                val rel = relationships.getJSONObject(i)
                if (rel.optString("type") == "scanlation_group") {
                    scanlationGroup = rel.optJSONObject("attributes")?.optStringOrNull("name")
                    break
                }
            }
        }

        return SChapter(
            sourceId = id,
            mangaUrl = mangaUrl,
            url = "$apiBase/chapter/$chapterId",
            name = title,
            chapterNumber = chapterNumber,
            dateUpload = parseIsoDateToMillis(dateUpload),
            scanlationGroup = scanlationGroup,
            volume = volume,
        )
    }

    suspend fun getRelatedManga(mangaId: String): List<SManga> = withContext(Dispatchers.IO) {
        val relJson = try { get("$apiBase/manga/$mangaId/relation") } catch (e: Exception) { e.rethrowIfControl(); return@withContext emptyList() }
        val relData = relJson.optJSONArray("data") ?: return@withContext emptyList()
        val ids = (0 until relData.length()).mapNotNull { i ->
            relData.getJSONObject(i)
                .optJSONArray("relationships")
                ?.let { rels ->
                    (0 until rels.length()).firstNotNullOfOrNull { j ->
                        val r = rels.getJSONObject(j)
                        if (r.optString("type") == "manga") r.optString("id").ifBlank { null } else null
                    }
                }
        }.take(10)
        if (ids.isEmpty()) return@withContext emptyList()
        val idsParam = ids.joinToString("&") { "ids[]=$it" }
        try { parseMangaList(get("$apiBase/manga?$idsParam&limit=10&includes[]=cover_art")) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun parseIsoDateToMillis(iso: String): Long {
        return try {
            java.time.Instant.parse(iso).toEpochMilli()
        } catch (e: Exception) {
            0L
        }
    }
}
