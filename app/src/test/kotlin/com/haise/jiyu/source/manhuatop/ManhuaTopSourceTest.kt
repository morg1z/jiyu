package com.haise.jiyu.source.manhuatop

import com.haise.jiyu.source.MangaFilter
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

class ManhuaTopSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ManhuaTopSource

    private val discoveryPage1Json = """
        {
          "items": [
            {
              "id": "103568",
              "slug": "i-became-the-rogue-first-prince",
              "title": "I Became The Rogue First Prince",
              "excerpt": "A prince awakens.",
              "path": "/manhua/i-became-the-rogue-first-prince/",
              "status": "on-going",
              "thumbnail": "https://cache.manhuatop.org/images/2026/04/cover.webp",
              "mangaType": "Manhwa"
            }
          ],
          "hasMore": true,
          "page": 1
        }
    """.trimIndent()

    private val genresJson = """
        {
          "page": 1,
          "hasMore": false,
          "terms": [
            {"id": "10", "slug": "drama", "name": "Drama"},
            {"id": "12", "slug": "fantasy", "name": "Fantasy"}
          ]
        }
    """.trimIndent()

    private val detailHtml = """
        <html><head><meta name="description" content="Full synopsis here." /></head><body>
        <h1>I Became The Rogue First Prince</h1>
        <dl class="metadata-list">
          <div><dt>Author</dt><dd>Author One</dd></div>
          <div><dt>Artist</dt><dd>Artist Two</dd></div>
          <div><dt>Genre</dt><dd class="genre-chips"><a href="/series/?genre=10">Drama</a><a href="/series/?genre=12">Fantasy</a></dd></div>
          <div><dt>Type</dt><dd><a href="/series/?manga_type=Manhwa">Manhwa</a></dd></div>
          <div><dt>Release</dt><dd>2026</dd></div>
        </dl>
        </body></html>
    """.trimIndent()

    private val chaptersPage1Html = """
        <html><body>
        <div id="detail-chapter-list"><div class="chapter-grid">
          <article class="chapter-item" data-chapter-id="999718">
            <a href="/manhua/i-became-the-rogue-first-prince/chapter-66/"><strong>Chapter 66</strong><time dateTime="2026-12-15T15:02:14Z">17 minutes ago</time></a>
          </article>
        </div></div>
        <a href="/manhua/i-became-the-rogue-first-prince/?tab=chapters&amp;chapter_page=2">Next</a>
        </body></html>
    """.trimIndent()

    private val chaptersPage2Html = """
        <html><body>
        <div id="detail-chapter-list"><div class="chapter-grid">
          <article class="chapter-item" data-chapter-id="990001">
            <a href="/manhua/i-became-the-rogue-first-prince/chapter-1/"><strong>Chapter 1</strong><time dateTime="2025-12-01T10:00:00Z">1y</time></a>
          </article>
        </div></div>
        </body></html>
    """.trimIndent()

    private val readerHtml = """
        <html><body>
        <div class="reader-content">
          <figure id="image-1" class="reader-image"><img src="https://s3.manhuatop.org/manga_x/chapter-1/ch-1-img-1.jpg" /></figure>
          <figure id="image-2" class="reader-image"><img src="https://s3.manhuatop.org/manga_x/chapter-1/ch-1-img-2.jpg" /></figure>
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
                    path.startsWith("/api/discovery") -> MockResponse().setBody(discoveryPage1Json)
                    path.startsWith("/api/genres") -> MockResponse().setBody(genresJson)
                    path == "/manhua/i-became-the-rogue-first-prince/" -> MockResponse().setBody(detailHtml)
                    path == "/manhua/i-became-the-rogue-first-prince/?tab=chapters" -> MockResponse().setBody(chaptersPage1Html)
                    path == "/manhua/i-became-the-rogue-first-prince/?tab=chapters&chapter_page=2" -> MockResponse().setBody(chaptersPage2Html)
                    path == "/manhua/i-became-the-rogue-first-prince/chapter-1/" -> MockResponse().setBody(readerHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = ManhuaTopSource(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient(),
        )
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `discovery API, genres API and search parse cleanly`() = runTest {
        val list = source.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("I Became The Rogue First Prince", list[0].title)
        assertEquals("ongoing", list[0].status)
        assertEquals("MANHWA", list[0].contentType)
        assertEquals("https://cache.manhuatop.org/images/2026/04/cover.webp", list[0].coverUrl)

        val tags = source.getAvailableTags()
        assertEquals(listOf("10", "12"), tags.map { it.id })

        val filtered = source.getPopular(1, MangaFilter(genres = listOf("10")))
        assertEquals(1, filtered.size)
    }

    @Test
    fun `full flow parses details, paginated chapters tab and reader images`() = runTest {
        val manga = source.getPopular(1).first()
        val detail = source.getMangaDetails(manga)
        assertEquals("Author One", detail.author)
        assertEquals("Artist Two", detail.artist)
        assertEquals(listOf("Drama", "Fantasy"), detail.genres)
        assertEquals(2026, detail.year)

        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(66f, chapters[0].chapterNumber)
        assertEquals(1f, chapters[1].chapterNumber)
        assertTrue(chapters[0].dateUpload > 0)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://s3.manhuatop.org/manga_x/chapter-1/ch-1-img-1.jpg", pages[0].url)
        assertEquals("https://s3.manhuatop.org/manga_x/chapter-1/ch-1-img-2.jpg", pages[1].url)
    }
}
