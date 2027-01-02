package com.haise.jiyu.source

import com.haise.jiyu.source.hitomi.HitomiSource
import com.haise.jiyu.source.i18n.JapscanSource
import com.haise.jiyu.source.manga18club.Manga18ClubSource
import com.haise.jiyu.source.mangahome.MangaHomeSource
import com.haise.jiyu.source.ranobescom.RanobesComSource
import com.haise.jiyu.source.weloma.WeLoMaSource
import com.haise.jiyu.source.wuxiabox.WuxiaBoxSource
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** Regrese stránkování a silent-drop chyb napříč klasickými scrapovanými zdroji. */
class ClassicSourcesPaginationAndErrorTest {

    private val servers = mutableListOf<MockWebServer>()

    @After
    fun tearDown() {
        servers.forEach { it.shutdown() }
    }

    private fun server(handler: (RecordedRequest) -> MockResponse): MockWebServer {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
        server.start()
        servers += server
        return server
    }

    // ─── Japscan: POST /ls/ autocomplete, žádný fallback na popular ──────────

    @Test
    fun `japscan search posts to ls endpoint, never falls back to popular, and ends after first batch`() = runTest {
        val bodies = CopyOnWriteArrayList<String>()
        val paths = CopyOnWriteArrayList<String>()
        val server = server { request ->
            val body = request.body.readUtf8()
            bodies += body
            paths += request.path.orEmpty()
            when {
                request.path == "/ls/" && body == "search=naruto" -> MockResponse()
                    .addHeader("Content-Type", "application/json")
                    .setBody("""[{"name":"Naruto","image":"/imgs/mangas/naruto.jpg","url":"/manga/naruto/"}]""")
                request.path == "/ls/" -> MockResponse()
                    .addHeader("Content-Type", "application/json")
                    .setBody("[]")
                // Kdyby starý fallback stále existoval, tady by vrátil fake výsledek.
                request.path.orEmpty().startsWith("/mangas/") -> MockResponse().setBody(
                    """<html><body><div class="d-flex flex-column"><a class="text-dark" href="/manga/fake/">Fake</a></div></body></html>""",
                )
                else -> MockResponse().setResponseCode(404)
            }
        }
        val source = JapscanSource(redirectingClient(server))

        val found = source.search("naruto", 1)
        val missing = source.search("nic-nenalezeno", 1)
        val beforePage2 = server.requestCount
        val page2 = source.search("naruto", 2)

        assertEquals(1, found.size)
        assertEquals("Naruto", found[0].title)
        assertEquals("/manga/naruto/", found[0].url)
        assertEquals("https://www.japscan.foo/imgs/mangas/naruto.jpg", found[0].coverUrl)
        assertTrue("prázdná shoda nesmí fallbackovat na popular", missing.isEmpty())
        assertTrue("page 2 autocomplete dávky musí skončit", page2.isEmpty())
        assertEquals("page 2 nesmí opakovat HTTP request", beforePage2, server.requestCount)
        assertTrue(paths.none { it.startsWith("/mangas/") })
        assertEquals(listOf("search=naruto", "search=nic-nenalezeno"), bodies)

        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals("/ls/", first.path)
        assertEquals("XMLHttpRequest", first.getHeader("X-Requested-With"))
    }

    // ─── Ranobes: path-based /search/<q>/page/N/ ─────────────────────────────

    private fun ranobesListing(title: String, slug: String) = """
        <html><body>
        <article class="story"><h2 class="title"><a href="/ranobe/$slug.html">$title</a></h2></article>
        </body></html>
    """.trimIndent()

