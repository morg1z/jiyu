package com.haise.jiyu.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Obrana proti paměťovému / diskovému DoS z nepřátelského nebo kompromitovaného CDN
 * (decompression bomb, extrémní rozměry obrázku, neomezené tělo odpovědi — audit SEC-05).
 * Limity rozměrů a pixelů zrcadlí [com.haise.jiyu.local.LocalMangaImporter] (50 MP / 32 000 px):
 * běžné i dlouhé webtoon stránky (např. 1600×30 000 px = 48 MP) projdou beze změny, zatímco
 * 8 000×8 000 (64 MP) nebo 20 000×20 000 (400 MP) se zastaví už v pre-passu před alokací pixelů.
 */
object ImageDecodeGuards {
    const val MAX_COMPRESSED_IMAGE_BYTES: Long = 32L * 1024 * 1024
    const val MAX_IMAGE_DIMENSION: Int = 32_000
    const val MAX_IMAGE_PIXELS: Long = 50_000_000L

    fun isWithinDecodeLimits(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_IMAGE_DIMENSION,
        maxPixels: Long = MAX_IMAGE_PIXELS,
    ): Boolean {
        if (width <= 0 || height <= 0) return false
        if (width > maxDimension || height > maxDimension) return false
        return width.toLong() * height.toLong() <= maxPixels
    }

    fun checkDecodeLimits(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_IMAGE_DIMENSION,
        maxPixels: Long = MAX_IMAGE_PIXELS,
    ) {
        if (!isWithinDecodeLimits(width, height, maxDimension, maxPixels)) {
            throw ImageTooLargeException(
                "Obrázek překračuje povolené rozměry (${width}×${height} px, limit $maxDimension px / $maxPixels px²)",
            )
        }
    }

    /**
     * Nejmenší mocnina dvou pro [BitmapFactory.Options.inSampleSize], po které se dekódovaný obrázek
     * bezpečně vejde do [maxDimension] a [maxPixels]. Pro obrázky v limitu vrací 1.
     */
    fun computeSafeSampleSize(
        width: Int,
        height: Int,
        maxDimension: Int = MAX_IMAGE_DIMENSION,
        maxPixels: Long = MAX_IMAGE_PIXELS,
    ): Int {
        if (width <= 0 || height <= 0) return 1
        require(maxDimension > 0 && maxPixels > 0)
        var sample = 1
        // Dekodér může zaokrouhlit necelý poslední pixel nahoru.
        while (!isWithinDecodeLimits(1 + (width - 1) / sample, 1 + (height - 1) / sample, maxDimension, maxPixels)) {
            if (sample >= (1 shl 30)) throw ImageTooLargeException("Obrázek nelze bezpečně zmenšit")
            sample *= 2
        }
        return sample
    }

    /**
     * Přečte [ResponseBody] do paměti s pevným bajtovým stropem [maxBytes]. Hlídá jak deklarovaný
     * `Content-Length`, tak skutečně přečtené bajty (chunked přenos / podhodnocená hlavička).
     */
    fun readBoundedBytes(body: ResponseBody, maxBytes: Long = MAX_COMPRESSED_IMAGE_BYTES): ByteArray {
        val declared = body.contentLength()
        if (declared > maxBytes) {
            // Interceptor vrací nové tělo, takže původní musí zavřít i při odmítnutí hlavičky.
            body.close()
            throw ImageTooLargeException("Obrázek je příliš velký ($declared B, limit $maxBytes B)")
        }
        val bytes = readBoundedBytes(body.byteStream(), maxBytes)
        if (declared >= 0 && bytes.size.toLong() != declared) {
            throw IOException("Neúplná odpověď obrázku (${bytes.size} B, očekáváno $declared B)")
        }
        return bytes
    }

