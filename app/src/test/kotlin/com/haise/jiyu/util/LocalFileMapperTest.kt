package com.haise.jiyu.util

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import coil.ImageLoader
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.SuccessResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalFileMapperTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dir = File(context.filesDir, "local_file_mapper_test")
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
    )
    private val loader = ImageLoader.Builder(context)
        .memoryCache(null)
        .components { add(LocalFileMapper()) }
        .build()

    @After
    fun tearDown() {
        loader.shutdown()
        dir.deleteRecursively()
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

    private fun assertDownloadedPageLoads(chapterFolder: String) {
        val chapter = File(dir, chapterFolder).apply { mkdirs() }
        File(chapter, "000.png").writeBytes(png)
        val url = ChapterStorage.listPageUrls(context, chapter.absolutePath).single()
        assertTrue(url, load(url) is SuccessResult)
    }

    @Test
    fun `page of a chapter with a hash in its name loads`() =
        assertDownloadedPageLoads("0009 - #009  Chapter 9 ~038721")

    @Test
    fun `page of a chapter with a percent sign in its name loads`() =
        assertDownloadedPageLoads("0010 - 100%25 love ~038722")

    @Test
    fun `page of an ordinary chapter loads`() =
        assertDownloadedPageLoads("0011 - Kapitola čtyři ~038723")
}
