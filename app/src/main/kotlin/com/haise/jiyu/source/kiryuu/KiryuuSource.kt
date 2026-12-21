package com.haise.jiyu.source.kiryuu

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
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Kiryuu (indonéský portál manga/manhwa/manhua, "5000+ judul"). Domény kiryuu.id/.co/.io
 * jsou jen anti-adblock "brána" (stejny obsah na vsech - jen JS tlacitko pro pokracovani,
 * zadny skutecny obsah ve staticky stazenem HTML) s odkazem na aktualni "zrcadlo" pres
 * `/domain` stranku - overeno zive, aktualni je `v7.kiryuu.to` (WordPress, vlastni motiv,
 * NE Madara - "wp-manga"/"page-item-detail" chybi). Doména se muze v budoucnu zmenit na
 * v8/v9 apod. (typicky vzorec pro indonesky manga web pod tlakem blokovani).
 *
 * Detail mangy je cisty `<script type="application/ld+json">` typu `["Book","ComicSeries"]`
 * (Yoast) - normalni nezanorene JSON, zadne RSC escapovani. Seznam kapitol je
 * `div#chapter-list div[data-chapter-number] > a[href]` (cislo primo v atributu).
 * Stranky kapitoly jsou na `yuucdn.com/wp-content/uploads/imgsc/...` (obrazkovy CDN),
 * nazvy souboru nejsou zero-padded ("1.jpg", "10.jpg", ...) - potreba numericke
 * (ne textove) razeni.
 */
