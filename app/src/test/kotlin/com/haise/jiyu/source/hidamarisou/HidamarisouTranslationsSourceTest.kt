package com.haise.jiyu.source.hidamarisou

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
 * Offline fixture testy pro HidamarisouTranslationsSource podle živé struktury
 * `hidamarisoutranslations.com` WP REST API (ověřeno 2026-12-15):
 * - kategorie jako série (uncategorized a count=0 vynechány),
 * - obálky z TOC stránek `/wp-json/wp/v2/pages` párované podle tokenů i shody
 *   odkazu prvního příspěvku kategorie (`isekai-walking` -> `walking-in-another-world`),
 * - kapitoly ze stránkovaného `/wp-json/wp/v2/posts?categories=...` a čistý text z `content.rendered`.
 */
class HidamarisouTranslationsSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: HidamarisouTranslationsSource

    private val categoriesJson = """[
        {"id":1,"name":"Uncategorized","slug":"uncategorized","count":5},
        {"id":43,"name":"Isekai walking","slug":"isekai-walking","count":778},
        {"id":71,"name":"Level Gacha","slug":"level-gacha","count":443},
        {"id":93,"name":"Big ship","slug":"big-ship","count":108}
    ]"""

    private val pagesJson = """[
        {
          "slug": "level-gacha-it-turns-out-the-dump-stat",
          "title": {"rendered": "Level Gacha ~ It turns out the dump stat"},
          "content": {"rendered": "<figure><img src=\"https://hidamarisoutranslations.com/wp-content/uploads/2024/01/level-gacha.jpg\"/></figure>"}
        },
        {
          "slug": "walking-in-another-world",
          "title": {"rendered": "Walking in another world"},
          "content": {"rendered": "<figure><img src=\"https://hidamarisoutranslations.com/wp-content/uploads/2022/09/walking.jpg\"/></figure><p><a href=\"https://hidamarisoutranslations.com/walking-in-another-world-chapter-0-prologue/\">Ch 0</a></p>"}
        },
        {
          "slug": "im-going-with-a-big-ship-big-gun-doctrine",
          "title": {"rendered": "Big ship doctrine"},
          "content": {"rendered": "<p>No cover image on this TOC page.</p>"}
        }
    ]"""

    private val cat43OldestJson = """[
        {"link":"https://hidamarisoutranslations.com/walking-in-another-world-chapter-0-prologue/"}
    ]"""

    private val cat93OldestJson = """[
        {"link":"https://hidamarisoutranslations.com/big-ship-ch-1/"}
    ]"""

    private val chapterListJson = """[
        {"id":2002,"date":"2026-12-15T10:00:00","link":"https://hidamarisoutranslations.com/ch-2/","title":{"rendered":"Chapter 2 &#8211; Next"}},
        {"id":2001,"date":"2026-12-14T10:00:00","link":"https://hidamarisoutranslations.com/ch-1/","title":{"rendered":"Chapter 1 &#8211; Start"}}
    ]"""

    private val chapterContentJson = """
        {"content":{"rendered":"<p>First paragraph of the chapter.</p><p>Second paragraph.</p>"}}
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/wp-json/wp/v2/categories") -> MockResponse().setBody(categoriesJson)
                    path.startsWith("/wp-json/wp/v2/pages") -> MockResponse().setBody(pagesJson)
                    path.startsWith("/wp-json/wp/v2/posts?categories=43&per_page=1&orderby=date&order=asc") ->
                        MockResponse().setBody(cat43OldestJson)
                    path.startsWith("/wp-json/wp/v2/posts?categories=93&per_page=1&orderby=date&order=asc") ->
                        MockResponse().setBody(cat93OldestJson)
                    path.startsWith("/wp-json/wp/v2/posts?categories=43&per_page=100&page=1") ->
                        MockResponse().setBody(chapterListJson)
                    path.startsWith("/wp-json/wp/v2/posts/2001") ->
                        MockResponse().setBody(chapterContentJson)
                    else -> MockResponse().setResponseCode(404).setBody("[]")
                }
            }
        }
        server.start()
        source = HidamarisouTranslationsSource(redirectingClient(server))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `getPopular maps categories and resolves TOC page covers by token subset and post link`() = runTest {
        val list = source.getPopular(1)
        assertEquals(3, list.size)

        // Isekai walking: spárováno přes permalink nejstaršího postu v TOC stránce walking-in-another-world
        assertEquals("Isekai walking", list[0].title)
        assertEquals("https://hidamarisoutranslations.com/wp-content/uploads/2022/09/walking.jpg", list[0].coverUrl)

        // Level Gacha: spárováno přímo token subsetem v titulu/slugu TOC stránky
        assertEquals("Level Gacha", list[1].title)
        assertEquals("https://hidamarisoutranslations.com/wp-content/uploads/2024/01/level-gacha.jpg", list[1].coverUrl)

        // Big ship: stránka nemá <img>, obálka zůstává null (žádné hádání URL)
        assertEquals("Big ship", list[2].title)
        assertNull(list[2].coverUrl)

        // Page 2 je u WP kategorií prázdná
        assertTrue(source.getPopular(2).isEmpty())
    }

    @Test
    fun `getChapterList reverses newest-first order and getPageList extracts clean novel text`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(1f, chapters[0].chapterNumber)
        assertEquals("Chapter 1 – Start", chapters[0].name)
        assertEquals(2f, chapters[1].chapterNumber)
        assertTrue(chapters[0].dateUpload > 0L)

        val pages = source.getPageList(chapters[0])
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertTrue(pages[0].url.contains("First paragraph of the chapter."))
    }
}