    @Test
    fun `ranobes search uses encoded path pagination`() = runTest {
        val server = server { request ->
            when (request.path) {
                "/search/one%20piece/" -> MockResponse().setBody(ranobesListing("One Piece", "1-one-piece"))
                "/search/one%20piece/page/2/" -> MockResponse().setBody(ranobesListing("One Piece Second", "2-one-piece-second"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val source = RanobesComSource(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient(),
        )

        val page1 = source.search("one piece", 1)
        val page2 = source.search("one piece", 2)

        assertEquals("One Piece", page1.single().title)
        assertEquals("One Piece Second", page2.single().title)
        assertEquals("/search/one%20piece/", server.takeRequest().path)
        assertEquals("/search/one%20piece/page/2/", server.takeRequest().path)
    }

    @Test
    fun `ranobes treats redirect back to first search page as end of pagination`() = runTest {
        val server = server { request ->
            when (request.path) {
                "/search/narrow/page/2/" -> MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "/search/narrow/")
                "/search/narrow/" -> MockResponse().setBody(ranobesListing("Narrow", "narrow"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val source = RanobesComSource(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient(),
        )

        assertTrue(source.search("narrow", 2).isEmpty())
    }

    // ─── WuxiaBox: EmpireCMS searchid je nulově indexovaný ───────────────────

    private fun wuxiaResults(title: String, slug: String, paginationSearchId: String? = null) = buildString {
        append("<html><body><ul><li class=\"novel-item\"><a href=\"/novel/$slug.html\">")
        append("<h4 class=\"novel-title\">$title</h4></a></li></ul>")
        if (paginationSearchId != null) {
            append("<a href=\"/e/search/result/index.php?page=1&amp;searchid=$paginationSearchId\">2</a>")
        }
        append("</body></html>")
    }

    private fun wuxiaServer(searchId: String, firstHtml: String, secondHtml: String? = null): MockWebServer =
        server { request ->
            when {
                request.path == "/e/search/index.php" && request.method == "POST" -> MockResponse()
                    .setResponseCode(302)
                    .addHeader("Location", "/e/search/result/?searchid=$searchId")
                request.path == "/e/search/result/?searchid=$searchId" -> MockResponse().setBody(firstHtml)
                secondHtml != null && request.path == "/e/search/result/index.php?page=1&searchid=$searchId" ->
                    MockResponse().setBody(secondHtml)
                else -> MockResponse().setResponseCode(404)
            }
        }

    @Test
    fun `wuxiabox reuses searchid and maps logical page two to zero based page one`() = runTest {
        val server = wuxiaServer(
            searchId = "abc",
            firstHtml = wuxiaResults("First Search", "first", paginationSearchId = "abc"),
            secondHtml = wuxiaResults("Second Search", "second"),
        )
        val source = WuxiaBoxSource(redirectingClient(server))

        val page1 = source.search("test", 1)
        val page2 = source.search("test", 2)

        assertEquals("First Search", page1.single().title)
        assertEquals("Second Search", page2.single().title)
        assertEquals("POST", server.takeRequest().method)
        assertEquals("/e/search/result/?searchid=abc", server.takeRequest().path)
        assertEquals("/e/search/result/index.php?page=1&searchid=abc", server.takeRequest().path)
    }

    @Test
    fun `wuxiabox without a pagination link ends instead of repeating first results`() = runTest {
        val server = wuxiaServer(
            searchId = "narrow",
            firstHtml = wuxiaResults("Only Result", "only"),
        )
        val source = WuxiaBoxSource(redirectingClient(server))

        assertEquals(1, source.search("only", 1).size)
        val requestsBeforePage2 = server.requestCount
        assertTrue(source.search("only", 2).isEmpty())
        assertEquals("bez pagination odkazu se page 2 nesmí vůbec dotazovat", requestsBeforePage2, server.requestCount)
    }

    // ─── Hitomi: scan-forward přes prázdné filtrované Nozomi slices ─────────

    private fun nozomiResponse(vararg ids: Long): MockResponse {
        val bytes = ByteArray(ids.size * 4)
        ids.forEachIndexed { index, id ->
            bytes[index * 4] = (id ushr 24).toByte()
            bytes[index * 4 + 1] = (id ushr 16).toByte()
            bytes[index * 4 + 2] = (id ushr 8).toByte()
            bytes[index * 4 + 3] = id.toByte()
        }
        return MockResponse().setBody(Buffer().write(bytes))
    }

    private fun hitomiBlock(id: Long, title: String) = """
        <html><body><h1 class="lillie"><a href="/g/$id.html" title="$title">$title</a></h1></body></html>
    """.trimIndent()

    @Test
    fun `hitomi search scans forward through empty filtered nozomi slices`() = runTest {
        val ranges = CopyOnWriteArrayList<String>()
        val server = server { request ->
            when {
                request.path == "/index-all.nozomi" -> {
                    val range = request.getHeader("Range").orEmpty()
                    ranges += range
                    when (range) {
                        "bytes=0-99" -> nozomiResponse(101)
                        "bytes=100-199" -> nozomiResponse(102)
                        "bytes=200-299" -> nozomiResponse(103)
                        "bytes=300-399" -> nozomiResponse(104)
                        else -> nozomiResponse()
                    }
                }
                request.path == "/galleryblock/101.html" -> MockResponse().setBody(hitomiBlock(101, "Alpha"))
                request.path == "/galleryblock/102.html" -> MockResponse().setBody(hitomiBlock(102, "Beta"))
                request.path == "/galleryblock/103.html" -> MockResponse().setBody(hitomiBlock(103, "Needle Gallery"))
                request.path == "/galleryblock/104.html" -> MockResponse().setBody(hitomiBlock(104, "Needle Later"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        val source = HitomiSource(redirectingClient(server))

        val filter = MangaFilter(sortBy = "latest")
        val result = source.search("needle", 1, filter)
        val page2 = source.search("needle", 2, filter)

        assertEquals("Needle Gallery", result.single().title)
        assertEquals("page 2 musí pokračovat za spotřebovanou slicí, ne vracet stejnou shodu", "Needle Later", page2.single().title)
        assertEquals(listOf("bytes=0-99", "bytes=100-199", "bytes=200-299", "bytes=300-399"), ranges)
    }

    @Test
    fun `hitomi malformed gallery json throws descriptive ioexception`() = runTest {
        val server = server { request ->
            when (request.path) {
                "/galleries/123.js" -> MockResponse().setBody("var galleryinfo = {broken;")
                "/galleries/456.js" -> MockResponse().setBody("var galleryinfo = {\"id\":456};")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val source = HitomiSource(redirectingClient(server))

        val malformed = try {
            source.getPageList(SChapter("hitomi", "/g/123.html", "/galleries/123", "Gallery", 1f, 0L))
            throw AssertionError("poškozený gallery JSON musí vyhodit IOException")
        } catch (e: IOException) {
            e
        }
        assertTrue(malformed.message.orEmpty().contains("poškozený JSON payload"))

        val missingFiles = try {
            source.getPageList(SChapter("hitomi", "/g/456.html", "/galleries/456", "Gallery", 1f, 0L))
            throw AssertionError("gallery JSON bez files musí vyhodit IOException")
        } catch (e: IOException) {
            e
        }
        assertTrue(missingFiles.message.orEmpty().contains("neobsahuje pole files"))
    }

    // ─── MangaHome: výpadek fallbacku není prázdný seznam kapitol ───────────

    @Test
    fun `mangahome chapter fallback propagates io failure for retry`() = runTest {
        val server = server { request ->
            when (request.path) {
                "/manga/test" -> MockResponse().setBody("<html><body><h1>Test</h1></body></html>")
                "/manga/test/" -> MockResponse().setResponseCode(500).setBody("fanfox down")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val source = MangaHomeSource(redirectingClient(server))

        try {
            source.getChapterList(SManga("mangahome", "/manga/test", "Test", null))
            fail("výpadek FanFox fallbacku nesmí vrátit prázdné kapitoly")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("HTTP 500"))
        }
    }

    // ─── Base64 čtečky: majority failure není tiše zahozená kapitola ────────

    private fun b64(value: String): String = Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    @Test
    fun `manga18club throws when majority of base64 page entries is broken`() = runTest {
        val html = """
            <html><body><script>
            var slides_p_path = ["${b64("https://cdn.example.com/1.jpg")}","!!!!","%%%%"];
            </script></body></html>
        """.trimIndent()
        val server = server { request ->
            if (request.path == "/chapter") MockResponse().setBody(html) else MockResponse().setResponseCode(404)
        }
        val source = Manga18ClubSource(redirectingClient(server))

        try {
            source.getPageList(SChapter("manga18club", "/m", "https://manga18.club/chapter", "Chapter", 1f, 0L))
            fail("většinově rozbitý base64 payload musí selhat")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("2 z 3"))
        }
    }

    @Test
    fun `weloma throws when majority of base64 page entries is broken`() = runTest {
        val html = buildString {
            append("<html><body>")
            append("<img class='chapter-img' data-img='${b64("https://cdn.example.com/1.jpg")}'>")
            append("<img class='chapter-img' data-img='!!!!'>")
            append("<img class='chapter-img' data-img='%%%%'>")
            append("</body></html>")
        }
        val server = server { request ->
            if (request.path == "/c/ch1") MockResponse().setBody(html) else MockResponse().setResponseCode(404)
        }
        val source = WeLoMaSource(redirectingClient(server))

        try {
            source.getPageList(SChapter("weloma", "/m/test", "/c/ch1", "Chapter", 1f, 0L))
            fail("většinově rozbitý base64 payload musí selhat")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("2 z 3"))
        }
    }
}
