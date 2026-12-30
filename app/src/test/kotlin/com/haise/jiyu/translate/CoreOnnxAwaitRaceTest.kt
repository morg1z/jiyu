package com.haise.jiyu.translate

import android.graphics.Bitmap
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Regression tests for the Japanese-upgrade race in [TranslateRepository.awaitCoreOnnxModelsIfNeeded].
 *
 * When a non-JA download (3 core models) is already in flight and a Japanese/Auto request arrives,
 * the JA caller must wait for the in-flight job and then run one follow-up pass for the JA OCR
 * models — without duplicate runs when the in-flight job already covers the request or fails.
 */
class CoreOnnxAwaitRaceTest {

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
        }
        val ocr = mockk<OcrEngine>(relaxed = true)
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
        ).apply {
            rapidOcrDownloadEnabled = false
            coreOnnxDownloadEnabled = true
            coreOnnxAwaitTimeoutMs = 5_000L
        }
    }

    @Test
    fun `JA request joining in-flight non-JA download waits and then downloads JA models`() = runBlocking {
        val coreReady = AtomicBoolean(false)
        val jaReady = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<Boolean>()
        val nonJaStarted = CompletableDeferred<Unit>()
        val releaseNonJa = CompletableDeferred<Unit>()

        val repo = repository().apply {
            coreOnnxIsReadyProbe = { includeJa ->
                if (includeJa) jaReady.get() else coreReady.get()
            }
            coreOnnxDownloadRunner = { includeJa ->
                calls.add(includeJa)
                if (!includeJa) {
                    nonJaStarted.complete(Unit)
                    releaseNonJa.await()
                    coreReady.set(true)
                    true
                } else {
                    delay(40)
                    coreReady.set(true)
                    jaReady.set(true)
                    true
                }
            }
        }

        val engJob = async { repo.awaitCoreOnnxModelsIfNeeded("English") }
        nonJaStarted.await()

        val jaJob = async { repo.awaitCoreOnnxModelsIfNeeded("Japanese") }
        delay(30)
        assertEquals(listOf(false), calls.toList())
        assertFalse("JA caller must wait for non-JA download to finish", jaJob.isCompleted)

        releaseNonJa.complete(Unit)
        awaitAll(engJob, jaJob)

        assertEquals(listOf(false, true), calls.toList())
        assertTrue(coreReady.get())
        assertTrue(jaReady.get())
    }

    @Test
    fun `non-JA request joining in-flight JA download deduplicates into single download`() = runBlocking {
        val coreReady = AtomicBoolean(false)
        val jaReady = AtomicBoolean(false)
        val calls = CopyOnWriteArrayList<Boolean>()
        val jaStarted = CompletableDeferred<Unit>()
        val releaseJa = CompletableDeferred<Unit>()

        val repo = repository().apply {
            coreOnnxIsReadyProbe = { includeJa ->
                if (includeJa) jaReady.get() else coreReady.get()
            }
            coreOnnxDownloadRunner = { includeJa ->
                calls.add(includeJa)
                jaStarted.complete(Unit)
                releaseJa.await()
                coreReady.set(true)
                jaReady.set(true)
                true
            }
        }

        val jaJob = async { repo.awaitCoreOnnxModelsIfNeeded("Japanese") }
        jaStarted.await()

        val engJob = async { repo.awaitCoreOnnxModelsIfNeeded("English") }
        delay(30)
        assertEquals(listOf(true), calls.toList())

        releaseJa.complete(Unit)
        awaitAll(jaJob, engJob)

        assertEquals(listOf(true), calls.toList())
        assertTrue(coreReady.get())
        assertTrue(jaReady.get())
    }

    @Test
    fun `single JA download runs only once even if readiness probe stays false`() = runBlocking {
        val calls = CopyOnWriteArrayList<Boolean>()
        val repo = repository().apply {
            coreOnnxIsReadyProbe = { false }
            coreOnnxDownloadRunner = { includeJa ->
                calls.add(includeJa)
                true
            }
        }

        repo.awaitCoreOnnxModelsIfNeeded("Japanese")

        assertEquals(listOf(true), calls.toList())
    }

    @Test
    fun `failed non-JA download does not trigger JA retry within the same call`() = runBlocking {
        val calls = CopyOnWriteArrayList<Boolean>()
        val nonJaStarted = CompletableDeferred<Unit>()
        val releaseNonJa = CompletableDeferred<Unit>()

        val repo = repository().apply {
            coreOnnxIsReadyProbe = { false }
            coreOnnxDownloadRunner = { includeJa ->
                calls.add(includeJa)
                if (!includeJa) {
                    nonJaStarted.complete(Unit)
                    releaseNonJa.await()
                    false
                } else {
                    true
                }
            }
        }

        val engJob = async { repo.awaitCoreOnnxModelsIfNeeded("English") }
        nonJaStarted.await()

        val jaJob = async { repo.awaitCoreOnnxModelsIfNeeded("Japanese") }
        delay(30)

        releaseNonJa.complete(Unit)
        awaitAll(engJob, jaJob)

        assertEquals(listOf(false), calls.toList())
    }
}
