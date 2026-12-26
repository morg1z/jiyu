package com.haise.jiyu.source.coloredmanga

import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import com.haise.jiyu.util.SourceParseException
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class ColoredMangaSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ColoredMangaSource

    private val homeHtml = """
        <html><head>
        <script type="application/ld+json">
        {"@graph":[{"@type":"CollectionPage","hasPart":[
          {"@type":"ComicSeries","name":"Hajime no Ippo","url":"https://colorizedmangas.com/hajime-no-ippo","author":{"name":"George Morikawa"}},
          {"@type":"ComicSeries","name":"One Piece","url":"https://colorizedmangas.com/one-piece","author":{"name":"Eiichiro Oda"}}
        ]}]}
        </script>
        </head><body></body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <script>self.__next_f.push([1,"{\"@type\":\"ComicSeries\",\"description\":\"Boxing story.\",\"genre\":[\"Sports\",\"Action\"],\"author\":{\"name\":\"George Morikawa\"}}"])</script>
        <a href="/hajime-no-ippo/chapter/2">Chapter 2</a>
        <a href="/hajime-no-ippo/chapter/1">Chapter 1</a>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body>
        <img src="https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/1/002.webp" />
        <img src="https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/1/001.webp" />
        </body></html>
    """.trimIndent()

    private val unpaddedChapterHtml = """
        <html><body>
        <img src="https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/10.webp" />
        <img src="https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/2.webp" />
        <img src="https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/11.webp" />
        <img src="https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/1.webp" />
        <img src="https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/3.webp" />
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when (path) {
                    "/" -> MockResponse().setBody(homeHtml)
                    "/hajime-no-ippo" -> MockResponse().setBody(detailHtml)
                    "/hajime-no-ippo/chapter/1" -> MockResponse().setBody(chapterHtml)
                    "/hajime-no-ippo/chapter/2" -> MockResponse().setBody(unpaddedChapterHtml)
                    "/one-piece" -> MockResponse().setResponseCode(451).setBody("error code: 1026")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = ColoredMangaSource(redirectingClient(server))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `parses catalog, details, chapters and jsdelivr pages for available titles`() = runTest {
        val list = source.getPopular(1)
        assertEquals(2, list.size)
        assertEquals("Hajime no Ippo", list[0].title)
        assertEquals("https://colorizedmangas.com/covers/hajime-no-ippo.jpg", list[0].coverUrl)

        val detail = source.getMangaDetails(list[0])
        assertEquals("Boxing story.", detail.description)
        assertEquals(listOf("Sports", "Action"), detail.genres)

        val chapters = source.getChapterList(list[0])
        assertEquals(2, chapters.size)
        assertEquals("Chapter 2", chapters[0].name)
        assertEquals(1f, chapters[1].chapterNumber)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/1/001.webp", pages[0].url)
        assertEquals("https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/1/002.webp", pages[1].url)
    }

    @Test
    fun `unpadded numeric page filenames sort numerically instead of lexicographically`() = runTest {
        val chapters = source.getChapterList(SManga("coloredmanga", "https://colorizedmangas.com/hajime-no-ippo", "Hajime no Ippo", null))
        val ch2 = chapters.first { it.chapterNumber == 2f }
        val pages = source.getPageList(ch2)
        assertEquals(
            listOf(
                "https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/1.webp",
                "https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/2.webp",
                "https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/3.webp",
                "https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/10.webp",
                "https://cdn.jsdelivr.net/gh/anon/ippo@abc/pages/2/11.webp",
            ),
            pages.map { it.url },
        )
    }

    @Test(expected = SourceParseException::class)
    fun `HTTP 451 legal block throws explicit SourceParseException instead of silent empty list`() = runTest {
        source.getChapterList(SManga("coloredmanga", "https://colorizedmangas.com/one-piece", "One Piece", null))
    }
}
