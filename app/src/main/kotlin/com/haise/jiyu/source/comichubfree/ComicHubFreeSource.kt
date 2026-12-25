package com.haise.jiyu.source.comichubfree

import com.haise.jiyu.source.FilterTag
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.LinkedPage
import com.haise.jiyu.source.fetchLinkedPages
import com.haise.jiyu.source.highestLinkedPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * ComicHubFree (comichubfree.com) - americké superhrdinské komiksy (DC/Marvel/indie),
 * aktuální vydání (Absolute Superman, Batman 2025, X-Men 2024...).
 *
 * Vetting 2026-12-15: žádný redirect chain, žádné malvertising signatury v HTML
 * (popads/exoclick/trafficjunky apod. negativní), obrázky servírované přímo z domény
 * bez meziredirectů, živý katalog 100 titulů/stránka. Narozdíl od zaparkovaných/
 * TDS domén (viewcomic.online, novelbin.net) je web čistý.
 *
 * Struktura (čistý SSR HTML, žádné AJAX):
 * - katalog `/comic-list?page=N` (100 titulů/stránka), latest `/comic-updates`
 * - žánry jako cesty `/{genre}-comic` (action-comic, comedy-comic...) = tag taxonomie
 * - detail `/comic/{slug}` - tabulka issue s `<time datetime>`, čtečka
 *   `/{slug}/issue-{N}/{page}` stránkovaná po jedné stránce, obrázek vždy v HTML
 *
 * Čtečka je per-page (1 request na stránku) - stejný model jako comicbookplus.
 */
