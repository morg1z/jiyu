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

    @Test
    fun `manhwaz custom searchUrl, genres tagPrefix, status selector and whitespace-padded images work`() = runTest {
        val manhwazListHtml = """
            <html><body>
            <a href="${server.url("/genres/action/")}">Action</a>
            <a href="${server.url("/genres/manhwa/")}">Manhwa</a>
            <div class="page-item-detail">
              <div class="item-thumb"><a href="${server.url("/manga/eleceed/")}" title="Eleceed"><img data-src="https://manhwaz.com/wp-content/uploads/eleceed.jpg" /></a></div>
              <div class="post-title"><h3><a href="${server.url("/manga/eleceed/")}">Eleceed</a></h3></div>
            </div>
            </body></html>
        """.trimIndent()
        val manhwazDetailHtml = """
            <html><body>
            <div class="summary__content show-more"><p>Kaiden hides inside a street cat.</p></div>
            <div class="post-status">
              <div class="post-content_item"><div class="summary-heading"><h5>Release</h5></div><div class="summary-content"><a href="/release/2020/">2020</a></div></div>
              <div class="post-content_item"><div class="summary-heading"><h5>Status</h5></div><div class="summary-content">OnGoing</div></div>
            </div>
            </body></html>
        """.trimIndent()
        val manhwazChaptersHtml = """
            <ul class="main version-chap">
              <li class="wp-manga-chapter"><a href="${server.url("/manga/eleceed/chapter-431/")}">Chapter 431</a></li>
            </ul>
        """.trimIndent()
        val manhwazPagesHtml = """
            <html><body>
            <div class="reading-content">
              <img id="image-0" src="&#9;&#10;https://manhwaz.com/wp-content/uploads/WP-manga/data/eleceed/0.jpg" class="wp-manga-chapter-img" />
              <img id="image-1" src="  https://manhwaz.com/wp-content/uploads/WP-manga/data/eleceed/1.jpg  " class="wp-manga-chapter-img" />
            </div>
            </body></html>
        """.trimIndent()
        val seenPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                seenPaths += path
                return when {
                    path == "/manga/?m_orderby=views" || path == "/manga/" -> MockResponse().setBody(manhwazListHtml)
                    path == "/?s=eleceed&post_type=wp-manga" -> MockResponse().setBody(manhwazListHtml)
                    path == "/?s=eleceed&post_type=wp-manga&paged=2" -> MockResponse().setBody(manhwazListHtml)
                    path == "/genres/action/" -> MockResponse().setBody(manhwazListHtml)
                    path == "/manga/eleceed/" -> MockResponse().setBody(manhwazDetailHtml)
                    request.method == "POST" && path == "/manga/eleceed/ajax/chapters/" -> MockResponse().setBody(manhwazChaptersHtml)
                    path == "/manga/eleceed/chapter-431/" -> MockResponse().setBody(manhwazPagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val manhwazSource = MadaraSource(
            id = "ext:manhwaz",
            name = "Manhwaz",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            selectors = MadaraSelectors.DEFAULT.copy(
                status = "div.post-content_item:has(h5:contains(Status)) .summary-content, div.post-status .summary-content",
            ),
            contentTypeOverride = "MANHWA",
            listPath = "manga",
            tagPrefix = "genres",
            popularUrl = { root, page, orderby ->
                if (page <= 1) "$root/manga/?m_orderby=$orderby" else "$root/manga/page/$page/?m_orderby=$orderby"
            },
            searchUrl = { root, query, page ->
                val q = java.net.URLEncoder.encode(query, "UTF-8")
                if (page <= 1) "$root/?s=$q&post_type=wp-manga" else "$root/?s=$q&post_type=wp-manga&paged=$page"
            },
            genreUrl = { root, slug, page ->
                if (page <= 1) "$root/genres/$slug/" else "$root/genres/$slug/page/$page/"
            },
            inGlobalSearch = false,
        )

        val list = manhwazSource.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("Eleceed", list[0].title)
        assertEquals("MANHWA", list[0].contentType)

        assertEquals(1, manhwazSource.search("eleceed", 1).size)
        assertEquals(1, manhwazSource.search("eleceed", 2).size)
        assertTrue(seenPaths.contains("/?s=eleceed&post_type=wp-manga"))
        assertTrue(seenPaths.contains("/?s=eleceed&post_type=wp-manga&paged=2"))

        val tags = manhwazSource.getAvailableTags()
        assertEquals(listOf("action", "manhwa"), tags.map { it.id })
        assertEquals(1, manhwazSource.getPopular(1, com.haise.jiyu.source.MangaFilter(genres = listOf("action"))).size)

        val details = manhwazSource.getMangaDetails(list[0])
        assertEquals("OnGoing", details.status)
        assertEquals("Kaiden hides inside a street cat.", details.description)

        val chapters = manhwazSource.getChapterList(list[0])
        assertEquals(1, chapters.size)
        assertEquals(431f, chapters[0].chapterNumber)

        val pages = manhwazSource.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals("https://manhwaz.com/wp-content/uploads/WP-manga/data/eleceed/0.jpg", pages[0].url)
        assertEquals("https://manhwaz.com/wp-content/uploads/WP-manga/data/eleceed/1.jpg", pages[1].url)
    }

    @Test
    fun `manhuaplus manga-genre taxonomy, ajax chapters and reading-content images parse cleanly`() = runTest {
        val mpArchiveHtml = """
            <html><body>
            <a href="${server.url("/manga-genre/action/")}">Action</a>
            <a href="${server.url("/manga-genre/martial-arts/")}">Martial Arts</a>
            <div class="page-item-detail">
              <a href="${server.url("/manga/martial-peak/")}" title="Martial Peak"><img data-src="https://cdn.manhuaplus.com/covers/mp.jpg" /></a>
            </div>
            </body></html>
        """.trimIndent()
        val mpChaptersHtml = """
            <ul><li class="wp-manga-chapter"><a href="${server.url("/manga/martial-peak/chapter-3862/")}">Chapter 3862</a></li></ul>
        """.trimIndent()
        val mpPagesHtml = """
            <html><body>
            <div class="reading-content">
              <img decoding="async" src="https://cdn.manhuaplus.com/2025/12/22/RFBlEg.jpg" alt="1" />
              <img decoding="async" src="https://cdn.manhuaplus.com/2025/12/22/RFBKuT.jpg" alt="2" />
            </div>
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/manga/page/") || path == "/manga/" -> MockResponse().setBody(mpArchiveHtml)
                    path.startsWith("/manga-genre/action/") -> MockResponse().setBody(mpArchiveHtml)
                    request.method == "POST" && path == "/manga/martial-peak/ajax/chapters/" -> MockResponse().setBody(mpChaptersHtml)
                    path == "/manga/martial-peak/chapter-3862/" -> MockResponse().setBody(mpPagesHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val mpSource = MadaraSource(
            id = "manhuaplus",
            name = "Manhuaplus",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            contentTypeOverride = "MANHUA",
            isAdultOverride = true,
            tagPrefix = "manga-genre",
        )

        val tags = mpSource.getAvailableTags()
        assertEquals(listOf("action", "martial-arts"), tags.map { it.id })
        val list = mpSource.getPopular(1, com.haise.jiyu.source.MangaFilter(genres = listOf("action")))
        assertEquals(1, list.size)
        assertEquals("MANHUA", list[0].contentType)

        val chapters = mpSource.getChapterList(list[0])
        assertEquals(3862f, chapters[0].chapterNumber)
        val pages = mpSource.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals("https://cdn.manhuaplus.com/2025/12/22/RFBlEg.jpg", pages[0].url)
    }

    @Test
    fun `lightnovelheaven novel-list archive, series detail and REAL_TEXT extraction work`() = runTest {
        val lnhArchiveHtml = """
            <html><body>
            <a href="${server.url("/genre/fantasy/")}">Fantasy</a>
            <div class="page-item-detail">
              <a href="${server.url("/series/predatory-marriage-novel/")}" title="Predatory Marriage"><img src="https://lightnovelheaven.com/wp-content/uploads/pm.jpg" /></a>
            </div>
            </body></html>
        """.trimIndent()
        val lnhChaptersHtml = """
            <ul><li class="wp-manga-chapter"><a href="${server.url("/series/predatory-marriage-novel/chapter-398/")}">Chapter 398 - Snow in the Desert</a></li></ul>
        """.trimIndent()
        val lnhChapterHtml = """
            <html><body>
            <div class="reading-content">
              <p>Under Genin’s gentle guidance, Leah stepped inside the house.</p>
              <p>The warmth within was just as comforting as the garden outside.</p>
            </div>
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/novel-list/") -> MockResponse().setBody(lnhArchiveHtml)
                    path.startsWith("/genre/fantasy/") -> MockResponse().setBody(lnhArchiveHtml)
                    request.method == "POST" && path == "/series/predatory-marriage-novel/ajax/chapters/" -> MockResponse().setBody(lnhChaptersHtml)
                    path == "/series/predatory-marriage-novel/chapter-398/" -> MockResponse().setBody(lnhChapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val lnhSource = MadaraSource(
            id = "ext:lightnovelheaven",
            name = "LightNovelHeaven",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            contentTypeOverride = "NOVEL",
            listPath = "novel-list",
            tagPrefix = "genre",
            inGlobalSearch = false,
        )

        val tags = lnhSource.getAvailableTags()
        assertEquals(listOf("fantasy"), tags.map { it.id })
        val list = lnhSource.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("NOVEL", list[0].contentType)

        val chapters = lnhSource.getChapterList(list[0])
        assertEquals(398f, chapters[0].chapterNumber)
        val pages = lnhSource.getPageList(chapters[0])
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertEquals(
            "Under Genin’s gentle guidance, Leah stepped inside the house.\n\n" +
                "The warmth within was just as comforting as the garden outside.",
            pages[0].url,
        )
    }

    @Test
    fun `getAvailableTags drops empty (0) genres, sorts descending by count, and falls back to genres page`() = runTest {
        val genresPageHtml = """
            <html><body>
            <a href="${server.url("/manga-genre/empty-genre/")}">Empty Genre (0)</a>
            <a href="${server.url("/manga-genre/small-genre/")}"><span>Small Genre</span><em>3</em></a>
            <a href="${server.url("/manga-genre/popular-genre/")}">Popular Genre (1,250)</a>
            </body></html>
        """.trimIndent()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when (path) {
                    "/genres/" -> MockResponse().setBody(genresPageHtml)
                    "/manga/" -> MockResponse().setBody("<html><body>no genre links</body></html>")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val countedSource = MadaraSource(
            id = "madara:counted",
            name = "Counted Madara",
            baseUrl = server.url("/").toString(),
            client = OkHttpClient(),
            tagPrefix = "manga-genre",
        )

        val tags = countedSource.getAvailableTags()
        assertEquals(listOf("popular-genre", "small-genre"), tags.map { it.id })
        assertEquals("Small Genre (3)", tags[1].label)
    }
}
