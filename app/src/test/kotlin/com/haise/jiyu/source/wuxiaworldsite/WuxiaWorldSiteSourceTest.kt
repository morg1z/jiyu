package com.haise.jiyu.source.wuxiaworldsite

import com.haise.jiyu.source.MangaFilter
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
 * Fixtury podle živého Next.js App Router HTML na `wuxiaworld.site` (ověřeno 2026-12-15):
 * `/novels-list`, `/novel/{slug}`, `/novel/{slug}/chapters?page=N`, `div.content-rendered p`.
 */
class WuxiaWorldSiteSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: WuxiaWorldSiteSource
    private val paths = mutableListOf<String>()

    private val listHtml = """
        <html><body>
        <div class="novel-card">
          <img src="/_next/image?url=https%3A%2F%2Fcdn.wuxiaworld.site%2Fwp-content%2Fuploads%2F2026%2F12%2Fcover.jpg&amp;w=3840&amp;q=75"/>
          <a aria-label="I Fell into the Martial World" href="/novel/martial-world"><span class="sr-only">I Fell into the Martial World</span></a>
          <h3>I Fell into the Martial World</h3>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head>
        <meta name="description" content="Read I Fell into the Martial World, an ongoing web novel by Miso."/>
        </head><body>
        <img src="/_next/image?url=https%3A%2F%2Fcdn.wuxiaworld.site%2Fwp-content%2Fuploads%2F2026%2F12%2Fcover.jpg&amp;w=1080&amp;q=75"/>
        <h1>I Fell into the Martial World</h1>
        <p>즉사기 들고 무림에 떨어지다</p>
        <p>by <a href="/novels-list?author=Miso">Miso</a></p>
        </body></html>
    """.trimIndent()

    private val chaptersPage1Html = buildString {
        append("<html><body>")
        for (i in 1..50) {
            append("""<a href="/novel/martial-world/chapter-$i-part">Ch. $i Title $i</a>""")
        }
        append("</body></html>")
    }

    private val chaptersPage2Html = """
        <html><body>
        <a href="/novel/martial-world/chapter-51-finale">Ch. 51 Finale</a>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body>
        <div class="content-rendered space-y-4">
          <p><strong>TL/ED – Miso</strong></p>
          <p>He was on his way to sit the college entrance exam.</p>
          <p>The bus crossed the overpass.</p>
        </div>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        paths.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths += path
                return when {
                    path.startsWith("/novels-list") -> MockResponse().setBody(listHtml)
                    path == "/novel/martial-world" -> MockResponse().setBody(detailHtml)
                    path == "/novel/martial-world/chapters?page=1" -> MockResponse().setBody(chaptersPage1Html)
                    path == "/novel/martial-world/chapters?page=2" -> MockResponse().setBody(chaptersPage2Html)
                    path.startsWith("/novel/martial-world/chapter-") -> MockResponse().setBody(chapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = WuxiaWorldSiteSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getPopular and search parse novels-list cards and decode next image covers`() = runTest {
        val list = source.getPopular(1, MangaFilter(sortBy = "popular"))
        assertEquals(1, list.size)
        assertEquals("I Fell into the Martial World", list[0].title)
        assertEquals("https://wuxiaworld.site/novel/martial-world", list[0].url)
        assertEquals("https://cdn.wuxiaworld.site/wp-content/uploads/2026/12/cover.jpg", list[0].coverUrl)
        assertEquals("NOVEL", list[0].contentType)
        assertTrue(paths.last().contains("sortBy=rating"))

        source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertTrue(paths.last().contains("sortBy=createdAt"))

        val searchRes = source.search("martial", 1)
        assertEquals(1, searchRes.size)
        assertTrue(paths.last().contains("search=martial"))
    }

    @Test
    fun `getMangaDetails parses title, author, alt title, status and description`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("Miso", details.author)
        assertEquals("ongoing", details.status)
        assertEquals(listOf("즉사기 들고 무림에 떨어지다"), details.alternateTitles)
        assertTrue(details.description.orEmpty().contains("ongoing web novel"))
    }

    @Test
    fun `getChapterList paginates chapters endpoint and getPageList extracts novel text`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(51, chapters.size)
        assertEquals(51f, chapters[0].chapterNumber)
        assertEquals(1f, chapters.last().chapterNumber)

        val pages = source.getPageList(chapters.last())
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertTrue(pages[0].url.contains("college entrance exam"))
        assertTrue(pages[0].url.contains("The bus crossed the overpass."))
    }

    @Test
    fun `broken HTML throws SourceParseException and HTTP 500 throws IOException`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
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
