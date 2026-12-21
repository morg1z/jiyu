package com.haise.jiyu.source.skythewood

import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.rethrowIfControl
import com.haise.jiyu.source.bodyOrThrow

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLEncoder
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton
import com.haise.jiyu.util.novelText

/**
 * skythewood.blogspot.com (puvodni ".sg" adresa v uzivatelove tabulce 302
 * presmerovava sem, overeno zive) - osobni Blogger blog s prekladem lehkych
 * romanu. Kazdy Blogger "label" (stitek) odpovida jedne prekladane serii
 * (napr. "Altina the Sword Princess", "Overlord", "Gamers", "Knight's & Magic"...).
 * Appka pouziva verejny Blogger GData JSON feed (Vzor A) misto HTML scrapovani.
 *
 * Seznam serii: root-level `feed.category` pole (overeno zive - JAKYKOLIV
 * "/feeds/posts/default?alt=json" dotaz vraci na urovni celeho feedu, ne jen
 * jednotlivych polozek, kompletni seznam VSECH 37 stitku pouzitych kdekoliv na
 * blogu, nezavisle na strankovani) minus rucne sestaveny blocklist obecnych/
 * mimotematickych stitku (Translation, Light Novel, Rant, Cafe, ...), ktere
 * neoznacuji samostatnou serii.
 *
 * DULEZITA CHYBA/OMEZENI BLOGGER FEEDU (overeno zive): strankovani pres CELY
 * blog bez filtru na label je nespolehlive - "start-index=1" vraci jen 4 z
 * deklarovanych 860 prispevku at uz s "max-results=500" nebo "orderby=published"
 * (zadny rozdil), zatimco "start-index=501" vraci uplne jine, korektni starsi
 * prispevky. Feed FILTROVANY podle konkretniho labelu je ale spolehlivy (overeno
 * zive na "Altina the Sword Princess", 89 vysledku) - strankovani funguje bez
 * mezer/prekryvu, pokud se dalsi "start-index" pocita jako soucet jiz skutecne
 * nactenych polozek (ne pozadovaneho "max-results", ktery Blogger tise oriznul
 * na promenlivy pocet dle velikosti obsahu, typicky 4-15 na jeden pozadavek).
 * getChapterList proto vzdy pracuje jen s per-label feedem, nikdy s celym blogem.
 *
 * "manga.url" je primo label-filtrovany feed endpoint
 * ("$base/feeds/posts/default/-/{label}?alt=json"), stejny trik jako u
 * HidamarisouTranslationsSource - getChapterList pak nemusi label znovu resit.
 * Kazda polozka feedu uz obsahuje PLNY text prispevku (`content.$t`) i staticky
 * "self" odkaz na jednotlivy prispevek - ten se uklada jako SChapter.url
 * (+ "&alt=json") a znovu se natahuje az v getPageList, aby se cely text
 * nemusel drzet v pameti mezi getChapterList a getPageList.
 *
 * Razeni: vychozi poradi per-label feedu je nejnovejsi->nejstarsi (overeno
 * zive), appka presto pro jistotu vysledky pred cislovanim kapitol explicitne
 * seradi podle "published" casove znamky (starsi->novejsi), aby cislovani
 * sedelo i kdyby poradi feedu nekdy neodpovidalo.
 *
 * NOVEL typ obsahu - getPageList vraci `Page(0, text, "novel://text")` stejne
 * jako HidamarisouTranslationsSource/NovelFullSource, text ziskany stripnutim
 * HTML z `content.$t` pres `Jsoup.parse(html).text()`.
 */
@Singleton
class SkythewoodSource @Inject constructor(private val client: OkHttpClient) : MangaSource {
    override val id = "skythewood"
    override val name = "Skythewood"
    override val supportsSortOrder: Boolean get() = false
    override val contentType = "NOVEL"
    override val homepageUrl get() = base
    override val supportsTagFilter: Boolean get() = false // web nema zanrovou/tagovou taxonomii
    private val base = "https://skythewood.blogspot.com"