@Singleton
class ComicHubFreeSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "comichubfree"
    override val name = "ComicHubFree"
    override val contentType = "COMIC"
    override val homepageUrl = "https://comichubfree.com"
    private val base = "https://comichubfree.com"

    override val supportsSortOrder: Boolean get() = true
    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() = listOf("ongoing", "completed")

    private fun get(url: String): Document {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        val html = client.newCall(req).execute().use { it.bodyOrThrow(url) }
        return Jsoup.parse(html, base)
    }

    private fun getRaw(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    /** Karty titulů - společné pro katalog, žánr, search i updates. Odkaz `/comic/{slug}`
     * nese název; cover je v lazyload `data-src` (src je base64 placeholder) a soubory
     * jsou číslované interním ID serie (`/images/series/5061.jpg`), ze slugu se nedají
     * odvodit - proto bez obrázku v kartě cover radši nevyplňujeme (placeholder v UI)
     * než abychom ukazovali cizí komiks. Stránky bez karet (`/comic-updates`, `/comic-list`)
     * obrázky nemají vůbec. */
    private fun parseCards(doc: Document): List<SManga> {
        val out = LinkedHashMap<String, SManga>()
        for (a in doc.select("a[href*=/comic/]")) {
            val href = a.attr("abs:href")
            val slug = href.substringAfter("/comic/", "").trim('/')
            if (slug.isBlank() || slug.contains('/')) continue
            val img = a.selectFirst("img")
            val rawTitle = a.selectFirst("[itemprop=name]")?.text()?.trim().orEmpty()
                .ifBlank { a.attr("title").trim() }
                .ifBlank { a.ownText().trim() }
                // alt lazyload coverů je "Comic cover for X" - prefix usekneme,
                // první kotva karty (a.image) jinak titulek nemá
                .ifBlank { img?.attr("alt")?.trim()?.removePrefix("Comic cover for ")?.trim().orEmpty() }
                .ifBlank { a.text().trim() }
            if (rawTitle.length < 2) continue
            val cover = img?.attr("abs:data-src")?.takeIf { it.startsWith("http") }
                ?: img?.attr("abs:src")?.takeIf { it.startsWith("http") }
            out.getOrPut(slug) {
                SManga(sourceId = id, url = "/comic/$slug", title = rawTitle, coverUrl = cover, contentType = contentType)
            }
        }
        return out.values.toList()
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        // Žánr má přednost - archiv žánru nerozlišuje popular/latest (stejná konvence jako BatCave).
        val genre = filter.genres.firstOrNull()
        val url = when {
            genre != null -> "$base/$genre-comic" + if (page > 1) "?page=$page" else ""
            filter.sortBy == "latest" -> "$base/comic-updates" + if (page > 1) "?page=$page" else ""
            filter.status == "completed" -> "$base/completed-comic" + if (page > 1) "?page=$page" else ""
            // /popular-comic je skutečný žebříček řazený popularitou s bohatými kartami
            // (lazyload covery); /comic-list je jen abecední textový index bez obrázků.
            else -> "$base/popular-comic" + if (page > 1) "?page=$page" else ""
        }
        parseCards(get(url))
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "$base/search-comic?key=$q" + if (page > 1) "&page=$page" else ""
        parseCards(get(url))
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = if (manga.url.startsWith("http")) manga.url else base + manga.url
        val doc = get(url)
        val slug = manga.url.substringAfter("/comic/", manga.url).trim('/')
        // Titulek web nemá v <h1> - je v <title> ve tvaru "Absolute Superman Comics Online | ComicHubFree"
        val title = doc.selectFirst("title")?.text()
            ?.replace(Regex("""\s*Comics Online\s*\|\s*ComicHubFree\s*$"""), "")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: manga.title
        // Cover na detailu hostuje blogger.googleusercontent.com (Google CDN), v kartách
        // deterministicke /images/series/{slug}.jpg - preferujeme skutecny detailni
        val cover = doc.selectFirst("img[src*=blogger.googleusercontent.com]")?.attr("abs:src")
            ?: doc.selectFirst("img[src*=/images/series/]")?.attr("abs:src")
            ?: manga.coverUrl
            ?: "$base/images/series/$slug.jpg"
        val desc = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
            ?.takeIf { it.length > 30 }
        val bodyText = doc.body().text()
        val status = when {
            bodyText.contains("Ongoing", ignoreCase = true) -> "ongoing"
            bodyText.contains("Completed", ignoreCase = true) -> "completed"
            else -> null
        }
        manga.copy(
            title = title, coverUrl = cover, description = desc, status = status,
        )
    }

    /** Kapitoly jsou v `table.chapter-list` jako odkazy `/{slug}/{kapitola}` - kromě
     * `issue-N` i `annual-N`, `special-N` apod. Číslo odvodíme ze slug konce: číslice
     * za poslední pomlčkou; pro stabilitu řazení dostávají ne-issue typy malý offset
     * (annual +0.3, special +0.5, ostatní +0.7). One-shoty tabulku nemají vůbec -
     * jen tlačítko READ NOW na `/{slug}/full`; tehdy syntetizujeme jedinou kapitolu.
     * Tabulka má 50 řádků na stránku, zbytek je na `?page=N`. */
    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val url = if (manga.url.startsWith("http")) manga.url else base + manga.url
        fetchLinkedPages { page ->
            val doc = get(if (page == 1) url else "$url?page=$page")
            LinkedPage(parseChapters(doc, manga), doc.highestLinkedPage("ul.pagination a[href*=page=]") ?: 1)
        }.distinctBy { it.url }.sortedBy { it.chapterNumber }
    }

    private fun parseChapters(doc: Document, manga: SManga): List<SChapter> {
        val slug = manga.url.substringAfter("/comic/", manga.url).trim('/')
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val out = mutableListOf<SChapter>()
        for (row in doc.select("table.chapter-list tr")) {
            val a = row.selectFirst("a[href*='/$slug/']") ?: continue
            val href = a.attr("abs:href")
            val chapterPath = href.removePrefix(base).trim('/')
            val chapSlug = chapterPath.substringAfter("$slug/", "")
            if (chapSlug.isBlank() || chapSlug.contains('/')) continue
            val baseNum = Regex("""(\d+(?:\.\d+)?)$""").find(chapSlug)?.value?.toFloatOrNull() ?: 0f
            val offset = when {
                chapSlug.startsWith("issue-") -> 0f
                chapSlug.startsWith("annual-") -> 0.3f
                chapSlug.startsWith("special-") || chapSlug.startsWith("one-shot") -> 0.5f
                else -> 0.7f
            }
            // datum vydání je ve stejném <tr> v <time datetime> - přímé parsování ISO data
            val datetime = row.selectFirst("time")?.attr("datetime")
            val date = datetime?.let { runCatching { df.parse(it)?.time }.getOrNull() } ?: 0L
            out += SChapter(
                sourceId = id, mangaUrl = manga.url, url = "/$chapterPath",
                name = a.text().trim().ifBlank { "Issue #$baseNum" },
                chapterNumber = baseNum + offset, dateUpload = date,
            )
        }
        if (out.isEmpty()) {
            // one-shot bez tabulky kapitol - READ NOW `/{slug}/full`
            val full = doc.selectFirst("a[href$='/$slug/full']")?.attr("abs:href")
                ?: doc.selectFirst("a[href$='/full']")?.attr("abs:href")?.takeIf { it.contains("/$slug/") }
            if (full != null) {
                out += SChapter(
                    sourceId = id, mangaUrl = manga.url, url = full.removePrefix(base),
                    name = manga.title.ifBlank { "Full issue" }, chapterNumber = 1f, dateUpload = 0L,
                )
            }
        }
        return out
    }

    /** Čtečka `/{slug}/issue-{N}/{page}` - každá stránka je samostatný HTML dokument
     * s jedním obrázkem, ale web má i režim "All Pages" (`{chapterUrl}/all`, odkazovaný
     * z `select.full-select` v čtečce): jediný dokument se všemi `img.chapter_img`
     * (první v `src`, zbytek lazyload v `data-src`). Ověřeno proti živému webu
     * 2026-12-21 na invincible/issue-127/all - 25 stran v jednom HTML. Primární cesta
     * je proto `/all` (1 request místo 25-35 sekvenčních - rychlost, throttling,
     * failure surface), per-page smyčka zůstává jako fallback.
     *
     * Pozn. k validaci v68 ("page URLs vrací 404, regex chytá og:image"): regex og:image
     * nikdy nechytil (share URL nemá číselné segmenty) - živá obstarošní evidence
     * 2026-12-21 ukazuje, že obrázky server-side hnědnou s časem od přidání issue
     * (batman-2016: issue-163=200 vs issue-160=404, týž mechanismus v rámci jedné
     * série; všechna čerstvě přidaná vydání z /comic-updates=200). Čerstvost je
     * produktový účel zdroje (aktuální vydání), back-catalog rot je server-side
     * realita neopravitelná klientem. */
    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val firstUrl = if (chapter.url.startsWith("http")) chapter.url else base + chapter.url
        // Primární cesta: all-pages dokument. Rozdělovník stran je číslo za posledním
        // lomítkem URL - spolehlivější než pořadí v dokumentu (lazyload data-src) a
        // dedup proti dvojímu výskytu téhož obrázku (og/schema.org markup).
        runCatching { getRaw("$firstUrl/all") }.getOrNull()?.let { allHtml ->
            val allPages = parseAllPagesDocument(allHtml)
            if (allPages.isNotEmpty()) return@withContext allPages
        }
        val firstHtml = getRaw(firstUrl)
        val pageCount = Jsoup.parse(firstHtml, base).select("select[name=page_select] option")
            .mapNotNull { it.text().trim().toIntOrNull() }.maxOrNull() ?: 1
        // obrázek stránky: `/{slug}/{kapitola}/{interni-id}/{strana}.jpg` - poznáme podle
        // dvou číselných segmentů na konci cesty; logo/share/series img tento tvar nemají
        // a `issue-` v cestě být nemusí (one-shoty čtou pod `/full/`).
        val imgRe = Regex("""https://comichubfree\.com/[^"'\s/]+/[^"'\s/]+/\d+/\d+\.(?:jpg|jpeg|png|webp)""")
        val pages = mutableListOf<Page>()
        imgRe.find(firstHtml)?.let { pages += Page(index = 0, url = it.value) }
        if (pageCount > 1) {
            // paralelně po 4 - sekvenční fetch 30+ stránkového issue by trhal desítky
            // sekund; 4 souběžné jsou slušné vůči webu i rychlé pro čtenáře
            val fetched = mutableListOf<Pair<Int, String>>()
            for (batch in (2..pageCount).chunked(4)) {
                batch.map { p ->
                    async {
                        runCatching {
                            imgRe.find(getRaw("$firstUrl/$p"))?.value?.let { p to it }
                        }.getOrNull()
                    }
                }.awaitAll().filterNotNullTo(fetched)
            }
            fetched.sortedBy { it.first }
                .forEach { (p, img) -> pages += Page(index = p - 1, url = img) }
        }
        pages
    }

    /** Rozbor all-pages dokumentu: `img.chapter_img` v pořadí dokumentu, obrázky
     * v `src` i lazyload `data-src`. Číslo stránky se čte z koncového číselného
     * segmentu URL (`.../47104/12.jpg` -> strana 12), výstup je seřazený podle něj
     * a deduplikovaný - schema.org JSON-LD v hlavičce opakuje první obrázek ještě
     * jednou a share/pinterest markup přidává další kopie, číselný klíč je jediná
     * spolehlivá identita stránky. Oba atributy se zkoušejí v pořadí src,data-src:
     * lazysizes placeholder (base64 nebo loading-small.gif) číselný tvar nemá, takže
     * se přeskočí a první match je vždy reálný obrázek. */
    private fun parseAllPagesDocument(html: String): List<Page> {
        val doc = Jsoup.parse(html, base)
        val byNumber = linkedMapOf<Int, String>()
        for (img in doc.select("img.chapter_img")) {
            for (candidate in listOf(img.attr("abs:src"), img.attr("abs:data-src"))) {
                if (!candidate.startsWith("http")) continue
                val number = ALL_PAGES_NUMBER.find(candidate)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                byNumber.putIfAbsent(number, candidate)
                break
            }
        }
        return byNumber.entries.sortedBy { it.key }
            .mapIndexed { index, entry -> Page(index = index, url = entry.value) }
    }

    /** Žánrová taxonomie z navigace webu (`/{genre}-comic` cesty) - ověřeno proti
     * homepage 2026-12-15. Statický seznam: web nemá samostatný endpoint s přehledem
     * žánrů a navigace je invariantní. */
    override suspend fun getAvailableTags(): List<FilterTag> = GENRES

    companion object {
        /** Koncový číselný segment URL obrázku stránky: `.../47104/12.jpg` -> 12. */
        private val ALL_PAGES_NUMBER = Regex("""/(\d+)\.(?:jpg|jpeg|png|webp)(?:\?.*)?$""", RegexOption.IGNORE_CASE)

        private val GENRES = listOf(
            "action", "adventure", "anthology", "anthropomorphic", "biography",
            "comedy", "crime", "cyberpunk", "demons", "drama", "fantasy",
            "historical", "horror", "martial-arts", "mystery", "mythology",
            "psychological", "romance", "sci-fi", "superhero", "supernatural",
            "thriller", "war", "western",
        ).map { FilterTag(id = it, label = it.replace('-', ' ')
            .replaceFirstChar { c -> c.uppercase(Locale.US) }, kind = "genre") }
    }
}
