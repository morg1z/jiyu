package com.haise.jiyu.translate

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/**
 * Novel preklad: kdyz cela LLM chain selze (mrtva proxy), musi zaskocit GoogleWeb tier.
 * Bez nej se novely neprekladaji vubec - kapitola se zobrazila v originalu, protoze
 * groq/openrouter/mistral provideri jsou za mrtvou supabase proxy.
 */
class NovelGoogleWebFallbackTest {

    private fun repository(
        groqClient: GroqTranslateClient,
        googleWebClient: GoogleWebTranslateClient,
    ) = TranslateRepository(
        context = mockk(relaxed = true),
        ocrEngine = mockk(relaxed = true),
        pageBitmapLoader = mockk(relaxed = true),
        groqClient = groqClient,
        geminiClient = mockk(relaxed = true),
        glossaryRepository = mockk(relaxed = true),
        providerHealth = mockk(relaxed = true),
        mangaDao = mockk(relaxed = true),
        dao = mockk(relaxed = true),
        novelDao = mockk(relaxed = true),
        manualDao = mockk(relaxed = true),
        byokClient = mockk(relaxed = true),
        googleWebClient = googleWebClient,
    ).apply { rapidOcrDownloadEnabled = false; coreOnnxDownloadEnabled = false }

    @Test
    fun `novel falls back to google web when every llm provider fails`() = runTest {
        val groqClient = mockk<GroqTranslateClient>()
        coEvery { groqClient.isConfigured } returns true
        coEvery {
            groqClient.translateNovelBatch(any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList() // strukturalni selhani - vsechny providery mrtve

        val googleWebClient = mockk<GoogleWebTranslateClient>()
        coEvery {
            googleWebClient.translate(any(), any(), any(), any())
        } answers {
            val texts = firstArg<List<String>>()
            texts.mapIndexed { i, _ -> "CS-odstavec-$i" } // pozicne spravny pocet, "cesky" vystup
        }

        val input = "First paragraph of the story.\nSecond paragraph continues it."
        val result = repository(groqClient, googleWebClient).translateNovelChapter(
            chapterId = "ch1", mangaId = "m1", text = input,
            targetLanguage = "Czech", sourceLanguage = "English", forceRefresh = true,
        )

        assertNotNull(result)
        // GT vystup se pozicne promítl do odstavcu - zadny anglicky original.
        assertEquals("CS-odstavec-0\nCS-odstavec-1", result)
    }

    @Test
    fun `llm result wins when it succeeds - gt is not even consulted`() = runTest {
        val groqClient = mockk<GroqTranslateClient>()
        coEvery { groqClient.isConfigured } returns true
        coEvery {
            groqClient.translateNovelBatch(any(), any(), any(), any(), any(), any(), any(), any())
        } answers { firstArg<List<String>>().map { "LLM překlad." } }

        val googleWebClient = mockk<GoogleWebTranslateClient>()
        coEvery { googleWebClient.translate(any(), any(), any(), any()) } returns null

        val result = repository(groqClient, googleWebClient).translateNovelChapter(
            chapterId = "ch1", mangaId = "m1", text = "Some paragraph.",
            targetLanguage = "Czech", sourceLanguage = "English", forceRefresh = true,
        )

        assertEquals("LLM překlad.", result)
    }

    @Test
    fun `novel falls back to offline ml kit when llm and google web fail`() = runTest {
        val groqClient = mockk<GroqTranslateClient>()
        coEvery { groqClient.isConfigured } returns true
        coEvery {
            groqClient.translateNovelBatch(any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()

        val googleWebClient = mockk<GoogleWebTranslateClient>()
        coEvery { googleWebClient.translate(any(), any(), any(), any()) } returns null

        val repo = repository(groqClient, googleWebClient).apply {
            novelOnDeviceTranslate = { texts, _, _, _ -> texts.map { "Offline český překlad." } }
        }

        val result = repo.translateNovelChapter(
            chapterId = "ch-mlkit", mangaId = "m1", text = "English sentence.",
            targetLanguage = "Czech", sourceLanguage = "English", forceRefresh = true,
        )

        assertEquals("Offline český překlad.", result)
    }

    @Test
    fun `novel returns null instead of untranslated english when every tier fails`() = runTest {
        val groqClient = mockk<GroqTranslateClient>()
        coEvery { groqClient.isConfigured } returns true
        coEvery {
            groqClient.translateNovelBatch(any(), any(), any(), any(), any(), any(), any(), any())
        } returns emptyList()

        val googleWebClient = mockk<GoogleWebTranslateClient>()
        coEvery { googleWebClient.translate(any(), any(), any(), any()) } returns null

        val repo = repository(groqClient, googleWebClient).apply {
            novelOnDeviceTranslate = { texts, _, _, _ -> texts.map { null } }
        }

        val result = repo.translateNovelChapter(
            chapterId = "ch-fail", mangaId = "m1", text = "Original English sentence.",
            targetLanguage = "Czech", sourceLanguage = "English", forceRefresh = true,
        )

        org.junit.Assert.assertNull(result)
    }
}
