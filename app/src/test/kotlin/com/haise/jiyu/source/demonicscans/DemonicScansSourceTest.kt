package com.haise.jiyu.source.demonicscans

import android.content.Context
import com.haise.jiyu.source.redirectingClient
import io.mockk.every
import io.mockk.mockk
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
import java.io.File
import java.nio.file.Files

/**
 * Offline fixture testy pro DemonicScansSource — ověřuje zachování pořadí stránek
 * po paralelizaci `sliceIfNeeded` v dávkách po 4 i filtrování reklamních bannerů.
 */
class DemonicScansSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var source: DemonicScansSource

    private val listHtml = """
        <html><body>
        <div id="updates-container">
          <div class="updates-element">
            <div class="thumb"><img src="https://demonicscans.org/img/cover1.webp"/></div>
            <h2><a href="/manga/Test-Manga" title="Test Manga">Test Manga</a></h2>
          </div>
        </div>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><body>
        <h1 class="big-fat-titles">Test Manga</h1>
        <div id="chapters-list">
          <a class="chplinks" href="/chaptered.php?manga=10&chapter=2">Chapter 2 <span>2026-12-15</span></a>
          <a class="chplinks" href="/chaptered.php?manga=10&chapter=1">Chapter 1 <span>2026-12-14</span></a>
        </div>
        </body></html>
    """.trimIndent()

    private val chapterHtml = """
        <html><body>
        <img class="imgholder" src="https://readermc.org/ch/p1.webp"/>
        <img class="imgholder" src="https://readermc.org/ads/banner.jpg"/>
        <img class="imgholder" src="https://readermc.org/ch/p2.webp"/>
        <img class="imgholder" src="https://readermc.org/ch/p3.webp"/>
        <img class="imgholder" src="https://readermc.org/ch/p4.webp"/>
        <img class="imgholder" src="https://readermc.org/ch/p5.webp"/>
        <img class="imgholder" src="https://readermc.org/ch/p6.webp"/>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("demonicscans-test").toFile()
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.cacheDir } returns cacheDir

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/translationlist.php") -> MockResponse().setBody(listHtml)
                    path == "/manga/Test-Manga" -> MockResponse().setBody(detailHtml)
                    path.startsWith("/chaptered.php") -> MockResponse().setBody(chapterHtml)
                    // Obrázky (prázdné tělo v JVM bez Android BitmapFactory vrátí originální URL)
                    path.startsWith("/ch/p") -> MockResponse().setResponseCode(200).setBody("fake-webp")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = DemonicScansSource(redirectingClient(server), ctx)
    }

    @After
    fun tearDown() {
        server.shutdown()
        cacheDir.deleteRecursively()
    }

    @Test
    fun `getPageList processes pages in parallel batches of 4, preserves exact order and filters ads`() = runTest {
        val manga = source.getPopular(1).single()
        val chapters = source.getChapterList(manga)
        assertEquals(2, chapters.size)

        val pages = source.getPageList(chapters[0])
        assertEquals(6, pages.size)
        assertEquals((0..5).toList(), pages.map { it.index })
        assertEquals(
            (1..6).map { "https://readermc.org/ch/p$it.webp" },
            pages.map { it.url },
        )
        assertTrue(pages.none { it.url.contains("/ads/") })
    }
}
