package com.haise.jiyu.source

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import coil.ImageLoader
import coil.disk.DiskCache
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.SuccessResult
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.source.mangaplus.MangaPlusImageFetcher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Base64

/** Stránky z vlastních fetcherů musí po prvním stažení jít načíst bez sítě. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageDiskCacheTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val server = MockWebServer()
    private val repository = mockk<MangaRepository>()
    private val client = OkHttpClient()
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )
    private lateinit var loader: ImageLoader

    @Before
    fun setUp() {
        server.start()
        every { repository.sourceHomepage(any()) } returns null
        loader = ImageLoader.Builder(context)
            .memoryCache(null)
            .diskCache(DiskCache.Builder().directory(File(context.cacheDir, "page_disk_cache_test")).build())
            .components {
                add(MangaPlusImageFetcher.Factory(client))
                add(LazyPageFetcher.Factory(client, repository))
            }
            .build()
    }

    @After
    fun tearDown() {
        loader.shutdown()
        server.shutdown()
        File(context.cacheDir, "page_disk_cache_test").deleteRecursively()
    }

    /** Coil dokončuje požadavek na hlavním vlákně, takže ho test nesmí blokovat. */
    private fun load(url: String): ImageResult {
        val request = ImageRequest.Builder(context).data(url).allowHardware(false).build()
        val result = CoroutineScope(Dispatchers.IO).async { loader.execute(request) }
        val deadline = System.nanoTime() + 20_000_000_000L
        while (!result.isCompleted) {
            check(System.nanoTime() < deadline) { "Coil request did not finish" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
        return runBlocking { result.await() }
    }

    private fun respond(bytes: ByteArray) = server.enqueue(MockResponse().setBody(Buffer().write(bytes)))

    @Test
    fun `lazy page is downloaded once`() {
        coEvery { repository.resolvePageImageUrl(any(), any()) } returns server.url("/img/1.png").toString()
        val url = server.url("/view/1").toString() + "#jiyu_lazy=ehentai/0"
        respond(png)

        assertTrue(load(url) is SuccessResult)
        assertTrue(load(url) is SuccessResult)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `MANGA Plus page is stored decrypted and downloaded once`() {
        val key = byteArrayOf(0x0a, 0x1b)
        val url = server.url("/page.png").toString() + "#mplus_key=0a1b"
        respond(ByteArray(png.size) { (png[it].toInt() xor key[it % 2].toInt()).toByte() })

        assertTrue(load(url) is SuccessResult)
        assertTrue(load(url) is SuccessResult)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an error page sent instead of an image is not stored`() {
        coEvery { repository.resolvePageImageUrl(any(), any()) } returns server.url("/img/2.png").toString()
        val url = server.url("/view/2").toString() + "#jiyu_lazy=ehentai/1"
        respond("<html>busy</html>".toByteArray())
        respond(png)

        assertTrue(load(url) is ErrorResult)
        assertTrue(load(url) is SuccessResult)
    }

    @Test
    fun `quota image is shown but not stored`() {
        coEvery { repository.resolvePageImageUrl(any(), any()) } returnsMany
            listOf(server.url("/g/509.gif").toString(), server.url("/img/3.png").toString())
        val url = server.url("/view/3").toString() + "#jiyu_lazy=ehentai/2"
        respond(png)
        respond(png)

        assertTrue(load(url) is SuccessResult)
        assertTrue(load(url) is SuccessResult)
        assertEquals(2, server.requestCount)
    }
}
