package com.haise.jiyu.source.interceptor

import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Jeden zámek pro všechny operace na hostu (včetně warm-upu a WebView). Evidujeme
 * jen aktivní držitele a čekající, takže LRU nemůže zahodit právě používaný zámek.
 */
internal class HostRequestLocks {
    private class Entry {
        val lock = ReentrantLock(true)
        var users = 0
    }

    private val hosts = mutableMapOf<String, Entry>()

    fun acquire(host: String, isCancelled: () -> Boolean): AutoCloseable {
        val entry = synchronized(hosts) { hosts.getOrPut(host) { Entry() }.also { it.users++ } }
        fun unregister() = synchronized(hosts) {
            if (--entry.users == 0) hosts.remove(host)
        }
        var locked = false
        try {
            while (!isCancelled()) {
                if (entry.lock.tryLock(100, TimeUnit.MILLISECONDS)) {
                    locked = true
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
            if (!locked) unregister()
        }
    }
}