    private fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .build()
        return client.newCall(req).execute().use { it.bodyOrThrow(url) }
    }

    // Stitky, ktere na tomto blogu neoznacuji samostatnou serii, ale obecne/
    // mimotematicke prispevky (overeno zive projitim ukazky nadpisu/obsahu
    // pro kazdy z 37 stitku ve feedu).
    private val nonSeriesLabels = setOf(
        "translation", "light novel", "web novel", "rant", "cafe", "death",
        "summary", "lewd", "food", "beta", "shadowskyexe", "webcomic",
    )

    private fun decodeHtmlEntities(text: String): String = Jsoup.parse(text).text()

    private fun encodeLabel(label: String): String =
        URLEncoder.encode(label, "UTF-8").replace("+", "%20")

    private fun labelToManga(label: String, cover: String?): SManga = SManga(
        sourceId = id,
        url = "$base/feeds/posts/default/-/${encodeLabel(label)}?alt=json",
        title = decodeHtmlEntities(label),
        coverUrl = cover,
    )

    /** Blogger thumbnail je s72 nahled - /s72-c/ -> /s400-c/ pro pouzitelny cover. */
    private fun upgradeThumbnail(url: String): String =
        url.replace(Regex("/s\\d+(-c)?/"), "/s400-c/")

    /** Cache seznamu sérií (blog má statický seznam ~25 štítků), aby search() nestahoval 25+ feedů znovu. */
    @Volatile private var cachedSeries: List<SManga>? = null

    /**
     * Feed s max-results=150 obsahuje zaroven feed-level kategorie (vsechny
     * stitky blogu) i entry-level thumbnaily. NEFILTROVANY feed ale Blogger
     * tise orizava (viz komentar tridy - typicky jen ~4 polozky), takze vetsina
     * labelu cover z nej nema. Pro chybejici labely se proto dotazeme per-label
     * feedu v omezenych davkach po 4 (misto neomezeneho fan-outu vsech 25+ najednou).
     */
    private suspend fun fetchSeries(): List<SManga> {
        cachedSeries?.let { return it }
        val feed = JSONObject(get("$base/feeds/posts/default?alt=json&max-results=150"))
            .optJSONObject("feed") ?: return emptyList()
        val coverByLabel = mutableMapOf<String, String>()
        feed.optJSONArray("entry")?.let { entries ->
            for (i in 0 until entries.length()) {
                val e = entries.optJSONObject(i) ?: continue
                val thumb = e.optJSONObject("media\$thumbnail")?.optString("url")
                    ?.takeIf { it.isNotBlank() }?.let(::upgradeThumbnail) ?: continue
                val cats = e.optJSONArray("category") ?: continue
                for (j in 0 until cats.length()) {
                    cats.optJSONObject(j)?.optString("term")?.trim()?.ifBlank { null }
                        ?.let { coverByLabel.putIfAbsent(it, thumb) }
                }
            }
        }
        val cats = feed.optJSONArray("category") ?: return emptyList()
        val labels = (0 until cats.length()).mapNotNull { i ->
            cats.optJSONObject(i)?.optString("term")?.trim()?.ifBlank { null }
        }.filter { it.lowercase() !in nonSeriesLabels }.distinct()

        val missing = labels.filter { coverByLabel[it] == null }
        if (missing.isNotEmpty()) {
            coroutineScope {
                for (batch in missing.chunked(4)) {
                    batch.map { label ->
                        async {
                            label to runCatching {
                                JSONObject(get("$base/feeds/posts/default/-/${encodeLabel(label)}?alt=json&max-results=1"))
                                    .optJSONObject("feed")?.optJSONArray("entry")?.optJSONObject(0)
                                    ?.optJSONObject("media\$thumbnail")?.optString("url")
                                    ?.takeIf { it.isNotBlank() }?.let(::upgradeThumbnail)
                            }.getOrNull()
                        }
                    }.awaitAll().forEach { (label, thumb) ->
                        if (thumb != null) coverByLabel[label] = thumb
                    }
                }
            }
        }
        val result = labels.map { labelToManga(it, coverByLabel[it]) }
        if (result.isNotEmpty()) cachedSeries = result
        return result
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (page > 1) return@withContext emptyList()
            fetchSeries()
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        try {
            if (page > 1) return@withContext emptyList()
            fetchSeries().filter { it.title.contains(query, ignoreCase = true) }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        if (!manga.coverUrl.isNullOrBlank()) return@withContext manga
        // manga.url je label-filtrovany feed - prvni polozka nese thumbnail.
        try {
            val thumb = JSONObject(get("${manga.url}&max-results=1"))
                .optJSONObject("feed")?.optJSONArray("entry")?.optJSONObject(0)
                ?.optJSONObject("media\$thumbnail")?.optString("url")
                ?.takeIf { it.isNotBlank() }?.let(::upgradeThumbnail)
            if (thumb != null) manga.copy(coverUrl = thumb) else manga
        } catch (e: Exception) { e.rethrowIfControl(); manga }
    }

    private fun selfLink(entry: JSONObject): String? {
        val links = entry.optJSONArray("link") ?: return null
        for (i in 0 until links.length()) {
            val l = links.optJSONObject(i) ?: continue
            if (l.optString("rel") == "self") return l.optString("href").ifBlank { null }
        }
        return null
    }

    private fun parseIsoDate(iso: String): Long = try {
        OffsetDateTime.parse(iso).toInstant().toEpochMilli()
    } catch (e: Exception) { e.rethrowIfControl(); 0L }

    private data class RawPost(val title: String, val selfHref: String, val published: Long)

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        try {
            val raws = mutableListOf<RawPost>()
            var start = 1
            var iterations = 0
            // Záměrně sekvenční: Blogger tiše ořezává max-results=150 na proměnlivý
            // počet položek podle velikosti HTML obsahu (4-15), takže další start-index
            // nejde určit dopředu bez odpovědi předchozí stránky.
            while (iterations < 40) {
                iterations++
                val json = JSONObject(get("${manga.url}&max-results=150&start-index=$start"))
                val entries = json.optJSONObject("feed")?.optJSONArray("entry") ?: break
                if (entries.length() == 0) break
                for (i in 0 until entries.length()) {
                    val e = entries.optJSONObject(i) ?: continue
                    val href = selfLink(e) ?: continue
                    val title = decodeHtmlEntities(e.optJSONObject("title")?.optString("\$t").orEmpty())
                        .ifBlank { "Chapter" }
                    val published = parseIsoDate(e.optJSONObject("published")?.optString("\$t").orEmpty())
                    raws += RawPost(title, href, published)
                }
                start += entries.length()
            }
            raws.sortedBy { it.published }.mapIndexed { idx, r ->
                SChapter(
                    sourceId = id, mangaUrl = manga.url,
                    url = "${r.selfHref}?alt=json",
                    name = r.title, chapterNumber = (idx + 1).toFloat(),
                    dateUpload = r.published,
                )
            }
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        try {
            val entry = JSONObject(get(chapter.url)).optJSONObject("entry") ?: return@withContext emptyList()
            val html = entry.optJSONObject("content")?.optString("\$t").orEmpty()
            val text = Jsoup.parse(html).body().let { c -> c.novelText().ifBlank { c.text().trim() } }
            if (text.isBlank()) emptyList() else listOf(Page(0, text, "novel://text"))
        } catch (e: Exception) { e.rethrowIfControl(); emptyList() }
    }
}
