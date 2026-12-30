package com.haise.jiyu.security

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.haise.jiyu.settings.SettingsRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AppLockManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createEnv(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        clockRef: () -> Long,
        backingStore: MutableMap<String, String> = mutableMapOf(),
    ): Pair<AppLockManager, SettingsRepository> {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.SupervisorJob()),
            produceFile = { tempFolder.newFile("app_lock_${System.nanoTime()}.preferences_pb") },
        )
        val settings = SettingsRepository(dataStore)
        val manager = AppLockManager(
            readHash = { backingStore[AppLockManager.KEY_PIN_HASH] },
            writeHash = { backingStore[AppLockManager.KEY_PIN_HASH] = it },
            clearHash = { backingStore.remove(AppLockManager.KEY_PIN_HASH) },
            settings = settings,
            clock = clockRef,
            computeDispatcher = dispatcher,
        )
        return manager to settings
    }

    @Test
    fun `enable, verify, change, and disable PIN work end-to-end without storing plaintext`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 1_000L
        val store = mutableMapOf<String, String>()
        val (manager, settings) = createEnv(dispatcher, { now }, store)

        assertTrue(manager.enableWithPin("2580"))
        assertTrue(settings.appLockEnabled.first())
        assertTrue(manager.hasPin.value)
        assertFalse(manager.isLocked.value)
        val stored = store[AppLockManager.KEY_PIN_HASH]!!
        assertNotEquals("2580", stored)
        assertFalse(stored.contains("2580"))

        manager.lockNow()
        assertTrue(manager.isLocked.value)
        assertFalse(manager.verifyAndUnlock("1111"))
        assertTrue(manager.isLocked.value)
        assertTrue(manager.verifyAndUnlock("2580"))
        assertFalse(manager.isLocked.value)

        assertFalse(manager.changePin("0000", "9999"))
        assertTrue(manager.changePin("2580", "9999"))
        manager.lockNow()
        assertFalse(manager.verifyAndUnlock("2580"))
        assertTrue(manager.verifyAndUnlock("9999"))

        assertFalse(manager.disableWithPin("2580"))
        assertTrue(manager.disableWithPin("9999"))
        assertNull(store[AppLockManager.KEY_PIN_HASH])
        assertFalse(settings.appLockEnabled.first())
        assertFalse(manager.hasPin.value)
    }

    @Test
    fun `background timeout locks only after configured delay`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 10_000L
        val (manager, settings) = createEnv(dispatcher, { now })

        manager.enableWithPin("1234")
        settings.setAppLockTimeoutSec(30)

        manager.onAppBackgrounded(now)
        now += 29_999L
        manager.onAppForegrounded(now)
        assertFalse(manager.isLocked.value)

        manager.onAppBackgrounded(now)
        now += 30_000L
        manager.onAppForegrounded(now)
        assertTrue(manager.isLocked.value)

        manager.unlockWithBiometric()
        assertFalse(manager.isLocked.value)
    }

    @Test
    fun `five wrong attempts trigger escalating lockout blocking even correct pin until elapsed`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var now = 5_000L
        val (manager, _) = createEnv(dispatcher, { now })

        manager.enableWithPin("4321")
        manager.lockNow()

        repeat(4) {
            assertFalse(manager.verifyAndUnlock("0000"))
            assertEquals(0L, manager.remainingLockoutMs(now))
        }
        assertFalse(manager.verifyAndUnlock("0000"))
        assertEquals(15_000L, manager.remainingLockoutMs(now))

        // Correct PIN is still rejected during lockout window.
        now += 10_000L
        assertFalse(manager.verifyAndUnlock("4321"))
        assertTrue(manager.isLocked.value)

        now += 5_000L
        assertEquals(0L, manager.remainingLockoutMs(now))
        assertTrue(manager.verifyAndUnlock("4321"))
        assertFalse(manager.isLocked.value)
        assertEquals(0, manager.failedAttempts.value)
    }

    @Test
    fun `cold start fails safe when enabled flag is true but PIN hash is missing`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (manager, settings) = createEnv(dispatcher, { 0L })
        settings.setAppLockEnabled(true)

        assertFalse(manager.lockStateReady.value)
        manager.initializeIfNeeded()
        assertTrue(manager.lockStateReady.value)
        assertFalse(manager.isLocked.value)
        assertFalse(settings.appLockEnabled.first())
    }

    @Test
    fun `cold start locks when enabled with stored PIN and skips hash read when disabled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var readCount = 0
        val dataStoreOff = PreferenceDataStoreFactory.create(
            scope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.SupervisorJob()),
            produceFile = { tempFolder.newFile("app_lock_off_${System.nanoTime()}.preferences_pb") },
        )
        val settingsOff = SettingsRepository(dataStoreOff)
        val managerOff = AppLockManager(
            readHash = {
                readCount++
                null
            },
            writeHash = {},
            clearHash = {},
            settings = settingsOff,
            clock = { 0L },
            computeDispatcher = dispatcher,
        )

        assertFalse(managerOff.lockStateReady.value)
        managerOff.initializeIfNeeded()
        assertTrue(managerOff.lockStateReady.value)
        assertFalse(managerOff.isLocked.value)
        assertEquals("readHash must not be called when App Lock is disabled", 0, readCount)

        // When enabled with a stored PIN hash, cold start locks immediately once ready.
        val dataStoreOn = PreferenceDataStoreFactory.create(
            scope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.SupervisorJob()),
            produceFile = { tempFolder.newFile("app_lock_on_${System.nanoTime()}.preferences_pb") },
        )
        val settingsOn = SettingsRepository(dataStoreOn)
        settingsOn.setAppLockEnabled(true)
        val storedHash = PinHasher.hash("1357".toCharArray())
        val managerOn = AppLockManager(
            readHash = { storedHash },
            writeHash = {},
            clearHash = {},
            settings = settingsOn,
            clock = { 0L },
            computeDispatcher = dispatcher,
        )

        assertFalse(managerOn.lockStateReady.value)
        managerOn.initializeIfNeeded()
        assertTrue(managerOn.lockStateReady.value)
        assertTrue(managerOn.isLocked.value)
        assertTrue(managerOn.hasPin.value)
    }

    @Test
    fun `concurrent initializeIfNeeded calls read hash only once and mark state ready`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val readCount = java.util.concurrent.atomic.AtomicInteger(0)
        val storedHash = PinHasher.hash("2468".toCharArray())
        val dataStore = PreferenceDataStoreFactory.create(
            scope = kotlinx.coroutines.CoroutineScope(dispatcher + kotlinx.coroutines.SupervisorJob()),
            produceFile = { tempFolder.newFile("app_lock_conc_${System.nanoTime()}.preferences_pb") },
        )
        val settings = SettingsRepository(dataStore)
        settings.setAppLockEnabled(true)
        val manager = AppLockManager(
            readHash = {
                readCount.incrementAndGet()
                storedHash
            },
            writeHash = {},
            clearHash = {},
            settings = settings,
            clock = { 0L },
            computeDispatcher = dispatcher,
        )

        val job1 = launch { manager.initializeIfNeeded() }
        val job2 = launch { manager.initializeIfNeeded() }
        job1.join()
        job2.join()

        assertTrue(manager.lockStateReady.value)
        assertTrue(manager.isLocked.value)
        assertEquals(1, readCount.get())
    }
}
