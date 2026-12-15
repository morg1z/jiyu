package com.haise.jiyu.source.i18n

import com.haise.jiyu.util.SourceParseException
import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.parseChapterNumber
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

// ── Japscan (FR) ──────────────────────────────────────────────────────────────
@Singleton
class JapscanSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id       = "japscan"
    override val name     = "Japscan 🇫🇷"
    override val language = "fr"
    override val homepageUrl get() = base
    // japscan.lol presmerovava na tuto novou domenu ("Nous avons demenage" -
    // "prestehovali jsme se") - zjisteno auditem 2026-07-27. Nova domena je
    // navic za Cloudflare JS vyzvou (spoleha na existujici CloudflareInterceptor).
    private val base      = "https://www.japscan.foo"

    private fun get(url: String) = client.newCall(
        Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", base).build()
    ).execute().use { it.bodyOrThrow(url) }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            Jsoup.parse(get("$base/mangas/$page/")).select(".d-flex.flex-column a.text-dark").mapNotNull { a ->
                val href = a.attr("href").ifBlank { return@mapNotNull null }
                SManga(sourceId = id, url = href,
                    title    = a.text().trim().ifBlank { return@mapNotNull null },
                    coverUrl = a.selectFirst("img")?.attr("src"))
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get("$base/search/"))
            // Japscan search is JS-driven; fallback to popular
            doc.select(".card .card-body a").mapNotNull { a ->
                val href = a.attr("href").ifBlank { return@mapNotNull null }
                SManga(sourceId = id, url = href, title = a.text().trim(), coverUrl = null)
            }.filter { it.title.contains(query, ignoreCase = true) }
                .ifEmpty { getPopular(page, filter) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            manga.copy(
                title       = doc.selectFirst("h1")?.text()?.trim() ?: manga.title,
                coverUrl    = doc.selectFirst(".d-flex img")?.attr("src") ?: manga.coverUrl,
                description = doc.selectFirst("p.m-0")?.text()?.trim(),
                genres      = doc.select("a[href*='/tags/']").map { it.text().trim() }.filter { it.isNotBlank() },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, manga.url)))
            doc.select("#chapters_list .chapters_list a").mapIndexed { i, a ->
                val href = a.attr("href")
                val name = a.text().trim().ifBlank { "Chapitre ${i + 1}" }
                SChapter(sourceId = id, mangaUrl = manga.url, url = href, name = name,
                    chapterNumber = parseChapterNumber(name) ?: (i + 1).toFloat(),
                    dateUpload = 0L)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(resolveSourceUrl(base, chapter.url)))
            doc.select("div#images img, .reading-content img").mapIndexedNotNull { i, img ->
                val url = img.lazySrc().orEmpty().let { absoluteMediaUrl(base, it) }
                    ?: return@mapIndexedNotNull null
                Page(i, url, url)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}

