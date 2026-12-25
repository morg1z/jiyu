package com.haise.jiyu.source

import com.haise.jiyu.source.astratoons.AstraToonsSource
import com.haise.jiyu.source.comichubfree.ComicHubFreeSource
import com.haise.jiyu.source.freewebnovel.FreeWebNovelSource
import com.haise.jiyu.source.lightnovelwp.LightNovelWpSource
import com.haise.jiyu.source.readwn.ReadWnSource
import com.haise.jiyu.source.webtoon.WebtoonSource
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Zdroje, které kapitoly stránkují: seznam musí být celý, ne jen první stránka. Značkování odpovídá
 * živým webům k 2026-12-25; každý web má dvě stránky a na druhé je kapitola, která dřív chyběla.
 */
class PaginatedChapterListTest {

    private lateinit var server: MockWebServer
    private val responses = mutableMapOf<String, String>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                responses[request.path]?.let { MockResponse().setBody("<html><body>$it</body></html>") }
                    ?: MockResponse().setResponseCode(404)
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private suspend fun numbers(source: MangaSource, url: String): List<Float> =
        source.getChapterList(SManga(sourceId = source.id, url = url, title = "T", coverUrl = null))
            .map { it.chapterNumber }.sorted()

    @Test
    fun webtoons() = runTest {
        fun episode(n: Int) =
            """<ul id="_listUl"><li data-episode-no="$n"><a href="/en/a/t/ep$n/viewer?title_no=1&episode_no=$n"><span class="subj">Ep. $n</span></a></li></ul>"""
        responses["/en/a/t/list?title_no=1"] =
            episode(2) + """<div class="paginate"><a href="#" class="pg_page">1</a><a href="/en/a/t/list?title_no=1&page=2" class="pg_page">2</a></div>"""
        responses["/en/a/t/list?title_no=1&page=2"] =
            episode(1) + """<div class="paginate"><a href="/en/a/t/list?title_no=1&page=1" class="pg_page">1</a><a href="#" class="pg_page">2</a></div>"""
        assertEquals(listOf(1f, 2f), numbers(WebtoonSource(redirectingClient(server)), "/en/a/t/list?title_no=1"))
    }

    @Test
    fun freeWebNovel() = runTest {
        fun block(n: Int) =
            """<div id="indexListPage" data-current-page="$n" data-total-page="2"><ul id="idData"><li><a class="con" href="/novel/t/chapter-$n">Chapter $n</a></li></ul></div>"""
        responses["/novel/t"] = block(1)
        responses["/novel/t?page=2"] = block(2)
        assertEquals(listOf(1f, 2f), numbers(FreeWebNovelSource(redirectingClient(server)), "/novel/t"))
    }

    @Test
    fun readWn() = runTest {
        fun list(n: Int, other: Int) =
            """<ul class="pagination"><li><a href="/e/extend/fy.php?page=$other&amp;wjm=t">x</a></li></ul>
               <ul class="chapter-list"><li><a href="/novel/t_$n.html"><span class="chapter-no">$n</span> <strong class="chapter-title">Chapter $n</strong></a></li></ul>"""
        responses["/novel/t.html"] = list(1, other = 1)
        responses["/e/extend/fy.php?page=1&wjm=t"] = list(2, other = 0)
        val source = ReadWnSource("ext:test", "Test", server.url("/").toString().trimEnd('/'), okhttp3.OkHttpClient())
        assertEquals(listOf(1f, 2f), numbers(source, "/novel/t.html"))
    }

    @Test
    fun comicHubFree() = runTest {
        fun table(n: Int, other: Int) =
            """<table class="chapter-list"><tr><td><a href="https://comichubfree.com/t/issue-$n">T Issue #$n</a></td></tr></table>
               <ul class="pagination"><li><a href="https://comichubfree.com/comic/t?page=$other">$other</a></li></ul>"""
        responses["/comic/t"] = table(2, other = 2)
        responses["/comic/t?page=2"] = table(1, other = 1)
        assertEquals(listOf(1f, 2f), numbers(ComicHubFreeSource(redirectingClient(server)), "/comic/t"))
    }

    @Test
    fun astraToons() = runTest {
        fun list(n: Int, other: Int) =
            """<section id="capitulos"><a href="/manga/t/capitulo/$n/">Cap. $n</a><nav><a href="?page=$other">$other</a></nav></section>"""
        responses["/t/"] = list(2, other = 2)
        responses["/t/?page=2"] = list(1, other = 1)
        assertEquals(listOf(1f, 2f), numbers(AstraToonsSource(redirectingClient(server)), "https://astratoons.com/t/"))
    }

    @Test
    fun kolNovel() = runTest {
        fun volume(n: Int) =
            """<details data-kol-chapter-volume="__kol_all__" data-kol-volume-pages="2"><ul><li class="kol-series-chapter">
               <a class="kol-series-chapter__link" href="https://kolnovel.com/c$n/"><span data-kol-chapter-number="$n">$n</span></a></li></ul></details>"""
        responses["/series/t/"] = volume(2)
        responses["/series/t/?chapter_volume=__kol_all__&chapter_search&chapter_order=newest&chapter_page=2"] = volume(1)
        val base = server.url("/").toString().trimEnd('/')
        val source = LightNovelWpSource(id = "ext:test", name = "Test", baseUrl = base, client = okhttp3.OkHttpClient())
        assertEquals(listOf(1f, 2f), numbers(source, "/series/t/"))
    }
}
