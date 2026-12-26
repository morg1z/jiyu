package com.haise.jiyu.source.hentaifox

import com.haise.jiyu.util.lazySrc
import com.haise.jiyu.util.resolveSourceUrl
import com.haise.jiyu.util.absoluteMediaUrl
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.executeCancellable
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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * hentaifox.com - nhentai-styl doujinshi galerie (vlastni ExHentai-like sablona,
 * stejny engine jako imhentai.xxx / hentaizap.com, ale s vlastnimi URL cestami).
 * Cela galerie = jedna "kapitola" (viz NhentaiSource). Detail stranka nema plne
 * rozliseni obrazku primo v HTML, jen thumbnaily (".../{n}t.jpg") a pocet stran -
 * plna URL se ziska az z reader stranky "/g/{id}/{n}/" (tag #gimg, atribut
 * data-src). Pripona souboru (jpg/webp/png) se LISI stranku od stranky, proto se
 * musi resolvovat lenive pres getImageUrl - nejde ji odhadnout z thumbnailu.
 */
@Singleton
class HentaiFoxSource @Inject constructor(private val client: OkHttpClient) : MangaSource {

    override val id = "hentaifox"
    override val name = "HentaiFox"
    override val supportsSortOrder: Boolean get() = false
    override val isAdult = true
    override val homepageUrl get() = base

    private val base = "https://hentaifox.com"