// ── Anime-Sama (FR) ───────────────────────────────────────────────────────────
// Domena se prestehovala z anime-sama.to (puvodne .fr) na anime-sama.tv
// (overeno zive 2026-12-15: anime-sama.to/transfert/ -> anime-sama.tv).
// Katalog prosel redesignem: misto .catalog-card/h2.card-title web renderuje
// server-side karty div.as-carte.as-carte-oeuvre s a.as-carte-lien, h3.as-carte-titre
// a .as-carte-image img, a podporuje server-side filtrovani type[]=Scans,
// vyhledavani (?search=...), strankovani (?page=N) i razeni (?tri=note|ajout|titre).
// Seznam kapitol/stranek se nadale nacita z interniho JSON API, ktere pouziva
// scans.js:
//   GET /s2/scans/get_nb_chap_et_img.php?oeuvre={presny nazev z #titreOeuvre}
//   -> {"1": pocetStranek, "2": pocetStranek, ...}
//   obrazky: /s2/scans/{presny nazev}/{cislo kapitoly}/{cislo stranky}.jpg
@Singleton
class AnimeSamaSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id       = "animesama"
    override val name     = "Anime-Sama 🇫🇷"
    override val language = "fr"
    override val homepageUrl get() = base
    private val base      = "https://anime-sama.tv"

    private fun normalizeUrl(url: String): String {
        val migrated = LEGACY_DOMAIN_REGEX.replace(url, base)
        return resolveSourceUrl(base, migrated)
    }

    private fun get(url: String) = client.newCall(
        Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", "$base/").build()
    ).execute().use { it.bodyOrThrow(url) }

    internal fun parseList(html: String, url: String, mustHaveContainer: Boolean = false): List<SManga> {
        val doc = Jsoup.parse(html)
        val cards = doc.select("div.as-carte.as-carte-oeuvre")
        if (mustHaveContainer && cards.isEmpty() && doc.selectFirst("#list_catalog") == null) {
            throw SourceParseException("Katalog Anime-Sama nenalezen (změněné HTML?)", url)
        }
        return cards.mapNotNull { el ->
            val a = el.selectFirst("a.as-carte-lien, a[href]") ?: return@mapNotNull null
            val href = a.attr("href").ifBlank { el.attr("data-url") }.ifBlank { return@mapNotNull null }
            val title = el.selectFirst("h3.as-carte-titre")?.text()?.trim().orEmpty()
                .ifBlank { el.attr("data-nom").trim() }
                .ifBlank { return@mapNotNull null }
            val cover = (el.selectFirst(".as-carte-image img")?.lazySrc()
                ?: el.attr("data-img").ifBlank { null })
                ?.let { absoluteMediaUrl(base, it) }
            SManga(sourceId = id, url = normalizeUrl(href), title = title, coverUrl = cover)
        }
    }

    override val supportsTagFilter: Boolean get() = true

    override val supportsSortOrder: Boolean get() = true

    override val availableSorts: Set<String> get() = setOf("popular", "latest", "title")

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        val url = "$base/catalogue/?type%5B%5D=Scans"
        val doc = Jsoup.parse(get(url))
        val tags = doc.select("input[name=genre[]]").mapNotNull { input ->
            val value = input.attr("value").trim().ifBlank { return@mapNotNull null }
            FilterTag(id = value, label = value)
        }.distinctBy { it.id }
        if (tags.isEmpty()) throw SourceParseException("Seznam žánrů Anime-Sama nenalezen", url)
        tagListCache.put(tags)
        tags
    }

    private fun genreQueryParam(filter: MangaFilter): String =
        filter.genres.firstOrNull()?.let { "&genre%5B%5D=${URLEncoder.encode(it, "UTF-8")}" }.orEmpty()

    private fun triParam(filter: MangaFilter): String = when (filter.sortBy) {
        "latest" -> "ajout"
        "title" -> "titre"
        else -> "note"
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val url = "$base/catalogue/?type%5B%5D=Scans&tri=${triParam(filter)}&page=$page${genreQueryParam(filter)}"
        parseList(get(url), url, mustHaveContainer = page <= 1 && filter.genres.isEmpty())
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext getPopular(page, filter)
        val url = "$base/catalogue/?type%5B%5D=Scans&page=$page&search=${URLEncoder.encode(q, "UTF-8")}${genreQueryParam(filter)}"
        parseList(get(url), url, mustHaveContainer = false)
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val url = normalizeUrl(manga.url)
        val doc = Jsoup.parse(get(url))
        val altTitles = doc.selectFirst("#titreAlter")?.text()?.split(",")
            ?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        manga.copy(
            title = doc.selectFirst("h1#titreOeuvre, h1")?.text()?.trim()?.ifBlank { null } ?: manga.title,
            coverUrl = doc.selectFirst(".oe-affiche img")?.lazySrc()?.let { absoluteMediaUrl(base, it) }
                ?: manga.coverUrl,
            description = doc.selectFirst("#synopsisText")?.text()?.trim()?.takeIf { it.isNotBlank() },
            genres = doc.select(".oe-genres a.genre-pill, a.genre-pill, span.genre-pill")
                .map { it.text().trim() }.filter { it.isNotBlank() }.distinct(),
            alternateTitles = altTitles.ifEmpty { manga.alternateTitles },
        )
    }

    private fun scanUrl(mangaUrl: String, scanSubPath: String = "scan/vf"): String =
        normalizeUrl(mangaUrl).trimEnd('/') + "/" + scanSubPath.trim('/') + "/"

    private fun discoverScanPaths(mangaUrl: String): List<String> {
        val html = get(normalizeUrl(mangaUrl))
        val found = PANNEAU_SCAN_REGEX.findAll(html).map { it.groupValues[1].trim('/') }
            .filter { it.isNotBlank() && it != "url" && !it.contains('"') }
            .distinct()
            .toList()
        return if (found.isNotEmpty()) found else listOf("scan/vf")
    }

    private fun fetchScanContext(mangaUrl: String, preferredScanBase: String? = null): Pair<String, Pair<String, org.json.JSONObject>> {
        val candidates = buildList {
            if (preferredScanBase != null) add(preferredScanBase)
            add(scanUrl(mangaUrl, "scan/vf"))
        }.distinct()
        var lastError: Exception? = null
        for (candidate in candidates) {
            try {
                val oeuvre = Jsoup.parse(get(candidate)).selectFirst("#titreOeuvre")?.text()?.trim()?.ifBlank { null }
                    ?: continue
                val apiUrl = "$base/s2/scans/get_nb_chap_et_img.php?oeuvre=${URLEncoder.encode(oeuvre, "UTF-8")}"
                val json = org.json.JSONObject(get(apiUrl))
                if (json.has("error")) {
                    lastError = SourceParseException("API Anime-Sama: ${json.optString("error")}", apiUrl)
                    continue
                }
                return candidate to (oeuvre to json)
            } catch (e: Exception) {
                e.rethrowIfControl()
                lastError = e
            }
        }
        // Fallback: zjisti alternativni scan cestu z detailu (napr. scan_noir-et-blanc/vf).
        if (preferredScanBase == null) {
            for (sub in discoverScanPaths(mangaUrl)) {
                val candidate = scanUrl(mangaUrl, sub)
                if (candidate in candidates) continue
                try {
                    val oeuvre = Jsoup.parse(get(candidate)).selectFirst("#titreOeuvre")?.text()?.trim()?.ifBlank { null }
                        ?: continue
                    val apiUrl = "$base/s2/scans/get_nb_chap_et_img.php?oeuvre=${URLEncoder.encode(oeuvre, "UTF-8")}"
                    val json = org.json.JSONObject(get(apiUrl))
                    if (json.has("error")) {
                        lastError = SourceParseException("API Anime-Sama: ${json.optString("error")}", apiUrl)
                        continue
                    }
                    return candidate to (oeuvre to json)
                } catch (e: Exception) {
                    e.rethrowIfControl()
                    lastError = e
                }
            }
        }
        throw lastError ?: SourceParseException("Scan stránka / titreOeuvre nenalezeny", scanUrl(mangaUrl))
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        val (resolvedScanUrl, pair) = fetchScanContext(manga.url)
        val counts = pair.second
        val names = counts.names()
            ?: throw SourceParseException("Prázdný seznam kapitol z API Anime-Sama", resolvedScanUrl)
        val chapters = (0 until names.length()).mapNotNull { i ->
            val key = names.getString(i)
            val num = key.toFloatOrNull() ?: return@mapNotNull null
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = "$resolvedScanUrl$key",
                name = "Chapitre $key",
                chapterNumber = num,
                dateUpload = 0L,
            )
        }.sortedByDescending { it.chapterNumber }
        if (chapters.isEmpty()) {
            throw SourceParseException("Žádné platné kapitoly v API Anime-Sama", resolvedScanUrl)
        }
        chapters
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val normalizedChapUrl = normalizeUrl(chapter.url).trimEnd('/')
        val chapNum = normalizedChapUrl.substringAfterLast('/')
        val scanBase = normalizedChapUrl.substringBeforeLast('/') + "/"
        val (_, pair) = fetchScanContext(chapter.mangaUrl, preferredScanBase = scanBase)
        val (oeuvre, counts) = pair
        val nbImages = counts.optInt(chapNum, 0)
        if (nbImages <= 0) {
            throw SourceParseException("Kapitola $chapNum nemá žádné stránky v API Anime-Sama", normalizedChapUrl)
        }
        val encodedOeuvre = URLEncoder.encode(oeuvre, "UTF-8").replace("+", "%20")
        (1..nbImages).map { i ->
            val url = "$base/s2/scans/$encodedOeuvre/$chapNum/$i.jpg"
            Page(i - 1, url, url)
        }
    }

    companion object {
        private val LEGACY_DOMAIN_REGEX = Regex("""^https?://(?:www\.)?anime-sama\.(?:to|fr)(?=/|$)""", RegexOption.IGNORE_CASE)
        private val PANNEAU_SCAN_REGEX = Regex("""panneauScan\(\s*"[^"]+"\s*,\s*"([^"]+)"\s*\)""")
    }
}

