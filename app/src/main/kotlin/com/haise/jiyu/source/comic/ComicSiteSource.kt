package com.haise.jiyu.source.comic

import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.toSourcePath
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow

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

/**
 * Base class for Western comic reader sites.
 * Override selectors/paths per-site as needed.
 */
abstract class ComicSiteSource(
    override val id: String,
    override val name: String,
    open val base: String,
    protected val client: OkHttpClient,
) : MangaSource {

    override val contentType: String = "COMIC"

    // getPopular() těchto webů řazení "Populární/Nejnovější" nerozlišuje - přepínač se nezobrazuje.
    override val supportsSortOrder: Boolean get() = false

    open val popularPath: String = "/"
    open val comicItemSelector: String = "div.eg-box"
    open val comicLinkAttr: String = "href"
    open val comicLinkSelector: String = "a.egitem_header, div.egitem_title a, h2.comic-name a"
    open val comicCoverSelector: String = "img"
    open val chapterItemSelector: String = "ul.chapterlist li a, div.chapter-list a"
    open val pageImgSelector: String = "#chapter_container img, div.reading-content img, div#divImage img, .viewer img"
    open val searchPath: String = "/?s="
    open val searchResultSelector: String = comicItemSelector
    open val descriptionSelector: String = "div.description, div.comic-description, div.summary__content p"
    open val statusSelector: String = "span.status, div.status"
    open val paginatedPopular: Boolean = false
    open val popularPageParam: String = "?page="
    // "&", ne "?" - searchPath uz obvykle nese vlastni query string ("/?s=..."), takze dalsi
    // "?" by vyrobil neplatnou URL se dvema otazniky (nahlaseno v auditu). Tento suffix
    // je ale jen legacy varianta pro nestandardni endpointy; standardni WordPress `/?s=`
    // stránkuje path prefixem `/page/N/` před query (viz searchRequestUrl).
    open val searchPageParam: String = "&page="

    /** Standardní WP šablona používá `/page/N/?s=...`; `/?s=...&page=N` ignoruje. */
    protected open val usesWordPressSearchPagination: Boolean
        get() = searchPath == "/?s=" && searchPageParam == "&page="

    /** URL fulltextu. Zůstává zpětně kompatibilní pro weby s vlastním query endpointem. */
    protected fun searchRequestUrl(query: String, page: Int): String {
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        return if (page > 1 && usesWordPressSearchPagination) {
            "$base/page/$page$searchPath$encodedQuery"
        } else {
            buildString {
                append(base).append(searchPath).append(encodedQuery)
                if (page > 1) append(searchPageParam).append(page)
            }
        }
    }

    protected suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        // Cizi host ze scrapeovane stranky nepoustime klientem zdroje - isSourceHost bere
        // ohled i na uzivatelsky nastavena zrcadla (DomainOverrides).
        if (!com.haise.jiyu.util.isSourceHost(base, url)) {
            throw java.io.IOException("Odmítnutý cizí hostitel: $url")
        }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // Protokol-relativni URL ("//cdn.example.com/x.jpg", bezne v <img src="//...">) nezacina
    // na "http", takze by se bez zvlastni vetve nespravne slepila s `base`
    // ("https://web.com//cdn.example.com/x.jpg") - nahlaseno v auditu.
    protected fun String.absoluteUrl(): String = when {
        startsWith("http", ignoreCase = true) -> this
        startsWith("//") -> "https:$this"
        startsWith("/") -> "$base$this"
        else -> "$base/$this"
    }

    // data: URI (base64 vlozeny primo v atributu) neni obrazek k nacteni pres HTTP - Coilu by
    // se poslal jako "URL" a skoncilo by to chybou/zbytecnou alokaci; navic to bejva jen
    // lazy-load placeholder, skutecny obrazek je v data-src (nahlaseno v auditu).
    private fun String.realImageUrlOrBlank(): String = if (startsWith("data:", ignoreCase = true)) "" else absoluteUrl()

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (page > 1 && !paginatedPopular) return@withContext emptyList()
        val url = if (page > 1 && paginatedPopular) "$base$popularPath$popularPageParam$page"
                  else "$base$popularPath"
        val doc = Jsoup.parse(get(url), url)
        doc.select(comicItemSelector).mapNotNull { el ->
            val linkEl = el.selectFirst(comicLinkSelector) ?: return@mapNotNull null
            val href = linkEl.attr(comicLinkAttr).ifBlank { return@mapNotNull null }
            val cover = el.selectFirst(comicCoverSelector)
            SManga(
                sourceId = id,
                url = toSourcePath(base, href),
                title = linkEl.text().trim().ifBlank { el.text().trim() },
                coverUrl = cover?.let { it.attr("src").ifBlank { it.attr("data-src").ifBlank { it.attr("data-lazy-src") } } }
                    ?.realImageUrlOrBlank()?.ifBlank { null },
                contentType = "COMIC",
            )
        }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = searchRequestUrl(query, page)
        val doc = Jsoup.parse(get(url), url)
        doc.select(searchResultSelector).mapNotNull { el ->
            val linkEl = el.selectFirst(comicLinkSelector) ?: return@mapNotNull null
            val href = linkEl.attr(comicLinkAttr).ifBlank { return@mapNotNull null }
            val cover = el.selectFirst(comicCoverSelector)
            SManga(
                sourceId = id,
                url = toSourcePath(base, href),
                title = linkEl.text().trim().ifBlank { el.text().trim() },
                coverUrl = cover?.let { it.lazySrc().orEmpty() }
                    ?.realImageUrlOrBlank()?.ifBlank { null },
                contentType = "COMIC",
            )
        }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, manga.url)
        val doc = Jsoup.parse(get(url), url)
        manga.copy(
            description = doc.selectFirst(descriptionSelector)?.text(),
            status = doc.selectFirst(statusSelector)?.text(),
        )
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, manga.url)
        val doc = Jsoup.parse(get(url), url)
        val chapterEls = doc.select(chapterItemSelector)
        chapterEls.mapIndexed { i, a ->
            val text = a.text().trim()
            // Fallback bez čísla v názvu: pořadové číslo relativní k VELIKOSTI seznamu
            // (drive pevne 1000f-i - u kratkych titulu kapitoly "cislo 980" a podobny nesmysl;
            // u vzestupnych seznamu poradi naopak - audit).
            val num = Regex("""#?(\d+(?:\.\d+)?)""").find(text)?.groupValues?.get(1)?.toFloatOrNull()
                ?: (chapterEls.size - i).toFloat()
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = toSourcePath(base, a.attr("href")),
                name = text.ifBlank { "Issue $num" },
                chapterNumber = num,
                dateUpload = 0L,
            )
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val url = resolveSourceUrl(base, chapter.url)
        val doc = Jsoup.parse(get(url), url)
        doc.select(pageImgSelector).mapIndexed { i, img ->
            val url = img.attr("src").ifBlank { img.attr("data-src").ifBlank { img.attr("data-lazy-src") } }.realImageUrlOrBlank()
            Page(i, url)
        }.filter { it.url.isNotBlank() }
    }
}