    private suspend fun get(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP_124)
            .header("Referer", "$base/")
            .build()
        return client.newCall(req).executeCancellable { it.bodyOrThrow(url) }
    }

    private suspend fun fetchDoc(url: String): Document = Jsoup.parse(get(url), url)

    private fun parseThumb(thumb: Element): SManga? {
        val a = thumb.selectFirst("div.inner_thumb a[href^=/gallery/]") ?: return null
        val href = a.attr("href").ifBlank { return null }
        val title = thumb.selectFirst("div.caption h2.g_title a")?.text()?.trim()
            ?.ifBlank { null } ?: return null
        val cover = thumb.selectFirst("img")?.let { img ->
            img.lazySrc().orEmpty()
        }?.trim()?.ifBlank { null }
        return SManga(sourceId = id, url = href, title = title, coverUrl = cover, contentType = "MANGA")
    }

    private fun parseList(doc: Document): List<SManga> =
        doc.select("div.lc_galleries div.thumb").mapNotNull(::parseThumb).distinctBy { it.url }

    // Plny seznam tagu ma pres 2000 polozek (viz /tags/) - prilis mnoho na hardcode
    // nebo zive stahovani celeho seznamu. Site ale ma i mnohem hrubsi, jen 7polozkovou
    // taxonomii "Categories" (/categories/) - artist-cg/doujinshi/image-set/manga/misc/
    // non-h/western - lehka na dotahnuti a live overena, ze skutecne filtruje vypis
    // (/category/{slug}/ vraci odlisne galerie nez / i nez jine kategorie).
    override val supportsTagFilter: Boolean get() = true

    private val tagListCache = TagListCache()

    override suspend fun getAvailableTags(): List<FilterTag> = withContext(Dispatchers.IO) {
        tagListCache.get()?.let { return@withContext it }
        try {
            val catDoc = fetchDoc("$base/categories/")
            val categories = catDoc.select("div.tag_item a.tag_btn, a.tag_btn[href^=/category/]").mapNotNull { a ->
                val href = a.attr("href").ifBlank { return@mapNotNull null }
                val slug = href.trim('/').substringAfterLast('/')
                val label = a.selectFirst("h3.list_tag")?.text()?.trim()?.ifBlank { null } ?: return@mapNotNull null
                FilterTag(id = slug, label = label, kind = "genre")
            }.distinctBy { it.id }

            // Vedle 7 kategorií dotáhneme i populární tagy z /tags/popular/ (ověřeno živě:
            // "big breasts", "sole female", "sole male"... -> /tag/{slug}/pag/{page}/).
            val popularTags = try {
                fetchDoc("$base/tags/popular/").select("a.tag_btn[href^=/tag/]").mapNotNull { a ->
                    val slug = a.attr("href").removePrefix("/tag/").trim('/').ifBlank { return@mapNotNull null }
                    val label = a.selectFirst("h3.list_tag")?.text()?.trim()?.ifBlank { null }
                        ?: a.ownText().trim().ifBlank { return@mapNotNull null }
                    FilterTag(id = slug, label = label, kind = "tag")
                }.distinctBy { it.id }
            } catch (e: Exception) {
                e.rethrowIfControl()
                emptyList()
            }

            val combined = categories + popularTags
            if (popularTags.isNotEmpty()) tagListCache.put(combined)
            combined
        } catch (e: Exception) { e.rethrowIfControl(); throw e }
    }

    // Stranka 1 kategorie/tagu je na /{type}/{slug}/, dalsi stranky pouzivaji "/pag/N/".
    private fun taxonomyUrl(type: String, slug: String, page: Int): String =
        if (page <= 1) "$base/$type/$slug/" else "$base/$type/$slug/pag/$page/"

    override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.tags.isNotEmpty()) {
            return@withContext parseList(fetchDoc(taxonomyUrl("tag", filter.tags.first(), page)))
        }
        if (filter.genres.isNotEmpty()) {
            return@withContext parseList(fetchDoc(taxonomyUrl("category", filter.genres.first(), page)))
        }
        val url = if (page <= 1) "$base/" else "$base/page/$page/"
        parseList(fetchDoc(url))
    }

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = withContext(Dispatchers.IO) {
        if (filter.tags.isNotEmpty()) {
            return@withContext parseList(fetchDoc(taxonomyUrl("tag", filter.tags.first(), page)))
        }
        if (filter.genres.isNotEmpty()) {
            return@withContext parseList(fetchDoc(taxonomyUrl("category", filter.genres.first(), page)))
        }
        if (query.isBlank()) return@withContext getPopular(page, filter)
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        parseList(fetchDoc("$base/search/?q=$q&page=$page"))
    }

    // a.tag_btn ma uvnitr jeste <span class='t_badge'>pocet</span> - ownText() vezme jen
    // text patrici primo elementu <a> (jmeno tagu), ne text vnoreneho span s citacem.
    private fun parseTagGroup(doc: Document, cssClass: String): List<String> =
        doc.select("ul.$cssClass li a.tag_btn").map { it.ownText().trim() }.filter { it.isNotBlank() }

    override suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        val doc = fetchDoc(resolveSourceUrl(base, manga.url))
        val title = doc.selectFirst("h1")?.text()?.trim()?.ifBlank { null } ?: manga.title
        val artists = parseTagGroup(doc, "artists")
        val tags = parseTagGroup(doc, "tags")
        val categories = parseTagGroup(doc, "categories")
        val pages = doc.selectFirst("span.i_text.pages")?.text()?.trim()

        manga.copy(
            title = title,
            author = artists.firstOrNull(),
            artist = artists.firstOrNull(),
            genres = tags,
            description = pages,
            status = categories.firstOrNull(),
        )
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        listOf(
            SChapter(
                sourceId = id,
                mangaUrl = manga.url,
                url = manga.url,
                name = manga.title,
                chapterNumber = 1f,
                dateUpload = 0L,
            )
        )
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        val doc = fetchDoc(resolveSourceUrl(base, chapter.url))
        val galleryId = chapter.url.trim('/').substringAfterLast('/')
        // "Pages: N" v span.i_text.pages je autoritativni soucet - thumby se
        // renderuji jen pro prvnich ~10 stran (audit 2026-11: Pages: 70 pri
        // 10 gallery_thumb divech), pocitat je stranky usekne.
        val count = doc.selectFirst("span.i_text.pages")?.text()?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }
            ?: doc.select("div#append_thumbs div.gallery_thumb").size.takeIf { it > 0 }
            ?: return@withContext emptyList()
        (1..count).map { n -> Page(index = n - 1, url = "$base/g/$galleryId/$n/") }
    }

    override suspend fun getImageUrl(page: Page): String = withContext(Dispatchers.IO) {
        val doc = fetchDoc(page.url)
        doc.selectFirst("img#gimg")?.let { img ->
            img.lazySrc().orEmpty()
        }?.trim()?.let { absoluteMediaUrl(base, it) } ?: page.url
    }
}
