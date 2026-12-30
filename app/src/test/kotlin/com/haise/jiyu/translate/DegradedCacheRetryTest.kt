package com.haise.jiyu.translate

import android.graphics.Bitmap
import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * JIYU-98: degraded/partial stav nesmi trvale zmrznout jako finalni kvalita.
 * Stranka prelozena zaloznim modelem se pri cache hitu prelozi znovu JEDNOU
 * za session - ale jen kdyz je primarni retezec zase obsluzny (jinak by retry
 * spalil kvotu a zase vyrobil jen degraded vysledek).
 *
 * Konstrukce [TranslateRepository] primo bez Hiltu - stejny vzor jako
 * [DegradedModelCacheTest].
 */
class DegradedCacheRetryTest {

    private val rawBlock = RawTextBlock(text = "Hello there, friend.", leftF = 0f, topF = 0f, rightF = 0.2f, bottomF = 0.1f)

    /** Cache zaznam stranky, jak ho ulozil degraded preklad z minule session. */
    private fun cachedDegradedEntity(): TranslatedPageEntity {
        val block = TranslatedBlock(
            originalText = "Hello there, friend.",
            translatedText = "Slabsi preklad.",
            leftF = 0f, topF = 0f, rightF = 0.2f, bottomF = 0.1f,
            // neprazdny tvar - jinak cache hit spusti shape-migracni cestu pres
            // detectShapesOnly a test by musel mockovat OCR geometricke detaily,
            // ktere pro degraded-logiku nejsou podstatne
            shape = listOf(
                BubbleShapePoint(yF = 0f, leftF = 0f, rightF = 0.2f),
                BubbleShapePoint(yF = 0.05f, leftF = 0f, rightF = 0.2f),
                BubbleShapePoint(yF = 0.1f, leftF = 0f, rightF = 0.2f),
            ),
            degraded = true,
        )
        return TranslatedPageEntity(
            id = pageCacheKey("ch1", 0, "Czech", "Auto"),
            blocksJson = listOf(block).toCacheJson(),
        )
    }

    private fun repository(
        dao: com.haise.jiyu.data.db.TranslatedPageDao,
        groqClient: GroqTranslateClient,
        primaryAvailable: Boolean,
    ): TranslateRepository {
        val context = mockk<android.content.Context>(relaxed = true).also {
            every { it.getExternalFilesDir(any()) } returns null
        }
        val pageBitmapLoader = mockk<PageBitmapLoader>().also {
            coEvery { it.load(any()) } returns mockk<Bitmap>()
        }
        val ocrEngine = mockk<OcrEngine>().also {
            coEvery { it.recognize(any(), any(), any(), any(), any()) } returns listOf(rawBlock)
        }
        val glossaryRepository = mockk<GlossaryRepository>().also {
            coEvery { it.getMap(any(), any()) } returns emptyMap()
            coEvery { it.getProtectedEntries(any(), any()) } returns emptyList()
        }
        val providerHealth = mockk<ProviderHealth>().also {
            every { it.isAvailable(any()) } returns primaryAvailable
            every { it.allUnavailable() } returns !primaryAvailable
        }
        val mangaDao = mockk<com.haise.jiyu.data.db.MangaDao>(relaxed = true).also {
            coEvery { it.getById(any()) } returns null
        }
        return TranslateRepository(
            context = context,
            ocrEngine = ocrEngine,
            pageBitmapLoader = pageBitmapLoader,
            groqClient = groqClient,
            geminiClient = mockk(relaxed = true),
            glossaryRepository = glossaryRepository,
            providerHealth = providerHealth,
            mangaDao = mangaDao,
            dao = dao,
            novelDao = mockk(relaxed = true),
            manualDao = mockk(relaxed = true),
            byokClient = mockk(relaxed = true),
        googleWebClient = mockk(relaxed = true),
        ).apply { rapidOcrDownloadEnabled = false; coreOnnxDownloadEnabled = false }
    }

    private fun groqReturningFresh(): GroqTranslateClient = mockk<GroqTranslateClient>().also { client ->
        every { client.isConfigured } returns true
        coEvery {
            client.translateBatch(any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            arg<(String?) -> Unit>(7)("openai/gpt-oss-120b")
            List(arg<List<String>>(0).size) { "Čerstvý překlad." }
        }
    }

    private fun daoWithDegradedCache(): com.haise.jiyu.data.db.TranslatedPageDao {
        val entity = cachedDegradedEntity()
        return mockk<com.haise.jiyu.data.db.TranslatedPageDao>(relaxed = true).also { dao ->
            coEvery { dao.getById(entity.id) } returns entity
        }
    }

    @Test
    fun `degraded cache is retranslated once when primary provider is available`() = runTest {
        val dao = daoWithDegradedCache()
        val groq = groqReturningFresh()
        val repo = repository(dao, groq, primaryAvailable = true)

        val result = repo.translatePage("page-url", "ch1", "m1", pageIndex = 0)

        // re-preklad probehl - vysledek je cerstvy, ne degradovany cache
        assertEquals("Čerstvý překlad.", result.single().translatedText)
        coVerify(exactly = 1) { groq.translateBatch(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `degraded cache is returned without api call when primaries are down`() = runTest {
        val dao = daoWithDegradedCache()
        val groq = groqReturningFresh()
        val repo = repository(dao, groq, primaryAvailable = false)

        val result = repo.translatePage("page-url", "ch1", "m1", pageIndex = 0)

        // primarni nedostupny -> cache se vrati, zadne spaleni kvoty na dalsi degraded
        assertEquals("Slabsi preklad.", result.single().translatedText)
        coVerify(exactly = 0) { groq.translateBatch(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `degraded retry happens at most once per session`() = runTest {
        val dao = daoWithDegradedCache()
        val groq = groqReturningFresh()
        val repo = repository(dao, groq, primaryAvailable = true)

        // prvni pristup: re-preklad (degraded cache je stale v dao - upsert je mock,
        // takze druhy pristup vidi zase degraded zaznam)
        repo.translatePage("page-url", "ch1", "m1", pageIndex = 0)
        // druhy pristup v teze session: degraded retry uz je spotrebovany -> cache bez API
        val second = repo.translatePage("page-url", "ch1", "m1", pageIndex = 0)

        assertEquals("Slabsi preklad.", second.single().translatedText)
        coVerify(exactly = 1) { groq.translateBatch(any(), any(), any(), any(), any(), any(), any(), any()) }
    }
}
