package com.haise.jiyu.source.eahentai

import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.TagListCache
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.bodyOrThrow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * eahentai.com - anglicka hentai doujinshi/manga galerie (Next.js App
 * Router). Karty (homepage i "/search?q=") jsou "a[href^=/a/]" s title
 * primo v "aria-label" a nahledem schovanym v Next.js Image proxy
 * ("/_next/image?url=<url-encoded cdn url>&..." v atributu srcset).
 * Reader strana ("/a/{id}/{page}") - libovolne cislo stranky - uz obsahuje
 * primo URL VSECH stranek cele galerie (bez proxy, primo na "i.eahentai.com"),
 * takze getPageList potrebuje jen jeden pozadavek bez ohledu na to, kolik
 * stranek ma zdrojova SChapter.url.
 *
 * Strankovani (homepage i search) je cistě klientske (nekonecny scroll pres
 * Next.js server action, ne query parametr - "?p=2"/"?page=2" overeno zive,
 * ze vraci uplne stejny obsah jako strana 1) - getPopular/search proto pro
 * page > 1 vraci prazdny seznam misto duplicitniho opakovani strany 1.
 */
@Singleton
class EAHentaiSource @Inject constructor(
    private val client: OkHttpClient,
) : MangaSource {

    override val id = "eahentai"
    override val name = "EAHentai"
    override val isAdult = true
    override val homepageUrl get() = base
    override val supportsTagFilter = true

    private val base = "https://eahentai.com"

    private val tagListCache = TagListCache()

    /**
     * "/tags" nema jeden endpoint se vsemi tagy najednou - je rozdeleny do
     * abecedni navigace ("/tags?q=A" .. "/tags?q=Z", overeno zive ze zadne
     * jine pismeno/kategorie neni potreba). Kazde pismeno vraci uz kompletni
     * (nestrankovany) seznam pro dane pismeno - overeno zive na "S" (40 tagu,
     * zadny "load more"/dalsi stranka v HTML). Samotne filtrovani pak jde
     * pres uz existujici /search endpoint - tagy na eahentai jsou proste
     * hledatelny text ("type=gallery&q=<tag>&p=<page>"), zadny samostatny
     * "/tag/{slug}" archiv web nema.
     */
    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val tags = try {
            ('A'..'Z').flatMap { letter ->
                try {
                    val doc = fetchDocument("$base/tags?q=$letter")
                    doc.select("a[href*=\"/search?type=gallery\"]").mapNotNull { a ->
                        val href = a.attr("href")
                        val raw = Regex("""[?&]q=([^&]+)""").find(href)?.groupValues?.get(1) ?: return@mapNotNull null
                        val name = try { URLDecoder.decode(raw, "UTF-8") } catch (e: Exception) { e.rethrowIfControl(); null }
                            ?.trim()?.ifBlank { null } ?: return@mapNotNull null
                        FilterTag(id = name, label = name)
                    }
                } catch (e: Exception) { e.rethrowIfControl(); throw e }
            }.distinctBy { it.id }
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
        tagListCache.put(tags)
        tags
    }

    private fun fetchHtml(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP_124)
            .build()
        return client.newCall(request).execute().use { it.bodyOrThrow(url) }
    }

    private fun fetchDocument(url: String): Document = Jsoup.parse(fetchHtml(url), url)

    private fun coverFromSrcset(img: Element?): String? {
        if (img == null) return null
        // Web presel z srcset (proxovane "url=" parametry) na primy src
        // "https://i.eahentai.com/file/..." - audit 2026-10: 0 coveru v listingu.
        img.attr("src").trim().takeIf { it.isNotBlank() }?.let { return it }
        val srcset = img.attr("srcset").ifBlank { null } ?: return null
        val encoded = Regex("""url=([^&\s]+)""").find(srcset)?.groupValues?.get(1) ?: return null
        return try { URLDecoder.decode(encoded, "UTF-8") } catch (e: Exception) { e.rethrowIfControl(); null }
    }

    private fun parseGalleryList(doc: Document): List<SManga> =
        doc.select("a[href^=/a/]").mapNotNull { a ->
            val url = a.absUrl("href").ifBlank { return@mapNotNull null }
            val title = a.attr("aria-label").trim().ifBlank { return@mapNotNull null }
            val cover = coverFromSrcset(a.selectFirst("img"))
            SManga(sourceId = id, url = url, title = title, coverUrl = cover, contentType = "MANGA")
        }.distinctBy { it.url }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> =
        withContext(Dispatchers.IO) {
            if (filter.genres.isNotEmpty()) {
                return@withContext try {
                    val tag = URLEncoder.encode(filter.genres.first(), "UTF-8")
                    parseGalleryList(fetchDocument("$base/search?type=gallery&q=$tag&p=$page"))
                } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
            }
            if (page > 1) return@withContext emptyList()
            // "/latest" je samostatna, chronologicky serazena stranka - overeno zive
            // (jina sada ID galerii nez uvodni "/"), zatimco homepage misi cerstve s
            // nejakym vlastnim vyberem webu ("popular"/featured neni verejne zvlast
            // dostupne - web nema zadny "?sort="/"?order=" parametr ani odkaz v navigaci).
            val url = if (filter.sortBy == "latest") "$base/latest" else base
            try { parseGalleryList(fetchDocument(url)) }
            catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> =
        withContext(Dispatchers.IO) {
            // "/search" nema zpusob jak kombinovat volny text s vybranym tagem (jedno
            // "q=" pole slouzi pro obojí) - kdyz je vybrany tag, chovame se stejne jako
            // vzorovy MadaraSource ("Vzor B") a prepneme na tagovy archiv misto textu.
            if (filter.genres.isNotEmpty()) return@withContext getPopular(page, filter)
            if (query.isBlank()) return@withContext getPopular(page, filter)
            if (page > 1) return@withContext emptyList()
            try {
                val q = URLEncoder.encode(query.trim(), "UTF-8")
                parseGalleryList(fetchDocument("$base/search?q=$q"))
            } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }

    /** Sekce jako "Artist"/"Tags" jsou label <span> následovaný sourozeneckým <div> s odkazy. */
    private fun labelledLinks(doc: Document, label: String): List<String> {
        val span = doc.select("span").firstOrNull { it.ownText().trim() == label } ?: return emptyList()
        val container = span.nextElementSibling() ?: return emptyList()
        return container.select("a").mapNotNull { it.text().trim().ifBlank { null } }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = fetchDocument(manga.url)
            val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title
            val artist = labelledLinks(doc, "Artist").joinToString(", ").ifBlank { null }
            val genres = labelledLinks(doc, "Tags")
            val descSpan = doc.select("span").firstOrNull { it.ownText().trim() == "Description" }
            val description = descSpan?.nextElementSibling()?.selectFirst("p")?.text()?.trim()?.ifBlank { null }
            manga.copy(title = title, artist = artist, genres = genres, description = description)
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        listOf(
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = "${manga.url}/1",
                name = manga.title,
                chapterNumber = 1f,
                dateUpload = 0L,
            )
        )
    }

    private val pageImageRegex = Regex("""i\.eahentai\.com/file/ea-gallery/galleries/[a-zA-Z0-9]+/image(\d+)\.webp""")

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val html = fetchHtml(chapter.url)
            pageImageRegex.findAll(html)
                .map { it.value to it.groupValues[1].toInt() }
                .distinctBy { it.second }
                .sortedBy { it.second }
                .mapIndexed { i, (match, _) ->
                    val url = "https://$match"
                    Page(index = i, url = url, imageUrl = url)
                }
                .toList()
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
