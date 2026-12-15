package com.haise.jiyu.source.arabtoons

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.util.SourceParseException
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

class ArabToonsSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ArabToonsSource

    private val browseJson = """
        {"data":{"items":[
          {"id":503,"title":"A Magical Girl Never Loses!","slug":"a-magical-girl-never-loses","cover":"e62f704b70bbffb4.webp","description":"Desc","status":1,"type":2}
        ]}}
    """.trimIndent()

    private val latestJson = """
        {"data":{"items":[
          {"id":586,"title":"Mother's Friends","slug":"mothers-friends","cover":"8c39ba47e553f780.webp","status":1,"type":2}
        ]}}
    """.trimIndent()

    private val genresJson = """
        {"data":[{"label":"إيتشي","value":2},{"label":"خيال","value":17}]}
    """.trimIndent()

    private val searchJson = """
        {"data":[{"id":503,"title":"A Magical Girl Never Loses!","slug":"a-magical-girl-never-loses","cover":"e62f704b70bbffb4.webp","type":2}]}
    """.trimIndent()

    private val detailJson = """
        {"data":{
          "mangaDetails":{
            "id":503,"title":"A Magical Girl Never Loses!","slug":"a-magical-girl-never-loses",
            "cover":"e62f704b70bbffb4.webp","description":"Full synopsis","author":"UMAIJO","artist":"UMAIJO",
            "status":1,"type":2,"releaseYear":2026,"genres":[{"id":17,"name":"خيال"}]
          },
          "chapters":{
            "items":[
              {"id":19561,"slug":"11","number":11,"title":null,"date":"2026-12-14T22:50:52.000000Z"},
              {"id":19264,"slug":"1","number":1,"title":"Start","date":"2026-11-29T21:18:19.000000Z"}
            ]
          }
        }}
    """.trimIndent()

    private val chapter1Json = """
        {"data":{
          "id":19264,"mangaId":503,"chapterNumber":1,"restricted":false,
          "mangaDir":"e870cd58bea6bab5","chapterDir":"be0c50c5853c",
          "images":[{"name":"6b0c957157e22.webp"},{"name":"6b0c95716fc8a.webp"}]
        }}
    """.trimIndent()

    private val lockedChapterJson = """
        {"data":{"id":19999,"restricted":true,"price":10,"mangaDir":"x","chapterDir":"y","images":[]}}
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/browse/genres" -> MockResponse().setBody(genresJson)
                    path.startsWith("/api/browse") && path.contains("sort=last_chapter_published_at") -> MockResponse().setBody(latestJson)
                    path.startsWith("/api/browse") -> MockResponse().setBody(browseJson)
                    path.startsWith("/api/manga/search") -> MockResponse().setBody(searchJson)
                    path == "/api/manga/a-magical-girl-never-loses" -> MockResponse().setBody(detailJson)
                    path == "/api/manga/a-magical-girl-never-loses/1" -> MockResponse().setBody(chapter1Json)
                    path == "/api/manga/a-magical-girl-never-loses/99" -> MockResponse().setBody(lockedChapterJson)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = ArabToonsSource(
            baseUrl = server.url("/").toString().trimEnd('/'),
            client = OkHttpClient(),
        )
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `browse, latest, search and genres parse ArabToons REST JSON`() = runTest {
        val pop = source.getPopular(1)
        assertEquals(1, pop.size)
        assertEquals("A Magical Girl Never Loses!", pop[0].title)
        assertTrue(pop[0].coverUrl.orEmpty().endsWith("/storage/covers/lg/e62f704b70bbffb4.webp"))

        val latest = source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertEquals("Mother's Friends", latest.single().title)

        val tags = source.getAvailableTags()
        assertEquals(listOf("2", "17"), tags.map { it.id })

        val searched = source.search("girl", 1)
        assertEquals(1, searched.size)
    }

    @Test
    fun `full flow parses details, chapters and storage image URLs`() = runTest {
        val manga = source.getPopular(1).first()
        val detail = source.getMangaDetails(manga)
        assertEquals("UMAIJO", detail.author)
        assertEquals(listOf("خيال"), detail.genres)
        assertEquals("ongoing", detail.status)
        assertEquals(2026, detail.year)

        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)
        assertEquals(11f, chapters[0].chapterNumber)
        assertEquals("Chapter 1 - Start", chapters[1].name)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertTrue(pages[0].url.endsWith("/storage/mangas/e870cd58bea6bab5/be0c50c5853c/6b0c957157e22.webp"))
        assertTrue(pages[1].url.endsWith("/storage/mangas/e870cd58bea6bab5/be0c50c5853c/6b0c95716fc8a.webp"))
    }

    @Test
    fun `getChapterList fetches pages 2 to lastPage in parallel and preserves exact order`() = runTest {
        val multiDetail = """
            {"data":{
              "mangaDetails":{"id":777,"title":"Long","slug":"long"},
              "chapters":{"lastPage":3,"items":[{"id":3,"slug":"3","number":3,"title":null,"date":"2026-12-15T00:00:00Z"}]}
            }}
        """.trimIndent()
        val chP2 = """{"data":{"items":[{"id":2,"slug":"2","number":2,"title":null,"date":"2026-12-14T00:00:00Z"}]}}"""
        val chP3 = """{"data":{"items":[{"id":1,"slug":"1","number":1,"title":null,"date":"2026-12-13T00:00:00Z"}]}}"""
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/manga/long" -> MockResponse().setBody(multiDetail)
                    path == "/api/manga/777/chapters?page=2" -> MockResponse().setBody(chP2)
                    path == "/api/manga/777/chapters?page=3" -> MockResponse().setBody(chP3)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val chapters = source.getChapterList(
            com.haise.jiyu.source.SManga("ext:arabtoons", "${source.homepageUrl}/manga/long", "Long", null)
        )
        assertEquals(listOf(3f, 2f, 1f), chapters.map { it.chapterNumber })
    }

    @Test(expected = SourceParseException::class)
    fun `restricted chapter throws SourceParseException`() = runTest {
        source.getPageList(
            SChapter(
                sourceId = "ext:arabtoons",
                mangaUrl = "${source.homepageUrl}/manga/a-magical-girl-never-loses",
                url = "${source.homepageUrl}/manga/a-magical-girl-never-loses/99",
                name = "Chapter 99",
                chapterNumber = 99f,
                dateUpload = 0L,
            )
        )
    }
}
