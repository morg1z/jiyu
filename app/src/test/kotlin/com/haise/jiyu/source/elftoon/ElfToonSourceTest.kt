package com.haise.jiyu.source.elftoon

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.redirectingClient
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

/**
 * ElfToon - fixtury kopiruji realne tvary overene zive 2026-12-12:
 * listing JSON {"data":[{slug,urlSlug,title,coverImage,genres:[{genre:{slug}}]}],"meta":{...}},
 * detail SSR HTML s og tagy + /genres/ anchory + status chipem (</svg>Ongoing</span>)
 * + type chipem (data-kind), kapitoly jako /series/comic/{slug}/chapter/{N} anchory,
 * stranky jako /uploads/series/.../p{NNNN}-{hash}.webp cesty (v img i RSC payloadu).
 */
class ElfToonSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ElfToonSource

    private val listJson = """
        {"data":[{"id":"elf-s-1","slug":"test-series","urlSlug":"test-series","title":"Test Series","coverImage":"/uploads/series/test-series/cover-abc123.webp","status":"ONGOING","type":"MANHUA","genres":[{"genre":{"slug":"action"}}]}],"meta":{"total":1,"page":1,"limit":24,"totalPages":1,"hasMore":false}}
    """.trimIndent()

    private val genresJson = """
        {"genres":[{"id":"g1","name":"Action","slug":"action"},{"id":"g2","name":"Fantasy","slug":"fantasy"}]}
    """.trimIndent()

    private val detailHtml = """
        <html><head>
        <meta property="og:title" content="Test Series" />
        <meta property="og:description" content="A butcher story." />
        <meta property="og:image" content="https://elftoon.com/uploads/series/test-series/cover-abc123.webp" />
        </head><body>
        <a href="/genres/action">Action</a>
        <a href="/genres/fantasy">Fantasy</a>
        <span><svg></svg>Ongoing</span>
        <span class="kind-chip" data-kind="comic" data-look="cover">Manhua</span>
        <a href="/series/comic/test-series/chapter/2">ch2</a>
        <a href="/series/comic/test-series/chapter/1">ch1</a>
        <a href="/series/comic/test-series/chapter/1">ch1 dupe</a>
        </body></html>
    """.trimIndent()

    // realita: prvni 3 stranky jako img src, zbytek v RSC payloadu self.__next_f
    private val chapterHtml = """
        <html><body>
        <img src="/uploads/series/test-series/c100/p0001-aaaa1111.webp" />
        <img src="/uploads/series/test-series/c100/p0002-bbbb2222.webp" />
        <script>self.__next_f.push([1,"escaped /uploads/series/test-series/c100/p0003-cccc3333.webp a /uploads/series/test-series/c100/p0001-aaaa1111.webp znovu"])</script>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/series?") -> MockResponse().setBody(listJson)
                    path == "/api/genres" -> MockResponse().setBody(genresJson)
                    path == "/series/comic/test-series" -> MockResponse().setBody(detailHtml)
                    path.startsWith("/series/comic/test-series/chapter/") -> MockResponse().setBody(chapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = ElfToonSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular parses api listing with absolutized cover`() = runTest {
        val result = source.getPopular(1, MangaFilter())
        assertEquals(1, result.size)
        assertEquals("Test Series", result[0].title)
        assertEquals("/series/comic/test-series", result[0].url)
        assertTrue(result[0].coverUrl!!.endsWith("/uploads/series/test-series/cover-abc123.webp"))
        // /uploads se absolutizuji na elftoon.net (elftoon.com tam stejne 301-presmerovava)
        assertTrue(result[0].coverUrl!!.startsWith("https://elftoon.net/"))
    }

    @Test
    fun `getAvailableTags parses genre slugs`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(2, tags.size)
        assertEquals("action", tags[0].id)
        assertEquals("Action", tags[0].label)
    }

    @Test
    fun `details parse og tags status and type chips`() = runTest {
        val manga = source.getPopular(1, MangaFilter()).first()
        val details = source.getMangaDetails(manga)
        assertEquals("Test Series", details.title)
        assertEquals("A butcher story.", details.description)
        assertEquals(listOf("Action", "Fantasy"), details.genres)
        assertEquals("ongoing", details.status)
        assertEquals("MANHUA", details.contentType)
    }

    @Test
    fun `chapters dedupe and sort descending`() = runTest {
        val manga = source.getPopular(1, MangaFilter()).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals(1f, chapters[1].chapterNumber)
        assertEquals("Chapter 2", chapters[0].name)
    }

    @Test
    fun `pages extract from both img src and RSC payload, deduped and ordered`() = runTest {
        val manga = source.getPopular(1, MangaFilter()).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters.last())
        // p0001 v img i v RSC (dupe), p0002 v img, p0003 jen v RSC -> 3 unikatni serazene
        assertEquals(3, pages.size)
        assertTrue(pages[0].url.contains("p0001"))
        assertTrue(pages[1].url.contains("p0002"))
        assertTrue(pages[2].url.contains("p0003"))
        assertTrue(pages[0].url.startsWith("http"))
    }

    @Test
    fun `malformed listing throws instead of silently returning empty`() {
        server.shutdown()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        server.start()
        val emptySource = ElfToonSource(redirectingClient(server))
        assertThrows(org.json.JSONException::class.java) {
            runBlocking { emptySource.getPopular(1, MangaFilter()) }
        }
    }
}
