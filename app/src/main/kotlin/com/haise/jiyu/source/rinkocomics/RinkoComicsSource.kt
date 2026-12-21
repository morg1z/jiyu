package com.haise.jiyu.source.rinkocomics

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.PageBatch
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.fetchPagesBatched
import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.normalizeContentType
import com.haise.jiyu.util.parseChapterDate
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * rinkocomics.com - WordPress motiv "ComicWorld" (`ui-v2` Tailwind redesign, Fáze 2 2026-12-15):
 *  - katalog: `/comic/` (+ `/comic/page/N/?post_type=comic&s=...&genres[]=...`), karty `li a[href*=/comic/]`
 *    (fallback na starší `article.ac-card`)
 *  - detail: `h1`, `#cwSynopsis`, žánry `a[href*=genres]`, kapitoly `a.chapter-item[href]` + AJAX
 *    `admin-ajax.php` (`action=load_more_chapters`, `ui=v2`, nonce z `comicworld_ajax`)
 *  - čtečka: `<script id="cwPages">` nese Base64 payload s 16-bajtovým XOR klíčem na začátku,
 *    který dekóduje JSON pole přímých CDN URL (`cdn.rinkocomics.com`, ověřeno 200/image/webp).
 */
@Singleton
class RinkoComicsSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "rinkocomics"
    override val name = "Rinko Comics"
    override val supportsSortOrder: Boolean get() = false
    override val homepageUrl get() = base
    private val base = "https://rinkocomics.com"

    override val supportsTagFilter: Boolean get() = true
    override val supportsMultiSelectFilters: Boolean get() = true

    private val tagListCache = TagListCache()

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/comic/"))
            val tags = doc.select("input[name='genres[]'][value], input.ac-genre-checkbox[value]").mapNotNull { input ->
                val slug = input.attr("value").trim().ifBlank { return@mapNotNull null }
                val label = input.parent()?.takeIf { it.tagName() == "label" }?.text()?.trim()?.ifBlank { null }
                    ?: input.nextElementSibling()?.text()?.trim()?.ifBlank { null }
                    ?: input.nextElementSibling()?.nextElementSibling()?.text()?.trim()?.ifBlank { null }
                    ?: slug.split('-').joinToString(" ") { w -> w.replaceFirstChar { it.titlecase(Locale.ENGLISH) } }
                FilterTag(id = slug, label = label)
            }.distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun catalogUrl(page: Int, query: String, genres: List<String>): String {
        val path = if (page > 1) "$base/comic/page/$page/" else "$base/comic/"
        val params = mutableListOf("post_type=comic")
        if (query.isNotBlank()) params += "s=" + URLEncoder.encode(query, "UTF-8")
        genres.forEach { params += "genres%5B%5D=" + URLEncoder.encode(it, "UTF-8") }
        return "$path?" + params.joinToString("&")
    }

    private fun parseList(html: String): List<SManga> {
        val doc = Jsoup.parse(html, base)
        // Nový Tailwind ui-v2 grid: <li class="min-w-0"><a href=".../comic/{slug}/">...<img class="...wp-post-image"><span class="line-clamp-2 ...">Title</span></a></li>
        val v2Cards = doc.select("li a[href*=/comic/]").mapNotNull { a ->
            val href = a.absUrl("href").trim()
            if (!href.contains("/comic/") || href.trimEnd('/').endsWith("/comic") || href.contains("/feed")) {
                return@mapNotNull null
            }
            val img = a.selectFirst("img") ?: return@mapNotNull null
            val title = a.selectFirst("span.line-clamp-2, h2, h3")?.text()?.trim()?.ifBlank { null }
                ?: img.attr("alt").trim().ifBlank { null }
                ?: return@mapNotNull null
            val cover = img.lazySrc()?.let { absoluteMediaUrl(base, it) }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = "MANHWA")
        }.distinctBy { it.url }

        if (v2Cards.isNotEmpty()) return v2Cards

        // Fallback na starší article.ac-card šablonu
        return doc.select("article.ac-card").mapNotNull { card ->
            val href = card.selectFirst("a.ac-thumb")?.absUrl("href")?.ifBlank { null }
                ?: return@mapNotNull null
            val title = card.selectFirst("h2.ac-title a")?.text()?.trim()?.ifBlank { null }
                ?: return@mapNotNull null
            val cover = card.selectFirst("img")?.lazySrc()?.let { absoluteMediaUrl(base, it) }
            val genres = card.select("div.ac-genres a").map { it.text().trim() }.filter { it.isNotBlank() }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover, genres = genres, contentType = "MANHWA")
        }.distinctBy { it.url }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseList(get(catalogUrl(page, "", filter.genres)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            parseList(get(catalogUrl(page, query, filter.genres)))
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun statValue(doc: Document, label: String): String? =
        doc.select("span, dt").firstOrNull { it.text().trim().trimEnd(':').equals(label, ignoreCase = true) }
            ?.nextElementSibling()?.text()?.trim()?.ifBlank { null }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val url = resolveSourceUrl(base, manga.url)
            val doc = Jsoup.parse(get(url), url)
            val typeText = doc.select("div.comic-graph span, a[href*='type=']").map { it.text().trim() }
                .firstOrNull { it.equals("Manga", true) || it.equals("Manhwa", true) || it.equals("Manhua", true) || it.equals("Novel", true) }
            val genres = doc.select("a[href*='genres'], div.comic-genres .genres .genre")
                .map { it.text().trim() }
                .filter { it.isNotBlank() && it.length < 40 }
                .distinct()
            val description = doc.selectFirst("#cwSynopsis, div.comic-synopsis")?.text()?.trim()?.ifBlank { null }
                ?: doc.selectFirst("meta[name='description']")?.attr("content")?.trim()?.ifBlank { null }
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title,
                description = description ?: manga.description,
                genres = genres.ifEmpty { manga.genres },
                status = statValue(doc, "Status")?.lowercase() ?: manga.status,
                contentType = normalizeContentType(typeText, default = "MANHWA"),
                alternateTitles = doc.select("span.alt-title").map { it.text().trim() }.filter { it.isNotBlank() },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private fun chapterFromLegacyElement(el: Element, mangaUrl: String): SChapter? {
        val permalink = el.attr("data-permalink").trim().ifBlank { return null }
        val title = el.attr("data-title").trim().ifBlank { null } ?: "Chapter"
        val num = Regex("""chapter-([\d.]+)/?$""").find(permalink)?.groupValues?.get(1)?.toFloatOrNull()
            ?: return null
        return SChapter(sourceId = id, mangaUrl = mangaUrl, url = permalink, name = title, chapterNumber = num, dateUpload = 0L)
    }

    private fun chapterFromV2Link(a: Element, mangaUrl: String): SChapter? {
        val href = a.absUrl("href").trim().ifBlank { a.attr("href").trim() }.ifBlank { return null }
        if (!href.contains("/chapter/")) return null
        val num = Regex("""chapter-([\d.]+)/?$""", RegexOption.IGNORE_CASE).find(href)?.groupValues?.get(1)?.toFloatOrNull()
            ?: Regex("""Chapter\s+([\d.]+)""", RegexOption.IGNORE_CASE).find(a.text())?.groupValues?.get(1)?.toFloatOrNull()
            ?: return null
        val title = a.selectFirst("span.font-semibold")?.text()?.trim()?.ifBlank { null }
            ?: "Chapter ${if (num == num.toLong().toFloat()) num.toLong() else num}"
        val dateRaw = a.selectFirst("span.text-subtle")?.text()?.substringBefore('·')?.trim()
        return SChapter(
            sourceId = id,
            mangaUrl = mangaUrl,
            url = href,
            name = title,
            chapterNumber = num,
            dateUpload = parseChapterDate(dateRaw),
        )
    }

    private fun nonceOf(html: String): String? =
        Regex("""comicworld_ajax\s*=\s*\{[^}]*"nonce"\s*:\s*"([a-f0-9]+)"""").find(html)?.groupValues?.get(1)

    private fun loadMoreChapters(nonce: String, comicId: String, offset: Int, uiV2: Boolean): String {
        val body = FormBody.Builder()
            .add("action", "load_more_chapters")
            .add("nonce", nonce)
            .add("comic_id", comicId)
            .add("offset", offset.toString())
            .apply { if (uiV2) add("ui", "v2") }
            .build()
        val req = Request.Builder().url("$base/wp-admin/admin-ajax.php")
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/")
            .post(body)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow("$base/wp-admin/admin-ajax.php") }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val url = resolveSourceUrl(base, manga.url)
            val html = get(url)
            val doc = Jsoup.parse(html, url)
            val chapters = mutableListOf<SChapter>()

            val v2Links = doc.select("a.chapter-item[href]")
            val isV2 = v2Links.isNotEmpty() || doc.body().hasClass("ui-v2")
            if (v2Links.isNotEmpty()) {
                v2Links.forEach { a -> chapterFromV2Link(a, manga.url)?.let { chapters += it } }
            } else {
                doc.select("li.chapter[data-permalink]").forEach { el ->
                    chapterFromLegacyElement(el, manga.url)?.let { chapters += it }
                }
            }

            val moreBtn = doc.selectFirst("#loadMoreChaptersBtn, button[data-offset][data-comic-id]")
            val comicId = moreBtn?.attr("data-comic-id")?.ifBlank { null }
            val startOffset = moreBtn?.attr("data-offset")?.toIntOrNull() ?: chapters.size.coerceAtLeast(10)
            val nonce = nonceOf(html)
            if (comicId != null && nonce != null) {
                val step = startOffset.coerceIn(10, 50)
                chapters += fetchPagesBatched(firstPage = 0, maxPages = 100) { idx ->
                    val json = JSONObject(loadMoreChapters(nonce, comicId, startOffset + idx * step, isV2))
                    val fragment = json.optJSONObject("data")?.optString("html").orEmpty()
                    val items = if (!json.optBoolean("success") || fragment.isBlank()) {
                        emptyList()
                    } else {
                        val fragDoc = Jsoup.parse(fragment, base)
                        val v2 = fragDoc.select("a.chapter-item[href]").mapNotNull { chapterFromV2Link(it, manga.url) }
                        v2.ifEmpty {
                            fragDoc.select("li.chapter[data-permalink]").mapNotNull { chapterFromLegacyElement(it, manga.url) }
                        }
                    }
                    PageBatch(items, isLast = items.isEmpty())
                }
            }
            chapters.distinctBy { it.chapterNumber }.sortedByDescending { it.chapterNumber }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    internal fun decodeCwPages(encoded: String): List<String> {
        val raw = encoded.trim().decodeBase64()?.toByteArray() ?: return emptyList()
        if (raw.size <= 16) return emptyList()
        val out = ByteArray(raw.size - 16)
        for (i in out.indices) {
            out[i] = (raw[i + 16].toInt() xor raw[i % 16].toInt()).toByte()
        }
        val arr = JSONArray(String(out, Charsets.UTF_8))
        return (0 until arr.length()).mapNotNull { i ->
            arr.optString(i).trim().takeIf { it.startsWith("http") }
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val url = resolveSourceUrl(base, chapter.url)
            val doc = Jsoup.parse(get(url), url)
            val cwEl = doc.selectFirst("#cwPages")
            if (cwEl != null) {
                val urls = decodeCwPages(cwEl.data().ifBlank { cwEl.text() })
                if (urls.isNotEmpty()) {
                    return@withContext urls.mapIndexed { i, imgUrl -> Page(i, imgUrl, imgUrl) }
                }
            }
            val legacy = doc.select("img.chapter-image[data-src], img.chapter-image[src]").mapIndexedNotNull { i, img ->
                val src = img.lazySrc()?.trim()?.takeIf { it.startsWith("http") } ?: return@mapIndexedNotNull null
                Page(i, src, src)
            }
            if (legacy.isEmpty()) {
                throw SourceParseException("Stránky kapitoly nenalezeny nebo je kapitola zamčená ($url)")
            }
            legacy
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }
}
