package com.haise.jiyu.source.novelfull

import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton
import com.haise.jiyu.util.novelText

@Singleton
class NovelFullSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "novelfull"
    override val name = "NovelFull"
    override val contentType = "NOVEL"
    override val homepageUrl get() = base
    private val base = "https://novelfull.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // Sidebar dropdown na homepage ("ul.dropdown-menu a[href^=/genre/]") uvadi
    // kompletni seznam zanru webu - href uz obsahuje presne zakodovany slug
    // (napr. "Gender+Bender", "Slice+of+Life"), ktery jde primo pouzit v ceste
    // "/genre/{slug}" - overeno zivě, ze /genre/Action a /genre/Comedy vraci
    // odlisne (a od /most-popular odlisne) seznamy.
    private val tagListCache = TagListCache()

    override val supportsTagFilter: Boolean get() = true

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/"))
            val tags = doc.select("a[href^=/genre/]").mapNotNull { a ->
                val slug = a.attr("href").substringAfter("/genre/").ifBlank { return@mapNotNull null }
                val label = a.text().trim().ifBlank { return@mapNotNull null }
                FilterTag(id = slug, label = label)
            }.distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun parseGenreList(doc: Document): List<SManga> =
        doc.select(".list-truyen .row").mapNotNull { row ->
            val link = row.selectFirst("h3.truyen-title a") ?: return@mapNotNull null
            SManga(
                sourceId = id,
                url = link.attr("href"),
                title = link.text().trim(),
                coverUrl = row.selectFirst("img.cover")?.attr("src")?.let {
                    resolveSourceUrl(base, it)
                },
                contentType = "NOVEL",
            )
        }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) {
            return@withContext try { parseGenreList(Jsoup.parse(get("$base/genre/${filter.genres.first()}?page=$page"))) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        try {
            // overeno zive: /latest-release-novel vraci jine poradi nez /most-popular
            val path = if (filter.sortBy == "latest") "latest-release-novel" else "most-popular"
            val doc = Jsoup.parse(get("$base/$path?page=$page"))
            doc.select(".list-truyen .row").mapNotNull { row ->
                val link = row.selectFirst("h3.truyen-title a") ?: return@mapNotNull null
                SManga(
                    sourceId = id,
                    url = link.attr("href"),
                    title = link.text().trim(),
                    coverUrl = row.selectFirst("img.cover")?.attr("src")?.let {
                        resolveSourceUrl(base, it)
                    },
                    contentType = "NOVEL",
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) {
            return@withContext try { parseGenreList(Jsoup.parse(get("$base/genre/${filter.genres.first()}?page=$page"))) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val doc = Jsoup.parse(get("$base/search?keyword=$q&page=$page"))
            doc.select(".list-truyen .row").mapNotNull { row ->
                val link = row.selectFirst("h3.truyen-title a") ?: return@mapNotNull null
                SManga(
                    sourceId = id,
                    url = link.attr("href"),
                    title = link.text().trim(),
                    coverUrl = row.selectFirst("img.cover")?.attr("src")?.let {
                        resolveSourceUrl(base, it)
                    },
                    contentType = "NOVEL",
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            manga.copy(
                title = doc.selectFirst("h3.title")?.text()?.trim() ?: manga.title,
                coverUrl = doc.selectFirst(".book img")?.attr("src")?.let {
                    resolveSourceUrl(base, it)
                } ?: manga.coverUrl,
                description = doc.selectFirst(".desc-text")?.text(),
                author = doc.selectFirst(".info a[href*='author']")?.text(),
                genres = doc.select(".info a[href*='genre']").map { it.text() },
                contentType = "NOVEL",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            // Čísla kapitol se odvozují z pozice v seznamu - dávky stáhneme
            // souběžně jako URL+name a přečíslujeme až po složení v pořadí.
            val raw = fetchPagesBatched(maxPages = 50) { page ->
                val doc = Jsoup.parse(get("$base${manga.url}?page=$page"))
                val items = doc.select("#list-chapter .row li a")
                    .map { a -> a.attr("href") to a.text().trim() }
                PageBatch(items, isLast = items.isEmpty() || doc.selectFirst("li.next a") == null)
            }
            raw.mapIndexed { i, (href, name) ->
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = href,
                    name = name,
                    chapterNumber = (i + 1).toFloat(),
                    dateUpload = 0L,
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, chapter.url)))
            doc.select("#chapter-content script, #chapter-content .ads-holder").remove()
            val content = doc.selectFirst("#chapter-content")
            val text = content?.novelText()?.ifBlank { content.text().trim() } ?: ""
            if (text.isBlank()) emptyList()
            else listOf(Page(0, text, "novel://text"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
