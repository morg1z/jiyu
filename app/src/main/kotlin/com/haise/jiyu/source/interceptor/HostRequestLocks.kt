package com.haise.jiyu.source.interceptor

import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Zámek hosta je právě obsazený a volající překročil povolený limit čekajících nebo času (CF-06). */
internal class HostLockContendedException(host: String) : InterruptedIOException("Host lock busy: $host")

/**
 * Jeden zámek pro všechny operace na hostu (včetně warm-upu a WebView). Evidujeme
 * jen aktivní držitele a čekající, takže LRU nemůže zahodit právě používaný zámek.
 * Volající mohou omezit počet čekajících ([maxWaiters]) i délku čekání ([maxWaitMs]),
 * aby požadavky na pozadí a souběžné návaly neparkovaly vlákna OkHttp/IO na desítky sekund.
 */
internal class HostRequestLocks {
    private class Entry {
        val lock = ReentrantLock(true)
        var users = 0
        var waiting = 0
    }

    private val hosts = mutableMapOf<String, Entry>()

    fun acquire(
        host: String,
        maxWaiters: Int = Int.MAX_VALUE,
        maxWaitMs: Long = Long.MAX_VALUE,
        isCancelled: () -> Boolean,
    ): AutoCloseable {
        val entry = synchronized(hosts) { hosts.getOrPut(host) { Entry() }.also { it.users++ } }
        fun unregister() = synchronized(hosts) {
            if (--entry.users == 0) hosts.remove(host)
        }
        var locked = false
        var registeredWaiter = false
        try {
            if (isCancelled()) throw InterruptedIOException("Canceled")
            if (entry.lock.tryLock()) {
                locked = true
                return AutoCloseable {
                    entry.lock.unlock()
                    unregister()
                }
            }
            if (maxWaiters <= 0 || maxWaitMs <= 0L) {
                throw HostLockContendedException(host)
            }
            synchronized(hosts) {
                if (entry.waiting >= maxWaiters) {
                    throw HostLockContendedException(host)
                }
                entry.waiting++
                registeredWaiter = true
            }
            val deadlineNs = if (maxWaitMs == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
            }
            while (!isCancelled()) {
                val waitMs = if (deadlineNs == Long.MAX_VALUE) {
                    100L
                } else {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) throw HostLockContendedException(host)
                    minOf(100L, TimeUnit.NANOSECONDS.toMillis(remainingNs).coerceAtLeast(1L))
                }
                if (entry.lock.tryLock(waitMs, TimeUnit.MILLISECONDS)) {
                    locked = true
                    synchronized(hosts) {
                        if (registeredWaiter) {
                            entry.waiting--
                            registeredWaiter = false
                        }
                    }
                    return AutoCloseable {
                        entry.lock.unlock()
                        unregister()
                    }
                }
            }
            throw InterruptedIOException("Canceled")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted")
        } finally {
            if (registeredWaiter) {
                synchronized(hosts) { entry.waiting-- }
            }
            if (!locked) unregister()
        }
    }

    internal fun activeHostCount(): Int = synchronized(hosts) { hosts.size }

    internal fun waitingCount(host: String): Int = synchronized(hosts) { hosts[host]?.waiting ?: 0 }
}
