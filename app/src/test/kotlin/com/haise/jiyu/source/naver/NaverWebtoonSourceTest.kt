package com.haise.jiyu.source.naver

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Naver Webtoon interni JSON API (viz KDoc zdroje - endpointy/struktura overena zive
 * 2026-12-22). Fixtures kopiruji realne tvary odpovedi (Tower of God titleId=183559).
 */
class NaverWebtoonSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: NaverWebtoonSource

    // Realny tvar z /api/webtoon/titlelist/weekday?order=view - mapa den -> pole titulu.
    private val weekdayJson = """
        {"titleListMap":{
          "MONDAY":[
            {"titleId":650305,"titleName":"호랑이형님","author":"이상규","thumbnailUrl":"https://image-comic.pstatic.net/webtoon/650305/thumbnail/t.jpg","up":false,"rest":false,"adult":false,"starScore":9.85,"viewCount":112350625,"finish":false},
            {"titleId":111,"titleName":"Adult Title","author":"X","thumbnailUrl":"https://image-comic.pstatic.net/x.jpg","adult":true,"starScore":9.0,"viewCount":999999999,"finish":false}
          ],
          "TUESDAY":[
            {"titleId":183559,"titleName":"신의 탑","author":"SIU","thumbnailUrl":"https://image-comic.pstatic.net/webtoon/183559/thumbnail/t.jpg","up":true,"rest":false,"adult":false,"starScore":9.91,"viewCount":999000111,"finish":false}
          ]
        }}
    """.trimIndent()

    private val searchJson = """
        {"searchList":[
          {"titleId":183559,"titleName":"신의 탑","thumbnailUrl":"https://image-comic.pstatic.net/webtoon/183559/thumbnail/t.jpg","displayAuthor":"SIU","synopsis":"자신의 모든 것이었던 소녀를 쫓아","finished":false,"adult":false,"nineteen":false},
          {"titleId":222,"titleName":"Adult Search","thumbnailUrl":"https://x","displayAuthor":"Y","synopsis":"z","finished":false,"adult":false,"nineteen":true}
        ],"pageInfo":{"totalRows":2,"page":1}}
    """.trimIndent()

    private val infoJson = """
        {"titleId":183559,"titleName":"신의 탑","finished":false,"rest":true,
         "synopsis":"자신의 모든 것이었던 소녀를 쫓아 탑에 들어온 소년",
         "communityArtists":[{"artistId":155779,"name":"SIU","artistTypeList":["ARTIST_WRITER","ARTIST_PAINTER"]}],
         "curationTagList":[{"id":183559,"tagName":"판타지","urlPath":"/webtoon?tab=genre&genre=FANTASY","curationType":"GENRE"}]}
    """.trimIndent()

    // Realny tvar z /api/article/list - fixni 20/stranka, totalPages v pageInfo.
    private fun articleListJson(page: Int, totalPages: Int) = """
        {"titleId":183559,"totalCount":41,"finished":false,
         "articleList":[
           {"no":${42 - (page - 1) * 20},"subtitle":"3부 235화","charge":false,"serviceDateDescription":"25.02.02"},
           {"no":${41 - (page - 1) * 20},"subtitle":"3부 234화","charge":false,"serviceDateDescription":"25.01.26"},
           {"no":999,"subtitle":"유료 회차","charge":true,"serviceDateDescription":"25.01.19"}
         ],
         "pageInfo":{"totalRows":41,"pageSize":20,"page":$page,"totalPages":$totalPages}}
    """.trimIndent()

    private val viewerHtml = """
        <html><body>
        <div class="wt_viewer" id="sectionContWide">
          <img src="https://image-comic.pstatic.net/webtoon/183559/654/img_1.jpg" alt="comic content" id="content_image_0">
          <img src="https://image-comic.pstatic.net/webtoon/183559/654/img_2.jpg" alt="comic content" id="content_image_1">
          <img src="https://image-comic.pstatic.net/webtoon/183559/654/img_3.jpg" alt="comic content" id="content_image_2">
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
                    path.startsWith("/api/webtoon/titlelist/weekday") ->
                        MockResponse().setBody(weekdayJson).setHeader("Content-Type", "application/json")
                    path.startsWith("/api/webtoon/titlelist/genre") ->
                        MockResponse().setBody("""{"titleList":[{"titleId":650305,"titleName":"호랑이형님","author":"이상규","thumbnailUrl":"https://image-comic.pstatic.net/t.jpg","adult":false,"starScore":9.8,"viewCount":100,"finish":false}]}""")
                    path.startsWith("/api/search/webtoon") ->
                        MockResponse().setBody(searchJson).setHeader("Content-Type", "application/json")
                    path.startsWith("/api/article/list/info") ->
                        MockResponse().setBody(infoJson).setHeader("Content-Type", "application/json")
                    path.matches(Regex("""/api/article/list\?titleId=183559&page=1""")) ->
                        MockResponse().setBody(articleListJson(1, 2)).setHeader("Content-Type", "application/json")
                    path.matches(Regex("""/api/article/list\?titleId=183559&page=2""")) ->
                        MockResponse().setBody(articleListJson(2, 2)).setHeader("Content-Type", "application/json")
                    path.startsWith("/webtoon/detail") -> MockResponse().setBody(viewerHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = NaverWebtoonSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `source identity is korean manhwa`() {
        assertEquals("naver", source.id)
        assertEquals("ko", source.language)
        assertEquals("MANHWA", source.contentType)
    }

    @Test
    fun `getPopular flattens weekday map, sorts by viewCount and excludes adult titles`() = runTest {
        val result = source.getPopular(1)
        assertEquals(2, result.size)
        // 999000111 (신의 탑) > 112350625 (호랑이형님) - razeni podle viewCount desc napric dny.
        assertEquals("신의 탑", result[0].title)
        assertEquals("호랑이형님", result[1].title)
        // Adult titul (navic s nejvyssim viewCount) se nesmi objevit vubec.
        assertTrue(result.none { it.title == "Adult Title" })
        assertEquals("/webtoon/list?titleId=183559", result[0].url)
        assertEquals("MANHWA", result[0].contentType)
    }

    @Test
    fun `getPopular paginates client-side over cached catalog`() = runTest {
        // CATALOG_PAGE_SIZE = 30, fixture ma 2 tituly - strana 2 musi byt prazdna.
        assertTrue(source.getPopular(2).isEmpty())
        assertEquals(2, source.getPopular(1).size)
    }

    @Test
    fun `getPopular with genre filter uses server-side genre endpoint`() = runTest {
        val result = source.getPopular(1, MangaFilter(genres = listOf("FANTASY")))
        assertEquals(1, result.size)
        assertEquals("호랑이형님", result[0].title)
    }

    @Test
    fun `search maps searchList and excludes nineteen titles`() = runTest {
        val result = source.search("신의탑", 1)
        assertEquals(1, result.size)
        assertEquals("신의 탑", result[0].title)
        assertEquals("자신의 모든 것이었던 소녀를 쫓아", result[0].description)
        assertEquals("SIU", result[0].author)
    }

    @Test
    fun `getMangaDetails maps synopsis, writer painter roles, genre tags and rest status`() = runTest {
        val manga = source.getPopular(1).first()
        val details = source.getMangaDetails(manga)
        assertEquals("자신의 모든 것이었던 소녀를 쫓아 탑에 들어온 소년", details.description)
        assertEquals("SIU", details.author)
        assertEquals("SIU", details.artist)
        assertEquals(listOf("판타지"), details.genres)
        // rest=true, finished=false -> Hiatus
        assertEquals("Hiatus", details.status)
    }

    @Test
    fun `getChapterList fetches all pages in parallel, excludes charge chapters and parses dates`() = runTest {
        val manga = source.getPopular(1).first { it.title == "신의 탑" }
        val chapters = source.getChapterList(manga)
        // 3+3 polozky na strankach, z toho 2 charge -> 4 free kapitoly celkem.
        assertEquals(4, chapters.size)
        assertTrue(chapters.none { it.name == "유료 회차" })
        // Nejvyssi no na 1. strance = 42, url format detail endpointu.
        val first = chapters.maxByOrNull { it.chapterNumber }!!
        assertEquals(42f, first.chapterNumber)
        assertEquals("/webtoon/detail?titleId=183559&no=42", first.url)
        assertEquals("3부 235화", first.name)
        // serviceDateDescription yy.MM.dd -> epoch (25.02.02 = 2025-02-02).
        assertTrue(first.dateUpload > 0L)
    }

    @Test
    fun `getPageList parses server-rendered content images in order`() = runTest {
        val manga = source.getPopular(1).first { it.title == "신의 탑" }
        val chapter = source.getChapterList(manga).first()
        val pages = source.getPageList(chapter)
        assertEquals(3, pages.size)
        assertEquals("https://image-comic.pstatic.net/webtoon/183559/654/img_1.jpg", pages[0].imageUrl)
        assertEquals("https://image-comic.pstatic.net/webtoon/183559/654/img_3.jpg", pages[2].imageUrl)
    }

    @Test
    fun `available tags contain verified genre keys including PURE romance`() = runTest {
        val tags = source.getAvailableTags()
        val ids = tags.map { it.id }
        assertTrue("PURE" in ids)
        assertTrue("THRILL" in ids)
        assertTrue("FANTASY" in ids)
        assertNull(tags.firstOrNull { it.id == "ROMANCE" })
    }
}
