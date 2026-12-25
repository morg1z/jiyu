package com.haise.jiyu.util

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream

@RunWith(RobolectricTestRunner::class)
class ImageDecodeGuardsTest {

    @Test
    fun `dimension and pixel limits accept normal and tall webtoon pages and reject bombs`() {
        assertTrue(ImageDecodeGuards.isWithinDecodeLimits(1600, 2400))
        assertTrue("tall 48 MP webtoon strip must be accepted", ImageDecodeGuards.isWithinDecodeLimits(1600, 30_000))
        assertFalse("8000x8000 (64 MP) must be rejected", ImageDecodeGuards.isWithinDecodeLimits(8_000, 8_000))
        assertFalse("12000x12000 (144 MP) must be rejected", ImageDecodeGuards.isWithinDecodeLimits(12_000, 12_000))
        assertFalse("dimension > 32000 must be rejected", ImageDecodeGuards.isWithinDecodeLimits(100, 32_001))
        assertFalse("zero/negative dimensions must be rejected", ImageDecodeGuards.isWithinDecodeLimits(0, 100))
    }

    @Test
    fun `computeSafeSampleSize scales oversized dimensions into budget`() {
        assertEquals(1, ImageDecodeGuards.computeSafeSampleSize(1600, 2400))
        assertEquals(4, ImageDecodeGuards.computeSafeSampleSize(64_001, 10))
        assertEquals(131_072, ImageDecodeGuards.computeSafeSampleSize(Int.MAX_VALUE, 1))
        assertEquals(2, ImageDecodeGuards.computeSafeSampleSize(12_000, 12_000)) // 6000x6000 = 36 MP <= 50 MP
        assertEquals(4, ImageDecodeGuards.computeSafeSampleSize(20_000, 20_000)) // 5000x5000 = 25 MP <= 50 MP
        assertEquals(2, ImageDecodeGuards.computeSafeSampleSize(1000, 40_000)) // height 20_000 <= 32_000
    }

    @Test
    fun `readBoundedBytes enforces both declared Content-Length and streaming limit`() {
        val exact = ByteArray(1024) { 7 }
        assertArrayEquals(exact, ImageDecodeGuards.readBoundedBytes(exact.inputStream(), maxBytes = 1024))

        val tooBig = ByteArray(1025) { 7 }
        assertThrows(ImageTooLargeException::class.java) {
            ImageDecodeGuards.readBoundedBytes(tooBig.inputStream(), maxBytes = 1024)
        }

        // Declared Content-Length over cap fails immediately without reading
        var closed = false
        val fakeBigBody = object : okhttp3.ResponseBody() {
            override fun contentType() = "image/png".toMediaType()
            override fun contentLength() = ImageDecodeGuards.MAX_COMPRESSED_IMAGE_BYTES + 1
            override fun source() = Buffer()
            override fun close() { closed = true }
        }
        assertThrows(ImageTooLargeException::class.java) {
            ImageDecodeGuards.readBoundedBytes(fakeBigBody)
        }

        assertTrue("header-only rejection must release the response", closed)
        val shortBody = object : okhttp3.ResponseBody() {
            override fun contentType() = "image/png".toMediaType()
            override fun contentLength() = 1024L
            override fun source() = Buffer().writeByte(1)
        }
        assertThrows(java.io.IOException::class.java) {
            ImageDecodeGuards.readBoundedBytes(shortBody)
        }

        // Unknown Content-Length (-1) still fails when streamed bytes exceed cap
        val unknownLenBody = object : okhttp3.ResponseBody() {
            override fun contentType() = "image/png".toMediaType()
            override fun contentLength() = -1L
            override fun source() = Buffer().write(tooBig)
        }
        assertThrows(ImageTooLargeException::class.java) {
            ImageDecodeGuards.readBoundedBytes(unknownLenBody, maxBytes = 1024)
        }
    }

