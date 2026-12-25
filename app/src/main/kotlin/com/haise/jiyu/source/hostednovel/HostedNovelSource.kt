package com.haise.jiyu.source.hostednovel

import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.ChapterPreviewOnlyException
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow
import com.haise.jiyu.source.unlessJsonNull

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
import org.jsoup.nodes.Document
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * HostedNovel (hostednovel.com) - redesignovano na vlastni Laravel/Vue
 * frontend, nikdy nebyla Madara. `?search=` parametr na /novels nefiltruje
 * server-side (jen klientsky JS komponent) - search proto stahne prvni
 * stranku a filtruje nazvy lokalne, stejny vzor jako
 * [com.haise.jiyu.source.hachirumi.HachirumiSource].
 *
 * Fáze 3 triáž (2026-12-15): web přešel na Laravel + Inertia.js v2 SSR.
 * Katalog i detail vrací HTTP 200, ale plný text každé kapitoly je na serveru
 * záměrně zkrácen (`content_truncated: true`, ořez uprostřed věty na ~2200 znaků
 * + `<p>&hellip;</p>`), a to i pro AJAX `X-Infinite-Chapter: 1` se session cookie.
 * Odemknutí plného textu vyžaduje Cloudflare Turnstile (`POST /api/chapter-content/{uuid}`
 * s tokenem z `challenges.cloudflare.com/turnstile/v0/api.js` — ověřeno v
 * `Show-CH6W4BiQ.js`). V inventuře proto reklasifikováno jako `CLOUDFLARE` (`cf_turnstile`).
 */
