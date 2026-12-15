package com.haise.jiyu.source.rinkocomics

import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RinkoComicsSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: RinkoComicsSource

    private fun encodeCwPages(urls: List<String>): String {
        val key = ByteArray(16) { (it + 7).toByte() }
        val json = urls.joinToString(",", "[", "]") { "\"$it\"" }.toByteArray(Charsets.UTF_8)
        val combined = ByteArray(16 + json.size)
        key.copyInto(combined, 0)
        for (i in json.indices) {
            combined[16 + i] = (json[i].toInt() xor key[i % 16].toInt()).toByte()
        }
        return combined.toByteString().base64()
    }

    private val catalogHtml = """
        <html><body>
        <form>
          <label><input type="checkbox" name="genres[]" value="action" class="peer sr-only" /><span>Action</span></label>
          <label><input type="checkbox" name="genres[]" value="romance" class="peer sr-only" /><span>Romance</span></label>
        </form>
        <ul class="grid grid-cols-3">
          <li class="min-w-0">
            <a href="https://rinkocomics.com/comic/28-youth/" class="group flex flex-col gap-2">
              <span><img src="https://rinkocomics.com/wp-content/uploads/2026/08/cover.webp" class="wp-post-image" alt="" /></span>
              <span class="line-clamp-2 text-[13px]">28, Youth!</span>
            </a>
          </li>
        </ul>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body class="ui-v2">
        <h1>28, Youth!</h1>
        <div id="cwSynopsis">After a long hiatus from school, Nara returns to university.</div>
        <a href="https://rinkocomics.com/comic/?genres%5B%5D=drama">Drama</a>
        <a href="https://rinkocomics.com/comic/?genres%5B%5D=romance">Romance</a>
        <a href="https://rinkocomics.com/chapter/28-youth-chapter-12/" class="chapter-item">
          <span class="font-semibold">Chapter 12</span>
          <span class="text-subtle">Sep 27, 2026 · 98 views</span>
        </a>
        <a href="https://rinkocomics.com/chapter/28-youth-chapter-1/" class="chapter-item">
          <span class="font-semibold">Chapter 1</span>
          <span class="text-subtle">Sep 21, 2026 · 210 views</span>
        </a>
        </body></html>
    """.trimIndent()

    private val readerHtml by lazy {
        val payload = encodeCwPages(
            listOf(
                "https://cdn.rinkocomics.com/wp-content/uploads/comics/28-youth/1/01.webp",
                "https://cdn.rinkocomics.com/wp-content/uploads/comics/28-youth/1/02.webp",
            )
        )
        """
            <html><body>
            <div class="images-flow">
              <canvas class="chapter-image lazy-image" data-page="1"></canvas>
              <canvas class="chapter-image lazy-image" data-page="2"></canvas>
            </div>
            <script id="cwPages" type="text/plain">$payload</script>
            </body></html>
        """.trimIndent()
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/comic/28-youth/") -> MockResponse().setBody(detailHtml)
                    path.startsWith("/comic/") -> MockResponse().setBody(catalogHtml)
                    path.startsWith("/chapter/28-youth-chapter-1/") -> MockResponse().setBody(readerHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = RinkoComicsSource(redirectingClient(server))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `getPopular and getAvailableTags parse redesigned ui-v2 catalog`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("action", "romance"), tags.map { it.id })
        assertEquals(listOf("Action", "Romance"), tags.map { it.label })

        val list = source.getPopular(1)
        assertEquals(1, list.size)
        assertEquals("28, Youth!", list[0].title)
        assertEquals("https://rinkocomics.com/comic/28-youth/", list[0].url)
        assertEquals("https://rinkocomics.com/wp-content/uploads/2026/08/cover.webp", list[0].coverUrl)
    }

    @Test
    fun `full flow parses details, v2 chapters and XOR-encoded cwPages`() = runTest {
        val manga = source.getPopular(1).first()
        val detail = source.getMangaDetails(manga)
        assertTrue(detail.description.orEmpty().contains("Nara returns to university"))
        assertEquals(listOf("Drama", "Romance"), detail.genres)

        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(12f, chapters[0].chapterNumber)
        assertEquals(1f, chapters[1].chapterNumber)
        assertTrue(chapters[0].dateUpload > 0)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://cdn.rinkocomics.com/wp-content/uploads/comics/28-youth/1/01.webp", pages[0].url)
        assertEquals("https://cdn.rinkocomics.com/wp-content/uploads/comics/28-youth/1/02.webp", pages[1].url)
    }
}
