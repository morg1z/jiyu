package com.haise.jiyu.source.wprest

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.util.novelText
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/**
 * Generický zdroj pro překladatelské blogy na WordPressu, kde jsou série
 * uspořádané jako kategorie a kapitoly jako příspěvky (hasutl.wordpress.com,
 * oasistranslations.wordpress.com …). Používá veřejné WP REST API -
 * self-hosted `{base}/wp-json/wp/v2` nebo WordPress.com přes
 * `public-api.wordpress.com/wp/v2/sites/{host}`.
 *
 * Mapování: kategorie = manga (url = veřejný link kategorie), příspěvek
 * v kategorii = kapitola (url = permalink, text z `content.rendered`).
 */
class WpRestNovelSource(
    override val id: String,
    override val name: String,
    private val baseUrl: String,
    private val apiBase: String,
    private val client: OkHttpClient,
    private val languageOverride: String = "en",
    private val isAdultOverride: Boolean = false,
    private val inGlobalSearch: Boolean = false,
) : MangaSource {

    private val root get() = baseUrl.trimEnd('/')
    private val api get() = apiBase.trimEnd('/')

    override val contentType = "NOVEL"
    override val homepageUrl get() = baseUrl
    override val supportsTagFilter: Boolean get() = false // WP kategorie = serie, ne zanry
    override val language get() = languageOverride
    override val isAdult get() = isAdultOverride
    override val includeInGlobalSearch get() = inGlobalSearch
    override val availableSorts get() = setOf("popular", "latest", "title")

    private fun getJson(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "application/json")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun JSONArray.toObjects(): List<JSONObject> =
        (0 until length()).mapNotNull { optJSONObject(it) }

    /** Slugy výchozí WP kategorie ("Uncategorized") napříč jazyky - nejsou série. */
    private val uncategorizedSlugs = setOf(
        "uncategorized", "non-classe", "sin-categoria", "sem-categoria", "non-classifiee",
    )

    private fun categoryToManga(c: JSONObject): SManga? {
        if (c.optString("slug") in uncategorizedSlugs) return null
        val link = c.optString("link").ifBlank { null } ?: return null
        val title = Jsoup.parse(c.optString("name")).text().trim()
        if (title.isBlank()) return null
        return SManga(
            sourceId = id,
            url = link,
            title = title,
            coverUrl = null,
            description = Jsoup.parse(c.optString("description")).text().trim().ifBlank { null },
            contentType = "NOVEL",
        )
    }

    private fun categoriesUrl(page: Int, filter: MangaFilter, search: String? = null): String {
        val orderby = when (filter.sortBy) {
            "latest" -> "id&order=desc"
            "title" -> "name&order=asc"
            else -> "count&order=desc"
        }
        var url = "$api/categories?per_page=100&page=$page&orderby=$orderby&exclude=1&_fields=id,name,slug,count,link,description"
        if (search != null) url += "&search=" + URLEncoder.encode(search, "UTF-8")
        return url
    }

    /** URL fragmenty dekorativních ikon/emoji/donate tlačítek, které nesmí posloužit jako cover. */
    private val ignoredCoverPatterns = listOf(
        "s.w.org/", "gravatar.com/", "pixel.wp.com/", "patreon", "ko-fi",
        "paypal", "discord", "/emoji", "smilies", "doubleclick",
    )

    private fun isUsableCoverUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        val lower = url.lowercase(Locale.US)
        return ignoredCoverPatterns.none { it in lower }
    }

    /**
     * Cache obálek per categoryId (prázdný řetězec = ověřeno, že kategorie obálku nemá),
     * aby opakované volání (přepnutí řazení popular/latest, hledání) nestahovalo stejné
     * `_embed` / nejstarší příspěvky opakovaně.
     */
    private val categoryCoverCache = ConcurrentHashMap<Int, String>()

    /**
     * WordPress.com (`*.wordpress.com/wp-content/uploads/...`) vrací HTTP 403 s Automattic
     * bot challenge (`_hcc`) pro výchozí Chrome/120 UA aplikace, zatímco oficiální
     * WordPress.com Photon CDN (`https://i0.wp.com/{host}{path}`) vrací HTTP 200 (obrázek) bez výzvy
     * (stejné CDN používá přímo samotný WordPress.com v HTML příspěvků). Self-hosted weby
     * ponechává beze změny.
     */
    internal fun normalizeCoverUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val host = parsed.host.lowercase(Locale.US)
        if (host.endsWith(".wordpress.com") && parsed.encodedPath.startsWith("/wp-content/uploads/")) {
            val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
            return "https://i0.wp.com/$host${parsed.encodedPath}$query"
        }
        return url
    }

    /**
     * Extrahuje obálku z WP REST příspěvku: primárně z `_embedded.wp:featuredmedia[0].source_url`
     * (přes parametr `_embed=wp:featuredmedia`), sekundárně z `jetpack_featured_media_url`
     * (WordPress.com), a při `allowContentFallback = true` z prvního skutečného `<img>`
     * v `content.rendered` (weby bez nastaveného Featured Image, např. oasistranslations).
     */
    private fun extractPostCover(post: JSONObject, allowContentFallback: Boolean = false): String? {
        val embedded = post.optJSONObject("_embedded")
            ?.optJSONArray("wp:featuredmedia")
            ?.optJSONObject(0)
            ?.optString("source_url")
            ?.trim()
            ?.takeIf(::isUsableCoverUrl)
        if (embedded != null) return normalizeCoverUrl(embedded)

        val jetpack = post.optString("jetpack_featured_media_url").trim()
            .takeIf(::isUsableCoverUrl)
        if (jetpack != null) return normalizeCoverUrl(jetpack)

        if (!allowContentFallback) return null
        val html = post.optJSONObject("content")?.optString("rendered").orEmpty()
        if (html.isBlank()) return null
        val doc = Jsoup.parse(html, root)
        for (img in doc.select("img[src]")) {
            val src = img.attr("abs:src").trim().ifBlank { img.attr("src").trim() }
            if (isUsableCoverUrl(src)) return normalizeCoverUrl(src)
        }
        return null
    }

    /**
     * Získá obálky pro zobrazené kategorie (série):
     * 1. Jeden hromadný dotaz na posledních 100 příspěvků s `_embed=wp:featuredmedia` —
     *    okamžitě pokryje kategorie, jejichž nedávné příspěvky mají Featured Image.
     * 2. Pro zbývající neprázdné kategorie (max 20, paralelně po 4) dotaz na nejstarší
     *    příspěvek kategorie s `_embed=wp:featuredmedia` a fallbackem na `<img>` v obsahu
     *    (kde blogy bez Featured Image typicky ukládají obálku svazku 1).
     */
    private suspend fun fetchCategoryCovers(categoryIds: List<Int>): Map<Int, String> {
        if (categoryIds.isEmpty()) return emptyMap()
        val uncached = categoryIds.filter { !categoryCoverCache.containsKey(it) }
        if (uncached.isEmpty()) {
            return categoryIds.mapNotNull { cid ->
                categoryCoverCache[cid]?.takeIf { it.isNotEmpty() }?.let { cid to it }
            }.toMap()
        }

        val targetSet = uncached.toSet()
        val found = HashMap<Int, String>()

        // 1. Hromadný dotaz pro featured_media z posledních příspěvků
        try {
            val batchUrl = "$api/posts?per_page=100&_embed=wp:featuredmedia" +
                "&_fields=categories,jetpack_featured_media_url,_links,_embedded"
            val posts = JSONArray(getJson(batchUrl)).toObjects()
            for (post in posts) {
                val cover = extractPostCover(post, allowContentFallback = false) ?: continue
                val cats = post.optJSONArray("categories") ?: continue
                for (i in 0 until cats.length()) {
                    val cid = cats.optInt(i, -1)
                    if (cid in targetSet && cid !in found) {
                        found[cid] = cover
                        categoryCoverCache[cid] = cover
                    }
                }
            }
        } catch (e: Exception) {
            e.rethrowIfControl()
        }

        // 2. Doplnění zbývajících kategorií (dávky po 4) přes nejstarší příspěvek kategorie
        val missing = uncached.filter { it !in found }.take(20)
        if (missing.isNotEmpty()) {
            coroutineScope {
                for (batch in missing.chunked(4)) {
                    batch.map { cid ->
                        async {
                            try {
                                val u = "$api/posts?categories=$cid&per_page=1&orderby=date&order=asc" +
                                    "&_embed=wp:featuredmedia&_fields=jetpack_featured_media_url,_links,_embedded,content"
                                val first = JSONArray(getJson(u)).optJSONObject(0)
                                val url = first?.let { extractPostCover(it, allowContentFallback = true) }
                                cid to (url ?: "")
                            } catch (e: Exception) {
                                e.rethrowIfControl()
                                null
                            }
                        }
                    }.awaitAll().filterNotNull().forEach { (cid, url) ->
                        categoryCoverCache[cid] = url
                        if (url.isNotEmpty()) found[cid] = url
                    }
                }
            }
        }

        return categoryIds.mapNotNull { cid ->
            categoryCoverCache[cid]?.takeIf { it.isNotEmpty() }?.let { cid to it }
        }.toMap()
    }

    private suspend fun fetchCategories(url: String): List<SManga> {
        val raw = JSONArray(getJson(url)).toObjects()
        val parsed = raw.mapNotNull { c ->
            val manga = categoryToManga(c) ?: return@mapNotNull null
            Triple(c.optInt("id", -1), c.optInt("count", 0), manga)
        }
        val nonEmptyIds = parsed.mapNotNull { (cid, count, _) ->
            cid.takeIf { it > 0 && count > 0 }
        }.distinct()
        val covers = fetchCategoryCovers(nonEmptyIds)
        return parsed.map { (cid, _, manga) ->
            val cover = covers[cid]
            if (cover != null) manga.copy(coverUrl = cover) else manga
        }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try { fetchCategories(categoriesUrl(page, filter)) }
        catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try { fetchCategories(categoriesUrl(page, filter, query)) }
        catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    /** Slug kategorie z veřejného linku (poslední segment cesty). */
    private fun categorySlug(url: String): String =
        url.trimEnd('/').substringAfterLast('/')

    private fun categoryId(url: String): Int? {
        val slug = categorySlug(url)
        val arr = JSONArray(getJson("$api/categories?slug=${URLEncoder.encode(slug, "UTF-8")}&_fields=id"))
        return arr.optJSONObject(0)?.optInt("id")?.takeIf { it > 0 }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val slug = categorySlug(resolveUrl(manga.url))
            val arr = JSONArray(getJson("$api/categories?slug=${URLEncoder.encode(slug, "UTF-8")}"))
            val c = arr.optJSONObject(0) ?: return@withContext manga
            manga.copy(
                title = Jsoup.parse(c.optString("name")).text().trim().ifBlank { manga.title },
                description = Jsoup.parse(c.optString("description")).text().trim().ifBlank { manga.description },
                contentType = "NOVEL",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private fun resolveUrl(url: String): String =
        if (url.startsWith("http")) url else root + if (url.startsWith("/")) url else "/$url"

    private fun isoDate(s: String): Long = try {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.parse(s)?.time ?: 0L
    } catch (e: Exception) { e.rethrowIfControl(); 0L }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val catId = categoryId(resolveUrl(manga.url)) ?: return@withContext emptyList()
            // WP REST: krátká stránka (<100) = konec; strop 50 stránek (5000 kapitol).
            // Číslo kapitoly jako fallback závisí na pozici - přečísluje se po složení.
            val raw = fetchPagesBatched(maxPages = 50) { page ->
                val url = "$api/posts?categories=$catId&per_page=100&page=$page" +
                    "&orderby=date&order=asc&_fields=id,date,link,slug,title"
                val posts = JSONArray(getJson(url)).toObjects()
                val items = posts.mapNotNull { p ->
                    val link = p.optString("link").ifBlank { null } ?: return@mapNotNull null
                    val title = Jsoup.parse(p.optJSONObject("title")?.optString("rendered") ?: "")
                        .text().trim().ifBlank { p.optString("slug") }
                    Triple(link, title, isoDate(p.optString("date")))
                }
                PageBatch(items, isLast = posts.size < 100)
            }
            val chapters = raw.mapIndexed { i, (link, title, date) ->
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = link,
                    name = title,
                    chapterNumber = Regex("[\\d.,]+").find(title)?.value?.replace(',', '.')?.toFloatOrNull()
                        ?: (i + 1).toFloat(),
                    dateUpload = date,
                )
            }
            // Kontrakt MangaSource = seřazené od nejnovější; API čerpá chronologicky (asc).
            chapters.asReversed()
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            // chapter.url je permalink příspěvku - post najdeme přes ?slug=.
            val slug = chapter.url.trimEnd('/').substringAfterLast('/')
            val arr = JSONArray(getJson("$api/posts?slug=${URLEncoder.encode(slug, "UTF-8")}&_fields=content"))
            val html = arr.optJSONObject(0)?.optJSONObject("content")?.optString("rendered") ?: ""
            if (html.isBlank()) return@withContext emptyList()
            val doc = Jsoup.parse(html)
            doc.select("script, style, iframe, ins, .pc-adv, .adsbygoogle, form, .sharedaddy").remove()
            val text = doc.body()?.novelText() ?: doc.novelText()
            if (text.isBlank()) emptyList() else listOf(Page(0, text, "novel://text"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
