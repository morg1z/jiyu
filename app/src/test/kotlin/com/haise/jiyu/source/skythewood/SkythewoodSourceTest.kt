package com.haise.jiyu.source.skythewood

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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline fixture testy pro SkythewoodSource — ověřuje batchované stahování obálek
 * po 4, cachování seznamu sérií pro okamžitý `search()`, chronologické řazení
 * kapitol ze sekvenčního Blogger GData feedu i čistý novel text.
 */
class SkythewoodSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: SkythewoodSource
    private val feedHits = AtomicInteger(0)

    private val mainFeedJson = """
        {
          "feed": {
            "category": [
              {"term": "Translation"},
              {"term": "Overlord"},
              {"term": "Altina the Sword Princess"}
            ],
            "entry": [
              {
                "category": [{"term": "Overlord"}],
                "media${'$'}thumbnail": {"url": "https://img.example.com/s72-c/overlord.jpg"}
              }
            ]
          }
        }
    """.trimIndent()

    private val altinaThumbJson = """
        {
          "feed": {
            "entry": [
              {"media${'$'}thumbnail": {"url": "https://img.example.com/s72-c/altina.jpg"}}
            ]
          }
        }
    """.trimIndent()

    private val altinaChaptersJson = """
        {
          "feed": {
            "entry": [
              {
                "title": {"${'$'}t": "Altina Vol 1 Ch 2"},
                "published": {"${'$'}t": "2025-02-01T10:00:00.000Z"},
                "link": [{"rel": "self", "href": "https://skythewood.blogspot.com/feeds/posts/default/2"}]
              },
              {
                "title": {"${'$'}t": "Altina Vol 1 Ch 1"},
                "published": {"${'$'}t": "2025-01-01T10:00:00.000Z"},
                "link": [{"rel": "self", "href": "https://skythewood.blogspot.com/feeds/posts/default/1"}]
              }
            ]
          }
        }
    """.trimIndent()

    private val singlePostJson = """
        {"entry":{"content":{"${'$'}t":"<p>Chapter one content.</p>"}}}
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/feeds/posts/default?alt=json") -> {
                        feedHits.incrementAndGet()
                        MockResponse().setBody(mainFeedJson)
                    }
                    path.contains("Altina") && path.endsWith("max-results=1") ->
                        MockResponse().setBody(altinaThumbJson)
                    path.contains("Altina") && path.contains("start-index=1") ->
                        MockResponse().setBody(altinaChaptersJson)
                    path.contains("Altina") && path.contains("start-index=3") ->
                        MockResponse().setBody("""{"feed":{}}""")
                    path.startsWith("/feeds/posts/default/1") ->
                        MockResponse().setBody(singlePostJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = SkythewoodSource(redirectingClient(server))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `getPopular upgrades thumbnails and caches series so search avoids redundant network fetches`() = runTest {
        val list = source.getPopular(1)
        assertEquals(2, list.size)
        assertEquals("Overlord", list[0].title)
        assertEquals("https://img.example.com/s400-c/overlord.jpg", list[0].coverUrl)
        assertEquals("Altina the Sword Princess", list[1].title)
        assertEquals("https://img.example.com/s400-c/altina.jpg", list[1].coverUrl)
        assertEquals(1, feedHits.get())

        val found = source.search("Altina", 1)
        assertEquals(1, found.size)
        assertEquals("Altina the Sword Princess", found[0].title)
        // Druhý průchod jde z cache — žádné další volání hlavního feedu
        assertEquals(1, feedHits.get())
    }

    @Test
    fun `getChapterList sorts chronologically and getPageList extracts clean novel text`() = runTest {
        val altina = source.getPopular(1)[1]
        val chapters = source.getChapterList(altina)
        assertEquals(2, chapters.size)
        assertEquals("Altina Vol 1 Ch 1", chapters[0].name)
        assertEquals(1f, chapters[0].chapterNumber)
        assertEquals("Altina Vol 1 Ch 2", chapters[1].name)

        val pages = source.getPageList(chapters[0])
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertTrue(pages[0].url.contains("Chapter one content."))
    }
}
