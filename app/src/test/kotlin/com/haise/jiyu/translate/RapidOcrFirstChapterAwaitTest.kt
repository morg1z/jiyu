package com.haise.jiyu.translate

import android.graphics.Bitmap
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regresní testy first-chapter race fixu (audit yaoshenji ch.2): OCR první kapitoly
 * po instalaci doběhlo za ~14 s, download rescue modelu za ~17 s - rescue se nikdy
 * neaktivovalo a první kapitola měla systematicky horší OCR než všechny další.
 * [TranslateRepository.awaitRapidOcrModelIfUseful] počká před startem OCR na in-flight
 * download (s timeout stropem), prefetch i await se napojují na TENTÝŽ dedup job.
 *
 * Testy jedou v reálném čase (runBlocking) s malými hodnotami - download scope
 * repozitáře je záměrně reálný Dispatchers.IO, virtuální čas by tu míchal dva režimy.
 * Seam runner/probe jsou per-instance, žádný globální reset není potřeba.
 */
class RapidOcrFirstChapterAwaitTest {

    private val rawBlock = RawTextBlock(
        text = "Hello there, friend.",
        leftF = 0f, topF = 0f, rightF = 0.2f, bottomF = 0.1f,
    )

    private val context = mockk<android.content.Context>(relaxed = true).also {
        every { it.getExternalFilesDir(any()) } returns null
        every { it.getSystemService(android.app.ActivityManager::class.java) } returns null
        every { it.getSystemService(android.content.Context.ACTIVITY_SERVICE) } returns null
    }