    fun readBoundedBytes(stream: InputStream, maxBytes: Long = MAX_COMPRESSED_IMAGE_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        stream.use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw ImageTooLargeException("Obrázek překročil limit velikosti ($maxBytes B)")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    /** Obalí proud vstupních bajtů tak, že po překročení [maxBytes] okamžitě vyhodí [ImageTooLargeException]. */
    fun boundedInputStream(stream: InputStream, maxBytes: Long = MAX_COMPRESSED_IMAGE_BYTES): InputStream =
        object : FilterInputStream(stream) {
            private var remaining = maxBytes

            override fun read(): Int {
                val b = super.read()
                if (b != -1) consume(1)
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = super.read(b, off, len)
                if (n > 0) consume(n.toLong())
                return n
            }

            override fun skip(n: Long): Long = super.skip(n).also { consume(it) }

            private fun consume(count: Long) {
                remaining -= count
                if (remaining < 0) {
                    throw ImageTooLargeException("Obrázek překročil limit velikosti ($maxBytes B)")
                }
            }
        }

    /**
     * Přečte rozměry obrázku přímo z binární hlavičky (PNG, JPEG, WebP, GIF, BMP) bez alokace
     * pixelového bufferu. Funguje i v prostředí, kde nativní dekodér ignoruje `inJustDecodeBounds`.
     * Vrací `null` pro neznámé nebo neúplné hlavičky (např. AVIF/HEIF pak prověří `BitmapFactory`).
     */
    fun parseImageDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size >= 24 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[12] == 'I'.code.toByte() && bytes[13] == 'H'.code.toByte() &&
            bytes[14] == 'D'.code.toByte() && bytes[15] == 'R'.code.toByte()
        ) {
            return readBeInt(bytes, 16) to readBeInt(bytes, 20)
        }
        if (bytes.size >= 10 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()
        ) {
            return readLeU16(bytes, 6) to readLeU16(bytes, 8)
        }
        if (bytes.size >= 26 && bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) {
            val w = readLeInt(bytes, 18)
            val h = kotlin.math.abs(readLeInt(bytes, 22))
            return w to h
        }
        if (bytes.size >= 30 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            val c0 = bytes[12].toInt().toChar()
            val c1 = bytes[13].toInt().toChar()
            val c2 = bytes[14].toInt().toChar()
            val c3 = bytes[15].toInt().toChar()
            val chunk = "$c0$c1$c2$c3"
            when (chunk) {
                "VP8 " -> if (bytes[23] == 0x9D.toByte() && bytes[24] == 0x01.toByte() && bytes[25] == 0x2A.toByte()) {
                    return (readLeU16(bytes, 26) and 0x3FFF) to (readLeU16(bytes, 28) and 0x3FFF)
                }
                "VP8L" -> if (bytes[20] == 0x2F.toByte()) {
                    val bits = readLeInt(bytes, 21)
                    return ((bits and 0x3FFF) + 1) to (((bits ushr 14) and 0x3FFF) + 1)
                }
                "VP8X" -> {
                    val w = 1 + (bytes[24].toInt() and 0xFF) + ((bytes[25].toInt() and 0xFF) shl 8) + ((bytes[26].toInt() and 0xFF) shl 16)
                    val h = 1 + (bytes[27].toInt() and 0xFF) + ((bytes[28].toInt() and 0xFF) shl 8) + ((bytes[29].toInt() and 0xFF) shl 16)
                    return w to h
                }
            }
        }
        if (bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            var pos = 2
            while (pos + 3 < bytes.size) {
                while (pos < bytes.size && bytes[pos] != 0xFF.toByte()) pos++
                while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
                if (pos >= bytes.size) break
                val marker = bytes[pos].toInt() and 0xFF
                pos++
                if (marker == 0xD9 || marker == 0xDA) break // EOI / SOS
                if (marker == 0x01 || marker in 0xD0..0xD8) continue
                if (pos + 1 >= bytes.size) break
                val segLen = readBeU16(bytes, pos)
                if (segLen < 2 || pos + segLen > bytes.size) break
                val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
                if (isSof && segLen >= 7) {
                    val h = readBeU16(bytes, pos + 3)
                    val w = readBeU16(bytes, pos + 5)
                    return w to h
                }
                pos += segLen
            }
        }
        return null
    }

    private fun readBeU16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun readLeU16(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun readBeInt(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)

    private fun readLeInt(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    /**
     * Dekóduje obrázek z [bytes] s předchozím ověřením hlavičky (binární parser + `inJustDecodeBounds`).
     * Pokud rozměry přesahují [maxDimension] nebo [maxPixels], vyhodí [ImageTooLargeException] bez alokace pixelů.
     * Pro neplatné/nedekódovatelné bajty vrátí `null`.
     */
    fun decodeBoundedByteArrayOrNull(
        bytes: ByteArray,
        maxDimension: Int = MAX_IMAGE_DIMENSION,
        maxPixels: Long = MAX_IMAGE_PIXELS,
    ): Bitmap? {
        parseImageDimensions(bytes)?.let { (w, h) ->
            checkDecodeLimits(w, h, maxDimension, maxPixels)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        } catch (oom: OutOfMemoryError) {
            throw ImageTooLargeException("Nedostatek paměti při čtení hlavičky obrázku", oom)
        }
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            checkDecodeLimits(bounds.outWidth, bounds.outHeight, maxDimension, maxPixels)
        } else {
            return null
        }
        return try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (oom: OutOfMemoryError) {
            throw ImageTooLargeException("Nedostatek paměti při dekódování obrázku (${bounds.outWidth}×${bounds.outHeight})", oom)
        }
    }

    /**
     * Bezpečně dekóduje lokální soubor — pokud přesahuje limit pixelů/rozměrů, automaticky ho
     * podvzorkuje pomocí [computeSafeSampleSize], aby ukládání do galerie neshodilo aplikaci OOM.
     */
    fun decodeBoundedFile(
        path: String,
        maxDimension: Int = MAX_IMAGE_DIMENSION,
        maxPixels: Long = MAX_IMAGE_PIXELS,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = computeSafeSampleSize(bounds.outWidth, bounds.outHeight, maxDimension, maxPixels)
        return try {
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        } catch (_: OutOfMemoryError) {
            null
        }
    }
}

/** Obrázek přesáhl bezpečnostní strop velikosti nebo rozměrů (trvalá chyba, nemá smysl opakovat). */
class ImageTooLargeException(message: String, cause: Throwable? = null) : IOException(message, cause)
