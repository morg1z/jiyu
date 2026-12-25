package com.haise.jiyu.source.interceptor

import com.haise.jiyu.util.ImageDecodeGuards
import com.haise.jiyu.util.ImageDecodeGuardsTest
import com.haise.jiyu.util.ImageTooLargeException
import io.mockk.every
import io.mockk.mockk
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ComixImageInterceptorTest {

    private val interceptor = ComixImageInterceptor()

    private fun fakeChain(request: Request, response: Response): Interceptor.Chain = mockk {
        every { request() } returns request
        every { proceed(any()) } returns response
    }

    @Test
    fun `rejects oversized response body declared via Content-Length before reading`() {
        val request = Request.Builder().url("https://cdn.comix.li/page.png").build()
        val oversizedBody = object : ResponseBody() {
            override fun contentType() = "image/png".toMediaType()
            override fun contentLength() = ImageDecodeGuards.MAX_COMPRESSED_IMAGE_BYTES + 1
            override fun source() = Buffer()
        }
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("x-scramble-grid", "5x5")
            .header("x-scramble-seed", "42")
            .body(oversizedBody)
            .build()

        assertThrows(ImageTooLargeException::class.java) {
            interceptor.intercept(fakeChain(request, response))
        }
    }

    @Test
    fun `rejects 12000x12000 scrambled PNG header before decoding pixels`() {
        val request = Request.Builder().url("https://pq4.cdn.site/hi/token.png").build()
        val bombBytes = ImageDecodeGuardsTest.validMonochromePng(width = 12_000, height = 12_000)
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "image/png")
            .header("x-scramble-grid", "5x5")
            .header("x-scramble-seed", "12345")
            .body(bombBytes.toResponseBody("image/png".toMediaType()))
            .build()

        assertThrows(ImageTooLargeException::class.java) {
            interceptor.intercept(fakeChain(request, response))
        }
    }
}