@Singleton
class HostedNovelSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "hostednovel"
    override val name = "HostedNovel"
    override val supportsSortOrder: Boolean get() = false
    override val contentType: String get() = "NOVEL"
    override val homepageUrl get() = base
    override val supportsTagFilter: Boolean get() = false // web nema zanrovou/tagovou taxonomii
    private val base = "https://hostednovel.com"

    // /novels prijima status= (any|ongoing|completed|hiatus) a sort=
    // (chapters|name|popular|release-rate) - overeno zive: completed 41 titulu,
    // ongoing 39, hiatus 31.
    override val supportsStatusFilter: Boolean get() = true
    override val availableStatuses: List<String> get() =
        listOf("ongoing", "completed", "hiatus")
    override val availableSorts: Set<String> get() = setOf("popular", "title")

    private val statusValues = mapOf(
        "ongoing" to "ongoing", "completed" to "completed", "hiatus" to "hiatus",
    )
    private val sortValues = mapOf("popular" to "popular", "title" to "name")

    private fun novelsUrl(filter: MangaFilter): String {
        val sort = sortValues[filter.sortBy] ?: "popular"
        val status = statusValues[filter.status] ?: "any"
        return "$base/novels?sort=$sort&status=$status"
    }

    private fun get(url: String): Document {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        val html = client.newCall(req).execute().use { it.bodyOrThrow(url) }
        return Jsoup.parse(html)
    }

    // Web je Laravel + Inertia v2 SSR: komplet data listing/detail nesou
    // <script data-page="app" type="application/json"> payload (overeno zive
    // 2026-12-23). HTML anchory nove nesou ani <p> titul, ani <img> cover -
    // legacy scraping proto z listing stranky nevytahuje nic pouzitelneho.
    private fun inertiaProps(doc: Document): JSONObject? {
        val raw = doc.selectFirst("script[data-page][type=\"application/json\"]")?.data()
            ?.trim().orEmpty()
        if (raw.isBlank()) return null
        return runCatching { JSONObject(raw).optJSONObject("props") }.getOrNull()
    }

    private fun parseList(doc: Document): List<SManga> {
        val novels = inertiaProps(doc)?.optJSONArray("novels")
        if (novels != null) {
            return (0 until novels.length()).mapNotNull { i ->
                val n = novels.optJSONObject(i) ?: return@mapNotNull null
                val href = n.optString("link").ifBlank { return@mapNotNull null }
                val title = n.optString("name").ifBlank { return@mapNotNull null }
                SManga(
                    sourceId = id,
                    url = href,
                    title = title,
                    coverUrl = n.optString("cover_url").ifBlank { null },
                    contentType = "NOVEL",
                )
            }
        }
        // Fallback pro pripad navratu klientskeho renderovani karet.
        return doc.select("a[href*=\"/novel/\"]")
            .filterNot { it.attr("href").contains("/chapter-") }
            .distinctBy { it.attr("href") }
            .mapNotNull { a ->
                val href = a.attr("href").ifBlank { return@mapNotNull null }
                val title = a.selectFirst("p")?.text()?.trim()
                    ?.ifBlank { null } ?: return@mapNotNull null
                val img = a.selectFirst("img")
                val cover = img?.attr("data-src")?.ifBlank { img.attr("src") }?.let { absoluteMediaUrl(base, it) }
                SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = "NOVEL")
            }
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        // "?page=" web ignoruje - archiv je jedna SSR stranka (~55 titulu), dalsi
        // obsah tahne Vue "load more" bez odhalitelneho endpointu. Bez teto
        // podminky by nekonecny scroll dokola pripojoval tutez stranku (audit DUP).
        if (page > 1) return@withContext emptyList()
        try { parseList(get(novelsUrl(filter))) } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (page > 1) return@withContext emptyList()
        try {
            // Textove hledani web server-side neumi (?search= ignoruje) -
            // filtrujeme nazvy lokalne nad abecedne razenym vypisem.
            val url = novelsUrl(filter.copy(sortBy = "title"))
            parseList(get(url)).filter { it.title.contains(query, ignoreCase = true) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    /** Popis chodí jednou jako prostý text, jindy jako HTML odstavce. */
    private fun plainText(raw: String): String? {
        val text = raw.unlessJsonNull() ?: return null
        val paragraphs = Jsoup.parse(text).select("p").map { it.text().trim() }.filter { it.isNotEmpty() }
        return paragraphs.joinToString("\n\n").ifBlank { null } ?: text.trim().ifBlank { null }
    }

    private fun ddFor(doc: Document, label: String): String? =
        doc.select("dt").firstOrNull { it.text().trim().trimEnd(':').equals(label, ignoreCase = true) }
            ?.nextElementSibling()?.text()?.trim()

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        try {
            val doc = get(manga.url)
            val novel = inertiaProps(doc)?.optJSONObject("novel")
            if (novel != null) {
                return@withContext manga.copy(
                    title = novel.optString("name").ifBlank { manga.title },
                    description = plainText(novel.optString("description")) ?: plainText(novel.optString("synopsis")),
                    author = novel.optString("author").ifBlank { null },
                    status = novel.optString("status").ifBlank { null }
                        ?.replaceFirstChar { it.uppercase() },
                    coverUrl = novel.optString("cover_url").ifBlank { null } ?: manga.coverUrl,
                    contentType = "NOVEL",
                )
            }
            manga.copy(
                title = doc.selectFirst("h1")?.text()?.trim() ?: manga.title,
                description = doc.selectFirst("div.prose div")?.text()?.trim()?.takeIf { it.isNotBlank() },
                author = ddFor(doc, "Author"),
                status = ddFor(doc, "Status"),
                contentType = "NOVEL",
            )
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    // Kapitoly jsou v Inertia payloadu strankovane (100/stranka, vzestupne -
    // Chaotic Sword God ma 41 stranek). id="chapters" je dnes jen prazdny
    // kotvici <span> bez obsahu, proto stary DOM selektor nachazel 0 kapitol
    // (audit FAIL 2026-12-23). ?page=N paginace vraci SSR HTML s vlastnim
    // chapters objektem pro danou stranku.
    private fun parseChaptersPayload(props: JSONObject, mangaUrl: String): Pair<List<SChapter>, Int> {
        val chapters = props.optJSONObject("chapters") ?: return emptyList<SChapter>() to 1
        val lastPage = chapters.optInt("last_page", 1)
        val data = chapters.optJSONArray("data") ?: return emptyList<SChapter>() to lastPage
        val parsed = (0 until data.length()).mapNotNull { i ->
            val c = data.optJSONObject(i) ?: return@mapNotNull null
            if (!c.optBoolean("is_visible", true)) return@mapNotNull null
            val href = c.optString("link").ifBlank { return@mapNotNull null }
            val num = c.optDouble("number", Double.NaN)
            if (num.isNaN()) return@mapNotNull null
            val date = runCatching {
                OffsetDateTime.parse(c.optString("publish_at")).toEpochSecond() * 1000L
            }.getOrDefault(0L)
            SChapter(
                sourceId = id,
                mangaUrl = mangaUrl,
                url = href,
                name = c.optString("title").ifBlank { "Chapter ${num.toInt()}" },
                chapterNumber = num.toFloat(),
                dateUpload = date,
            )
        }
        return parsed to lastPage
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val first = get(manga.url)
            val props = inertiaProps(first) ?: return@withContext emptyList()
            val (pageOne, lastPage) = parseChaptersPayload(props, manga.url)
            val all = pageOne.toMutableList()
            // Stranky 2..last - u novel s tisici kapitolami desitky requestu,
            // proto zdvořilostni jitter mezi nimi (ranobescom lekce z burst 429).
            for (pageNum in 2..lastPage) {
                kotlinx.coroutines.delay(150L + (0..150).random())
                val nextProps = inertiaProps(get("${manga.url}?page=$pageNum")) ?: break
                val (chunk, _) = parseChaptersPayload(nextProps, manga.url)
                if (chunk.isEmpty()) break
                all += chunk
            }
            all.distinctBy { it.url }.sortedByDescending { it.chapterNumber }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val doc = get(chapter.url)
            // Inertia payload props.chapter.parsed_content - HTML fragment odstavcu.
            val payload = inertiaProps(doc)?.optJSONObject("chapter")
            // Server text ucelove zkracuje (~2200 znaku, orez uprostred vety) a zbytek vydava jen
            // na webu po overeni (viz komentar tridy). Ukazku nesmime vydavat za celou kapitolu -
            // ctenar by nepoznal, ze chybi vetsina textu, a stazeni by ji ulozilo natrvalo.
            if (payload?.optBoolean("content_truncated") == true) {
                throw ChapterPreviewOnlyException(chapter.url)
            }
            val parsedContent = payload?.optString("parsed_content").orEmpty()
            val text = if (parsedContent.isNotBlank()) {
                Jsoup.parse(parsedContent).text().trim()
            } else {
                doc.selectFirst("div#chapter-content")?.text()?.trim().orEmpty()
            }
            if (text.isBlank()) emptyList() else listOf(Page(0, text, "novel://text"))
        } catch (e: ChapterPreviewOnlyException) { throw e
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
