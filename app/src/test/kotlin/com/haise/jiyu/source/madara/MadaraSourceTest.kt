package com.haise.jiyu.source.madara

import com.haise.jiyu.source.SManga
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Overuje MadaraSource proti staticke fixture s bezným Madara markupem
 * (bez zavislosti na zivem webu - viz CLAUDE.md TODO o neoverenem parseru).
 */
class MadaraSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: MadaraSource

    private val listHtml = """
        <html><body>
        <div class="page-item-detail">
          <a href="/manga/one-piece/" title="One Piece"><img data-src="https://cdn.example.com/one-piece.jpg" /></a>
        </div>
        <div class="page-item-detail">
          <a href="/manga/naruto/" title="Naruto"><img src="https://cdn.example.com/naruto.jpg" /></a>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <div class="summary__content"><p>A great pirate adventure.</p></div>
        <div class="post-status"><div class="summary-content">Vychází</div></div>
        </body></html>
    """.trimIndent()

    // Reálná struktura pole "Type" v Madara šabloně - ověřeno živým stažením mangaread.org,
    // mangasushi.org a coffeemanga.ink (viz komentář u MadaraSource.getMangaDetails).
    private val detailHtmlManhwa = """
        <html><body>
        <div class="summary__content"><p>A revenge story.</p></div>
        <div class="post-content_item"><div class="summary-heading"><h5>Genre(s)</h5></div><div class="summary-content"><a href="#">Action</a></div></div>
        <div class="post-content_item"><div class="summary-heading"><h5>Type</h5></div><div class="summary-content">Manhwa</div></div>
        <div class="post-status"><div class="summary-content">Vychází</div></div>
        </body></html>
    """.trimIndent()

    // Realny pripad z mangaread.org ("The Former Supreme"): pole "Type" tam u
    // nekterych titulu neobsahuje klasifikaci, ale seznam alternativnich nazvu
    // ("Supreme Job Change, ...") - normalizeContentType() ho spravne nerozpozna
    // a vrati null. Klasifikace je ale i tak dohledatelna v "Genre(s)" - Madara
    // weby tam casto maji format ("Manga"/"Manhwa"/"Manhua"/"Novel") jako jeden
    // ze zanru.
    private val detailHtmlTypeFieldIsAltTitles = """
        <html><body>
        <div class="summary__content"><p>A cultivation revenge story.</p></div>
        <div class="post-content_item"><div class="summary-heading"><h5>Genre(s)</h5></div><div class="summary-content"><a href="#">Action</a>, <a href="#">Manhwa</a>, <a href="#">Martial Arts</a></div></div>
        <div class="post-content_item"><div class="summary-heading"><h5>Type</h5></div><div class="summary-content">Supreme Job Change, The Former Absolute Supreme</div></div>
        <div class="post-status"><div class="summary-content">Vychází</div></div>
        </body></html>
    """.trimIndent()

    private val chaptersHtml = """
        <ul>
          <li class="wp-manga-chapter"><a href="/manga/one-piece/chapter-1092/">Chapter 1092</a><span class="chapter-release-date"><i>July 1, 2026</i></span></li>
          <li class="wp-manga-chapter"><a href="/manga/one-piece/chapter-1091/">Chapter 1091</a><span class="chapter-release-date"><i>June 24, 2026</i></span></li>
        </ul>
    """.trimIndent()

    private val pagesHtml = """
        <html><body>
        <div class="reading-content">
          <img data-src="https://cdn.example.com/one-piece/1092/01.jpg" />
          <img data-src="https://cdn.example.com/one-piece/1092/02.jpg" />
        </div>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    request.method == "POST" && path.contains("/ajax/chapters/") -> MockResponse().setBody(chaptersHtml)
                    path.startsWith("/manga/page/") -> MockResponse().setBody(listHtml)
                    path.startsWith("/page/") && path.contains("post_type=wp-manga") -> MockResponse().setBody(listHtml)
                    path == "/manga/one-piece/" -> MockResponse().setBody(detailHtml)
                    path == "/manga/naruto/" -> MockResponse().setBody(detailHtmlManhwa)
                    path == "/manga/former-supreme/" -> MockResponse().setBody(detailHtmlTypeFieldIsAltTitles)
                    path == "/manga/one-piece/chapter-1092/" -> MockResponse().setBody(pagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = MadaraSource(
            id = "madara:test",
            name = "Test Madara",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses title, url and cover from standard Madara list markup`() = runTest {
        val result = source.getPopular(1)

        assertEquals(2, result.size)
        assertEquals("One Piece", result[0].title)
        assertEquals("https://cdn.example.com/one-piece.jpg", result[0].coverUrl)
        assertTrue(result[0].url.endsWith("/manga/one-piece/"))
        // druhá položka nemá title atribut, spoléhá se na text odkazu + src fallback
        assertEquals("Naruto", result[1].title)
        assertEquals("https://cdn.example.com/naruto.jpg", result[1].coverUrl)
    }

    @Test
    fun `getMangaDetails extracts description and status`() = runTest {
        val manga = source.getPopular(1).first()

        val details = source.getMangaDetails(manga)

        assertEquals("A great pirate adventure.", details.description)
        assertEquals("Vychází", details.status)
    }

    @Test
    fun `getMangaDetails falls back to the site override when the page has no Type field`() = runTest {
        val manga = source.getPopular(1).first()

        val details = source.getMangaDetails(manga)

        assertEquals("MANGA", details.contentType)
    }

    @Test
    fun `getMangaDetails prefers the page's own Type field over the site-wide override`() = runTest {
        // "naruto" nema vlastni title atribut na listovaci karte, takze zdroj title odvodi
        // z textu odkazu - viz "getPopular parses..." test. Zdroj sam je nastaveny na MANGA,
        // ale detail teto konkretni polozky rika Manhwa - presne situace z mangaread.org,
        // kde smichany web ma pevny odhad za cely web, ale kazdy titul uvadi typ zvlast.
        val manga = source.getPopular(1)[1]

        val details = source.getMangaDetails(manga)

        assertEquals("MANHWA", details.contentType)
    }

    @Test
    fun `getPopular tags every item with the site's own content type immediately, not always MANGA`() = runTest {
        // Driv parseMangaList() nikdy nenastavovalo contentType, takze kazda polozka v
        // Prochazet/pri pridani do knihovny dostala vychozi "MANGA" z SManga() - bez ohledu
        // na contentTypeOverride zdroje - dokud si ji uzivatel rucne neobnovil (refreshMangaDetails).
        // Manhwa/manhua/novel zdroje tak vzdy ukazovaly spatny stitek, dokud nedoslo k refreshi.
        val manhuaSource = MadaraSource(
            id = "madara:test-manhua-list",
            name = "Test Manhua List",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            contentTypeOverride = "MANHUA",
        )

        val result = manhuaSource.getPopular(1)

        assertEquals("MANHUA", result[0].contentType)
    }

    @Test
    fun `getMangaDetails falls back to a Manga-Manhwa-Manhua-Novel tag in Genre(s) when the Type field isn't a classification`() = runTest {
        // "The Former Supreme" na mangaread.org: pole "Type" tam obsahuje seznam
        // alternativnich nazvu, ne klasifikaci - normalizeContentType ho neuzna, takze by
        // to bez fallbacku spadlo zpet na site-wide override "MANGA", presne jako predtim.
        val manga = SManga(sourceId = source.id, url = server.url("/manga/former-supreme/").toString(), title = "The Former Supreme", coverUrl = null)

        val details = source.getMangaDetails(manga)

        assertEquals("MANHWA", details.contentType)
    }

    @Test
    fun `getMangaDetails without a Type field respects a non-default site override`() = runTest {
        val manhuaSource = MadaraSource(
            id = "madara:test-manhua",
            name = "Test Manhua",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            contentTypeOverride = "MANHUA",
        )
        val manga = manhuaSource.getPopular(1).first()

        val details = manhuaSource.getMangaDetails(manga)

        assertEquals("MANHUA", details.contentType)
    }

    @Test
    fun `getChapterList parses chapters from the AJAX endpoint`() = runTest {
        val manga = source.getPopular(1).first()

        val chapters = source.getChapterList(manga)

        assertEquals(2, chapters.size)
        assertEquals(1092f, chapters[0].chapterNumber)
        assertTrue(chapters[0].url.endsWith("/manga/one-piece/chapter-1092/"))
    }

    @Test
    fun `getPageList extracts image URLs from reading-content`() = runTest {
        val manga = source.getPopular(1).first()
        val chapter = source.getChapterList(manga).first()

        val pages = source.getPageList(chapter)

        assertEquals(2, pages.size)
        assertEquals("https://cdn.example.com/one-piece/1092/01.jpg", pages[0].url)
        assertEquals("https://cdn.example.com/one-piece/1092/02.jpg", pages[1].url)
    }

    @Test
    fun `custom popularUrl and searchUrl override the default WordPress permalink paths`() = runTest {
        val customSource = MadaraSource(
            id = "madara:custom",
            name = "Custom Madara",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            popularUrl = { root, page, _ -> "$root/genre/manga?page=$page" },
            searchUrl = { root, query, page -> "$root/search?s=$query&page=$page" },
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/genre/manga") -> MockResponse().setBody(listHtml)
                    path.startsWith("/search") -> MockResponse().setBody(listHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        assertEquals(2, customSource.getPopular(1).size)
        assertEquals(2, customSource.search("one piece", 1).size)
    }

    @Test
    fun `getPageList extracts paragraph text for NOVEL content type`() = runTest {
        val novelPagesHtml = """
            <html><body>
            <div class="reading-content">
              <p>First paragraph.</p>
              <p>Second paragraph.</p>
            </div>
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    request.method == "POST" && path.contains("/ajax/chapters/") -> MockResponse().setBody(chaptersHtml)
                    path.startsWith("/manga/page/") -> MockResponse().setBody(listHtml)
                    path == "/manga/one-piece/" -> MockResponse().setBody(detailHtml)
                    path == "/manga/one-piece/chapter-1092/" -> MockResponse().setBody(novelPagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val novelSource = MadaraSource(
            id = "madara:novel",
            name = "Test Madara Novel",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            contentTypeOverride = "NOVEL",
        )
        val manga = novelSource.getPopular(1).first()
        val chapter = novelSource.getChapterList(manga).first()

        val pages = novelSource.getPageList(chapter)

        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertEquals("First paragraph.\n\nSecond paragraph.", pages[0].url)
    }

    @Test
    fun `cocomic custom asura-card MadaraSelectors parse listing, details, chapters and pages`() = runTest {
        val cocomicListHtml = """
            <html><body><div class="asura-comics-grid">
            <article class="asura-card">
              <div class="asura-card-poster">
                <a href="${server.url("/manga/cheat-batter/")}" aria-label="The Cheat Batter">
                  <img src="https://cocomic.co/wp-content/uploads/cover.webp" alt="The Cheat Batter">
                </a>
              </div>
              <div class="asura-card-body">
                <a href="${server.url("/manga/cheat-batter/")}" class="asura-card-title">The Cheat Batter</a>
              </div>
            </article>
            </div></body></html>
        """.trimIndent()
        val cocomicDetailHtml = """
            <html><body>
            <div class="asura-synopsis-content"><p>A baseball manhwa synopsis.</p></div>
            <div class="asura-chap-card" data-index="104">
              <a href="${server.url("/manga/cheat-batter/chapter-104/")}" class="chap-card-left">
                <span class="chap-bolt">⚡</span><span class="chap-name">Ch. 104</span>
              </a>
            </div>
            </body></html>
        """.trimIndent()
        val cocomicPagesHtml = """
            <html><body>
            <div class="asura-stream-images">
              <img src="https://img.cocomic.co/cheat-batter/chapter-104/001.webp" data-src="https://img.cocomic.co/cheat-batter/chapter-104/001.webp">
              <img src="https://img.cocomic.co/cheat-batter/chapter-104/002.webp" data-src="https://img.cocomic.co/cheat-batter/chapter-104/002.webp">
            </div>
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/manga/page/") -> MockResponse().setBody(cocomicListHtml)
                    path == "/manga/cheat-batter/" -> MockResponse().setBody(cocomicDetailHtml)
                    path == "/manga/cheat-batter/chapter-104/" -> MockResponse().setBody(cocomicPagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val cocomicSource = MadaraSource(
            id = "cocomic",
            name = "Cocomic",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            selectors = MadaraSelectors(
                listItem = "article.asura-card, div.c-tabs-item__content, div.page-item-detail",
                titleLink = "a.asura-card-title, .post-title a, a[href]",
                description = "div.asura-synopsis-content, div.summary__content, div.description-summary",
                chapterList = ".asura-chap-card, li.wp-manga-chapter",
                pageImage = "div.asura-stream-images img, div.reading-content img, div.page-break img",
            ),
            contentTypeOverride = "MANHWA",
            isAdultOverride = true,
            supportsTags = false,
        )

        val list = cocomicSource.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("The Cheat Batter", list[0].title)
        assertEquals("https://cocomic.co/wp-content/uploads/cover.webp", list[0].coverUrl)

        val details = cocomicSource.getMangaDetails(list[0])
        assertEquals("A baseball manhwa synopsis.", details.description)

        val chapters = cocomicSource.getChapterList(list[0])
        assertEquals(1, chapters.size)
        assertEquals(104f, chapters[0].chapterNumber)

        val pages = cocomicSource.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals("https://img.cocomic.co/cheat-batter/chapter-104/001.webp", pages[0].url)
        assertEquals("https://img.cocomic.co/cheat-batter/chapter-104/002.webp", pages[1].url)
    }

    @Test
    fun `gedecomix custom mc-card MadaraSelectors parse listing, details, ajax chapters and pages`() = runTest {
        val gedeListHtml = """
            <html><body><div class="mc-grid">
            <article class="mc-card">
              <a class="mc-card__cover" href="${server.url("/porncomic/ai-collab-redoxa/")}">
                <img src="https://gedecomix.com/static/2023/05/AI-Collab-Redoxa-386x556.webp" class="mc-card__img" alt="AI Collab [Redoxa]" />
              </a>
              <div class="mc-card__body">
                <h2 class="mc-card__title"><a href="${server.url("/porncomic/ai-collab-redoxa/")}">AI Collab [Redoxa]</a></h2>
              </div>
            </article>
            </div></body></html>
        """.trimIndent()
        val gedeDetailHtml = """
            <html><body>
            <span class="mc-tag mc-tag--status mc-tag--completed">Completed</span>
            <div class="mc-summary__text"><p>Adult comic summary.</p></div>
            </body></html>
        """.trimIndent()
        val gedeAjaxChaptersHtml = """
            <ul class="main version-chap no-volumn">
              <li class="wp-manga-chapter"><a href="${server.url("/porncomic/ai-collab-redoxa/ai-collab-2/")}">AI Collab 2</a></li>
              <li class="wp-manga-chapter"><a href="${server.url("/porncomic/ai-collab-redoxa/ai-collab-1/")}">AI Collab 1</a></li>
            </ul>
        """.trimIndent()
        val gedePagesHtml = """
            <html><body>
            <img class="mc-rpage__img" src="https://gedecomix.com/static/WP-manga/data/x/1.jpg" />
            <img class="mc-rpage__img" src="https://gedecomix.com/static/WP-manga/data/x/2.jpg" />
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/porncomic/page/") -> MockResponse().setBody(gedeListHtml)
                    path == "/porncomic/ai-collab-redoxa/" -> MockResponse().setBody(gedeDetailHtml)
                    path == "/porncomic/ai-collab-redoxa/ajax/chapters/" -> MockResponse().setBody(gedeAjaxChaptersHtml)
                    path == "/porncomic/ai-collab-redoxa/ai-collab-2/" -> MockResponse().setBody(gedePagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val gedeSource = MadaraSource(
            id = "ext:gedecomix",
            name = "GedeComix",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            selectors = MadaraSelectors(
                listItem = "article.mc-card, div.c-tabs-item__content, div.page-item-detail",
                titleLink = "h2.mc-card__title a, .post-title a, a[href]",
                description = ".mc-summary__text, div.summary__content, div.description-summary",
                status = ".mc-tag--status, div.post-status .summary-content, .post-content_item .summary-content",
                chapterList = "li.wp-manga-chapter, .mc-chapter",
                pageImage = "img.mc-rpage__img, div.reading-content img, div.page-break img",
            ),
            isAdultOverride = true,
            listPath = "porncomic",
            tagPrefix = "comics-tag",
            supportsTags = false,
        )

        val list = gedeSource.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("AI Collab [Redoxa]", list[0].title)
        assertEquals("https://gedecomix.com/static/2023/05/AI-Collab-Redoxa-386x556.webp", list[0].coverUrl)

        val details = gedeSource.getMangaDetails(list[0])
        assertEquals("Adult comic summary.", details.description)
        assertEquals("Completed", details.status)

        val chapters = gedeSource.getChapterList(list[0])
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)

        val pages = gedeSource.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals("https://gedecomix.com/static/WP-manga/data/x/1.jpg", pages[0].url)
        assertEquals("https://gedecomix.com/static/WP-manga/data/x/2.jpg", pages[1].url)
    }
}
