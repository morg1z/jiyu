package com.haise.jiyu.source.mangapill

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
import org.jsoup.Jsoup
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Obrázky se servírují z cdn.readdetectiveconan.com a vyžadují Referer:
 * mangapill.com (403 bez něj) - viz hotlinkReferers v AppModule.kt.
 */
@Singleton
class MangapillSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "mangapill"
    override val name = "Mangapill"
    override val homepageUrl get() = base
    private val base = "https://mangapill.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun parseList(html: String): List<SManga> {
        val doc = Jsoup.parse(html)
        val covers = doc.select("a.relative.block[href^=/manga/]")
            .associate { it.attr("href") to it.selectFirst("img")?.attr("data-src") }
        return doc.select("a.mb-2[href^=/manga/]").mapNotNull { titleLink ->
            val href = titleLink.attr("href")
            val title = titleLink.selectFirst("div")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            SManga(sourceId = id, url = href, title = title, coverUrl = covers[href])
        }
    }

    // Hodnoty <option> ze /search formulare (overeno zive): publishing,
    // finished, "on hiatus", discontinued, "not yet published". Appka nabizi
    // jen ongoing/completed/hiatus.
    private fun statusParam(status: String?): String = when (status) {
        "ongoing" -> "publishing"
        "completed" -> "finished"
        "hiatus" -> "on+hiatus"
        else -> ""
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        // Genre/status filtr (/search) ma prednost pred specialnim "latest" pruchodem
        // pres /mangas/new, ktery zadny filtr nepodporuje.
        if (filter.genres.isNotEmpty() || filter.status != null) {
            val genreParams = filter.genres.joinToString("") { "&genre=${URLEncoder.encode(it, "UTF-8")}" }
            return@withContext try {
                parseList(get("$base/search?q=&type=manga&status=${statusParam(filter.status)}&page=$page$genreParams"))
            } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        // overeno zive: /mangas/new (nove pridane tituly) je razeni odlisne od
        // /search (razeno dle ID vzestupne = zavedena/popularni dila); /mangas/new
        // nema strankovani (vzdy stejnych 50 polozek, overeno zive page=1 vs page=2).
        if (filter.sortBy == "latest") {
            if (page > 1) return@withContext emptyList()
            try { parseList(get("$base/mangas/new")) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        } else {
            try { parseList(get("$base/search?q=&type=manga&status=&page=$page")) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val genreParams = filter.genres.joinToString("") { "&genre=${URLEncoder.encode(it, "UTF-8")}" }
            parseList(get("$base/search?q=$q&status=${statusParam(filter.status)}&page=$page$genreParams"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // ─── Filtrování podle žánru ─────────────────────────────────────────────
    // /search stranka ma checkbox filtr <input name="genre" value="Action">
    // (madara-nezavisly, vlastni tailwind sablona) - overeno zive (46 zanru,
    // filtrovane vysledky pro Isekai prokazatelne odlisne od vychoziho vypisu).

    override val supportsTagFilter: Boolean get() = true

    // /search?status= aplikuje filtr server-side (overeno zive: publishing vs
    // finished vraci odlisne vysledky).
    override val supportsStatusFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/search"))
            val tags = doc.select("input[name=genre]").mapNotNull { input ->
                val value = input.attr("value").trim().ifBlank { null } ?: return@mapNotNull null
                val label = input.parent()?.text()?.trim()?.ifBlank { null } ?: value
                FilterTag(id = value, label = label)
            }.distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            val statusText = doc.selectFirst("label:contains(Status)")?.nextElementSibling()?.text()?.trim()
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim() ?: manga.title,
                description = doc.selectFirst("p.text-sm")?.text()?.trim(),
                genres = doc.select("a[href^=/search?genre=]").map { it.text() },
                status = when {
                    statusText?.contains("publish", ignoreCase = true) == true -> "Ongoing"
                    statusText?.contains("finish", ignoreCase = true) == true -> "Completed"
                    else -> statusText
                },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            val links = doc.select("a[href^=/chapters/]")
            links.mapIndexedNotNull { i, a ->
                val href = a.attr("href")
                val text = a.text().trim()
                val num = Regex("""Chapter\s+([\d.]+)""", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: (links.size - i).toFloat()
                SChapter(sourceId = id, mangaUrl = manga.url, url = href, name = text.ifBlank { "Chapter $num" },
                    chapterNumber = num, dateUpload = 0L)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, chapter.url)))
            doc.select("img.js-page[data-src]").mapIndexedNotNull { i, img ->
                val url = img.attr("data-src").takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                Page(i, url, url)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
