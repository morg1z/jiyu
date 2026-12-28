package com.haise.jiyu.util

import kotlinx.coroutines.CancellationException

/**
 * Bezpečná obdoba [runCatching] pro suspend funkce a korutiny:
 * [CancellationException] se vždy propaguje dál, aby strukturovaná konkurence
 * (zrušení ViewModelu, timeouty, odchod do pozadí) nikdy nezmizela jako běžná chyba.
 */
internal inline fun <R> runCatchingCancellable(block: () -> R): Result<R> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