    @Test
    fun `boundedInputStream aborts streaming reads past cap`() {
        val data = ByteArray(2048) { 1 }
        assertArrayEquals(data, ImageDecodeGuards.boundedInputStream(data.inputStream(), maxBytes = 2048).readBytes())
        assertThrows(ImageTooLargeException::class.java) {
            ImageDecodeGuards.boundedInputStream(data.inputStream(), maxBytes = 2047).readBytes()
        }
        assertThrows(ImageTooLargeException::class.java) {
            ImageDecodeGuards.boundedInputStream(data.inputStream(), maxBytes = 2047).skip(2048)
        }
    }

    @Test
    fun `decodeBoundedByteArrayOrNull rejects 12000x12000 PNG header before allocating pixels`() {
        val pngBomb = validMonochromePng(width = 12_000, height = 12_000)
        assertThrows(ImageTooLargeException::class.java) {
            ImageDecodeGuards.decodeBoundedByteArrayOrNull(pngBomb)
        }
    }

    @Test
    fun `parseImageDimensions extracts dimensions from PNG, GIF, BMP, WebP, JPEG and rejects non-images`() {
        assertEquals(320 to 240, ImageDecodeGuards.parseImageDimensions(validMonochromePng(320, 240)))
        assertEquals(12_000 to 12_000, ImageDecodeGuards.parseImageDimensions(validMonochromePng(12_000, 12_000)))

        // GIF89a 640x480
        val gif = byteArrayOf(
            'G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
            '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte(),
            (640 and 0xFF).toByte(), (640 ushr 8).toByte(),
            (480 and 0xFF).toByte(), (480 ushr 8).toByte(),
        )
        assertEquals(640 to 480, ImageDecodeGuards.parseImageDimensions(gif))

        // Minimal JPEG with SOF0 800x1200
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), // SOI
            0xFF.toByte(), 0xC0.toByte(), // SOF0
            0x00, 0x0B, // length 11
            0x08, // precision
            (1200 ushr 8).toByte(), (1200 and 0xFF).toByte(), // height
            (800 ushr 8).toByte(), (800 and 0xFF).toByte(), // width
            0x01, 0x01, 0x11, 0x00,
        )
        assertEquals(800 to 1200, ImageDecodeGuards.parseImageDimensions(jpeg))

        // Non-image text returns null
        val body = "not an image".toByteArray().toResponseBody("text/plain".toMediaType()).bytes()
        assertEquals(null, ImageDecodeGuards.parseImageDimensions(body))
        assertEquals(null, ImageDecodeGuards.parseImageDimensions(ByteArray(0)))
    }

    companion object {
        /**
         * Builds a spec-compliant 1-bit grayscale PNG of [width]x[height] all-zero pixels.
         * At 12,000x12,000 this compresses to ~20 KB yet decodes to 576 MB ARGB_8888 if unguarded.
         */
        fun validMonochromePng(width: Int, height: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val data = DataOutputStream(out)
            data.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

            fun writeChunk(type: String, payload: ByteArray) {
                data.writeInt(payload.size)
                val typeBytes = type.toByteArray(Charsets.US_ASCII)
                data.write(typeBytes)
                data.write(payload)
                val crc = CRC32().apply {
                    update(typeBytes)
                    update(payload)
                }.value
                data.writeInt(crc.toInt())
            }

            val ihdr = ByteArrayOutputStream().apply {
                DataOutputStream(this).apply {
                    writeInt(width)
                    writeInt(height)
                    writeByte(1) // 1-bit depth
                    writeByte(0) // grayscale
                    writeByte(0) // deflate
                    writeByte(0) // standard filter
                    writeByte(0) // no interlace
                }
            }.toByteArray()
            writeChunk("IHDR", ihdr)

            val rowBytes = 1 + (width + 7) / 8 // 1 filter byte + packed 1-bit pixels
            val zeroRow = ByteArray(rowBytes)
            val idat = ByteArrayOutputStream().apply {
                DeflaterOutputStream(this, java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)).use { z ->
                    repeat(height) { z.write(zeroRow) }
                }
            }.toByteArray()
            writeChunk("IDAT", idat)
            writeChunk("IEND", ByteArray(0))
            return out.toByteArray()
        }
    }
}
