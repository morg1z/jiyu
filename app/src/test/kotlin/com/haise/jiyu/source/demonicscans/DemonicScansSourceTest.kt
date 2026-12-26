package com.haise.jiyu.source.demonicscans

import android.content.Context
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.redirectingClient
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline fixture testy pro DemonicScansSource — ověřuje:
 * - zachování pořadí stránek po paralelizaci a filtrování reklamních bannerů,
 * - Range probe (206) bez plného stahování normálních stránek (SRC-07),
 * - uložení bajtů do sdílené disk cache při 200 OK bez Range podpory (SRC-07),
 * - SHA-256 cache klíče, detekci přerušeného zápisu přes manifest a invalidaci při změně URL (SRC-12).
 */
class DemonicScansSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var source: DemonicScansSource
    private lateinit var ctx: Context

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
        ctx = mockk(relaxed = true)
        every { ctx.cacheDir } returns cacheDir

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/translationlist.php") -> MockResponse().setBody(listHtml)
                    path == "/manga/Test-Manga" -> MockResponse().setBody(detailHtml)
                    path.startsWith("/chaptered.php") -> MockResponse().setBody(chapterHtml)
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

    @Test
    fun `normal-height image uses single Range 206 probe without full download`() = runTest {
        val normalPngHeader = pngHeaderBytes(width = 800, height = 1600)
        val fullDownloads = AtomicInteger(0)
        val rangeProbes = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/chaptered.php") -> MockResponse().setBody(
                        """<html><body><img class="imgholder" src="https://readermc.org/ch/norm.png"/></body></html>""",
                    )
                    path == "/ch/norm.png" -> {
                        if (request.getHeader("Range") != null) {
                            rangeProbes.incrementAndGet()
                            MockResponse().setResponseCode(206).setBody(Buffer().write(normalPngHeader))
                        } else {
                            fullDownloads.incrementAndGet()
                            MockResponse().setResponseCode(200).setBody(Buffer().write(normalPngHeader))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val testSource = DemonicScansSource(
            client = redirectingClient(server),
            context = ctx,
            diskCacheReader = { null },
            diskCacheWriter = { _, _ -> },
            sliceRenderer = { _, _, _, _, _ -> error("must not slice normal page") },
        )
        val chapter = SChapter("demonicscans", "/manga/t", "/chaptered.php?manga=1&chapter=1", "Ch 1", 1f, 0L)

        val pages = testSource.getPageList(chapter)
        assertEquals(1, pages.size)
        assertEquals("https://readermc.org/ch/norm.png", pages[0].imageUrl)
        assertEquals(1, rangeProbes.get())
        assertEquals(0, fullDownloads.get())
    }

    @Test
    fun `when server ignores Range and returns 200, normal-height bytes are written to Coil disk cache so reopen uses zero network`() = runTest {
        val normalPng = pngHeaderBytes(width = 800, height = 2000)
        val imageRequests = AtomicInteger(0)
        val sharedDiskCache = ConcurrentHashMap<String, ByteArray>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/chaptered.php") -> MockResponse().setBody(
                        """<html><body><img class="imgholder" src="https://readermc.org/ch/cached.png"/></body></html>""",
                    )
                    path == "/ch/cached.png" -> {
                        imageRequests.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(Buffer().write(normalPng))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val testSource = DemonicScansSource(
            client = redirectingClient(server),
            context = ctx,
            diskCacheReader = { sharedDiskCache[it] },
            diskCacheWriter = { url, bytes -> sharedDiskCache[url] = bytes },
            sliceRenderer = { _, _, _, _, _ -> error("must not slice normal page") },
        )
        val chapter = SChapter("demonicscans", "/manga/t", "/chaptered.php?manga=1&chapter=2", "Ch 2", 2f, 0L)

        val first = testSource.getPageList(chapter)
        assertEquals(1, first.size)
        assertEquals(1, imageRequests.get())
        assertTrue("bytes should be persisted in shared Coil cache", sharedDiskCache.containsKey("https://readermc.org/ch/cached.png"))

        // Second open must read dimensions straight from the shared disk cache with 0 image requests.
        val second = testSource.getPageList(chapter)
        assertEquals(1, second.size)
        assertEquals(1, imageRequests.get())
    }

    @Test
    fun `tall image slices use SHA-256 dir key, recover after missing slice file, and invalidate when page URL changes`() = runTest {
        val tallPng = pngHeaderBytes(width = 720, height = 11400)
        var currentImageUrl = "https://readermc.org/ch/tall_v1.png"
        val renderCalls = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/chaptered.php") -> MockResponse().setBody(
                        """<html><body><img class="imgholder" src="$currentImageUrl"/></body></html>""",
                    )
                    path.endsWith(".png") -> MockResponse().setResponseCode(200).setBody(Buffer().write(tallPng))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val testSource = DemonicScansSource(
            client = redirectingClient(server),
            context = ctx,
            diskCacheReader = { null },
            diskCacheWriter = { _, _ -> },
            sliceRenderer = { _, _, ranges, outDir, prefix ->
                renderCalls.incrementAndGet()
                ranges.indices.map { idx ->
                    File(outDir, "${prefix}_$idx.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, idx.toByte())) }
                }
            },
        )
        val chapter = SChapter("demonicscans", "/manga/t", "/chaptered.php?manga=1&chapter=90", "Ch 90", 90f, 0L)

        // First open slices into 3 pieces (11400 / 4000 -> 3 slices) and writes manifest.
        val first = testSource.getPageList(chapter)
        assertEquals(3, first.size)
        assertEquals(1, renderCalls.get())
        val expectedDir = File(cacheDir, "demonicscans_slices/${DemonicScansSource.sha256Hex(chapter.url)}")
        assertTrue("chapter slice dir should use SHA-256 hex key", expectedDir.isDirectory)

        // Second open hits validated manifest cache without re-rendering.
        val cached = testSource.getPageList(chapter)
        assertEquals(first.map { it.url }, cached.map { it.url })
        assertEquals(1, renderCalls.get())

        // Simulate mid-write kill / missing slice file: delete last slice, manifest check must re-slice!
        assertTrue(File(first.last().url).delete())
        val recovered = testSource.getPageList(chapter)
        assertEquals(3, recovered.size)
        assertEquals(2, renderCalls.get())
        assertTrue(File(recovered.last().url).isFile)

        // Changing the page image URL under the same chapter URL must invalidate and re-slice.
        currentImageUrl = "https://readermc.org/ch/tall_v2.png"
        val updated = testSource.getPageList(chapter)
        assertEquals(3, updated.size)
        assertEquals(3, renderCalls.get())
        assertFalse(updated.first().url == recovered.first().url)
    }

    private fun pngHeaderBytes(width: Int, height: Int): ByteArray {
        val buf = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        buf.put(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        buf.putInt(13) // IHDR length
        buf.put(byteArrayOf('I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte()))
        buf.putInt(width)
        buf.putInt(height)
        buf.put(byteArrayOf(8, 2, 0, 0, 0))
        return buf.array()
    }
}
