package com.haise.jiyu.translate

import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GoogleWebTranslateClientTest {

    private lateinit var server: MockWebServer
    private lateinit var client: GoogleWebTranslateClient
    private var nowMs = 1_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = GoogleWebTranslateClient(redirectingClient(server)).apply {
            clockMs = { nowMs }
            resetRateLimitForTest()
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `HTTP 429 trips cooldown so subsequent calls skip network until cooldown expires`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "90"))

        val first = client.translate(listOf("Hello world"), "English", "Czech")
        assertNull(first)
        assertEquals(1, server.requestCount)

        // Still inside 90s cooldown -> 0 additional HTTP calls
        nowMs += 30_000L
        val second = client.translate(listOf("Second call"), "English", "Czech")
        assertNull(second)
        assertEquals(1, server.requestCount)

        // After 90s cooldown expires -> resumes normally
        nowMs += 61_000L
        server.enqueue(MockResponse().setBody("""[[["Ahoj světe","Hello world",null,null,1]]]"""))
        val third = client.translate(listOf("Hello world"), "English", "Czech")
        assertEquals(listOf("Ahoj světe"), third)
        assertEquals(2, server.requestCount)
    }
}
