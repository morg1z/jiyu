package com.haise.jiyu.source.kencomics

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Parser testy KenComicsSource proti skutečným JSON odpovědím API zachyceným
 * 2026-12-23 (test/resources/kencomics_*.json) - kryjí drift tvaru odpovědí
 * i regrese v URL/paginaci. Endpoints jsou na MockWebServeru routované podle
 * cesty, takže test netrefí síť.
 */
class KenComicsSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: KenComicsSource

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource(name)!!.readText()

    private val recordedPaths = mutableListOf<String>()

    @Before
    fun setUp() {
        recordedPaths.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedPaths += path
                return when {
                    path.startsWith("/api/v1/manga?") && "q=" !in path && "chapter-nav" !in path ->
                        MockResponse().setBody(fixture("kencomics_catalog.json"))
                    path.startsWith("/api/v1/manga?") && "q=" in path ->
                        MockResponse().setBody(fixture("kencomics_catalog.json"))
                    path.endsWith("/chapter-nav") ->
                        MockResponse().setBody(fixture("kencomics_chapters.json"))
                    path.matches(Regex("/api/v1/manga/[^?]+")) ->
                        MockResponse().setBody(fixture("kencomics_detail.json"))
                    path.matches(Regex("/api/v1/chapters/\\d+")) ->
                        MockResponse().setBody(fixture("kencomics_pages.json"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = KenComicsSource("kenscans", "Ken Scans", "https://kencomics.com", redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `popular parses catalog entries`() = runTest {
        val list = source.getPopular(1, MangaFilter())
        assertTrue("katalog má tituly", list.isNotEmpty())
        val first = list.first()
        assertEquals("Prices Depreciated, and I Became the World's Richest Person", first.title)
        assertEquals("https://kencomics.com/manga/prices-depreciated-and-i-became-the-worlds-richest-person", first.url)
        assertNotNull(first.coverUrl)
        assertTrue(first.coverUrl!!.contains("storage.kencomics.com"))
    }

    @Test
    fun `popular page 2 uses offset pagination not page param`() = runTest {
        source.getPopular(2, MangaFilter())
        val catalogCall = recordedPaths.first { it.startsWith("/api/v1/manga?") }
        assertTrue("offset=50 v url: $catalogCall", catalogCall.contains("offset=50"))
        assertTrue("žádný page= param: $catalogCall", !catalogCall.contains("page="))
    }

    @Test
    fun `popular sort passes sort param`() = runTest {
        source.getPopular(1, MangaFilter(sortBy = "popular"))
        val catalogCall = recordedPaths.first { it.startsWith("/api/v1/manga?") }
        assertTrue(catalogCall.contains("sort=popular"))
    }

    @Test
    fun `latest sort does not emit bogus param`() = runTest {
        source.getPopular(1, MangaFilter(sortBy = "latest"))
        val catalogCall = recordedPaths.first { it.startsWith("/api/v1/manga?") }
        assertTrue(!catalogCall.contains("sort="))
    }

    @Test
    fun `search passes url-encoded query`() = runTest {
        source.search("genius girl", 1, MangaFilter())
        val searchCall = recordedPaths.first { "q=" in it }
        assertTrue(searchCall.contains("q=genius+girl") || searchCall.contains("q=genius%20girl"))
    }

    @Test
    fun `details parses description status genres`() = runTest {
        val manga = SManga("kenscans", "https://kencomics.com/manga/a-genius-martial-arts-girl", "x", null)
        val detail = source.getMangaDetails(manga)
        assertEquals("A Genius Martial Arts Girl", detail.title)
        assertEquals("Ongoing", detail.status)
        assertTrue("popis bez HTML tagů", detail.description!!.contains("Hyeon Dokgo"))
        assertTrue("žádné <p> v popisu", !detail.description!!.contains("<p>"))
        assertTrue(detail.genres.contains("Martial Arts"))
    }

    @Test
    fun `details resolves legacy series url slug`() = runTest {
        // Stare knihovni zaznamy z VComics ery maji /series/{slug} format -
        // slug je posledni segment v obou, takze detail musi projet.
        val manga = SManga("kenscans", "https://kencomics.com/series/a-genius-martial-arts-girl", "x", null)
        val detail = source.getMangaDetails(manga)
        assertEquals("A Genius Martial Arts Girl", detail.title)
        val detailCall = recordedPaths.first { it.matches(Regex("/api/v1/manga/[^?]+")) }
        assertTrue(detailCall.contains("a-genius-martial-arts-girl"))
    }

    @Test
    fun `chapter list skips locked premium chapters`() = runTest {
        val manga = SManga("kenscans", "https://kencomics.com/manga/a-genius-martial-arts-girl", "x", null)
        val chapters = source.getChapterList(manga)
        assertTrue(chapters.isNotEmpty())
        // fixture obsahuje is_locked=true na chapter 43 - ta se nesmi vratit
        assertTrue("locked kapitola odfiltrována", chapters.none { it.chapterNumber == 43f })
        assertTrue(chapters.any { it.chapterNumber == 37f })
        // serazeno od nejnovejsi
        assertTrue(chapters.zipWithNext().all { (a, b) -> a.chapterNumber >= b.chapterNumber })
    }

    @Test
    fun `chapter url is api endpoint pattern`() = runTest {
        val manga = SManga("kenscans", "https://kencomics.com/manga/a-genius-martial-arts-girl", "x", null)
        val chapters = source.getChapterList(manga)
        val ch37 = chapters.first { it.chapterNumber == 37f }
        assertEquals("https://kencomics.com/api/v1/chapters/11077", ch37.url)
    }

    @Test
    fun `page list parses signed content urls in order`() = runTest {
        val chapter = com.haise.jiyu.source.SChapter(
            sourceId = "kenscans",
            mangaUrl = "https://kencomics.com/manga/x",
            url = "https://kencomics.com/api/v1/chapters/11077",
            name = "Chapter 37",
            chapterNumber = 37f,
            dateUpload = 0L,
        )
        val pages = source.getPageList(chapter)
        assertTrue("stránky nalezeny", pages.size >= 10)
        assertEquals(0, pages.first().index)
        assertTrue(pages.first().url.startsWith("https://storage.kencomics.com/uploads/content/"))
        assertTrue("podepsané url (sig param)", pages.first().url.contains("sig="))
        // pořadí z API = pořadí stránek
        assertEquals(pages.indices.toList(), pages.map { it.index })
    }

    @Test
    fun `page list on empty content throws parse exception`() = runTest {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("""{"id":1,"content":[]}""")
        }
        val chapter = com.haise.jiyu.source.SChapter(
            sourceId = "kenscans", mangaUrl = "m", url = "https://kencomics.com/api/v1/chapters/1",
            name = "x", chapterNumber = 1f, dateUpload = 0L,
        )
        val ex = runCatching { source.getPageList(chapter) }.exceptionOrNull()
        assertNotNull(ex)
        assertTrue(ex!!.message!!.contains("Stránky kapitoly nenalezeny"))
    }
}
