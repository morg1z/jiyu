package com.haise.jiyu.util

import coil.annotation.ExperimentalCoilApi
import coil.disk.DiskCache
import com.haise.jiyu.source.interceptor.ImageProxyConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Path.Companion.toOkioPath
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regresní testy pro READER-03:
 * 1. Souběžné volání `withDownloadedFile` i koordinovaného prefetchu (`withUrlLock`) nad
 *    stejnou URL stáhne obrázek ze sítě jen JEDNOU a druhý volající čte z disk cache.
 * 2. Zrušení korutiny / timeout okamžitě zruší probíhající OkHttp `Call` místo blokování
 *    vlákna až do síťového timeoutu.
 */
@OptIn(ExperimentalCoilApi::class)
class PageImageSourceCoordinationTest {

    private lateinit var tempDir: File
    private lateinit var diskCache: DiskCache
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var pageSource: PageImageSource

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("jiyu-page-source-test").toFile()
        diskCache = DiskCache.Builder()
            .directory(File(tempDir, "coil_cache").apply { mkdirs() }.toOkioPath())
            .maxSizeBytes(8L * 1024 * 1024)
            .build()
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        pageSource = PageImageSource(
            cacheDirProvider = { File(tempDir, "app_cache").apply { mkdirs() } },
            diskCacheProvider = { diskCache },
            httpClient = client,
            imageProxyConfig = ImageProxyConfig().apply { enabled = false },
        )
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching { client.dispatcher.executorService.shutdownNow() }
        runCatching { tempDir.deleteRecursively() }
    }

    @Test
    fun `concurrent withDownloadedFile calls for same cold URL hit network only once`() = runBlocking {
        val payload = "PNG-TEST-PAYLOAD-1234567890".toByteArray()
        val requestCount = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(150, TimeUnit.MILLISECONDS)
                    .setBody(okio.Buffer().write(payload))
            }
        }
        val url = server.url("/page-1.png").toString()

        val results = (1..4).map {
            async(Dispatchers.IO) {
                pageSource.withDownloadedFile(url, referer = null) { file -> file.readBytes() }
            }
        }.awaitAll()

        assertEquals("Expected exactly 1 network download across 4 concurrent callers", 1, requestCount.get())
        results.forEach { bytes ->
            assertArrayEquals(payload, bytes)
        }
    }

    @Test
    fun `concurrent prefetch holding withUrlLock avoids duplicate download by PageImageSource`() = runBlocking {
        val payload = "PREFETCHED-IMAGE-BYTES".toByteArray()
        val networkCalls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                networkCalls.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(okio.Buffer().write(payload))
            }
        }
        val url = server.url("/page-2.png").toString()

        // Simulace ReaderViewModel prefetch workeru, který drží withUrlLock(url) a zapisuje do Coil diskCache.
        val started = CompletableDeferred<Unit>()
        val prefetchJob = async(Dispatchers.IO) {
            pageSource.withUrlLock(url) {
                started.complete(Unit)
                val editor = diskCache.openEditor(url)!!
                try {
                    diskCache.fileSystem.write(editor.data) { write(payload) }
                    editor.commitAndOpenSnapshot()?.close()
                } catch (e: Exception) {
                    editor.abort()
                    throw e
                }
            }
        }
        // PageSlicer / PageImageSource dorazí těsně po startu prefetchu.
        withTimeout(5_000) { started.await() }
        val slicerBytes = pageSource.withDownloadedFile(url, referer = null) { it.readBytes() }
        prefetchJob.await()

        assertArrayEquals(payload, slicerBytes)
        assertEquals("PageImageSource should read prefetch cache entry without hitting network", 0, networkCalls.get())
    }

    @Test
    fun `cancelling coroutine promptly aborts in-flight OkHttp download`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(10, TimeUnit.SECONDS)
                    .setBody("too-late")
        }
        val url = server.url("/slow-page.png").toString()

        val startMs = System.currentTimeMillis()
        val timedOutResult = withTimeoutOrNull(250L) {
            pageSource.withDownloadedFile(url, referer = null) { it.readBytes() }
        }
        val elapsedMs = System.currentTimeMillis() - startMs

        assertNull(timedOutResult)
        assertTrue(
            "Download should cancel promptly on timeout instead of blocking for 10s (took ${elapsedMs}ms)",
            elapsedMs < 2_000L,
        )
    }

    @Test
    fun `executeCancellable rethrows CancellationException and cancels call`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(10, TimeUnit.SECONDS)
                    .setBody("never")
        }
        val call = client.newCall(Request.Builder().url(server.url("/hang")).build())
        var caughtCancel = false
        val job = launch(Dispatchers.IO) {
            try {
                pageSource.executeCancellable(call) { it.body?.string() }
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        assertTrue("request must reach the server", server.takeRequest(5, TimeUnit.SECONDS) != null)
        job.cancel()
        job.join()

        assertTrue("Call must be canceled when coroutine cancels", call.isCanceled())
        assertTrue("CancellationException must propagate", caughtCancel)
    }

    @Test
    fun `cancelling while reading a stalled body closes the response and cancels the call`() = runBlocking {
        server.enqueue(MockResponse().setBody("delayed").setBodyDelay(5, TimeUnit.SECONDS))
        val call = client.newCall(Request.Builder().url(server.url("/body")).build())
        val reading = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) {
            pageSource.executeCancellable(call) {
                reading.complete(Unit)
                it.body!!.string()
            }
        }
        withTimeout(5_000) { reading.await() }
        job.cancel()
        withTimeout(2_000) { job.join() }
        assertTrue(call.isCanceled())
        assertTrue(job.isCancelled)
    }
}
