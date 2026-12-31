package com.haise.jiyu.source.mangafire

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.fetchPagesParallel
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Zdroj pro mangafire.to napojený na JSON API v2 (`/api/v2/`):
 *  - taxonomie filtrů: `GET /api/v2/filter-options`
 *  - listing / hledání: `GET /api/v2/titles?content_ratings[]=safe&...`
 *  - detail titulu: `GET /api/v2/titles/{id}`
 *  - kapitoly: `GET /api/v2/titles/{id}/chapters?language=en&order=desc&page=N&limit=200&with_total=1`
 *  - stránky kapitoly: `GET /api/v2/chapters/{chapterId}`
 *
 * Všechny GET požadavky se podepisují časovým HMAC-SHA256 parametrem `vrf` a HTTP 200
 * odpovědi s hlavičkou `X-Enc: 1` se dešifrují (AES-256-GCM + raw DEFLATE) přes
 * [MangaFireVrfSigner]. Stránky kapitol na `*.mfcdn1.xyz` vyžadují `Referer: https://mangafire.to/`
 * (nastavuje `HotlinkRefererInterceptor` v `AppModule`).
 */
@Singleton
class MangaFireSource @Inject constructor(
    private val client: OkHttpClient,
    private val keyHarvester: MangaFireKeyHarvester,
) : MangaSource {

    @Volatile private var vrfSigner: MangaFireVrfSigner = MangaFireVrfSigner()
    private val keyRefreshMutex = Mutex()

    internal constructor(
        client: OkHttpClient,
        vrfSigner: MangaFireVrfSigner,
        keyHarvester: MangaFireKeyHarvester = MangaFireKeyHarvester.UNAVAILABLE,
    ) : this(client, keyHarvester) {
        this.vrfSigner = vrfSigner
    }

    override val id = "mangafire"
    override val name = "MangaFire"
    override val homepageUrl get() = BASE
    override val isAggregator: Boolean get() = true

    private val apiBaseUrl: HttpUrl = "$BASE/api/v2".toHttpUrl()

    override val supportsTagFilter: Boolean get() = true
    override val supportsStatusFilter: Boolean get() = true
    override val supportsExcludeTags: Boolean get() = true
    override val supportsMultiSelectFilters: Boolean get() = true
    override val supportsYearFilter: Boolean get() = true
    override val supportsMinChaptersFilter: Boolean get() = true
    override val supportsSortDirection: Boolean get() = true

    override val availableStatuses: List<String> get() =
        listOf("ongoing", "completed", "hiatus", "cancelled")

    override val availableComicTypes: List<FilterTag> get() = listOf(
        FilterTag(id = "manga", label = "Manga"),
        FilterTag(id = "manhwa", label = "Manhwa"),
        FilterTag(id = "manhua", label = "Manhua"),
        FilterTag(id = "other", label = "Other"),
    )

    override val availableDemographics: List<FilterTag> get() = listOf(
        FilterTag(id = "268918", label = "Shounen"),
        FilterTag(id = "268917", label = "Shoujo"),
        FilterTag(id = "268920", label = "Seinen"),
        FilterTag(id = "268919", label = "Josei"),
        FilterTag(id = "340652", label = "Kodomo"),
    )

    override val availableSorts: Set<String> get() = setOf("popular", "latest", "rating", "title")

    private val statusValues = mapOf(
        "ongoing" to "releasing",
        "completed" to "finished",
        "hiatus" to "on_hiatus",
        "cancelled" to "discontinued",
    )
    private val siteTypes = setOf("manga", "manhwa", "manhua", "other")
    private val siteDemos = setOf("268917", "268918", "268919", "268920", "340652")

    /** UI sortBy id -> `order[<pole>]` v API v2 (směr z [MangaFilter.sortAscending]). */
    private val sortFields = mapOf(
        "popular" to "views_7d",
        "latest" to "chapter_updated_at",
        "rating" to "score",
        "title" to "title",
    )

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val url = apiBaseUrl.newBuilder().addPathSegment("filter-options").build()
            val data = JSONObject(getApi(url)).optJSONObject("data") ?: return@withContext emptyList()
            val genres = data.optJSONArray("genres") ?: return@withContext emptyList()
            val tags = (0 until genres.length()).mapNotNull { i ->
                val g = genres.optJSONObject(i) ?: return@mapNotNull null
                val gid = g.optInt("id", -1).takeIf { it >= 0 } ?: return@mapNotNull null
                val gname = g.optStringOrNull("name") ?: return@mapNotNull null
                FilterTag(id = gid.toString(), label = gname)
            }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) {
            e.rethrowIfControl()
            throw e
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> =
        withContext(Dispatchers.IO) {
            val defaultFeed = filter.status == null &&
                filter.year == null &&
                filter.minChapters == null &&
                filter.comicTypes.isEmpty() &&
                filter.demographic.isEmpty() &&
                filter.genres.isEmpty() &&
                filter.excludeGenres.isEmpty() &&
                filter.sortBy == "popular" &&
                !filter.sortAscending

            val url = apiBaseUrl.newBuilder()
                .addPathSegment("titles")
                .apply {
                    addContentRatings()
                    if (defaultFeed) {
                        addQueryParameter("sort", "hot")
                    } else {
                        val orderField = sortFields[filter.sortBy] ?: "views_7d"
                        val orderDir = if (filter.sortAscending) "asc" else "desc"
                        addQueryParameter("order[$orderField]", orderDir)
                    }
                    addQueryParameter("page", page.toString())
                    addQueryParameter("limit", TITLES_PAGE_LIMIT.toString())
                    appendFilters(filter)
                }
                .build()

            parseList(getApi(url))
        }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> =
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return@withContext getPopular(page, filter)
            val orderField = sortFields[filter.sortBy] ?: "views_7d"
            val orderDir = if (filter.sortAscending) "asc" else "desc"
            val url = apiBaseUrl.newBuilder()
                .addPathSegment("titles")
                .apply {
                    addQueryParameter("keyword", trimmed)
                    addContentRatings()
                    addQueryParameter("order[$orderField]", orderDir)
                    addQueryParameter("page", page.toString())
                    addQueryParameter("limit", TITLES_PAGE_LIMIT.toString())
                    appendFilters(filter)
                }
                .build()

            parseList(getApi(url))
        }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val hid = hidOf(manga)
        if (hid.isBlank()) return@withContext manga
        val url = apiBaseUrl.newBuilder()
            .addPathSegment("titles")
            .addPathSegment(hid)
            .build()
        val data = JSONObject(getApi(url)).optJSONObject("data") ?: return@withContext manga

        val cover = extractCoverUrl(data) ?: manga.coverUrl
        val genres = extractNamedList(data, "genres")
        val author = extractNamedList(data, "authors").joinToString(", ").ifBlank { null }
        val artist = extractNamedList(data, "artists").joinToString(", ").ifBlank { null }
        val demographic = extractNamedList(data, "demographics").firstOrNull()
        val description = data.optStringOrNull("synopsis_html")?.let { Jsoup.parse(it).text() }
        val title = data.optStringOrNull("title") ?: manga.title
        val altTitles = data.optJSONArray("alt_titles")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                if (arr.isNull(i)) null else arr.optString(i).takeIf { it.isNotBlank() && it != title }
            }.distinct().take(8)
        }.orEmpty()
        val rating = data.optJSONObject("rating")?.optDouble("average", Double.NaN)
            ?.takeUnless { it.isNaN() || it <= 0.0 }
            ?: data.optDouble("rated_avg", Double.NaN).takeUnless { it.isNaN() || it <= 0.0 }

        manga.copy(
            title = title,
            coverUrl = cover,
            description = description ?: manga.description,
            status = mapStatus(data.optStringOrNull("status")) ?: manga.status,
            author = author ?: manga.author,
            artist = artist ?: manga.artist,
            genres = genres.ifEmpty { manga.genres },
            demographic = demographic ?: manga.demographic,
            year = data.optInt("year", 0).takeIf { it > 0 } ?: manga.year,
            contentType = mapContentType(data.optStringOrNull("type")) ?: manga.contentType,
            rating = rating ?: manga.rating,
            followCount = data.optInt("follows", 0).takeIf { it > 0 } ?: manga.followCount,
            rank = data.optInt("rank", 0).takeIf { it > 0 } ?: manga.rank,
            alternateTitles = altTitles.ifEmpty { manga.alternateTitles },
            lastChapter = data.optDouble("latest_chapter", Double.NaN)
                .takeUnless { it.isNaN() }?.toFloat() ?: manga.lastChapter,
        )
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> =
        withContext(Dispatchers.IO) {
            val hid = hidOf(manga)
            if (hid.isBlank()) return@withContext emptyList()
            val firstJson = JSONObject(getApi(chaptersUrl(hid, page = 1)))
            val firstChapters = parseChapters(firstJson, manga.url)
            val meta = firstJson.optJSONObject("meta")
            val hasMore = meta?.optBoolean("has_more", false) == true
            val lastPage = meta?.optInt("last_page", 1)?.coerceIn(1, MAX_CHAPTER_PAGES) ?: 1
            if (!hasMore || lastPage <= 1) return@withContext firstChapters

            val remaining = fetchPagesParallel(2, lastPage) { page ->
                parseChapters(JSONObject(getApi(chaptersUrl(hid, page))), manga.url)
            }
            firstChapters + remaining
        }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val chapterId = chapter.url.substringBefore("?").trimEnd('/').substringAfterLast("/")
        if (chapterId.isBlank()) return@withContext emptyList()
        val url = apiBaseUrl.newBuilder()
            .addPathSegment("chapters")
            .addPathSegment(chapterId)
            .build()
        val data = JSONObject(getApi(url)).optJSONObject("data") ?: return@withContext emptyList()
        val items = data.optJSONObject("pages")?.optJSONArray("items")
            ?: return@withContext emptyList()
        (0 until items.length()).mapNotNull { i ->
            val item = items.optJSONObject(i) ?: return@mapNotNull null
            absoluteMediaUrl(BASE, item.optStringOrNull("url"))
        }.mapIndexed { idx, imgUrl ->
            Page(index = idx, url = imgUrl, imageUrl = imgUrl)
        }
    }

    // ─── HTTP & V2 signing / decryption ──────────────────────────────────────

    private suspend fun getApi(
        unsignedUrl: HttpUrl,
        tokenRetried: Boolean = false,
        retiredKeyRetried: Boolean = false,
    ): String {
        val signer = vrfSigner
        val signedUrl = signer.sign(unsignedUrl)
        val request = Request.Builder()
            .url(signedUrl)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$BASE/")
            .header("Accept", "application/json")
            .build()

        client.newCall(request).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            if (response.isSuccessful) {
                return signer.decodeResponse(bytes, response.header("X-Enc"))
            }

            val errText = bytes.toString(Charsets.UTF_8)
            if (response.code == 403) {
                val code = runCatching { JSONObject(errText).optString("code") }.getOrDefault("")
                if (code == "token_expired" && !tokenRetried) {
                    signer.updateClockOffsetFromDateHeader(response.header("Date"))
                    return getApi(unsignedUrl, tokenRetried = true, retiredKeyRetried = retiredKeyRetried)
                }
                if (code == "key_retired" && !retiredKeyRetried) {
                    try {
                        refreshKeysAfterRetired(signer.kid)
                    } catch (e: Exception) {
                        e.rethrowIfControl()
                        throw IOException(
                            "MangaFire API v2 klíč '${signer.kid}' vypršel (HTTP 403 key_retired) a jeho obnova selhala",
                            e,
                        )
                    }
                    return getApi(unsignedUrl, tokenRetried = tokenRetried, retiredKeyRetried = true)
                }
                if (code == "key_retired") {
                    throw IOException(
                        "MangaFire API v2 klíč '${signer.kid}' vypršel (HTTP 403 key_retired) pro $unsignedUrl",
                    )
                }
            }
            throw IOException("HTTP ${response.code} při načítání $unsignedUrl")
        }
    }

    /**
     * Rotující klíče se sklízejí jen jednou na várku. Souběžné requesty, které ještě
     * odeslaly starý podpis, po uvolnění mutexu poznají novější `kid` a nepoučí se znovu.
     */
    private suspend fun refreshKeysAfterRetired(failedKid: String) {
        if (vrfSigner.kid != failedKid) return
        keyRefreshMutex.withLock {
            if (vrfSigner.kid != failedKid) return
            val material = try {
                keyHarvester.harvest()
            } catch (e: Exception) {
                e.rethrowIfControl()
                throw IOException("Nepodařilo se obnovit rotující MangaFire v2 klíče", e)
            }
            val refreshed = try {
                MangaFireVrfSigner(material.toKeyBundle())
            } catch (e: Exception) {
                throw IOException("MangaFire sklížečka vrátila neplatné v2 klíče", e)
            }
            if (refreshed.kid == failedKid) {
                throw IOException("MangaFire sklížečka vrátila stále stejný retired klíč '$failedKid'")
            }
            vrfSigner = refreshed
        }
    }

    // ─── URL & JSON pomocné funkce ───────────────────────────────────────────

    private fun HttpUrl.Builder.addContentRatings() {
        addQueryParameter("content_ratings[]", "safe")
        addQueryParameter("content_ratings[]", "suggestive")
    }

    private fun HttpUrl.Builder.appendFilters(filter: MangaFilter) {
        filter.genres.forEach { addQueryParameter("genres_in[]", it) }
        filter.excludeGenres.forEach { addQueryParameter("genres_ex[]", it) }
        statusValues[filter.status]?.let { addQueryParameter("statuses[]", it) }
        filter.comicTypes.filter { it in siteTypes }.forEach { addQueryParameter("types[]", it) }
        filter.demographic.filter { it in siteDemos }.forEach { addQueryParameter("demographics[]", it) }
        filter.year?.takeIf { it > 0 }?.let { y ->
            addQueryParameter("year_from", y.toString())
            addQueryParameter("year_to", y.toString())
        }
        filter.minChapters?.takeIf { it > 0 }?.let {
            addQueryParameter("min_chap", it.toString())
        }
    }

    private fun chaptersUrl(hid: String, page: Int): HttpUrl = apiBaseUrl.newBuilder()
        .addPathSegment("titles")
        .addPathSegment(hid)
        .addPathSegment("chapters")
        .addQueryParameter("language", "en")
        .addQueryParameter("order", "desc")
        .addQueryParameter("page", page.toString())
        .addQueryParameter("limit", CHAPTERS_PAGE_LIMIT.toString())
        .addQueryParameter("with_total", "1")
        .build()

    private fun parseList(body: String): List<SManga> {
        val data = JSONObject(body).optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            data.optJSONObject(i)?.let(::itemToSManga)
        }
    }

    private fun itemToSManga(o: JSONObject): SManga? {
        val title = o.optStringOrNull("title") ?: return null
        val url = o.optStringOrNull("url")
            ?: o.optStringOrNull("id")?.let { "/title/$it" }
            ?: return null
        return SManga(
            sourceId = id,
            url = url,
            title = title,
            coverUrl = extractCoverUrl(o),
            status = mapStatus(o.optStringOrNull("status")),
            year = o.optInt("year", 0).takeIf { it > 0 },
            contentType = mapContentType(o.optStringOrNull("type")) ?: "MANGA",
            rating = o.optDouble("rated_avg", Double.NaN).takeUnless { it.isNaN() || it <= 0.0 },
            rank = o.optInt("rank", 0).takeIf { it > 0 },
            lastChapter = o.optDouble("latest_chapter", Double.NaN)
                .takeUnless { it.isNaN() }?.toFloat(),
        )
    }

    private fun parseChapters(json: JSONObject, mangaUrl: String): List<SChapter> {
        val data = json.optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { i ->
            val c = data.optJSONObject(i) ?: return@mapNotNull null
            val chapterId = c.optStringOrNull("id") ?: return@mapNotNull null
            val num = c.optDouble("number", 0.0).toFloat()
            val formattedNum = formatChapterNumber(num)
            val title = c.optStringOrNull("name")
            val name = title ?: "Chapter $formattedNum"
            val volume = if (c.isNull("volume")) null
            else c.optString("volume").takeIf { it.isNotBlank() && it != "0" }
            val scanlator = when (c.optStringOrNull("type")) {
                "official" -> "Official"
                "unofficial" -> "Unofficial"
                else -> null
            }
            SChapter(
                sourceId = id,
                mangaUrl = mangaUrl,
                url = chapterId,
                name = name,
                chapterNumber = num,
                dateUpload = c.optLong("created_at", 0L) * 1000L,
                scanlationGroup = scanlator,
                volume = volume,
                language = c.optStringOrNull("language"),
            )
        }
    }

    /** hid je krátký alfanumerický kód před první pomlčkou slugu: `/title/dkw-one-piece` → `dkw`. */
    private fun hidOf(manga: SManga): String = manga.url
        .substringBefore("?")
        .trimEnd('/')
        .substringAfterLast("/")
        .substringBefore("-")

    private fun extractCoverUrl(o: JSONObject): String? {
        val poster = o.optJSONObject("poster") ?: return null
        val raw = poster.optStringOrNull("large")
            ?: poster.optStringOrNull("medium")
            ?: poster.optStringOrNull("small")
        return absoluteMediaUrl(BASE, raw)
    }

    private fun extractNamedList(o: JSONObject, key: String): List<String> {
        val arr = o.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.optStringOrNull("name")
        }
    }

    private fun mapStatus(status: String?): String? = when (status) {
        "releasing" -> "Vychází"
        "finished" -> "Dokončeno"
        "on_hiatus" -> "Přerušeno"
        "discontinued" -> "Zrušeno"
        else -> null
    }

    private fun mapContentType(type: String?): String? = when (type) {
        "manhwa" -> "MANHWA"
        "manhua" -> "MANHUA"
        "manga", "other" -> "MANGA"
        else -> null
    }

    private fun formatChapterNumber(n: Float): String =
        if (n == n.toInt().toFloat()) n.toInt().toString() else n.toString()

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf { it.isNotBlank() }

    private companion object {
        private const val BASE = "https://mangafire.to"
        private const val TITLES_PAGE_LIMIT = 30
        private const val CHAPTERS_PAGE_LIMIT = 200
        private const val MAX_CHAPTER_PAGES = 50
    }
}