    private fun repository(): TranslateRepository {
        val dao = mockk<com.haise.jiyu.data.db.TranslatedPageDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val novelDao = mockk<com.haise.jiyu.data.db.TranslatedNovelDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val mangaDao = mockk<com.haise.jiyu.data.db.MangaDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val glossaryRepository = mockk<GlossaryRepository>().also {
            coEvery { it.getMap(any(), any()) } returns emptyMap()
            coEvery { it.getProtectedEntries(any(), any()) } returns emptyList()
        }
        val groq = mockk<GroqTranslateClient>().also { client ->
            every { client.isConfigured } returns true
            coEvery {
                client.translateBatch(any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<(String?) -> Unit>(7)("openai/gpt-oss-120b")
                List(arg<List<String>>(0).size) { "Krátká odpověď." }
            }
        }
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } returns listOf(rawBlock)
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns mockk<Bitmap>()
        }
        return TranslateRepository(
            context = context,
            ocrEngine = ocr,
            pageBitmapLoader = loader,
            groqClient = groq,
            geminiClient = mockk(relaxed = true),
            glossaryRepository = glossaryRepository,
            providerHealth = mockk(relaxed = true),
            mangaDao = mangaDao,
            dao = dao,
            novelDao = novelDao,
            manualDao = mockk(relaxed = true),
            byokClient = mockk(relaxed = true),
            googleWebClient = mockk(relaxed = true),
        )
    }

    /** Repozitář s aktivním downloadem pod kontrolou testu (probe=false, runner z testu). */
    private fun TranslateRepository.withDownloadRunner(runner: suspend () -> Boolean): TranslateRepository = apply {
        rapidOcrDownloadEnabled = true; coreOnnxDownloadEnabled = false
        rapidOcrIsDownloadedProbe = { false }
        rapidOcrDownloadRunner = runner
    }

    // ── awaitRapidOcrModelIfUseful jednotkově ──

    @Test
    fun `await waits for in-flight download before returning`() = runBlocking {
        val completed = AtomicBoolean(false)
        val repo = repository().withDownloadRunner {
            delay(150)
            completed.set(true)
            true
        }

        val start = System.nanoTime()
        repo.awaitRapidOcrModelIfUseful("Chinese")
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertTrue("await se vrátil před dokončením downloadu", completed.get())
        assertTrue("await netrval ani zlomek doby downloadu (${elapsedMs}ms)", elapsedMs >= 100)
    }

    @Test
    fun `await returns after timeout when download hangs`() = runBlocking {
        val repo = repository().withDownloadRunner {
            delay(10_000) // visící download - mobilní síť bez dat
            true
        }
        repo.rapidOcrAwaitTimeoutMs = 150

        val start = System.nanoTime()
        repo.awaitRapidOcrModelIfUseful("Chinese")
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertTrue(
            "timeout nerespektován - čekání ${elapsedMs}ms při stropu 150ms",
            elapsedMs in 100..2000,
        )
    }

    @Test
    fun `await is no-op when model already downloaded`() = runBlocking {
        val runs = AtomicInteger(0)
        val repo = repository().withDownloadRunner {
            runs.incrementAndGet()
            true
        }
        repo.rapidOcrIsDownloadedProbe = { true }

        repo.awaitRapidOcrModelIfUseful("Chinese")

        assertEquals(0, runs.get())
    }

    @Test
    fun `await is no-op for non-cjk languages`() = runBlocking {
        val runs = AtomicInteger(0)
        val repo = repository().withDownloadRunner {
            runs.incrementAndGet()
            true
        }

        repo.awaitRapidOcrModelIfUseful("Japanese")
        repo.awaitRapidOcrModelIfUseful("Korean")
        repo.awaitRapidOcrModelIfUseful("English")

        assertEquals(0, runs.get())
    }

    @Test
    fun `await is no-op when downloads disabled`() = runBlocking {
        val runs = AtomicInteger(0)
        val repo = repository().withDownloadRunner {
            runs.incrementAndGet()
            true
        }
        repo.rapidOcrDownloadEnabled = false; repo.coreOnnxDownloadEnabled = false

        repo.awaitRapidOcrModelIfUseful("Chinese")

        assertEquals(0, runs.get())
    }

    @Test
    fun `dedup - concurrent prefetch and awaits share one download job`() = runBlocking {
        val runs = AtomicInteger(0)
        val repo = repository().withDownloadRunner {
            runs.incrementAndGet()
            delay(200)
            true
        }

        repo.prefetchRapidOcrModelIfUseful("Chinese")
        val awaits = (1..3).map { async { repo.awaitRapidOcrModelIfUseful("Chinese") } }
        awaits.awaitAll()
        // Nechám doběhnout případné zpožděné spuštění duplicitního jobu.
        delay(100)

        assertEquals("download běžel vícekrát - dedup job nesdílený", 1, runs.get())
    }

    @Test
    fun `after failure the next await starts a fresh download`() = runBlocking {
        val runs = AtomicInteger(0)
        val repo = repository().withDownloadRunner {
            runs.incrementAndGet()
            false // download selhal - síť/CDN
        }

        repo.awaitRapidOcrModelIfUseful("Chinese")
        repo.awaitRapidOcrModelIfUseful("Chinese")

        assertEquals("neúspěšný download se nemá znovu zkusit při další kapitole", 2, runs.get())
    }

    // ── integrace: chapter OCR nezačne před dokončením downloadu ──

    @Test
    fun `chapter OCR does not start before download completes`() = runBlocking {
        val events = ConcurrentLinkedQueue<String>()
        val instrumented = buildInstrumentedRepo(events)

        instrumented.translateChapter(listOf("p0"), "ch1", "m1") { _, _ -> }

        val log = events.toList()
        val dlIdx = log.indexOf("download-done")
        val ocrIdx = log.indexOf("ocr-start")
        assertTrue("download-done chybí: $log", dlIdx >= 0)
        assertTrue("ocr-start chybí: $log", ocrIdx >= 0)
        assertTrue("OCR začalo před dokončením downloadu: $log", dlIdx < ocrIdx)
    }

    @Test
    fun `chapter OCR proceeds despite hanging download once timeout passes`() = runBlocking {
        val events = ConcurrentLinkedQueue<String>()
        val instrumented = buildInstrumentedRepo(events).withDownloadRunner {
            delay(10_000)
            true
        }
        instrumented.rapidOcrAwaitTimeoutMs = 100

        val start = System.nanoTime()
        instrumented.translateChapter(listOf("p0"), "ch1", "m1") { _, _ -> }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertTrue("OCR vůbec neproběhlo: $events", events.contains("ocr-start"))
        assertTrue(
            "kapitola čekala na visící download přes timeout (${elapsedMs}ms)",
            elapsedMs < 5_000,
        )
    }

    /** Repozitář s OCR enginem zapisujícím "ocr-start" do sdílené fronty. */
    private fun buildInstrumentedRepo(events: ConcurrentLinkedQueue<String>): TranslateRepository {
        val base = repository()
        // ocrEngine je constructor param - musím postavit znovu. Pomocná cesta:
        // vytvořím kopii přes stejnou továrnu s instrumentovaným OCR.
        val dao = mockk<com.haise.jiyu.data.db.TranslatedPageDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val novelDao = mockk<com.haise.jiyu.data.db.TranslatedNovelDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val mangaDao = mockk<com.haise.jiyu.data.db.MangaDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        val glossaryRepository = mockk<GlossaryRepository>().also {
            coEvery { it.getMap(any(), any()) } returns emptyMap()
            coEvery { it.getProtectedEntries(any(), any()) } returns emptyList()
        }
        val groq = mockk<GroqTranslateClient>().also { client ->
            every { client.isConfigured } returns true
            coEvery {
                client.translateBatch(any(), any(), any(), any(), any(), any(), any(), any())
            } coAnswers {
                arg<(String?) -> Unit>(7)("openai/gpt-oss-120b")
                List(arg<List<String>>(0).size) { "Krátká odpověď." }
            }
        }
        val ocr = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } answers {
                events += "ocr-start"
                listOf(rawBlock)
            }
        }
        val loader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns mockk<Bitmap>()
        }
        return TranslateRepository(
            context = context,
            ocrEngine = ocr,
            pageBitmapLoader = loader,
            groqClient = groq,
            geminiClient = mockk(relaxed = true),
            glossaryRepository = glossaryRepository,
            providerHealth = mockk(relaxed = true),
            mangaDao = mangaDao,
            dao = dao,
            novelDao = novelDao,
            manualDao = mockk(relaxed = true),
            byokClient = mockk(relaxed = true),
            googleWebClient = mockk(relaxed = true),
        ).withDownloadRunner {
            delay(150)
            events += "download-done"
            true
        }
    }
}
