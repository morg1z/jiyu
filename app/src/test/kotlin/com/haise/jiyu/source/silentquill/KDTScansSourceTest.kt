package com.haise.jiyu.source.silentquill

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KDTScansSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: KDTScansSource

    private val searchPage1Html = """
        <html><body>
        <a href="/search/?genre=action">Action</a>
        <a href="/search/?genre=romance">Romance</a>
        <script>self.__next_f.push([1,"{\"href\":\"/series/love-manual/\",\"className\":\"block\",\"children\":[[\"$\",\"div\",null,{\"className\":\"relative\",\"children\":[[\"$\",\"img\",null,{\"src\":\"/img/abc123?w=320\",\"alt\":\"A Love Manual\"}]]}]]}"])</script>
        </body></html>
    """.trimIndent()

    private val searchPage2Html = """
        <html><body>
        <script>self.__next_f.push([1,"{\"href\":\"/series/knight-tale/\",\"className\":\"block\",\"children\":[[\"$\",\"div\",null,{\"className\":\"relative\",\"children\":[[\"$\",\"img\",null,{\"src\":\"/img/def456?w=320\",\"alt\":\"Knight Tale\"}]]}]]}"])</script>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head>
        <meta name="description" content="A summoned hero mission." />
        </head><body>
        <h1>A Love Manual</h1>
        <a href="/search/?genre=fantasy">Fantasy</a>
        <a href="/search/?genre=romance">Romance</a>
        <a href="/love-manual-chapter-1/">Start reading</a>
        <div class="break-inside-avoid"><a href="/love-manual-chapter-2/"><span class="text-base font-medium">Ch. 2</span></a></div>
        <div class="break-inside-avoid"><a href="/love-manual-chapter-1/"><span class="text-base font-medium">Ch. 1</span></a></div>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body>
        <script>self.__next_f.push([1,"{\"chapterId\":9770,\"pages\":[{\"url\":\"/img/p/81177-aaa\",\"width\":null,\"height\":null},{\"url\":\"/img/p/81178-bbb\",\"width\":null,\"height\":null}]}"])</script>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/search/") && path.contains("page=2") -> MockResponse().setBody(searchPage2Html)
                    path.startsWith("/search/") -> MockResponse().setBody(searchPage1Html)
                    path == "/series/love-manual/" -> MockResponse().setBody(detailHtml)
                    path == "/love-manual-chapter-1/" -> MockResponse().setBody(chapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = KDTScansSource(redirectingClient(server))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `source is active and getPopular paginates RSC search cards`() = runTest {
        assertFalse(source.isBroken)
        val p1 = source.getPopular(1)
        val p2 = source.getPopular(2)
        assertEquals(1, p1.size)
        assertEquals("A Love Manual", p1[0].title)
        assertEquals("https://silentquill.net/series/love-manual/", p1[0].url)
        assertEquals("https://silentquill.net/img/abc123?w=320", p1[0].coverUrl)
        assertEquals("Knight Tale", p2.single().title)
    }

    @Test
    fun `getAvailableTags and status filter work on search endpoint`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("action", "romance"), tags.map { it.id })
        val completed = source.getPopular(1, MangaFilter(status = "completed"))
        assertEquals(1, completed.size)
        val paths = listOf(server.takeRequest().path.orEmpty(), server.takeRequest().path.orEmpty())
        assertTrue(paths.any { it.contains("status=completed") })
    }

    @Test
    fun `full flow parses details, chapters and RSC reader pages`() = runTest {
        val manga = source.getPopular(1).first()
        val detail = source.getMangaDetails(manga)
        assertEquals("A summoned hero mission.", detail.description)
        assertEquals(listOf("Fantasy", "Romance"), detail.genres)

        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertEquals(1f, chapters[1].chapterNumber)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://silentquill.net/img/p/81177-aaa", pages[0].url)
        assertEquals("https://silentquill.net/img/p/81178-bbb", pages[1].url)
    }
}
