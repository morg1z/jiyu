package com.haise.jiyu.source.mangafire

import okhttp3.HttpUrl
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.floor

/**
 * Kryptografická vrstva pro mangafire.to API v2 (`/api/v2/`):
 *  1. Podepisování GET požadavků query parametrem `vrf=<kid>.<base36_bucket>.<mac16>`:
 *     - časový bucket: `floor((nowSec + clockOffsetSeconds) / 600).toString(36)`
 *     - kanonický řetězec: `<bucket>\n<decodedPath>[?<rawEncodedQuery>]`
 *       (bez třídění parametrů a bez přeindexování `[]` → `[0]`)
 *     - HMAC-SHA256 přes 32B klíč, zkrácený na prvních 16 znaků base64url (= 12 bajtů / 96 bitů)
 *  2. Dešifrování odpovědí s hlavičkou `X-Enc: 1`:
 *     - `body[0..11]` = 12B IV, `body[12..]` = AES-256-GCM ciphertext + 16B tag (bez AAD)
 *     - dešifrovaný obsah je raw DEFLATE (RFC 1951, `Inflater(nowrap = true)`) → UTF-8 JSON
 *  3. Synchronizace hodinového posunu při HTTP 403 `token_expired` podle hlavičky `Date`.
 *
 * Algoritmus i klíčový balíček odpovídají webovému bundlu `polyfill-*.js` (VM fn#296–#312).
 */