// ── ScanVF (FR) ───────────────────────────────────────────────────────────────
@Singleton
class ScanVFSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id       = "scanvf"
    override val name     = "ScanVF 🇫🇷"
    override val language = "fr"
    override val homepageUrl get() = base
    private val base      = "https://www.scan-vf.net"

    private fun get(url: String) = client.newCall(
        Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Referer", base).build()
    ).execute().use { it.bodyOrThrow(url) }

    // Web prošel redesignem na Bootstrap "media" karty (audit 2026-07-27) - stare
    // selektory (.manga-poster/.bsx/.novel-item) uz nikde v HTML neexistuji, proto
    // appka vzdy vracela prazdny seznam. Karta: div.media > div.media-left a.thumbnail
    // (obalka obrazku) + div.media-body h5.media-heading a.chart-title (nazev+odkaz).
    // Listing ma fixni "sort=views" - web jine razeni vypisu neumi (audit:
    // latest == popular), prepinac razeni v UI by byl dekorace.
    override val supportsSortOrder: Boolean get() = false

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.genres.isNotEmpty()) {
            return@withContext try { parseMediaList(Jsoup.parse(get(filterListUrl(filter.genres.first(), page)))) }
            catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        try {
            parseMediaList(Jsoup.parse(get("$base/manga-list?page=$page&sort=views")))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        // Genre archiv (AJAX "/filterList?cat=...") nema parametr pro fulltextovy
        // dotaz zaroven - stejne jako u Madary tak pri vybranem zanru filtr
        // vyhrava a textovy dotaz se ignoruje.
        if (filter.genres.isNotEmpty()) {
            return@withContext try { parseMediaList(Jsoup.parse(get(filterListUrl(filter.genres.first(), page)))) }
            catch (e: Exception) { e.rethrowIfControl(); emptyList() }
        }
        // Web nema server-side fulltext stranku - "/?s=" vraci jen layout bez
        // vysledku (audit 2026-10). Existuje ale JSON autocomplete endpoint
        // "/search?query=X" -> {"suggestions":[{"value":nazev,"data":slug}]}
        // (jQuery autocomplete plugin, overeno zive).
        if (page > 1) return@withContext emptyList()
        try {
            val q = URLEncoder.encode(query.trim(), "UTF-8")
            val json = org.json.JSONObject(get("$base/search?query=$q"))
            val suggestions = json.optJSONArray("suggestions") ?: return@withContext emptyList()
            (0 until suggestions.length()).mapNotNull { i ->
                val s = suggestions.getJSONObject(i)
                val slug = s.optString("data").ifBlank { null } ?: return@mapNotNull null
                val title = s.optString("value").ifBlank { null } ?: return@mapNotNull null
                SManga(sourceId = id, url = "$base/$slug", title = title, coverUrl = null)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    private fun parseMediaList(doc: org.jsoup.nodes.Document): List<SManga> =
        doc.select("div.media").mapNotNull { el ->
            val a = el.selectFirst(".media-heading a.chart-title") ?: return@mapNotNull null
            val href = a.attr("href").ifBlank { return@mapNotNull null }
            val titleText = a.text().trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SManga(sourceId = id, url = href,
                title    = titleText,
                coverUrl = el.selectFirst(".media-left img")?.attr("src"))
        }

    // Detailni strana kazde mangy odkazuje na sve zanry pres "/manga-list/category/{slug}"
    // (dt "Catégories" v postrannim panelu, zive overeno), ale sidebar na /manga-list
    // ("Parcourir suivant la categorie") ma navic hotovy kompletni seznam vsech 32 zanru
    // s citelnymi anglickymi nazvy a numeric "?cat=N" odkazem - numericke ID i slug funguji
    // v AJAX endpointu /filterList stejne (zive overeno, oba vraci identicky vysledek),
    // takze appka pouziva numericke ID z tohodle sidebaru jako [FilterTag.id].
    override val supportsTagFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val doc = Jsoup.parse(get("$base/manga-list"))
            val tags = doc.select("ul.list-category a.category").mapNotNull { a ->
                val catId = Regex("""[?&]cat=([^&]+)""").find(a.attr("href"))?.groupValues?.get(1)
                    ?.ifBlank { null } ?: return@mapNotNull null
                val label = a.text().trim().ifBlank { null } ?: return@mapNotNull null
                FilterTag(id = catId, label = label)
            }.distinctBy { it.id }
            tagListCache.put(tags)
            tags
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    // Radi vzdy podle zhlednuti (sestupne) - stejna vychozi logika, jakou uz getPopular
    // pouziva pro nefiltrovany vypis ("sort=views"), jen pres jiny (AJAX) endpoint.
    private fun filterListUrl(catId: String, page: Int): String {
        val cat = URLEncoder.encode(catId, "UTF-8")
        return "$base/filterList?page=$page&cat=$cat&alpha=&sortBy=views&asc=false&author=&artist=&tag="
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(manga.url))
            val author = doc.select("dt:matchesOwn((?i)Auteur)").first()?.nextElementSibling()?.text()?.trim()
            val status = doc.select("dt:matchesOwn((?i)Statut)").first()?.nextElementSibling()?.text()?.trim()
            manga.copy(
                coverUrl    = doc.selectFirst(".thumbnail img, img[itemprop=image]")?.attr("src") ?: manga.coverUrl,
                author      = author?.takeIf { it.isNotBlank() },
                status      = status?.takeIf { it.isNotBlank() },
                genres      = doc.select(".tag-links a").map { it.text().trim() }.filter { it.isNotBlank() },
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    // Kapitoly jsou v h5.chapter-title-rtl > a (ne .chapter-list li a - ten uz neexistuje).
    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(manga.url))
            doc.select("h5.chapter-title-rtl a").mapIndexed { i, a ->
                val href = a.attr("href")
                val name = a.text().trim().ifBlank { "Chapitre ${i + 1}" }
                SChapter(sourceId = id, mangaUrl = manga.url, url = href, name = name,
                    chapterNumber = parseChapterNumber(name) ?: (i + 1).toFloat(),
                    dateUpload = 0L)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = Jsoup.parse(get(chapter.url))
            doc.select("img.img-responsive").mapIndexedNotNull { i, img ->
                val url = img.attr("data-src").trim().ifBlank { img.attr("src").trim() }.let { absoluteMediaUrl(base, it) }
                    ?: return@mapIndexedNotNull null
                Page(i, url, url)
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}

private fun String?.ifNullOrBlank(fallback: () -> Nothing): String =
    if (this.isNullOrBlank()) fallback() else this
