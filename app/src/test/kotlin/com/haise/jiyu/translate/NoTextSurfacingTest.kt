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
 * Surfacing stránek bez detekovaného textu (A1.2) - outcome "no_text" (OCR čistě doběhl
 * a nenašel nic) se hlásí přes onPageNoText, zatímco selhání OCR (mrtvá bitmapa, engine
 * error) dál patří do onPageFailed. Čtenář tak pozná flaky false-negative na barevném artu
 * (validace v68: 5/54 manga stran tiše bez překladu, flip-flop no_text/ok mezi běhy).
 *
 * Konstrukce bez Hiltu - stejný vzor jako [OcrResilienceTest].
 */
class NoTextSurfacingTest {

    private val rawBlock = RawTextBlock(
        text = "Hello there, friend.",
        leftF = 0f, topF = 0f, rightF = 0.2f, bottomF = 0.1f,
    )

    private val context = mockk<android.content.Context>(relaxed = true).also {
        every { it.getExternalFilesDir(any()) } returns null
        every { it.getSystemService(android.app.ActivityManager::class.java) } returns null
        every { it.getSystemService(android.content.Context.ACTIVITY_SERVICE) } returns null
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
    fun `stranka kde OCR nic nenasel hlasi onPageNoText a ne onPageFailed`() = runTest {
        val bitmap = mockk<Bitmap>()
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } returns emptyList()
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns bitmap
        }
        val repo = repository(ocr, loader)
        repo.ocrDispatcher = StandardTestDispatcher(testScheduler)

        val noText = mutableListOf<Int>()
        val failed = mutableListOf<Int>()
        repo.translateChapter(
            listOf("p0", "p1"), "ch1", "m1",
            onPageFailed = { failed += it },
            onPageNoText = { noText += it },
        ) { _, _ -> }

        assertEquals(listOf(0, 1), noText.sorted())
        assertTrue("no_text nesmí padnout do onPageFailed: $failed", failed.isEmpty())
    }

    @Test
    fun `mrtva bitmapa hlasi onPageFailed a ne onPageNoText`() = runTest {
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } returns listOf(rawBlock)
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns null
        }
        val repo = repository(ocr, loader)
        repo.ocrDispatcher = StandardTestDispatcher(testScheduler)

        val noText = mutableListOf<Int>()
        val failed = mutableListOf<Int>()
        repo.translateChapter(
            listOf("p0"), "ch1", "m1",
            onPageFailed = { failed += it },
            onPageNoText = { noText += it },
        ) { _, _ -> }

        assertEquals(listOf(0), failed)
        assertTrue("bitmap_failed nesmí padnout do onPageNoText: $noText", noText.isEmpty())
    }

    @Test
    fun `stranka s textem nehlasi ani noText ani failed`() = runTest {
        val bitmap = mockk<Bitmap>()
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } returns listOf(rawBlock)
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns bitmap
        }
        val repo = repository(ocr, loader)
        repo.ocrDispatcher = StandardTestDispatcher(testScheduler)

        val noText = mutableListOf<Int>()
        val failed = mutableListOf<Int>()
        val ready = mutableListOf<Int>()
        repo.translateChapter(
            listOf("p0"), "ch1", "m1",
            onPageFailed = { failed += it },
            onPageNoText = { noText += it },
        ) { idx, _ -> ready += idx }

        assertTrue(noText.isEmpty())
        assertTrue(failed.isEmpty())
        assertEquals(listOf(0), ready)
    }
}
