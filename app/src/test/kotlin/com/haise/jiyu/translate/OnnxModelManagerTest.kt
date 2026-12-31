package com.haise.jiyu.translate

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
class OnnxModelManagerTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        OnnxModelManager.deleteAllDownloadedModels(context)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        OnnxModelManager.deleteAllDownloadedModels(context)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `ALL_SPECS pins all 6 models with valid sizes and 64-hex SHA-256`() {
        assertEquals(6, OnnxModelManager.ALL_SPECS.size)
        val hexRegex = Regex("^[0-9a-f]{64}$")
        OnnxModelManager.ALL_SPECS.forEach { spec ->
            assertTrue("Expected positive size for ${spec.fileName}", spec.expectedSizeBytes > 1_000_000L)
            assertTrue("Invalid sha256 for ${spec.fileName}", hexRegex.matches(spec.expectedSha256))
            assertTrue("Expected pinned onnx-models-v1 URL for ${spec.fileName}", spec.url.contains("/releases/download/onnx-models-v1/${spec.fileName}"))
        }
        assertEquals(3, OnnxModelManager.specsFor(includeJapaneseOcr = false).size)
        assertEquals(6, OnnxModelManager.specsFor(includeJapaneseOcr = true).size)
    }

    @Test
    fun `downloads, verifies SHA-256, skips on re-call, and deletes cleanly`() = runTest {
        val payload = "onnx-test-payload-bytes-12345".toByteArray()
        val spec = OnnxModelSpec(
            fileName = "test_model.onnx",
            url = server.url("/test_model.onnx").toString(),
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = sha256(payload),
            group = OnnxModelGroup.CORE_BUBBLE_INPAINT,
        )
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))

        val ok1 = OnnxModelManager.ensureModelsDownloaded(
            context = context,
            httpClient = OkHttpClient(),
            includeJapaneseOcr = false,
            specsOverride = listOf(spec),
        )
        assertTrue(ok1)
        assertTrue(OnnxModelManager.isModelReady(context, spec))
        assertEquals(1, server.requestCount)

        // Second call sees matching file size and skips download completely
        val ok2 = OnnxModelManager.ensureModelsDownloaded(
            context = context,
            httpClient = OkHttpClient(),
            includeJapaneseOcr = false,
            specsOverride = listOf(spec),
        )
        assertTrue(ok2)
        assertEquals(1, server.requestCount)

        OnnxModelManager.modelFile(context, spec.fileName).delete()
        assertFalse(OnnxModelManager.isModelReady(context, spec))
    }

    @Test
    fun `rejects tampered SHA-256 and leaves no corrupt file or tmp behind`() = runTest {
        val valid = "expected-model-bytes".toByteArray()
        val tampered = "tampered-model-bytes".toByteArray()
        val spec = OnnxModelSpec(
            fileName = "tampered_model.onnx",
            url = server.url("/tampered_model.onnx").toString(),
            expectedSizeBytes = valid.size.toLong(),
            expectedSha256 = sha256(valid),
            group = OnnxModelGroup.CORE_BUBBLE_INPAINT,
        )
        repeat(3) {
            server.enqueue(MockResponse().setBody(Buffer().write(tampered)))
        }

        val ok = OnnxModelManager.ensureModelsDownloaded(
            context = context,
            httpClient = OkHttpClient(),
            includeJapaneseOcr = false,
            specsOverride = listOf(spec),
        )
        assertFalse(ok)
        val out = OnnxModelManager.modelFile(context, spec.fileName)
        assertFalse(out.exists())
        assertFalse(java.io.File(out.parentFile, "${spec.fileName}.tmp").exists())
        val err = OnnxModelManager.downloadState.value
        assertTrue("Expected Error state, got $err", err is OnnxDownloadState.Error)
        assertEquals(spec.fileName, (err as OnnxDownloadState.Error).fileName)
    }

    @Test
    fun `resumes partial download using HTTP Range 206 and verifies full SHA-256`() = runTest {
        val payload = "0123456789abcdefghijklmnopqrstuvwxyz-onnx-range".toByteArray()
        val split = 12
        val spec = OnnxModelSpec(
            fileName = "range_model.onnx",
            url = server.url("/range_model.onnx").toString(),
            expectedSizeBytes = payload.size.toLong(),
            expectedSha256 = sha256(payload),
            group = OnnxModelGroup.CORE_BUBBLE_INPAINT,
        )
        val tmp = java.io.File(OnnxModelManager.modelFile(context, spec.fileName).parentFile, "${spec.fileName}.tmp")
        tmp.writeBytes(payload.copyOfRange(0, split))

        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Range", "bytes $split-${payload.size - 1}/${payload.size}")
                .setBody(Buffer().write(payload.copyOfRange(split, payload.size))),
        )

        val ok = OnnxModelManager.ensureModelsDownloaded(
            context = context,
            httpClient = OkHttpClient(),
            includeJapaneseOcr = false,
            specsOverride = listOf(spec),
        )
        assertTrue(ok)
        val req = server.takeRequest()
        assertEquals("bytes=$split-", req.getHeader("Range"))
        assertTrue(OnnxModelManager.isModelReady(context, spec))
        assertEquals(payload.toList(), OnnxModelManager.modelFile(context, spec.fileName).readBytes().toList())
        assertFalse(tmp.exists())
    }

    @Test
    fun `streamingClient clears short callTimeout and interceptors`() {
        val base = OkHttpClient.Builder()
            .callTimeout(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            .addInterceptor { chain -> chain.proceed(chain.request()) }
            .build()
        val derived = OnnxModelManager.streamingClient(base)
        assertEquals(0, derived.callTimeoutMillis)
        assertEquals(60_000, derived.readTimeoutMillis)
        assertTrue(derived.interceptors.isEmpty())
        assertTrue(derived.networkInterceptors.isEmpty())
    }
}
