package com.haise.jiyu.source.nihonkuni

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
 * Detail stránka schovává hlavní <h1> titul za base64 "data-enc" atribut
 * (jednoduchý anti-scraping trik), proto se titul bere ze seznamu
 * (a.manga-title) a na detailu se nepřepisuje. Obrázky nevyžadují Referer
 * (`referrerpolicy="no-referrer"` přímo na <img> tagu na zdrojovém webu).
 */
@Singleton
class NihonKuniSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "nihonkuni"
    override val name = "NihonKuni (Raw)"
    override val language = "ja"
    override val homepageUrl get() = base
    private val base = "https://nihonkuni.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun normalizeHref(href: String) = if (href.startsWith("/")) href else "/$href"

    private fun parseList(html: String): List<SManga> {
        val doc = Jsoup.parse(html)
        return doc.select("div.manga-card").mapNotNull { card ->
            val titleLink = card.selectFirst("a.manga-title") ?: return@mapNotNull null
            val href = normalizeHref(titleLink.attr("href"))
            val title = titleLink.text().trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val style = card.selectFirst("a.manga-cover")?.attr("style").orEmpty()
            // U casti titulu web sam vygeneruje HTML s chybejici uzavirajici uvozovkou
            // (overeno zive - cca 2/30 na strance), coz prohlizec/Jsoup uzavre atribut
            // driv nez cekana ')' - URL obrazku uz je ale v tu chvili kompletni, jen
            // bez uzaviraciho apostrofu. Regex ho proto nevyzaduje.
            val cover = Regex("""url\('([^'"]+)""").find(style)?.groupValues?.get(1)
            SManga(sourceId = id, url = href, title = title, coverUrl = cover)
        }
    }

    // "/manga-list-genre-{slug}.html" archiv pouziva stejne "div.manga-card" karty
    // jako "/manga-list.html" - overeno zive (odlisne tituly pro "action" vs "romance").
    // Archiv nema vlastni razeni (sort= zde nema vliv), takze pouzivame jen filter.genres.first().
    override val supportsTagFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/manga-list.html"))
            val tags = doc.select("a.genre-item[href]").mapNotNull { a ->
                val href = a.attr("href")
                val slug = Regex("""manga-list-genre-([a-z0-9-]+)\.html""").find(href)?.groupValues?.get(1)?.ifBlank { null }
                    ?: return@mapNotNull null
                val label = a.text().trim().ifBlank { null } ?: return@mapNotNull null
                FilterTag(id = slug, label = label)
            }.distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val genre = filter.genres.firstOrNull()
        if (genre != null) {
            return@withContext try { parseList(get("$base/manga-list-genre-$genre.html?page=$page")) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        val sort = if (filter.sortBy == "latest") "last_update" else "views"
        try { parseList(get("$base/manga-list.html?sort=$sort&page=$page")) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val genre = filter.genres.firstOrNull()
        if (genre != null) {
            return@withContext try { parseList(get("$base/manga-list-genre-$genre.html?page=$page")) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            parseList(get("$base/manga-list.html?name=$q&page=$page"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun fieldValue(doc: org.jsoup.nodes.Document, label: String) =
        doc.selectFirst("div.info-field-label:contains($label)")
            ?.nextElementSibling()
            ?.takeIf { it.hasClass("info-field-value") }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            val statusText = fieldValue(doc, "Status")?.text()?.trim()
            manga.copy(
                description = doc.selectFirst("meta[property=og:description]")?.attr("content")?.ifBlank { null },
                author = fieldValue(doc, "Author(s)")?.selectFirst("a")?.text()?.trim(),
                genres = fieldValue(doc, "Genre(s)")?.select("a")?.map { it.text() } ?: emptyList(),
                status = when {
                    statusText == null -> null
                    statusText.contains("going", ignoreCase = true) -> "Ongoing"
                    statusText.contains("complet", ignoreCase = true) -> "Completed"
                    else -> statusText
                },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            val links = doc.select("div.chapters-list-wrapper a[href]")
            links.mapIndexedNotNull { i, a ->
                val href = normalizeHref(a.attr("href"))
                val text = a.selectFirst(".chapter-name")?.text()?.trim()
                    ?: a.text().trim().takeIf { it.isNotBlank() }
                    ?: return@mapIndexedNotNull null
                val num = Regex("""chapter-(\d+(?:\.\d+)?)""").find(href)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: (links.size - i).toFloat()
                SChapter(sourceId = id, mangaUrl = manga.url, url = href, name = text, chapterNumber = num, dateUpload = 0L)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, chapter.url)))
            doc.select("img.chapter-img[src]").mapIndexedNotNull { i, img ->
                val url = img.attr("src").takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                Page(i, url, url)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
