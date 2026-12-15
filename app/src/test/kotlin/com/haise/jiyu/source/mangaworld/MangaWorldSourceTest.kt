package com.haise.jiyu.source.mangaworld

import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import com.haise.jiyu.util.SourceParseException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Fixtury podle živého HTML na `www.mangaworld.me` (ověřeno 2026-12-15 po přesunu
 * z `www.mangaworld.mx`): karty `article.archive-card`, detail `.manga-info` /
 * `p.manga-plot`, kapitoly `ul.ch-list li.ch-row a.ch`, a všechny stránky kapitoly
 * přímo v `img.reader-page` včetně smíšených přípon `.jpg`/`.png`.
 */
class MangaWorldSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: MangaWorldSource

    private val listHtml = """
        <html><body>
        <div id="filter-genre">
          <ul class="filter-options">
            <li><label class="check"><input type="checkbox" name="genre" value="azione"><span class="check-label">Azione</span></label></li>
            <li><label class="check"><input type="checkbox" name="genre" value="commedia"><span class="check-label">Commedia</span></label></li>
          </ul>
        </div>
        <div class="archive-grid">
          <article class="card archive-card">
            <a class="card-cover" href="https://www.mangaworld.me/manga/1708/one-piece" title="One Piece">
              <img src="https://cdn.mangaworld.me/mangas/one-piece.jpg" alt="One Piece">
            </a>
            <div class="card-body">
              <h3 class="card-title"><a href="https://www.mangaworld.me/manga/1708/one-piece" title="One Piece">One Piece</a></h3>
            </div>
          </article>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head><meta name="description" content="Meta fallback."/></head><body>
        <header>
          <div class="dd-panel dd-genres" id="dd-genres" hidden>
            <a href="https://www.mangaworld.me/archive?genre=ecchi">Ecchi</a>
          </div>
        </header>
        <section class="manga-hero">
          <div class="manga-cover"><img src="https://cdn.mangaworld.me/mangas/one-piece.jpg" alt="One Piece"></div>
          <div class="manga-info">
            <h1 class="manga-title display">One Piece</h1>
            <a href="https://www.mangaworld.me/archive?genre=azione">Azione</a>
            <a href="https://www.mangaworld.me/archive?genre=avventura">Avventura</a>
            <a href="https://www.mangaworld.me/archive?status=ongoing">In corso</a>
            <a href="https://www.mangaworld.me/archive?author=ODA%20Eiichiro">ODA Eiichiro</a>
            <a href="https://www.mangaworld.me/archive?artist=ODA%20Eiichiro">ODA Eiichiro</a>
          </div>
        </section>
        <section class="panel">
          <p class="manga-plot">Monkey D. Rufy vuole diventare il re dei pirati.</p>
        </section>
        <div class="manga-actions">
          <a class="btn" href="https://www.mangaworld.me/manga/1708/one-piece/read/abc1">Ultimo capitolo</a>
        </div>
        <div class="volume-list" data-chapters-list>
          <ul class="ch-list volume-chapters">
            <li class="ch-row">
              <a class="ch" href="https://www.mangaworld.me/manga/1708/one-piece/read/abc1">
                <span class="ch-label"><span class="ch-name">Capitolo 1201</span></span>
                <span class="ch-date">06 Dicembre 2026</span>
              </a>
            </li>
          </ul>
        </div>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body>
        <img class="reader-page" src="https://cdn.mangaworld.me/chapters/op/1.jpg" data-reader-image>
        <img class="reader-page" src="https://cdn.mangaworld.me/chapters/op/2.png" data-reader-image>
        <img class="reader-page" src="https://cdn.mangaworld.me/chapters/op/3.jpg" data-reader-image>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/manga/1708/one-piece/read/") -> MockResponse().setBody(chapterHtml)
                    path == "/manga/1708/one-piece" -> MockResponse().setBody(detailHtml)
                    path.startsWith("/archive") -> MockResponse().setBody(listHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = MangaWorldSource(redirectingClient(server))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `homepage points to mangaworld me and getPopular parses archive-card`() = runTest {
        assertEquals("https://www.mangaworld.me", source.homepageUrl)
        val result = source.getPopular(1)
        assertEquals(1, result.size)
        assertEquals("One Piece", result[0].title)
        assertEquals("https://www.mangaworld.me/manga/1708/one-piece", result[0].url)
        assertEquals("https://cdn.mangaworld.me/mangas/one-piece.jpg", result[0].coverUrl)
    }

    @Test
    fun `getAvailableTags parses filter-genre checkboxes`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("azione", "commedia"), tags.map { it.id })
        assertEquals(listOf("Azione", "Commedia"), tags.map { it.label })
    }

    @Test
    fun `getMangaDetails migrates legacy mx URL and ignores navbar dd-genres`() = runTest {
        val legacy = SManga(sourceId = "mangaworld", url = "https://www.mangaworld.mx/manga/1708/one-piece", title = "Old", coverUrl = null)
        val details = source.getMangaDetails(legacy)
        assertEquals("Monkey D. Rufy vuole diventare il re dei pirati.", details.description)
        assertEquals(listOf("Azione", "Avventura"), details.genres)
        assertEquals("In corso", details.status)
        assertEquals("ODA Eiichiro", details.author)
        assertEquals("ODA Eiichiro", details.artist)
    }

    @Test
    fun `getChapterList parses only ch-row links and skips header action buttons`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        assertEquals(1, chapters.size)
        assertEquals("Capitolo 1201", chapters[0].name)
        assertEquals(1201f, chapters[0].chapterNumber)
        assertTrue(chapters[0].dateUpload > 0L)
    }

    @Test
    fun `getPageList reads exact reader-page URLs including mixed jpg and png`() = runTest {
        val manga = source.getPopular(1).first()
        val chapters = source.getChapterList(manga)
        val pages = source.getPageList(chapters[0])
        assertEquals(3, pages.size)
        assertEquals("https://cdn.mangaworld.me/chapters/op/1.jpg", pages[0].url)
        assertEquals("https://cdn.mangaworld.me/chapters/op/2.png", pages[1].url)
        assertEquals("https://cdn.mangaworld.me/chapters/op/3.jpg", pages[2].url)
    }

    @Test
    fun `broken HTML throws SourceParseException and HTTP 500 throws IOException`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html></html>")
        }
        assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPopular(1) }
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(500)
        }
        assertThrows(IOException::class.java) {
            runBlocking { source.getPopular(1) }
        }
    }
}
