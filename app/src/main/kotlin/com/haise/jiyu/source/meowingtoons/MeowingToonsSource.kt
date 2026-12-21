package com.haise.jiyu.source.meowingtoons

import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.parseChapterNumber
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import com.haise.jiyu.source.FilterTag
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

/**
 * Genericky zdroj pro sdilenou sablonu "meowing" (CDN cdn.meowing.org) - Timeless
 * Toons, Asmodeus Scans, Nyanu Kafe, Genz Toons.
 *
 * PREPIS 2026-12-13 pro novou HTMX sablonu (puvodni /series/ a /chapter/ struktura
 * zanikla). Nova architektura webu - overeno zive na timelesstoons.net:
 * - katalog `/recently-updated?page=N` je SSR (`article.ru-card`), strankovany klasicky
 * - search `/?q=dotaz` je SSR (`#series-grid a`)
 * - detail `/{slug}` je SSR (h1, #series-desc, status), ale chapter list se hydratuje
 *   pres fragment endpoint `/?_chapters_html=1&series_uid=X&series_slug=Y&part=N`
 *   (JSON `{"success":true,"chapter_count":N,"rows_html":"<a class=chapter-row...>"}`),
 *   ktery funguje STATICKY bez WebView/cookies - series_uid je v detailu na
 *   `#chapters-list[data-series-uid]`
 * - stranky kapitoly `/{slug}-chapter-N` jsou SSR: `img.reader-page[data-page=N]` s
 *   primou CDN URL (cdn.meowing.org/uploads/…) - avif format
 *
 * WebView eskalace (tier 2) zustava jako posledni zachrana pro pripad, ze web
 * fragment endpoint vypne - viz docs/scraping/TIERED_EXTRACTION.md.
 *
 * DOPLNENI 2026-12-13 (odpoledne): rodina je dvougeneracni - nyanukafe.com zustava
 * na LEGACY sablone (/library/, /series/{hash}/, img[uid] stranky primo v SSR u
 * free kapitol), zatimco timelesstoons/asmotoon/genztoons jedou NEW sablonu.
 * Generace se detekuje pri prvnim listingu a cachuje - viz [TemplateGen].
 */
