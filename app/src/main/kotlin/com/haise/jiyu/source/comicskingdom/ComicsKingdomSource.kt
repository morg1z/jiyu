package com.haise.jiyu.source.comicskingdom

import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Comics Kingdom (comicskingdom.com) - oficialni King Features Syndicate
 * archiv denne aktualizovanych americkych novinovych komiksovych pasku
 * (Blondie, Popeye, Hagar the Horrible, Zits, Mutts...). Frontend je
 * Next.js SSR, ale __NEXT_DATA__ na kazde strance prozradi, ze cely obsah
 * jede pres verejne headless WordPress REST API na wp.comicskingdom.com -
 * scrapujeme proto primo to, misto Next.js HTML.
 *
 * Datovy model: jeden "feature" (pásek/série, WP taxonomie
 * ck_feature_taxonomy) = jedna SManga. Kazdy denni pásek je vlastni
 * ck_comic post filtrovatelny pres ?ck_feature_taxonomy={termId} = jedna
 * SChapter (chapterNumber roste chronologicky, 1 = nejstarsi dostupny
 * pásek, ne 1 = nejnovejsi).
 */
@Singleton
class ComicsKingdomSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "comicskingdom"
    override val name = "Comics Kingdom"
    override val contentType = "COMIC"
    override val homepageUrl get() = "https://comicskingdom.com"
    private val api = "https://wp.comicskingdom.com/wp-json/wp/v2"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    /**
     * Dotáhne oficiální obálky/loga sérií jedním dávkovým voláním WP REST
     * `/ck_feature?include=...&_embed=wp:featuredmedia`. Pole `slug` v taxonomii
     * `ck_feature_taxonomy` odpovídá přímo číselnému `id` příslušného `ck_feature`
     * postu (ověřeno živě 2026-12-15: 24/24 u popular). Při chybě degraduje na
     * prázdnou mapu bez pádu listingu.
     */
    private fun fetchFeatureCovers(featurePostIds: List<String>): Map<String, String> {
        if (featurePostIds.isEmpty()) return emptyMap()
        return try {
            val include = featurePostIds.joinToString(",")
            val raw = get("$api/ck_feature?include=$include&per_page=100&_embed=wp:featuredmedia&_fields=id,_links,_embedded")
            val arr = JSONArray(raw)
            val covers = HashMap<String, String>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val postId = o.optInt("id", -1).takeIf { it > 0 }?.toString() ?: continue
                val mediaArr = o.optJSONObject("_embedded")?.optJSONArray("wp:featuredmedia") ?: continue
                val sourceUrl = mediaArr.optJSONObject(0)?.optString("source_url")?.trim()
                    ?.takeIf { it.startsWith("http") } ?: continue
                covers[postId] = sourceUrl
            }
            covers
        } catch (e: Exception) {
            e.rethrowIfControl()
            emptyMap()
        }
    }

    private fun parseFeatures(raw: String): List<SManga> {
        val arr = JSONArray(raw)
        val parsed = (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val termId = o.optInt("id", -1).takeIf { it > 0 } ?: return@mapNotNull null
            val name = o.optString("name").ifBlank { return@mapNotNull null }
            val featurePostId = o.optString("slug").trim()
                .takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            Triple(termId, name, featurePostId)
        }
        val covers = fetchFeatureCovers(parsed.mapNotNull { it.third }.distinct())
        return parsed.map { (termId, name, featurePostId) ->
            SManga(
                sourceId = id,
                url = "/$termId",
                title = name,
                coverUrl = featurePostId?.let { covers[it] },
                contentType = "COMIC",
            )
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (filter.genres.isNotEmpty()) {
                return@withContext getFeaturesByGenre(filter.genres.first(), page)
            }
            // "latest" = nejnovejsi pridany pasek (razeni podle WP term id, overeno zive
            // ze vraci jine porati nez count), "popular" = nejvic dennich stripu (count).
            val orderby = if (filter.sortBy == "latest") "id" else "count"
            parseFeatures(get("$api/ck_feature_taxonomy?per_page=24&page=$page&orderby=$orderby&order=desc"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (filter.genres.isNotEmpty()) {
                return@withContext getFeaturesByGenre(filter.genres.first(), page)
            }
            val q = URLEncoder.encode(query, "UTF-8")
            parseFeatures(get("$api/ck_feature_taxonomy?search=$q&per_page=24&page=$page"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // ─── Filtrování podle žánru (ck_genre taxonomie) ──────────────────────────

    override val supportsTagFilter: Boolean get() = true

    // ck_genre je maly, staticky seznam (~19 polozek) - overeno zive 2026-09-04,
    // stejny vzor kesovani jako u ostatnich zdroju s vlastnim tag API.
    @Volatile private var cachedGenres: List<FilterTag>? = null

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        cachedGenres?.let { return@withContext it }
        try {
            val arr = JSONArray(get("$api/ck_genre?per_page=100"))
            val tags = (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val genreId = o.optInt("id", -1).takeIf { it > 0 } ?: return@mapNotNull null
                val name = o.optString("name").ifBlank { return@mapNotNull null }
                FilterTag(id = genreId.toString(), label = name)
            }.sortedBy { it.label }
            cachedGenres = tags
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    /**
     * ck_genre taxonomie neni na feature (SManga) primo, ale na jednotlivych
     * dennich paskach (ck_comic) - overeno zive: `/ck_comic?ck_genre={id}` vrati
     * jednotlive stripy, kazdy s polem `ck_feature_taxonomy` odkazujicim na svuj
     * feature. Nasbira se proto poslednich 100 stripu daneho zanru, z nich se
     * vytahnou UNIKATNI feature id (v poradi prvniho vyskytu) a az ty se pouzi
     * pro dotazeni skutecnych feature zaznamu - stejny tvar odpovedi jako
     * bezny listing, takze [parseFeatures] jde znovupouzit beze zmeny.
     */
    private fun getFeaturesByGenre(genreId: String, page: Int): List<SManga> {
        val comics = JSONArray(get("$api/ck_comic?ck_genre=$genreId&per_page=100&orderby=date&order=desc&_fields=ck_feature_taxonomy"))
        val orderedIds = LinkedHashSet<Int>()
        for (i in 0 until comics.length()) {
            val ids = comics.getJSONObject(i).optJSONArray("ck_feature_taxonomy") ?: continue
            for (j in 0 until ids.length()) orderedIds.add(ids.getInt(j))
        }
        val pageIds = orderedIds.toList().drop((page - 1) * 24).take(24)
        if (pageIds.isEmpty()) return emptyList()
        return parseFeatures(get("$api/ck_feature_taxonomy?include=${pageIds.joinToString(",")}&per_page=100"))
    }

    private fun assetUrl(post: JSONObject): String? {
        val assets = post.optJSONObject("assets") ?: return null
        return assets.optJSONObject("single")?.optString("url")?.ifBlank { null }
            ?: assets.optJSONObject("featured")?.optString("url")?.ifBlank { null }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val termId = manga.url.removePrefix("/")
            val arr = JSONArray(get("$api/ck_comic?ck_feature_taxonomy=$termId&per_page=1&orderby=date&order=desc"))
            if (arr.length() == 0) return@withContext manga
            val post = arr.getJSONObject(0)
            manga.copy(
                coverUrl = assetUrl(post) ?: manga.coverUrl,
                author = post.optString("ck_comic_byline").ifBlank { null },
                description = "Denní komiksový pásek ${manga.title} (King Features Syndicate).",
                status = "Ongoing",
                contentType = "COMIC",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    // WP REST vraci max. 100 polozek na stranku - u dlouho bezicich pasku
    // (Blondie ma pres 13000 dennich stripu) je proto potreba strankovat.
    // Strop 40 stranek (4000 pasku) je bezpecnostni pojistka proti
    // nekonecne smycce, ne realne omezeni (nejdelsi ověřene série maji
    // pod 3000 zaznamu).
    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val termId = manga.url.removePrefix("/")
            // Krátká/prázdná stránka = konec - stahujeme po paralelních dávkách.
            val posts = fetchPagesBatched(maxPages = 40) { page ->
                val arr = JSONArray(
                    get("$api/ck_comic?ck_feature_taxonomy=$termId&per_page=100&page=$page&orderby=date&order=desc&_fields=id,date,ck_formatted_date")
                )
                PageBatch(
                    (0 until arr.length()).map { arr.getJSONObject(it) },
                    isLast = arr.length() < 100,
                )
            }
            // API vraci nejnovejsi prvni - otocime, aby kapitola 1 byla
            // nejstarsi dostupny pásek (konvence stejna jako u ostatnich zdroju).
            posts.reversed().mapIndexed { i, post ->
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = post.getInt("id").toString(),
                    name = post.optString("ck_formatted_date").ifBlank { "Strip ${i + 1}" },
                    chapterNumber = (i + 1).toFloat(),
                    dateUpload = parseDate(post.optString("date")),
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun parseDate(text: String?): Long {
        if (text.isNullOrBlank()) return 0L
        return try {
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.ENGLISH)
            fmt.parse(text)?.time ?: 0L
        } catch (e: Exception) { e.rethrowIfControl(); 0L }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val post = JSONObject(get("$api/ck_comic/${chapter.url}?_fields=assets"))
            val url = assetUrl(post) ?: return@withContext emptyList()
            listOf(Page(0, url))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