internal class MangaFireVrfSigner(
    keyBundle: String = DEFAULT_KEY_BUNDLE,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    val kid: String
    private val hmacKey: SecretKeySpec
    private val aesKey: SecretKeySpec

    @Volatile
    var clockOffsetSeconds: Double = 0.0

    init {
        val dot = keyBundle.indexOf('.')
        require(dot > 0 && dot < keyBundle.lastIndex) { "Neplatný MangaFire v2 key bundle" }
        kid = keyBundle.substring(0, dot)
        val raw = Base64.getUrlDecoder().decode(keyBundle.substring(dot + 1))
        require(raw.size == KEY_LENGTH * 2) {
            "Očekáváno ${KEY_LENGTH * 2} bajtů klíčů, nalezeno ${raw.size}"
        }
        hmacKey = SecretKeySpec(raw.copyOfRange(0, KEY_LENGTH), HMAC_ALGORITHM)
        aesKey = SecretKeySpec(raw.copyOfRange(KEY_LENGTH, KEY_LENGTH * 2), "AES")
    }

    /** Aktuální base36 časový bucket (10min krok + případný offset ze serverové hlavičky Date). */
    fun currentBucket(nowMs: Long = nowMillis()): String {
        val adjustedSec = nowMs / 1000.0 + clockOffsetSeconds
        return floor(adjustedSec / TIME_STEP_SECONDS).toLong().toString(36)
    }

    /** Kanonický vstup HMAC podpisu pro dané unsigned URL a base36 bucket. */
    fun canonicalString(url: HttpUrl, bucket: String): String {
        val decodedPath = decodePathPercentOnly(url.encodedPath)
        val rawQuery = url.encodedQuery
        return buildString {
            append(bucket)
            append('\n')
            append(decodedPath)
            if (!rawQuery.isNullOrEmpty()) {
                append('?')
                append(rawQuery)
            }
        }
    }

    /** Spočítá samotnou hodnotu `vrf` (`<kid>.<bucket>.<mac16>`) pro unsigned URL. */
    fun computeToken(url: HttpUrl, nowMs: Long = nowMillis()): String {
        val bucket = currentBucket(nowMs)
        val canonical = canonicalString(url, bucket)
        val mac = Mac.getInstance(HMAC_ALGORITHM).run {
            init(hmacKey)
            doFinal(canonical.toByteArray(Charsets.UTF_8))
        }
        // Prvních 12 bajtů = přesně 16 base64url znaků bez paddingu (ekvivalent JS .slice(0, 16)).
        val macPart = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.copyOfRange(0, MAC_RAW_BYTES))
        return "$kid.$bucket.$macPart"
    }

    /**
     * Vrátí URL s připojeným `vrf` parametrem na konec původního `encodedQuery` (beze změny
     * pořadí a kódování existujících parametrů). Cesty mimo `/api/v2` ponechá beze změny.
     */
    fun sign(url: HttpUrl, nowMs: Long = nowMillis()): HttpUrl {
        val path = url.encodedPath
        if (path != API_V2_PREFIX && !path.startsWith("$API_V2_PREFIX/")) return url
        val token = computeToken(url, nowMs)
        val rawQuery = url.encodedQuery
        val signedQuery = if (rawQuery.isNullOrEmpty()) {
            "$TOKEN_PARAMETER=$token"
        } else {
            "$rawQuery&$TOKEN_PARAMETER=$token"
        }
        return url.newBuilder()
            .fragment(null)
            .encodedQuery(signedQuery)
            .build()
    }

    /**
     * Dekóduje tělo HTTP odpovědi: při `X-Enc: 1` provede AES-256-GCM + raw DEFLATE,
     * jinak vrátí prosté UTF-8 tělo (prázdné bajty → prázdný řetězec).
     */
    fun decodeResponse(body: ByteArray, xEncHeader: String?): String = when {
        xEncHeader == "1" -> decryptResponse(body)
        body.isEmpty() -> ""
        else -> body.toString(Charsets.UTF_8)
    }

    /** Dešifruje binární odpověď (`12B IV || AES-256-GCM(raw-deflate(json))`). */
    fun decryptResponse(body: ByteArray): String {
        if (body.size <= IV_LENGTH) {
            throw IOException("Šifrovaná odpověď MangaFire je příliš krátká (${body.size} B)")
        }
        val decrypted = try {
            val iv = body.copyOfRange(0, IV_LENGTH)
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, aesKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(body, IV_LENGTH, body.size - IV_LENGTH)
        } catch (e: Exception) {
            throw IOException("Selhalo AES-GCM dešifrování odpovědi MangaFire", e)
        }
        return inflateRaw(decrypted).toString(Charsets.UTF_8)
    }

    /**
     * Aktualizuje [clockOffsetSeconds] ze serverové HTTP `Date` hlavičky (RFC 1123),
     * jak dělá webový error interceptor při HTTP 403 `token_expired`.
     */
    fun updateClockOffsetFromDateHeader(dateHeader: String?, nowMs: Long = nowMillis()): Boolean {
        if (dateHeader.isNullOrBlank()) return false
        return try {
            val serverMs = ZonedDateTime.parse(dateHeader.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
            clockOffsetSeconds = (serverMs - nowMs) / 1000.0
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun inflateRaw(input: ByteArray): ByteArray {
        val inflater = Inflater(/* nowrap = */ true)
        try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream(maxOf(input.size * 3, 256))
            val buffer = ByteArray(8192)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count > 0) {
                    out.write(buffer, 0, count)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            if (!inflater.finished()) {
                throw IOException("Neúplný raw-deflate proud v odpovědi MangaFire")
            }
            return out.toByteArray()
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Selhala raw-deflate dekomprese odpovědi MangaFire", e)
        } finally {
            inflater.end()
        }
    }

    /**
     * Ekvivalent JS `try { decodeURIComponent(path) } catch { path }`:
     * dekóduje pouze `%XX` UTF-8 sekvence a ponechává literální `+` beze změny
     * (`java.net.URLDecoder` by `+` poškodil přepisem na mezeru).
     */
    internal fun decodePathPercentOnly(encodedPath: String): String {
        if ('%' !in encodedPath) return encodedPath
        val out = ByteArrayOutputStream(encodedPath.length)
        var i = 0
        while (i < encodedPath.length) {
            val ch = encodedPath[i]
            if (ch == '%') {
                if (i + 2 >= encodedPath.length) return encodedPath
                val hi = Character.digit(encodedPath[i + 1], 16)
                val lo = Character.digit(encodedPath[i + 2], 16)
                if (hi < 0 || lo < 0) return encodedPath
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                i += 1
            }
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (_: Exception) {
            encodedPath
        }
    }

    internal companion object {
        // Získáno z https://s.mfcdn.nl/build/mf24/assets/polyfill-mxzhrgtnCMbLIs6d.js (build 39fb230dcdc53be57dd7a8a2750aac0f)
        const val DEFAULT_KEY_BUNDLE =
            "kd0.T_gSzZYP1BNRqFAjiGzLkiTL0vvaZL76hsDwB44OcjRVuAKlCuQzuMHlv4nwynjiuueEkEwN6dI5iEwyK7BfwA"

        private const val API_V2_PREFIX = "/api/v2"
        private const val TOKEN_PARAMETER = "vrf"
        private const val TIME_STEP_SECONDS = 600.0
        private const val MAC_RAW_BYTES = 12 // 12 bajtů = 16 base64url znaků (_MAC_LENGTH)
        private const val IV_LENGTH = 12
        private const val KEY_LENGTH = 32
        private const val GCM_TAG_BITS = 128
        private const val HMAC_ALGORITHM = "HmacSHA256"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"

        /**
         * WebView sklížečka vrací surové HMAC/AES klíče jako hex; pro podpisové a
         * dešifrovací API používáme stejný kompaktní bundle formát jako dosud
         * (`kid.base64url(hmacKey || aesKey)`).
         */
        fun bundleFromHex(prefix: String, signHex: String, dataHex: String): String {
            require(prefix.matches(Regex("[A-Za-z0-9_-]{2,16}"))) { "Neplatný MangaFire v2 key prefix" }
            val sign = decodeHex(signHex)
            val data = decodeHex(dataHex)
            require(sign.size == KEY_LENGTH && data.size == KEY_LENGTH) {
                "Očekávány dva 32B MangaFire klíče, nalezeno ${sign.size}+${data.size} bajtů"
            }
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(sign + data)
            return "$prefix.$encoded"
        }

        private fun decodeHex(hex: String): ByteArray {
            val clean = hex.trim()
            require(clean.length % 2 == 0 && clean.matches(Regex("[0-9A-Fa-f]+"))) { "Neplatný hex klíč" }
            return ByteArray(clean.length / 2) { i ->
                ((Character.digit(clean[i * 2], 16) shl 4) or Character.digit(clean[i * 2 + 1], 16)).toByte()
            }
        }
    }
}
