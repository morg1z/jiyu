package com.haise.jiyu.source.kiryuu

import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class KiryuuSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: KiryuuSource

    private val mangaListHtml = """
        <html><body>
        <ul id="genre-selector">
          <li value="action"><a data-show="Action">Action</a></li>
          <li value="4-koma"><a data-show="4-Koma">4-Koma</a></li>
        </ul>
        <div id="search-results">
          <a href="/manga/the-face-reading-lawyer/">
            <img class="wp-post-image" src="https://v8.kiryuu.to/wp-content/uploads/cover.jpg" alt="The Face-Reading Lawyer" />
          </a>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head>
        <script type="application/ld+json">
        {"@type":["Book","ComicSeries"],"name":"The Face-Reading Lawyer","description":"A lawyer reads faces.","genre":["Action","Drama"],"author":{"name":"Author A"},"creativeWorkStatus":"Ongoing"}
        </script>
        </head><body>
        <div id="chapter-list">
          <div data-chapter-number="2"><a href="/manga/the-face-reading-lawyer/chapter-2/"><span>Chapter 2</span><time datetime="2026-12-10T10:00:00Z"></time></a></div>
          <div data-chapter-number="1"><a href="/manga/the-face-reading-lawyer/chapter-1/"><span>Chapter 1</span><time datetime="2026-12-01T10:00:00Z"></time></a></div>
        </div>
        </body></html>
    """.trimIndent()

    private val readerHtml = """
        <html><head>
        <meta property="og:image" content="https://cdn.kiryuu.io/T/the-face-reading-lawyer/1/1.jpg" />
        </head><body>
        <div class="ad-banner"><img src="https://v8.kiryuu.to/wp-content/uploads/ad.gif" /></div>
        <section class="w-full flex flex-col" data-image-data="1">
          <img src="https://cdn.kiryuu.io/T/the-face-reading-lawyer/1/1.jpg" alt="The Face-Reading Lawyer - Chapter 1 - Page 1" />
          <img src="https://cdn.kiryuu.io/T/the-face-reading-lawyer/1/2.jpg" alt="The Face-Reading Lawyer - Chapter 1 - Page 2" />
        </section>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/manga/the-face-reading-lawyer/chapter-1") -> MockResponse().setBody(readerHtml)
                    path == "/manga/the-face-reading-lawyer/" -> MockResponse().setBody(detailHtml)
                    path.startsWith("/manga/") -> MockResponse().setBody(mangaListHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = KiryuuSource(redirectingClient(server))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `homepage points to v8 mirror and listing parses cards and tags`() = runTest {
        assertEquals("https://v8.kiryuu.to", source.homepageUrl)
        val tags = source.getAvailableTags()
        assertEquals(listOf("action", "4-koma"), tags.map { it.id })

        val list = source.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("The Face-Reading Lawyer", list[0].title)
        assertEquals("https://v8.kiryuu.to/manga/the-face-reading-lawyer/", list[0].url)
    }

    @Test
    fun `normalizes legacy v7 library URLs and parses chapters and cdn kiryuu io pages`() = runTest {
        val legacyManga = SManga(
            sourceId = "kiryuu",
            url = "https://v7.kiryuu.to/manga/the-face-reading-lawyer/",
            title = "Legacy",
            coverUrl = null,
        )
        val details = source.getMangaDetails(legacyManga)
        assertEquals("The Face-Reading Lawyer", details.title)
        assertEquals("ongoing", details.status)
        assertEquals(listOf("Action", "Drama"), details.genres)

        val chapters = source.getChapterList(legacyManga)
        assertEquals(2, chapters.size)
        assertEquals(2f, chapters[0].chapterNumber)
        assertTrue(chapters[0].url.startsWith("https://v8.kiryuu.to/"))

        val legacyChapter = SChapter(
            sourceId = "kiryuu",
            mangaUrl = legacyManga.url,
            url = "https://v7.kiryuu.to/manga/the-face-reading-lawyer/chapter-1/",
            name = "Chapter 1",
            chapterNumber = 1f,
            dateUpload = 0L,
        )
        val pages = source.getPageList(legacyChapter)
        assertEquals(2, pages.size)
        assertEquals("https://cdn.kiryuu.io/T/the-face-reading-lawyer/1/1.jpg", pages[0].url)
        assertEquals("https://cdn.kiryuu.io/T/the-face-reading-lawyer/1/2.jpg", pages[1].url)
    }
}
