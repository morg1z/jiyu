package com.haise.jiyu.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Pure-JVM salted PBKDF2-HMAC-SHA256 PIN/passcode hasher.
 * Stored format: `v1:<iterations>:<base64Salt>:<base64Hash>`.
 * Never logs raw PINs or derived hashes.
 */
object PinHasher {
    private const val VERSION_PREFIX = "v1"
    private const val ALGORITHM = "PBKDF2WithHmacSHA256"
    private const val SALT_BYTES = 16
    private const val KEY_LENGTH_BITS = 256
    internal const val DEFAULT_ITERATIONS = 120_000
    internal const val MIN_ITERATIONS = 100_000

    private val secureRandom = SecureRandom()

    fun isValidPin(pin: String): Boolean = pin.length in 4..16 && pin.isNotBlank()

    fun hash(pin: CharArray, iterations: Int = DEFAULT_ITERATIONS): String {
        require(iterations >= MIN_ITERATIONS) { "Iteration count below minimum threshold" }
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        val derived = derive(pin, salt, iterations)
        return try {
            val saltB64 = Base64.getEncoder().encodeToString(salt)
            val hashB64 = Base64.getEncoder().encodeToString(derived)
            "$VERSION_PREFIX:$iterations:$saltB64:$hashB64"
        } finally {
            derived.fill(0)
        }
    }

    fun verify(pin: CharArray, stored: String): Boolean {
        val parts = stored.split(':')
        if (parts.size != 4 || parts[0] != VERSION_PREFIX) return false
        val iterations = parts[1].toIntOrNull() ?: return false
        if (iterations < MIN_ITERATIONS) return false
        val salt = runCatching { Base64.getDecoder().decode(parts[2]) }.getOrNull() ?: return false
        val expected = runCatching { Base64.getDecoder().decode(parts[3]) }.getOrNull() ?: return false
        if (salt.size < 8 || expected.size != KEY_LENGTH_BITS / 8) return false

        val actual = derive(pin, salt, iterations)
        return try {
            MessageDigest.isEqual(expected, actual)
        } finally {
            actual.fill(0)
            expected.fill(0)
        }
    }

    private fun derive(pin: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(pin, salt, iterations, KEY_LENGTH_BITS)
        return try {
            SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}

/**
 * Pure escalating lockout helper after consecutive failed App Lock PIN entries.
 */
object AppLockThrottle {
    const val FREE_ATTEMPTS = 5
    const val MAX_LOCKOUT_MS = 300_000L

    fun lockoutDurationMs(failedAttempts: Int): Long {
        if (failedAttempts < FREE_ATTEMPTS) return 0L
        val step = (failedAttempts - FREE_ATTEMPTS).coerceAtMost(10)
        val seconds = 15L shl step
        return (seconds * 1_000L).coerceAtMost(MAX_LOCKOUT_MS)
    }
}
