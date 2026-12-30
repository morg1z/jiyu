package com.haise.jiyu.security

import android.os.SystemClock
import com.haise.jiyu.settings.SettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages App Lock state, salted PBKDF2 PIN storage inside [SecureCredentialStore],
 * escalating failed-attempt throttling, and background auto-lock timeouts.
 *
 * Driven by ProcessLifecycleOwner (ON_STOP / ON_START) so system dialogs such as
 * BiometricPrompt or permission sheets never trigger false re-locks.
 */
@Singleton
class AppLockManager internal constructor(
    private val readHash: () -> String?,
    private val writeHash: (String) -> Unit,
    private val clearHash: () -> Unit,
    private val settings: SettingsRepository,
    private val clock: () -> Long,
    private val computeDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        secureCredentialStore: SecureCredentialStore,
        settings: SettingsRepository,
    ) : this(
        readHash = { secureCredentialStore.get(KEY_PIN_HASH) },
        writeHash = { secureCredentialStore.set(KEY_PIN_HASH, it) },
        clearHash = { secureCredentialStore.remove(KEY_PIN_HASH) },
        settings = settings,
        clock = { SystemClock.elapsedRealtime() },
        computeDispatcher = Dispatchers.Default,
    )

    private val _isLocked = MutableStateFlow(false)
    val isLocked: StateFlow<Boolean> = _isLocked.asStateFlow()

    private val _lockStateReady = MutableStateFlow(false)
    val lockStateReady: StateFlow<Boolean> = _lockStateReady.asStateFlow()

    private val _hasPin = MutableStateFlow(false)
    val hasPin: StateFlow<Boolean> = _hasPin.asStateFlow()

    private val _lockoutUntilMs = MutableStateFlow(0L)
    val lockoutUntilMs: StateFlow<Long> = _lockoutUntilMs.asStateFlow()

    private val _failedAttempts = MutableStateFlow(0)
    val failedAttempts: StateFlow<Int> = _failedAttempts.asStateFlow()

    private val initMutex = Mutex()

    @Volatile
    private var initialized = false

    @Volatile
    private var lastBackgroundedAtMs = 0L

    /** Returns remaining lockout time in ms based on the manager's monotonic clock. */
    fun remainingLockoutMs(nowMs: Long = clock()): Long =
        (_lockoutUntilMs.value - nowMs).coerceAtLeast(0L)

    suspend fun initializeIfNeeded() {
        if (initialized && _lockStateReady.value) return
        initMutex.withLock {
            if (initialized) return
            try {
                val enabled = settings.appLockEnabled.first()
                if (!enabled) {
                    // Short-circuit before touching EncryptedSharedPreferences / Keystore
                    // when App Lock is off so cold start pays zero crypto overhead.
                    _isLocked.value = false
                    _hasPin.value = false
                    return
                }
                val storedHash = withContext(computeDispatcher) { readHash() }
                val pinPresent = !storedHash.isNullOrBlank()
                _hasPin.value = pinPresent
                if (pinPresent) {
                    _isLocked.value = true
                } else {
                    // Fail safe (e.g. Keystore recovery wiped EncryptedSharedPreferences) so the
                    // user is never permanently locked out of their library.
                    settings.setAppLockEnabled(false)
                    _isLocked.value = false
                }
            } finally {
                initialized = true
                _lockStateReady.value = true
            }
        }
    }

    fun onAppBackgrounded(nowMs: Long = clock()) {
        if (lastBackgroundedAtMs == 0L) {
            lastBackgroundedAtMs = nowMs
        }
    }

    suspend fun onAppForegrounded(nowMs: Long = clock()) {
        val backgroundedAt = lastBackgroundedAtMs
        lastBackgroundedAtMs = 0L
        if (!initialized) {
            initializeIfNeeded()
            return
        }
        val enabled = settings.appLockEnabled.first()
        val pinPresent = !readHash().isNullOrBlank()
        _hasPin.value = pinPresent
        if (!enabled || !pinPresent) {
            _isLocked.value = false
            return
        }
        if (backgroundedAt <= 0L) return
        val timeoutSec = settings.appLockTimeoutSec.first().coerceAtLeast(0)
        val elapsedMs = (nowMs - backgroundedAt).coerceAtLeast(0L)
        if (elapsedMs >= timeoutSec * 1_000L) {
            _isLocked.value = true
        }
    }

    suspend fun enableWithPin(pin: String): Boolean {
        if (!PinHasher.isValidPin(pin)) return false
        val chars = pin.toCharArray()
        val hash = try {
            withContext(computeDispatcher) { PinHasher.hash(chars) }
        } finally {
            chars.fill('\u0000')
        }
        writeHash(hash)
        _hasPin.value = true
        _failedAttempts.value = 0
        _lockoutUntilMs.value = 0L
        settings.setAppLockEnabled(true)
        initialized = true
        _lockStateReady.value = true
        _isLocked.value = false
        return true
    }

    suspend fun changePin(currentPin: String, newPin: String): Boolean {
        if (!PinHasher.isValidPin(newPin)) return false
        if (!verifyPinInternal(currentPin)) return false
        val chars = newPin.toCharArray()
        val hash = try {
            withContext(computeDispatcher) { PinHasher.hash(chars) }
        } finally {
            chars.fill('\u0000')
        }
        writeHash(hash)
        _hasPin.value = true
        resetFailures()
        return true
    }

    suspend fun disableWithPin(currentPin: String): Boolean {
        if (!verifyPinInternal(currentPin)) return false
        clearHash()
        _hasPin.value = false
        settings.setAppLockEnabled(false)
        resetFailures()
        _isLocked.value = false
        return true
    }

    suspend fun verifyAndUnlock(pin: String): Boolean {
        val now = clock()
        if (now < _lockoutUntilMs.value) return false
        val ok = verifyPinInternal(pin)
        if (ok) {
            resetFailures()
            _isLocked.value = false
        } else {
            recordFailure(now)
        }
        return ok
    }

    fun unlockWithBiometric() {
        resetFailures()
        _isLocked.value = false
    }

    fun lockNow() {
        if (_hasPin.value) {
            _isLocked.value = true
        }
    }

    private suspend fun verifyPinInternal(pin: String): Boolean {
        val stored = readHash() ?: return false
        val chars = pin.toCharArray()
        return try {
            withContext(computeDispatcher) { PinHasher.verify(chars, stored) }
        } finally {
            chars.fill('\u0000')
        }
    }

    private fun recordFailure(nowMs: Long) {
        val count = _failedAttempts.value + 1
        _failedAttempts.value = count
        val lockoutMs = AppLockThrottle.lockoutDurationMs(count)
        if (lockoutMs > 0L) {
            _lockoutUntilMs.value = nowMs + lockoutMs
        }
    }

    private fun resetFailures() {
        _failedAttempts.value = 0
        _lockoutUntilMs.value = 0L
    }

    internal companion object {
        const val KEY_PIN_HASH = "app_lock_pin_hash"
    }
}
