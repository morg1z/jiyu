package com.haise.jiyu.translate

import com.haise.jiyu.util.report
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Drží drahý nativní zdroj (ONNX model) jen po dobu používání. Modely překladu zabíraly po první
 * přeložené kapitole přes 1 GB nativní paměti až do konce procesu, i když se dál jen četlo
 * (měřeno na telefonu, audit OCR-11).
 *
 * Zdroj se načte při prvním [use] a zavře po [idleMillis] bez použití, nebo hned přes
 * [releaseAllIdle] při tlaku na paměť. Dokud ho někdo používá, nezavře se nikdy - zavření ORT
 * session během běžící inference je pád v nativním kódu.
 */
internal class IdleReleased<T : AutoCloseable>(
    private val idleMillis: Long = IDLE_MILLIS,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val schedule: (Long, () -> Unit) -> Unit = ::scheduleCheck,
    private val afterClose: () -> Unit = OnnxArena::shrink,
    private val load: () -> T,
) {
    private val lock = Any()
    private var value: T? = null
    private var users = 0
    private var lastUsedAt = 0L
    private var checkPending = false
    private var closeWhenUnused = false

    init {
        all += this
    }

    inline fun <R> use(block: (T) -> R): R {
        val resource = acquire()
        try {
            return block(resource)
        } finally {
            release()
        }
    }

    /** Zavře zdroj hned, jak ho nikdo nepoužívá (třeba po výměně souboru modelu). */
    fun invalidate() = synchronized(lock) {
        if (users == 0) closeNow() else closeWhenUnused = true
    }

    fun releaseIfUnused() = synchronized(lock) {
        if (users == 0) closeNow()
    }

    @PublishedApi
    internal fun acquire(): T = synchronized(lock) {
        val resource = value ?: load().also { value = it }
        users++
        resource
    }

    @PublishedApi
    internal fun release() = synchronized(lock) {
        users--
        lastUsedAt = nowMillis()
        if (users > 0) return@synchronized
        if (closeWhenUnused) closeNow() else scheduleIdleCheck(idleMillis)
    }

    private fun scheduleIdleCheck(delayMillis: Long) {
        if (checkPending) return
        checkPending = true
        schedule(delayMillis) { onIdleCheck() }
    }

    private fun onIdleCheck() = synchronized(lock) {
        checkPending = false
        if (users > 0 || value == null) return@synchronized
        val remaining = lastUsedAt + idleMillis - nowMillis()
        if (remaining <= 0) closeNow() else scheduleIdleCheck(remaining)
    }

    private fun closeNow() {
        closeWhenUnused = false
        val resource = value ?: return
        value = null
        runCatching { resource.close() }.onFailure { it.report("translate:idleReleased:close") }
        afterClose()
    }

    companion object {
        /** Déle než pauza mezi stránkami a kapitolami, takže se při čtení s překladem nenačítá znovu. */
        private const val IDLE_MILLIS = 60_000L

        private val all = CopyOnWriteArrayList<IdleReleased<*>>()

        private val executor by lazy {
            ScheduledThreadPoolExecutor(1) { r -> Thread(r, "model-release").apply { isDaemon = true } }
        }

        private fun scheduleCheck(delayMillis: Long, check: () -> Unit) {
            executor.schedule(check, delayMillis, TimeUnit.MILLISECONDS)
        }

        /** Tlak na paměť: zavřít všechny modely, které zrovna nikdo nepoužívá. */
        fun releaseAllIdle() = executor.execute { all.forEach { it.releaseIfUnused() } }
    }
}
