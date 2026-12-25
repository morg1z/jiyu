package com.haise.jiyu.source.astratoons

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.LinkedPage
import com.haise.jiyu.source.fetchLinkedPages
import com.haise.jiyu.source.highestLinkedPage
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * astratoons.com — brazilská (pt-BR) Django SSR aplikace (redesign z dřívějšího
 * Laravel `/api/comics` na SSR `/manga/todos/`, Fáze 2 2026-12-15):
 *  - katalog / vyhledávání / žánry: `GET /manga/todos/?page=N&q=...&genero=...`
 *    (karty `article.group.min-w-0` s `a[href][title]` + `img`)
 *  - detail: `GET /{slug}/` (zpětná normalizace starých `/comics/{slug}` URL z knihovny),
 *    kapitoly `a[href*=/capitulo/]`
 *  - čtečka: `GET /manga/{slug}/capitulo/{num}/` → přímé `div[data-paginas] img[src]`
 *    (`/manga/cdn/...`, 302 → R2 `200/image/webp`).
 */
@Singleton
class AstraToonsSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "astratoons"
    override val name = "AstraToons"
    override val language = "pt"
    override val supportsSortOrder: Boolean get() = false
    override val supportsTagFilter: Boolean get() = true
    override val supportsMultiSelectFilters: Boolean get() = true
    override val homepageUrl get() = base
    private val base = "https://astratoons.com"

    private val tagListCache = TagListCache()

    private fun normalizeMangaUrl(url: String): String {
        val clean = url.trim()
        val withLegacyFixed = clean
            .replace("$base/comics/", "$base/")
            .replace(Regex("^/comics/"), "/")
        return resolveSourceUrl(base, withLegacyFixed)
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun parseListing(html: String): List<SManga> {
        val doc = Jsoup.parse(html, base)
        return doc.select("article.group").mapNotNull { card ->
            val a = card.selectFirst("a[href]") ?: return@mapNotNull null
            val href = a.absUrl("href").trim().ifBlank { return@mapNotNull null }
            if (href.contains("/manga/todos")) return@mapNotNull null
            val img = card.selectFirst("img")
            val title = a.attr("title").trim().ifBlank { null }
                ?: card.selectFirst("h2, h3")?.text()?.trim()?.ifBlank { null }
                ?: img?.attr("alt")?.removePrefix("Capa de ")?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val cover = img?.lazySrc()?.let { absoluteMediaUrl(base, it) }
            SManga(
                sourceId = id,
                url = href,
                title = title,
                coverUrl = cover,
                contentType = "MANGA",
            )
        }.distinctBy { it.url }
    }

    private fun catalogUrl(page: Int, query: String?, filter: MangaFilter): String {
        val params = mutableListOf<String>()
        if (page > 1) params += "page=$page"
        query?.trim()?.takeIf { it.isNotBlank() }?.let { params += "q=${URLEncoder.encode(it, "UTF-8")}" }
        filter.genres.forEach { g -> params += "genero=${URLEncoder.encode(g, "UTF-8")}" }
        return if (params.isEmpty()) "$base/manga/todos/" else "$base/manga/todos/?${params.joinToString("&")}"
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/manga/todos/"), base)
            val tags = doc.select("input[name=genero][value]").mapNotNull { input ->
                val slug = input.attr("value").trim().ifBlank { return@mapNotNull null }
                val label = input.parent()?.takeIf { it.tagName() == "label" }?.text()?.trim()?.ifBlank { null }
                    ?: input.nextElementSibling()?.text()?.trim()?.ifBlank { null }
                    ?: slug.split('-').joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.getDefault()) } }
                FilterTag(id = slug, label = label)
            }.distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseListing(get(catalogUrl(page, null, filter)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext getPopular(page, filter)
        try {
            parseListing(get(catalogUrl(page, query, filter)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val url = normalizeMangaUrl(manga.url)
            val doc = Jsoup.parse(get(url), url)
            val genres = doc.select("a[href*='genero=']")
                .map { it.text().trim() }
                .filter { it.isNotBlank() && it.length < 40 }
                .distinct()
            val description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()?.ifBlank { null }
                ?: doc.selectFirst("p.whitespace-pre-line, div.sinopse p")?.text()?.trim()?.ifBlank { null }
            val cover = doc.selectFirst("img[alt^='Capa de']")?.lazySrc()?.let { absoluteMediaUrl(base, it) }
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title,
                coverUrl = manga.coverUrl ?: cover,
                description = description ?: manga.description,
                genres = genres.ifEmpty { manga.genres },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private val chapterNumRegex = Regex("""/capitulo/([\d.]+)""")

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val url = normalizeMangaUrl(manga.url)
            // 25 kapitol na stránku, zbytek na ?page=N.
            fetchLinkedPages { page ->
                val doc = Jsoup.parse(get(if (page == 1) url else "$url?page=$page"), url)
                LinkedPage(doc.select("a[href*=/capitulo/]"), doc.highestLinkedPage("#capitulos nav a[href*=page=]") ?: 1)
            }.mapNotNull { a ->
                val href = a.absUrl("href").trim().ifBlank { return@mapNotNull null }
                val num = chapterNumRegex.find(href)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: return@mapNotNull null
                val numLabel = if (num == num.toLong().toFloat()) num.toLong().toString() else num.toString()
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = href,
                    name = "Capítulo $numLabel",
                    chapterNumber = num,
                    dateUpload = 0L,
                )
            }.distinctBy { it.chapterNumber }.sortedByDescending { it.chapterNumber }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val url = resolveSourceUrl(base, chapter.url)
            val doc = Jsoup.parse(get(url), url)
            val imgs = doc.select("div[data-paginas] img[src], section[data-capitulo] img[src*=/manga/cdn/]")
                .mapNotNull { img ->
                    img.lazySrc()?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                        ?.let { absoluteMediaUrl(base, it) }
                }
                .distinct()
            if (imgs.isEmpty()) {
                throw SourceParseException("Stránky kapitoly nenalezeny na astratoons.com ($url)")
            }
            imgs.mapIndexed { i, imgUrl -> Page(i, imgUrl, imgUrl) }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }
}
