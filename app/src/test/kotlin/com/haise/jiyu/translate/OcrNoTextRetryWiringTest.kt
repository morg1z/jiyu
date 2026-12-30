package com.haise.jiyu.translate

import android.graphics.Bitmap
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring automatického OCR retry s jinými parametry (validace v68 M7/A1.2c):
 * barevná stránka s prázdným prvním průchodem se retryuje se sníženým YOLO prahem,
 * černobílá nikoliv. Konstrukce bez Hiltu - vzor [NoTextSurfacingTest].
 */
class OcrNoTextRetryWiringTest {

    private val rawBlock = RawTextBlock(
        text = "Hello there, friend.",
        leftF = 0f, topF = 0f, rightF = 0.2f, bottomF = 0.1f,
    )

    private val context = mockk<android.content.Context>(relaxed = true).also {
        every { it.getExternalFilesDir(any()) } returns null
        every { it.getSystemService(android.app.ActivityManager::class.java) } returns null
        every { it.getSystemService(android.content.Context.ACTIVITY_SERVICE) } returns null
    }

    /** Bitmap mock s ovlivnitelnými pixely - saturate=true simuluje barevný spread. */
    private fun bitmapMock(saturated: Boolean): Bitmap = mockk<Bitmap>().also {
        every { it.width } returns 64
        every { it.height } returns 64
        every { it.getPixel(any(), any()) } answers {
            if (saturated) (0xFF shl 24) or (230 shl 16) or (60 shl 8) or 40
            else (0xFF shl 24) or (128 shl 16) or (128 shl 8) or 128
        }
    }

    private fun repository(
        ocrEngine: OcrEngine,
        pageBitmapLoader: PageBitmapLoader,
    ): TranslateRepository {
        val dao = mockk<com.haise.jiyu.data.db.TranslatedPageDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val mangaDao = mockk<com.haise.jiyu.data.db.MangaDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val glossaryRepository = mockk<GlossaryRepository>().also {
            coEvery { it.getMap(any(), any()) } returns emptyMap()
            coEvery { it.getProtectedEntries(any(), any()) } returns emptyList()
        }
        val groqClient = mockk<GroqTranslateClient>().also { client ->
            every { client.isConfigured } returns true
            coEvery {
                client.translateBatch(any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<(String?) -> Unit>(7)("openai/gpt-oss-120b")
                List(arg<List<String>>(0).size) { "Krátká odpověď." }
            }
        }
        return TranslateRepository(
            context = context,
            ocrEngine = ocrEngine,
            pageBitmapLoader = pageBitmapLoader,
            groqClient = groqClient,
            geminiClient = mockk(relaxed = true),
            glossaryRepository = glossaryRepository,
            providerHealth = mockk(relaxed = true),
            mangaDao = mangaDao,
            dao = dao,
            novelDao = mockk(relaxed = true),
            manualDao = mockk(relaxed = true),
            byokClient = mockk(relaxed = true),
            googleWebClient = mockk(relaxed = true),
        ).apply { rapidOcrDownloadEnabled = false; coreOnnxDownloadEnabled = false }
    }

    @Test
    fun `barevna stranka s prazdnym OCR se retryje se snizenym prahem`() = runTest {
        val calls = mutableListOf<Float?>()
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } coAnswers {
                calls += arg<Float?>(3)
                // První průchod prázdny (detekční slepota), retry už text najde.
                if (calls.size == 1) emptyList() else listOf(rawBlock)
            }
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns bitmapMock(saturated = true)
        }
        val repo = repository(ocr, loader)
        repo.ocrDispatcher = StandardTestDispatcher(testScheduler)

        val ready = mutableMapOf<Int, List<TranslatedBlock>>()
        repo.translateChapter(listOf("p0"), "ch1", "m1", onPageReady = { i, b -> ready[i] = b })

        assertEquals("colorful no_text musí retryovat - 2 OCR průchody: $calls", 2, calls.size)
        assertEquals("první průchod default práh (null=default)", null, calls[0])
        assertEquals("retry se sníženým prahem", OcrNoTextRetry.RETRY_YOLO_CONF, calls[1])
        assertEquals("retry výsledek se přeloží", 1, ready.size)
    }

    @Test
    fun `cernobila stranka s prazdnym OCR se neretryje`() = runTest {
        var calls = 0
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } coAnswers {
                calls++
                emptyList()
            }
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns bitmapMock(saturated = false)
        }
        val repo = repository(ocr, loader)
        repo.ocrDispatcher = StandardTestDispatcher(testScheduler)

        val noText = mutableListOf<Int>()
        repo.translateChapter(listOf("p0"), "ch1", "m1", onPageNoText = { noText += it }) { _, _ -> }

        assertEquals("černobílá art-only stránka se retryovat nesmí - 1 průchod", 1, calls)
        assertEquals(listOf(0), noText)
    }

    @Test
    fun `stranka s textem z prvniho pruchodu se neretryje`() = runTest {
        var calls = 0
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } coAnswers {
                calls++
                listOf(rawBlock)
            }
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns bitmapMock(saturated = true)
        }
        val repo = repository(ocr, loader)
        repo.ocrDispatcher = StandardTestDispatcher(testScheduler)

        val ready = mutableMapOf<Int, List<TranslatedBlock>>()
        repo.translateChapter(listOf("p0"), "ch1", "m1", onPageReady = { i, b -> ready[i] = b })

        assertEquals(1, calls)
        assertEquals(1, ready.size)
    }
}