@Singleton
class KiryuuSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "kiryuu"
    override val name = "Kiryuu"
    override val language = "id" // indonesky scanlation web (overeno zive)
    override val homepageUrl get() = base
    // Doména přesunuta z v7.kiryuu.to na v8.kiryuu.to (Fáze 2, 2026-12-15);
    // normalizeUrl přepisuje uložené v7/starší URL z knihovny na aktuální base.
    private val base = "https://v8.kiryuu.to"

    private val legacyHostRegex = Regex("""^https?://v\d+\.kiryuu\.to(?=/|$)""", RegexOption.IGNORE_CASE)

    private fun normalizeUrl(url: String): String = when {
        url.startsWith("/") -> "$base$url"
        legacyHostRegex.containsMatchIn(url) -> legacyHostRegex.replace(url, base)
        else -> url
    }

    // "/manga/" ma vlastni (ne-Madara) JS filtr formular s hidden inputem
    // "the_genre" naplnovanym z <ul id="genre-selector"> (151 polozek, hodnota
    // v atributu "value" <li>, label v "data-show" jeho <a>). Query parametr
    // "?the_genre=slug" funguje i staticky bez JS (overeno zive - bogus slug
    // vrati skoro prazdny vypis, platny slug jinou sadu titulu nez bez filtru;
    // pro srovnani "?genre=slug" misto toho vraci 404 - spatny parametr).
    // Kombinuje se i s "search_term" (overeno zive - prusecik obou filtru).
    override val supportsTagFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/manga/"))
            val tags = doc.select("ul#genre-selector li[value]").mapNotNull { li ->
                val value = li.attr("value").ifBlank { return@mapNotNull null }
                val label = li.selectFirst("a")?.attr("data-show")?.trim()?.ifBlank { null } ?: return@mapNotNull null
                FilterTag(id = value, label = label)
            }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    private fun archiveUrl(page: Int, genre: String?, searchTerm: String?): String {
        val params = listOfNotNull(genre?.let { "the_genre=$it" }, searchTerm?.let { "search_term=$it" })
        val query = if (params.isEmpty()) "" else "?" + params.joinToString("&")
        return if (page <= 1) "$base/manga/$query" else "$base/manga/page/$page/$query"
    }

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    private fun parseList(html: String): List<SManga> {
        val doc = Jsoup.parse(html, base)
        return doc.select("#search-results a[href*=/manga/]").mapNotNull { a ->
            val img = a.selectFirst("img.wp-post-image") ?: return@mapNotNull null
            val href = a.absUrl("href").ifBlank { return@mapNotNull null }
            val title = img.attr("alt").trim().ifBlank { return@mapNotNull null }
            val cover = img.attr("src").trim().ifBlank { null }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover)
        }.distinctBy { it.url }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val genre = filter.genres.firstOrNull()
        if (genre != null) {
            return@withContext try { parseList(get(archiveUrl(page, genre, null))) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        try {
            // Overeno zive: "/latest/" ma jine (skutecne cerstvejsi) poradi titulu nez
            // archiv "/manga/" uz od prvni polozky. "/latest/" ale nema funkcni dalsi
            // strankovani (/page/N/ i ?page=N vraci bud identicky obsah, nebo presmerovani)
            // - proto pro page>1 vracime prazdny seznam misto duplicit.
            val url = if (filter.sortBy == "latest") {
                if (page > 1) return@withContext emptyList()
                "$base/latest/"
            } else if (page <= 1) "$base/manga/" else "$base/manga/page/$page/"
            parseList(get(url))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val genre = filter.genres.firstOrNull()
        if (genre != null) {
            return@withContext try {
                val q = if (query.isBlank()) null else URLEncoder.encode(query, "UTF-8")
                parseList(get(archiveUrl(page, genre, q)))
            } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        if (query.isBlank()) return@withContext getPopular(page, filter)
        try {
            val q = URLEncoder.encode(query, "UTF-8")
            val url = if (page <= 1) "$base/manga/?search_term=$q" else "$base/manga/page/$page/?search_term=$q"
            parseList(get(url))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun ldJsonHasType(o: JSONObject, type: String): Boolean = when (val t = o.opt("@type")) {
        is String -> t == type
        is JSONArray -> (0 until t.length()).any { t.optString(it) == type }
        else -> false
    }

    private fun extractLdJsonBlocks(html: String): List<String> {
        val marker = "application/ld+json"
        val result = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val mi = html.indexOf(marker, searchFrom)
            if (mi < 0) break
            val s = html.indexOf('>', mi) + 1
            val e = html.indexOf("</script>", s)
            if (s <= 0 || e < 0) break
            result += html.substring(s, e)
            searchFrom = e + 1
        }
        return result
    }

    private fun normalizeStatus(status: String?): String? = when (status?.trim()?.lowercase()) {
        "ongoing" -> "ongoing"
        "completed" -> "completed"
        "hiatus" -> "hiatus"
        "cancelled", "canceled" -> "cancelled"
        else -> status
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val html = get(normalizeUrl(manga.url))
            val series = extractLdJsonBlocks(html)
                .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                .firstOrNull { ldJsonHasType(it, "ComicSeries") } ?: return@withContext manga
            val genres = series.optJSONArray("genre")
                ?.let { arr -> (0 until arr.length()).map { arr.getString(it) } }
                ?.ifEmpty { null } ?: manga.genres
            val description = series.optString("description").ifBlank { null }
                ?.let { Parser.unescapeEntities(it, false) }
            manga.copy(
                title = series.optString("name").ifBlank { manga.title },
                description = description,
                genres = genres,
                author = series.optJSONObject("author")?.optString("name")?.ifBlank { null } ?: manga.author,
                status = normalizeStatus(series.optString("creativeWorkStatus").ifBlank { null }) ?: manga.status,
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val targetUrl = normalizeUrl(manga.url)
            val doc = Jsoup.parse(get(targetUrl), targetUrl)
            doc.select("div#chapter-list div[data-chapter-number] > a[href]").mapNotNull { a ->
                val href = a.absUrl("href").ifBlank { return@mapNotNull null }
                val num = a.parent()?.attr("data-chapter-number")?.toFloatOrNull() ?: return@mapNotNull null
                val name = a.selectFirst("span")?.text()?.trim()?.ifBlank { null } ?: "Chapter $num"
                val dateText = a.selectFirst("time")?.attr("datetime")?.trim()
                SChapter(
                    sourceId = id,
                    mangaUrl = manga.url,
                    url = href,
                    name = name,
                    chapterNumber = num,
                    dateUpload = parseIsoDate(dateText),
                )
            }.distinctBy { it.chapterNumber }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun parseIsoDate(text: String?): Long = com.haise.jiyu.util.parseChapterDate(text)


    private val pageImageRegex = Regex("""https://(?:cdn\.kiryuu\.io|yuucdn\.com)/[^"'\s]+/(\d+)\.(?:jpg|jpeg|png|webp)""")

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val targetUrl = normalizeUrl(chapter.url)
            val html = get(targetUrl)
            val doc = Jsoup.parse(html, targetUrl)
            // Primárně přímý DOM kontejner čtečky (`[data-image-data] img` - funguje pro
            // jakoukoliv CDN doménu vč. cdn.kiryuu.io i yuucdn.com bez bannerových GIFů).
            val domImages = doc.select("[data-image-data] img, section.w-full img[alt*=Page], #readerarea img")
                .mapNotNull { img ->
                    val src = img.attr("data-src").trim().ifBlank { img.attr("src").trim() }
                    src.takeIf { it.startsWith("http") && !it.endsWith(".gif", ignoreCase = true) }
                }
                .distinct()
            if (domImages.isNotEmpty()) {
                return@withContext domImages.mapIndexed { i, url -> Page(i, url, url) }
            }
            pageImageRegex.findAll(doc.body().html())
                .map { it.value to (it.groupValues[1].toIntOrNull() ?: 0) }
                .distinctBy { it.first }
                .sortedBy { it.second }
                .mapIndexed { i, (url, _) -> Page(i, url, url) }
                .toList()
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
