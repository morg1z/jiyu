package com.haise.jiyu.source.i18n

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import com.haise.jiyu.util.SourceParseException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Fixtury podle živého HTML/JSON na `anime-sama.tv` (ověřeno 2026-12-15 po přesunu
 * z `anime-sama.to`): karty `div.as-carte.as-carte-oeuvre` v `#list_catalog`,
 * server-side `type[]=Scans`, `tri=note|ajout|titre`, `search=...`, detail s
 * `.oe-affiche img` / `#synopsisText` / `.oe-genres a.genre-pill`, a interní JSON API
 * `/s2/scans/get_nb_chap_et_img.php?oeuvre=...`.
 */
class AnimeSamaSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: AnimeSamaSource
    private val requestedPaths = mutableListOf<String>()

    private val listHtml = """
        <html><body>
        <input type="checkbox" name="genre[]" value="Action" />
        <input type="checkbox" name="genre[]" value="Aventure" />
        <div id="list_catalog" class="overflow-y-scroll">
          <div class="as-carte as-carte-oeuvre" data-url="/catalogue/one-piece/" data-nom="One Piece" data-img="https://cdn.example.com/one-piece-full.jpg">
            <a class="as-carte-lien" href="https://anime-sama.tv/catalogue/one-piece/">
              <div class="as-carte-image">
                <img src="https://cdn.example.com/one-piece-thumb.webp" alt="" loading="lazy">
              </div>
              <div class="as-carte-texte">
                <h3 class="as-carte-titre" title="One Piece">One Piece</h3>
              </div>
            </a>
          </div>
        </div>
        </body></html>
    """.trimIndent()

    private val emptyCatalogHtml = """
        <html><body><div id="list_catalog"></div></body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <div class="oe-affiche"><img src="https://cdn.example.com/one-piece-cover.jpg" alt="One Piece"></div>
        <h1 id="titreOeuvre" class="oe-titre">One Piece </h1>
        <p id="titreAlter" class="oe-alters">Wan Pisu, ONE PIECE</p>
        <p id="synopsisText">Gold Roger était le roi des pirates.</p>
        <div class="oe-genres">
          <a class="genre-pill" href="/catalogue/?genre[]=Action">Action</a>
          <a class="genre-pill" href="/catalogue/?genre[]=Aventure">Aventure</a>
        </div>
        <script>
          panneauScan("Scans (couleur)", "scan/vf");
          panneauScan("Scans (noir et blanc)", "scan_noir-et-blanc/vf");
        </script>
        </body></html>
    """.trimIndent()

    private val scanPageHtml = """
        <html><body><h4 id="titreOeuvre">One Piece Couleur</h4></body></html>
    """.trimIndent()

    private val chapterCountsJson = """{"1":2,"2":3}"""

    @Before
    fun setUp() {
        requestedPaths.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when {
                    path.startsWith("/s2/scans/get_nb_chap_et_img.php?oeuvre=One+Piece+Couleur") ->
                        MockResponse().setBody(chapterCountsJson)
                    path == "/catalogue/one-piece/scan/vf/" -> MockResponse().setBody(scanPageHtml)
                    path == "/catalogue/one-piece/" || path == "/catalogue/one-piece" -> MockResponse().setBody(detailHtml)
                    path.startsWith("/catalogue/") && path.contains("search=nomatch") -> MockResponse().setBody(emptyCatalogHtml)
                    path.startsWith("/catalogue/") -> MockResponse().setBody(listHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = AnimeSamaSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `homepage points to anime-sama tv and getPopular parses as-carte-oeuvre cards`() = runTest {
        assertEquals("https://anime-sama.tv", source.homepageUrl)
        assertEquals("fr", source.language)
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("One Piece", result[0].title)
        assertEquals("https://anime-sama.tv/catalogue/one-piece/", result[0].url)
        assertEquals("https://cdn.example.com/one-piece-thumb.webp", result[0].coverUrl)
        assertTrue(requestedPaths.last().contains("type%5B%5D=Scans"))
        assertTrue(requestedPaths.last().contains("tri=note"))
    }

    @Test
    fun `getPopular maps latest and title sort orders to tri param`() = runTest {
        source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertTrue(requestedPaths.last().contains("tri=ajout"))
        source.getPopular(1, MangaFilter(sortBy = "title"))
        assertTrue(requestedPaths.last().contains("tri=titre"))
    }

    @Test
    fun `search passes query server-side and returns empty list for legitimate no-hit catalog`() = runTest {
        val hit = source.search("one piece", 1)
        assertEquals(1, hit.size)
        assertTrue(requestedPaths.last().contains("search=one+piece"))

        val miss = source.search("nomatch", 1)
        assertTrue(miss.isEmpty())
    }

    @Test
    fun `getAvailableTags parses genre checkboxes`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("Action", "Aventure"), tags.map { it.id })
    }

    @Test
    fun `getMangaDetails migrates legacy anime-sama to URLs and parses synopsis, cover, genres`() = runTest {
        val legacyManga = SManga(sourceId = "animesama", url = "https://anime-sama.to/catalogue/one-piece/", title = "Old", coverUrl = null)
        val details = source.getMangaDetails(legacyManga)
        assertEquals("One Piece", details.title)
        assertEquals("https://cdn.example.com/one-piece-cover.jpg", details.coverUrl)
        assertEquals("Gold Roger était le roi des pirates.", details.description)
        assertEquals(listOf("Action", "Aventure"), details.genres)
        assertEquals(listOf("Wan Pisu", "ONE PIECE"), details.alternateTitles)
    }

    @Test
    fun `getChapterList and getPageList resolve oeuvre via scan vf and scans JSON API`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals(1f, chapters[1].chapterNumber)

        val pages = source.getPageList(chapters.first { it.chapterNumber == 1f })
        assertEquals(2, pages.size)
        assertEquals("https://anime-sama.tv/s2/scans/One%20Piece%20Couleur/1/1.jpg", pages[0].url)
        assertEquals("https://anime-sama.tv/s2/scans/One%20Piece%20Couleur/1/2.jpg", pages[1].url)
    }

    @Test
    fun `broken HTML throws SourceParseException and HTTP 500 throws IOException instead of masking empty`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html><body>broken</body></html>")
        }
        assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPopular(1) }
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500)
        }
        assertThrows(IOException::class.java) {
            runBlocking { source.getPopular(1) }
        }
    }
}
