package com.haise.jiyu.source.mangak

import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.resolveSourceUrl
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
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * mangak.io je Next.js aplikace, ktera na kazde strance (listing, detail,
 * cetba) embeduje kompletni server-rendered props do `<script
 * id="__NEXT_DATA__">` jako JSON - misto scrapovani HTML se proto parsuje
 * primo tenhle blok (props.pageProps.{initialItems|ssrItems|initialManga|
 * initialChapter}). Poznamka: `initialManga.chapters` je u velmi dlouhych
 * serii (50+ kapitol) oriznuty na poslednich 50 - skutecny endpoint pro
 * dotazeni starsich kapitol se nepodarilo najit (neni v zadnem staticky
 * nactenem JS chunku), takze u takovych serii chybi nejstarsi kapitoly.
 */
@Singleton
class MangaKSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "mangak"
    override val name = "MangaK"
    override val homepageUrl get() = base
    override val supportsChapterComments: Boolean get() = true
    private val base = "https://mangak.io"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", base)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun pageProps(html: String): JSONObject {
        val raw = Jsoup.parse(html).selectFirst("script#__NEXT_DATA__")?.data() ?: return JSONObject()
        return JSONObject(raw).optJSONObject("props")?.optJSONObject("pageProps") ?: JSONObject()
    }

    private fun itemToSManga(o: JSONObject) = SManga(
        sourceId = id,
        url = o.optString("url"),
        title = o.optString("name"),
        coverUrl = o.optString("cover").takeIf { it.isNotBlank() },
    )

    // Overeno zive: "/filters" je Next.js route, jejiz __NEXT_DATA__.props.pageProps
    // obsahuje "initialGenres" - pole {id, name, slug, url, titles_count} (72 zaznamu).
    // Kazdy zaznam ma vlastni archivni cestu "/genres/{slug}" (pageProps klic "items",
    // stejny tvar jako u /latest), ktera podporuje strankovani "?page=N" - zivym
    // porovnanim potvrzeno, ze vysledky /genres/action se od /latest lisi uz od
    // druhe polozky. Kombinace vice zanru najednou v URL neni podporovana (jedna
    // cesta = jeden slug), takze pri vice vybranych se pouzije jen prvni.
    override val supportsTagFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val genres = pageProps(get("$base/filters")).optJSONArray("initialGenres") ?: return@withContext emptyList()
            val tags = (0 until genres.length()).mapNotNull { i ->
                val g = genres.getJSONObject(i)
                val slug = g.optString("slug").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = g.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                FilterTag(id = slug, label = name)
            }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (filter.genres.isNotEmpty()) {
                val items = pageProps(get("$base/genres/${filter.genres.first()}?page=$page")).optJSONArray("items")
                    ?: return@withContext emptyList()
                return@withContext (0 until items.length()).map { itemToSManga(items.getJSONObject(it)) }
            }
            // "/latest" je samostatna Next.js route s jinym klicem v pageProps ("items",
            // ne "initialItems") - overeno zive, vraci odlisne tituly nez /ranking.
            val (url, key) = if (filter.sortBy == "latest") "$base/latest?page=$page" to "items"
                              else "$base/ranking?page=$page" to "initialItems"
            val items = pageProps(get(url)).optJSONArray(key) ?: return@withContext emptyList()
            (0 until items.length()).map { itemToSManga(items.getJSONObject(it)) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) return@withContext getPopular(page, filter)
        if (query.isBlank()) return@withContext getPopular(page, filter)
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val items = pageProps(get("$base/search?q=$q&page=$page")).optJSONArray("ssrItems") ?: return@withContext emptyList()
            (0 until items.length()).map { itemToSManga(items.getJSONObject(it)) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val m = pageProps(get(resolveSourceUrl(base, manga.url))).optJSONObject("initialManga") ?: return@withContext manga
            val genres = m.optJSONArray("genres")?.let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it).optString("name") }.filter { it.isNotBlank() }
            } ?: emptyList()
            val author = m.optJSONArray("authors")?.let { arr ->
                if (arr.length() > 0) arr.getJSONObject(0).optString("name").takeIf { it.isNotBlank() } else null
            }
            manga.copy(
                title = m.optString("name").takeIf { it.isNotBlank() } ?: manga.title,
                coverUrl = m.optString("cover").takeIf { it.isNotBlank() } ?: manga.coverUrl,
                description = m.optString("summary").takeIf { it.isNotBlank() },
                genres = genres,
                author = author,
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val chapters = pageProps(get(resolveSourceUrl(base, manga.url))).optJSONObject("initialManga")?.optJSONArray("chapters")
                ?: return@withContext emptyList()
            (0 until chapters.length()).map { i ->
                val c = chapters.getJSONObject(i)
                val chapName = c.optString("name")
                val num = Regex("""(\d+(?:\.\d+)?)""").find(chapName)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: (chapters.length() - i).toFloat()
                SChapter(sourceId = id, mangaUrl = manga.url, url = c.optString("url"),
                    name = chapName.ifBlank { "Chapter $num" }, chapterNumber = num, dateUpload = 0L)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun extractPageUrls(initialChapter: JSONObject): List<String> {
        // Live 2026-12-23: Next.js reader migrated initialChapter.images ([String])
        // to initialChapter.pages ([{url, width, height}]). Keep images fallback for
        // legacy payloads.
        val arr = initialChapter.optJSONArray("pages")?.takeIf { it.length() > 0 }
            ?: initialChapter.optJSONArray("images")
            ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val raw = arr.optJSONObject(i)?.optString("url") ?: arr.optString(i)
            absoluteMediaUrl(base, raw)
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val ic = pageProps(get(resolveSourceUrl(base, chapter.url))).optJSONObject("initialChapter")
                ?: return@withContext emptyList()
            extractPageUrls(ic).mapIndexed { i, u -> Page(i, u, u) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getChapterComments(chapter: SChapter): List<com.haise.jiyu.source.comments.ChapterComment> =
        withContext(Dispatchers.IO) {
            try {
                val ic = pageProps(get(resolveSourceUrl(base, chapter.url))).optJSONObject("initialChapter") ?: return@withContext emptyList()
                com.haise.jiyu.source.comments.parseMangaReaderJsonComments(ic)
            } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
}