class MeowingToonsSource(
    override val id: String,
    override val name: String,
    private val baseUrl: String,
    private val client: OkHttpClient,
    private val domScraper: com.haise.jiyu.source.domscraper.DomScraper? = null,
) : MangaSource {
    override val homepageUrl get() = baseUrl
    private val root get() = baseUrl.trimEnd('/')

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // ---------- detekce generace sablony ----------

    /**
     * Rodina ma DVE generace sablon (overeno zive 2026-12-13):
     * - NEW: timelesstoons.net, asmotoon.com, genztoons.net - HTMX `/recently-updated`
     *   s `article.ru-card`, detail `/{slug}` s `#chapters-list[data-series-uid]`.
     * - LEGACY: nyanukafe.com - `/library/` katalog na jedne strance, karty
     *   `a[href^=/series/]`, detail `/series/{hash}/` s `#expand_content` a kapitoly
     *   primo v detail HTML (`a[href^=/chapter/]`).
     * Generace se detekuje jednou podle obsahu listing response a cachuje - vazy se
     * na domenu, ta se za behu nemeni.
     */
    private enum class TemplateGen { UNKNOWN, NEW, LEGACY }
    @Volatile private var templateGen = TemplateGen.UNKNOWN

    // ---------- legacy generace (nyanukafe) ----------

    private val coverStyleRegex = Regex("""url\(([^)]+)\)""")

    /** Legacy karta `/library/` nebo `/latest/`: `a[href^=/series/]` s title/alt a cover ve style. */
    private fun parseLegacyLibrary(html: String): List<SManga> {
        val doc = Jsoup.parse(html, root)
        return doc.select("a[href^=/series/]").mapNotNull { card ->
            val href = card.absUrl("href").ifBlank { return@mapNotNull null }
            if (!href.matches(Regex(""".*/series/[^/?]+/?$"""))) return@mapNotNull null
            val title = card.attr("title").ifBlank { card.attr("alt") }.trim().ifBlank { return@mapNotNull null }
            val styleHost = card.selectFirst("[style*=background-image]")
            val cover = styleHost?.attr("style")?.let { coverStyleRegex.find(it)?.groupValues?.get(1) }
                ?.trim('\'', '"', ' ')?.ifBlank { null }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover)
        }.distinctBy { it.url }
    }

    /**
     * Detekce generace: NEW pozname podle ru-card v /recently-updated, LEGACY podle
     * /series/ karet v /library/. Probing se cachuje; pri totalnim vypadku (ani jedno)
     * zustava UNKNOWN a dalsi pokusy probing zopakuji.
     */
    private suspend fun detectGen(): TemplateGen {
        templateGen.let { if (it != TemplateGen.UNKNOWN) return it }
        val recent = try {
            get("$root/recently-updated?page=1")
        } catch (e: Exception) { e.rethrowIfControl(); "" }
        val gen = when {
            recent.contains("ru-card") -> TemplateGen.NEW
            else -> {
                val library = try {
                    get("$root/library/")
                } catch (e: Exception) { e.rethrowIfControl(); "" }
                if (library.contains("/series/")) TemplateGen.LEGACY else TemplateGen.UNKNOWN
            }
        }
        if (gen != TemplateGen.UNKNOWN) templateGen = gen
        return gen
    }

    // ---------- listing / search ----------

    /** Karta v /recently-updated: `article.ru-card` s cover odkazem a `h2.ru-title a`. */
    private fun parseRecentCards(html: String): List<SManga> {
        val doc = Jsoup.parse(html, root)
        return doc.select("article.ru-card").mapNotNull { card ->
            val titleA = card.selectFirst("h2.ru-title a[href]") ?: return@mapNotNull null
            val href = titleA.absUrl("href").ifBlank { return@mapNotNull null }
            val title = titleA.text().trim().ifBlank { return@mapNotNull null }
            // lazy cover: data-src ma skutecne URL (src je 1px gif placeholder)
            // lazy cover: data-src ma skutecnou URL - wsrv.nl proxy s w=200&q=55,
            // coz je idealni velikost pro thumby v listu; jsoup entity dekoduje sam
            val cover = card.selectFirst("img.ru-cover-img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }.ifBlank { null }
            }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover)
        }.distinctBy { it.url }
    }

    /** Vysledky hledani `/?q=`: `#series-grid a[href]` s img[alt=title] uvnitr. */
    private fun parseSearchResults(html: String): List<SManga> {
        val doc = Jsoup.parse(html, root)
        return doc.select("#series-grid a[href]").mapNotNull { a ->
            val href = a.absUrl("href").ifBlank { return@mapNotNull null }
            // jen manga slugy (root-level), ne navigace
            if (!href.matches(Regex(Regex.escape(root) + """/[a-z0-9][a-z0-9-]{2,}/?$"""))) return@mapNotNull null
            // serie karta ma vzdy cover img - ciste textove/navigacni odkazy preskocit
            val img = a.selectFirst("img") ?: return@mapNotNull null
            val title = img?.attr("alt")?.trim()?.ifBlank { null }
                ?: a.text().trim().ifBlank { return@mapNotNull null }
            val cover = img?.let {
                it.attr("data-src").ifBlank { it.attr("src") }.ifBlank { null }
            }
            SManga(sourceId = id, url = href, title = title, coverUrl = cover)
        }.distinctBy { it.url }
    }

    override val supportsTagFilter: Boolean get() = false

    override suspend fun getAvailableTags(): List<FilterTag> = emptyList()

    /**
     * Adaptivni eskalace (tier 1 -> tier 2, docs/scraping/TIERED_EXTRACTION.md):
     * /recently-updated je SSR, takze statika normalne staci. Kdyby web listing
     * prehodil za JS hydrataci (ru-card v statickem HTML zmizi), eskaluje se na
     * WebView render se waitSelectorem - stejne selektory pak funguji beze zmeny.
     */
    private suspend fun fetchListingCards(url: String): List<SManga> {
        val staticHtml = get(url)
        val parsed = parseRecentCards(staticHtml)
        if (parsed.isNotEmpty()) return parsed
        val scraper = domScraper ?: return parsed
        val rendered = try {
            scraper.renderHtml(url, waitSelector = "article.ru-card", timeoutMs = 30_000L)
        } catch (e: Exception) { e.rethrowIfControl(); null } ?: return parsed
        return parseRecentCards(rendered.html).ifEmpty { parsed }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (detectGen() == TemplateGen.LEGACY) {
                // legacy katalog je cely na jedne strance, bez strankovani (overeno zive)
                if (page > 1) return@withContext emptyList()
                val path = if (filter.sortBy == "latest") "$root/latest/" else "$root/library/"
                return@withContext parseLegacyLibrary(get(path))
            }
            fetchListingCards("$root/recently-updated?page=$page")
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext getPopular(page, filter)
        if (page > 1) return@withContext emptyList() // search nema strankovani (overeno)
        try {
            if (detectGen() == TemplateGen.LEGACY) {
                // legacy webovy "search" ve skutecnosti nefiltruje (overeno zive na
                // puvodni template) - katalog je maly, hledame klientsky
                return@withContext parseLegacyLibrary(get("$root/library/"))
                    .filter { it.title.contains(query, ignoreCase = true) }
            }
            parseSearchResults(get("$root/?q=" + java.net.URLEncoder.encode(query, "UTF-8")))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // ---------- detail ----------

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(manga.url), manga.url)
            // NEW: #series-desc; LEGACY: #expand_content p
            val description = doc.selectFirst("#series-desc")?.text()?.trim()?.ifBlank { null }
                ?: doc.selectFirst("#expand_content p")?.text()?.trim()?.ifBlank { null }
            // badge ve formatu "Ongoing series" / "Completed series" (overeno zive)
            val status = Regex("""(Ongoing|Completed|Hiatus)\s+series""", RegexOption.IGNORE_CASE)
                .find(doc.text())?.groupValues?.get(1)?.replaceFirstChar { it.uppercase() }
            // genres jsou browse linky `/?browse&tag%5B%5D=xyz` (NEW) nebo `?genre=` (LEGACY)
            val genres = (doc.select("a[href^=/?browse]") + doc.select("""a[href*="?genre="]"""))
                .mapNotNull { it.text().trim().ifBlank { null } }.distinct()
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim() ?: manga.title,
                description = description,
                status = status,
                genres = genres,
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    // ---------- kapitoly ----------

    /**
     * Chapter list z HTMX fragment endpointu `/?_chapters_html=1` - JSON s rows_html
     * (unescape + Jsoup parse). Radky `a.chapter-row[data-ch-url,data-ch-label,data-ch-date,
     * data-ch-locked]`. Dlouhe serie se strankuji pres part=0,1,2... - iterujeme,
     * dokud rows chodi (cap 20 partu = 1000+ kapitol, bezpecnostni brzda).
     * Zamcene kapitoly (data-ch-locked=1) preskakujeme - nejsou zdarma citelne.
     */
    private suspend fun fetchChapters(seriesUid: String, seriesSlug: String, mangaUrl: String): List<SChapter> {
        val out = mutableListOf<SChapter>()
        val seen = mutableSetOf<String>()
        for (part in 0..19) {
            val url = "$root/?_chapters_html=1&series_uid=$seriesUid&series_slug=$seriesSlug&part=$part"
            val json = try {
                JSONObject(get(url))
            } catch (e: Exception) { e.rethrowIfControl(); break }
            if (!json.optBoolean("success")) break
            val rowsHtml = json.optString("rows_html")
            if (rowsHtml.isBlank()) break
            val rows = Jsoup.parse(rowsHtml, root).select("a.chapter-row")
            var added = 0
            for (row in rows) {
                if (row.attr("data-ch-locked") == "1") continue
                val chPath = row.attr("data-ch-url").ifBlank { continue }
                if (!seen.add(chPath)) continue
                val label = row.attr("data-ch-label").trim()
                val num = parseChapterNumber(label)
                    ?: Regex("""chapter-(\d+(?:\.\d+)?)""").find(chPath)?.groupValues?.get(1)?.toFloatOrNull()
                    ?: continue
                val dateIso = row.attr("data-ch-date").trim()
                out += SChapter(
                    sourceId = id,
                    mangaUrl = mangaUrl,
                    url = if (chPath.startsWith("http")) chPath else "$root$chPath",
                    name = label.ifBlank { "Chapter $num" },
                    chapterNumber = num,
                    dateUpload = parseIsoDate(dateIso),
                )
                added++
            }
            if (added == 0) break
        }
        return out.sortedByDescending { it.chapterNumber }
    }

    /** ISO datetime z data-ch-date (`2026-12-12T09:43:30+00:00` nebo epoch fallback). */
    private fun parseIsoDate(raw: String): Long {
        if (raw.isBlank()) return System.currentTimeMillis()
        return try {
            java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                java.time.Instant.parse(raw).toEpochMilli()
            } catch (_: Exception) { System.currentTimeMillis() }
        }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(manga.url), manga.url)
            // LEGACY generace: chapter linky jsou primo v detail HTML (zadna hydratace)
            val legacyRows = doc.select("a[href^=/chapter/]")
            if (legacyRows.isNotEmpty()) {
                return@withContext legacyRows.mapNotNull { a ->
                    val href = a.absUrl("href").ifBlank { return@mapNotNull null }
                    val label = a.attr("title").ifBlank { a.attr("alt") }.ifBlank { a.text() }.trim()
                    val num = parseChapterNumber(label) ?: return@mapNotNull null
                    SChapter(
                        sourceId = id, mangaUrl = manga.url, url = href,
                        name = label.ifBlank { "Chapter $num" },
                        chapterNumber = num, dateUpload = System.currentTimeMillis(),
                    )
                }.distinctBy { it.url }.sortedByDescending { it.chapterNumber }
            }
            val list = doc.selectFirst("#chapters-list") ?: return@withContext emptyList()
            val uid = list.attr("data-series-uid").trim()
            val slug = list.attr("data-series-slug").trim()
                // fallback: slug z URL detailu (root-level slug)
                .ifBlank { manga.url.trimEnd('/').substringAfterLast('/') }
            if (uid.isBlank()) return@withContext emptyList()
            fetchChapters(uid, slug, manga.url)
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // ---------- stranky ----------

    /**
     * LEGACY generace: stranky jsou lazy `img[uid]` placeholdery - skutecna URL se sklada
     * jako `https://cdn.meowing.org/uploads/{uid}` (puvodni kontrakt, overeny zive na
     * timelesstoons.org pred redesignem rodiny). Placeholdery hydratuje JS - ve statickem
     * HTML nemusi byt, proto fallback na WebView render.
     */
    private fun parseLegacyPages(html: String, baseUrl: String): List<Page> {
        val doc = Jsoup.parse(html, baseUrl)
        return doc.select("img[uid]").mapIndexedNotNull { i, img ->
            val uid = img.attr("uid").trim().ifBlank { return@mapIndexedNotNull null }
            val url = "https://cdn.meowing.org/uploads/$uid"
            Page(i, url, url)
        }
    }

    /** Chapter stranka je SSR: `img.reader-page[data-page=N]` s primou CDN URL. */
    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val html = get(chapter.url)
            // LEGACY: img[uid] placeholdery (staticke nebo hydratovane)
            if (!html.contains("reader-page")) {
                val staticPages = parseLegacyPages(html, chapter.url)
                if (staticPages.isNotEmpty()) return@withContext staticPages
                // legacy kapitoly hydratuji obsah az JS - tier 2 eskalace
                val scraper = domScraper ?: return@withContext emptyList()
                val rendered = try {
                    scraper.renderHtml(chapter.url, waitSelector = "img[uid]", timeoutMs = 30_000L)
                } catch (e: Exception) { e.rethrowIfControl(); null } ?: return@withContext emptyList()
                return@withContext parseLegacyPages(rendered.html, chapter.url)
            }
            val doc = Jsoup.parse(html, chapter.url)
            doc.select("img.reader-page")
                .mapNotNull { img ->
                    val url = img.attr("src").trim().ifBlank { return@mapNotNull null }
                    val idx = img.attr("data-page").toIntOrNull()?.minus(1)
                    (idx ?: -1) to url
                }
                .sortedBy { if (it.first >= 0) it.first else Int.MAX_VALUE }
                .mapIndexed { i, (_, url) -> Page(i, url, url) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
