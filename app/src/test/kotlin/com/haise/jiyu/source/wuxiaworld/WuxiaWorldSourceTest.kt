package com.haise.jiyu.source.wuxiaworld

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.util.SourceParseException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Offline fixture unit testy pro [WuxiaWorldSource] podle živého SSR HTML na
 * `lite.wuxiaworld.com` (ověřeno 2026-12-15): `/novels` (cursor `?after=`),
 * `/novel/{slug}` (`?toc=N`), `div#chapter-body p` a `<div class="notice">` pro VIP kapitoly.
 */
class WuxiaWorldSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: WuxiaWorldSource
    private val requestedPaths = mutableListOf<String>()

    private val novelsPage1Html = """
        <!doctype html><html lang="en"><body><main class="wrap">
        <table class="novel-grid"><tbody><tr>
          <td class="novel-cell">
            <a class="cover" href="/novel/nine-star-hegemon"><img src="https://cdn.wuxiaworld.com/images/covers/nshba.webp" width="200" height="280" /></a>
            <p class="title"><a href="/novel/nine-star-hegemon">Nine Star Hegemon Body Art</a></p>
            <p class="tag">Ongoing · Fantasy, Comedy</p>
            <p class="syn">Long Chen, a crippled youth who cannot cultivate…</p>
          </td>
          <td class="novel-cell">
            <a class="cover" href="/novel/overgeared"><img src="https://cdn.wuxiaworld.com/images/covers/og.webp" width="200" height="280" /></a>
            <p class="title"><a href="/novel/overgeared">Overgeared</a></p>
            <p class="tag">Completed · LitRPG, Action</p>
            <p class="syn">Shin Youngwoo has had an unfortunate life…</p>
          </td>
        </tr></tbody></table>
        <div class="pager cf"><a class="btn next" href="/novels?after=315">Next page &rarr;</a></div>
        </main></body></html>
    """.trimIndent()

    private val novelsPage2Html = """
        <!doctype html><html lang="en"><body><main class="wrap">
        <table class="novel-grid"><tbody><tr>
          <td class="novel-cell">
            <a class="cover" href="/novel/sovereign-of-the-ashes"><img src="https://cdn.wuxiaworld.com/images/covers/sota.webp" /></a>
            <p class="title"><a href="/novel/sovereign-of-the-ashes">Sovereign of the Ashes</a></p>
            <p class="tag">Ongoing · Cultivation, Xianxia</p>
            <p class="syn">Born into ashes…</p>
          </td>
        </tr></tbody></table>
        </main></body></html>
    """.trimIndent()

    private val searchHtml = """
        <!doctype html><html lang="en"><body><main class="wrap">
        <table class="novel-grid"><tbody><tr>
          <td class="novel-cell">
            <a class="cover" href="/novel/overgeared"><img src="https://cdn.wuxiaworld.com/images/covers/og.webp" /></a>
            <p class="title"><a href="/novel/overgeared">Overgeared</a></p>
            <p class="tag">Completed · LitRPG, Action</p>
            <p class="syn">Shin Youngwoo has had an unfortunate life…</p>
          </td>
        </tr></tbody></table>
        </main></body></html>
    """.trimIndent()

    private val detailToc1Html = """
        <!doctype html><html lang="en"><body><main class="wrap">
        <div class="novel-head cf">
          <div class="cover"><img src="https://cdn.wuxiaworld.com/images/covers/nshba.webp" /></div>
          <h1>Nine Star Hegemon Body Art</h1>
          <p class="muted small">Ongoing · Author: Ordinary Magician (平凡魔术师) · Translator: Houseau3 · 3 chapters</p>
          <p><a class="btn" href="/novel/nine-star-hegemon/nshba-chapter-0-1">Start reading</a></p>
        </div>
        <h2>Synopsis</h2>
        <div class="chapter-body">
          <p>Long Chen wakes up with a Pill Sovereign's soul.</p>
          <p>Fate destined him to be only a chess piece.</p>
        </div>
        <h2>Chapters</h2>
        <ul class="toc">
          <li><a href="/novel/nine-star-hegemon/nshba-chapter-0-1">Leng Yueyan Chapter 1 Side Story</a></li>
          <li><a href="/novel/nine-star-hegemon/nshba-chapter-1">Chapter 1 Memories of a Pill Sovereign</a></li>
        </ul>
        <div class="pager cf"><a class="btn next" href="/novel/nine-star-hegemon?toc=2">Next &rarr;</a><span class="small muted"> Page 1 of 2</span></div>
        </main></body></html>
    """.trimIndent()

    private val detailToc2Html = """
        <!doctype html><html lang="en"><body><main class="wrap">
        <ul class="toc">
          <li><a href="/novel/nine-star-hegemon/nshba-chapter-2">Chapter 2 Despicable Scum</a></li>
          <li><a href="/novel/nine-star-hegemon/nshba-chapter-7400">Chapter 7400</a></li>
        </ul>
        <div class="pager cf"><span class="small muted"> Page 2 of 2</span></div>
        </main></body></html>
    """.trimIndent()

    private val freeChapterHtml = """
        <!doctype html><html lang="en"><body><main class="wrap">
        <h1 id="chapter-title">Chapter 1 Memories of a Pill Sovereign</h1>
        <div class="chapter-viewport" id="chapter-viewport"><div class="chapter-body" id="chapter-body">
          <p dir="ltr"><span>“Who am I? I am… Long Chen!”&nbsp;</span></p>
          <p dir="ltr"><span>His mind was a whirl of confusion, and at the same time, severe pain came from all over his body.</span></p>
          <p dir="ltr"><span>Long Chen slowly opened his eyes and gazed up at the wooden ceiling.</span></p>
          <script>window.ad = 1;</script>
        </div></div>
        </main></body></html>
    """.trimIndent()

    private val lockedChapterHtml = """
        <!doctype html><html lang="en"><body><main class="wrap">
        <h1 id="chapter-title">Chapter 7400</h1>
        <div class="notice">
          <p>This chapter requires an account. <a href="/login">Sign in</a> to continue reading.</p>
          <p class="small">Premium (advance) chapters can be unlocked on the full website.</p>
        </div>
        </main></body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        requestedPaths.clear()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when {
                    path == "/novels" || path.startsWith("/novels?sort=") || path.startsWith("/novels?status=") ->
                        MockResponse().setBody(novelsPage1Html)
                    path == "/novels?after=315" -> MockResponse().setBody(novelsPage2Html)
                    path.startsWith("/novels?q=") -> MockResponse().setBody(searchHtml)
                    path == "/novel/nine-star-hegemon" -> MockResponse().setBody(detailToc1Html)
                    path == "/novel/nine-star-hegemon?toc=2" -> MockResponse().setBody(detailToc2Html)
                    path == "/novel/nine-star-hegemon/nshba-chapter-1" -> MockResponse().setBody(freeChapterHtml)
                    path == "/novel/nine-star-hegemon/nshba-chapter-7400" -> MockResponse().setBody(lockedChapterHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = WuxiaWorldSource(
            client = OkHttpClient(),
            baseUrl = server.url("/").toString().trimEnd('/'),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `metadata declares id wuxiaworld, NOVEL type, global search and supported filters`() {
        assertEquals("wuxiaworld", source.id)
        assertEquals("Wuxiaworld", source.name)
        assertEquals("NOVEL", source.contentType)
        assertEquals("en", source.language)
        assertFalse(source.isAdult)
        assertTrue(source.includeInGlobalSearch)
        assertFalse(source.supportsTagFilter)
        assertTrue(source.supportsStatusFilter)
        assertEquals(listOf("ongoing", "completed", "hiatus"), source.availableStatuses)
        assertEquals(setOf("popular", "latest", "title", "rating"), source.availableSorts)
    }

    @Test
    fun `getPopular parses novel cells and paginates via after cursor without repeating page 1`() = runTest {
        val page1 = source.getPopular(1)
        assertEquals(2, page1.size)
        assertEquals("Nine Star Hegemon Body Art", page1[0].title)
        assertEquals("NOVEL", page1[0].contentType)
        assertEquals("ongoing", page1[0].status)
        assertEquals(listOf("Fantasy", "Comedy"), page1[0].genres)
        assertEquals("https://cdn.wuxiaworld.com/images/covers/nshba.webp", page1[0].coverUrl)
        assertTrue(page1[0].url.endsWith("/novel/nine-star-hegemon"))

        val page2 = source.getPopular(2)
        assertEquals(1, page2.size)
        assertEquals("Sovereign of the Ashes", page2[0].title)
        assertTrue(requestedPaths.contains("/novels?after=315"))

        // Page 2 má prázdný pager -> page 3 musí korektně vrátit prázdný seznam (neopakovat p1)
        val page3 = source.getPopular(3)
        assertTrue(page3.isEmpty())
    }

    @Test
    fun `sorts, status filter and search send expected query params and isolate cursors`() = runTest {
        source.getPopular(1, MangaFilter(sortBy = "latest"))
        assertEquals("/novels?sort=new", requestedPaths.last())

        source.getPopular(1, MangaFilter(sortBy = "title"))
        assertEquals("/novels?sort=name", requestedPaths.last())

        source.getPopular(1, MangaFilter(sortBy = "rating", status = "completed"))
        assertEquals("/novels?sort=rating&status=completed", requestedPaths.last())

        // Globální hledání nesmí přepsat cursor z browse sequence
        source.getPopular(1)
        val found = source.search("overgeared", 1)
        assertEquals(1, found.size)
        assertEquals("Overgeared", found[0].title)
        assertEquals("/novels?q=overgeared", requestedPaths.last())

        // Browse page 2 stále najde svůj vlastní cursor ?after=315
        val browsePage2 = source.getPopular(2)
        assertEquals(1, browsePage2.size)
        assertEquals("Sovereign of the Ashes", browsePage2[0].title)
    }

    @Test
    fun `getMangaDetails parses author, status, multi-paragraph synopsis and normalizes www host`() = runTest {
        val stub = SManga(
            sourceId = source.id,
            url = "https://www.wuxiaworld.com/novel/nine-star-hegemon?toc=2",
            title = "Stub",
            coverUrl = null,
            genres = listOf("Fantasy", "Comedy"),
        )
        val details = source.getMangaDetails(stub)
        assertEquals("Nine Star Hegemon Body Art", details.title)
        assertEquals("Ordinary Magician (平凡魔术师)", details.author)
        assertEquals("ongoing", details.status)
        assertEquals(
            "Long Chen wakes up with a Pill Sovereign's soul.\n\nFate destined him to be only a chess piece.",
            details.description,
        )
        assertEquals(listOf("Fantasy", "Comedy"), details.genres)
        assertTrue(details.url.endsWith("/novel/nine-star-hegemon"))
    }

    @Test
    fun `getChapterList fetches all TOC pages in parallel and reverses to newest-first`() = runTest {
        val novel = source.getPopular(1).first()
        val chapters = source.getChapterList(novel)

        assertEquals(4, chapters.size)
        // Nejnovější první, zachované pořadí z TOC (side story na konci)
        assertEquals("Chapter 7400", chapters[0].name)
        assertEquals(7400f, chapters[0].chapterNumber)
        assertEquals("Chapter 2 Despicable Scum", chapters[1].name)
        assertEquals(2f, chapters[1].chapterNumber)
        assertEquals("Chapter 1 Memories of a Pill Sovereign", chapters[2].name)
        assertEquals(1f, chapters[2].chapterNumber)
        assertEquals("Leng Yueyan Chapter 1 Side Story", chapters[3].name)
    }

    @Test
    fun `getPageList extracts clean novel text for free chapter and throws SourceParseException for VIP notice`() = runTest {
        val novel = source.getPopular(1).first()
        val chapters = source.getChapterList(novel)

        val freeChapter = chapters.first { it.url.endsWith("/nshba-chapter-1") }
        val pages = source.getPageList(freeChapter)
        assertEquals(1, pages.size)
        assertEquals("novel://text", pages[0].imageUrl)
        assertEquals(
            "“Who am I? I am… Long Chen!”\n\n" +
                "His mind was a whirl of confusion, and at the same time, severe pain came from all over his body.\n\n" +
                "Long Chen slowly opened his eyes and gazed up at the wooden ceiling.",
            pages[0].url,
        )
        assertFalse(pages[0].url.contains("window.ad"))

        val lockedChapter = chapters.first { it.url.endsWith("/nshba-chapter-7400") }
        val ex = assertThrows(SourceParseException::class.java) {
            runBlocking { source.getPageList(lockedChapter) }
        }
        assertTrue(ex.message.orEmpty().contains("VIP"))
    }

    @Test
    fun `empty catalog HTML throws SourceParseException and HTTP 500 throws IOException`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setBody("<html><body></body></html>")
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
