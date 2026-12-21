package com.haise.jiyu.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Serializovaná fronta odložených startovních úloh (JIYU-104).
 *
 * Problém: `JiyuApp.onCreate` spouštěl v t=0 naráz cloud sync, backfill kapitol,
 * canonical repair, cache úklid i Cloudflare warmup — všechny coroutiny najednou
 * konkurovaly první kompozici UI o CPU, disk, síť i DB zámky. U knihovny s 1 115
 * tituly je samotný backfill stovky stránkovaných API callů.
 *
 * Řešení (spec: oddělit od zobrazení UI, omezit konkurenci, sdílet práci, neskrývat chyby):
 *  - Úlohy se nespustí při startu procesu, ale až [GRACE_AFTER_UI_MS] po první
 *    resumnuté aktivitě — první kompozice a první scroll mají stroj pro sebe.
 *  - Proces bez UI (start ze WorkManageru/SyncWorkeru) nečešká donekonečna:
 *    [FALLBACK_NO_UI_MS] po registraci se fronta otevře sama.
 *  - Úlohy běží SÉRIOVĚ v jediné coroutině v pořadí registrace — nulová vzájemná
 *    konkurence, DB/síť se neperou; levné úklidy jedou první, těžký backfill poslední.
 *  - Selhání jedné úlohy neblokuje zbytek fronty a neskryje se — jde do `.report()`
 *    s tagem úlohy (stejný kanál jako dosavadní error reporting).
 */
class StartupTaskQueue(
    private val scope: CoroutineScope,
    /** Časová základna pro testování — v produkci `kotlinx.coroutines.delay`. */
    private val delayMs: suspend (Long) -> Unit = { delay(it) },
    /** Hranice error reportingu — injektovaná kvůli čistým JVM testům (android.util.Log/Firebase). */
    private val reportError: (String, Throwable) -> Unit = { ctx, e -> e.report(ctx) },
    /** Hranice diagnostických milníků — injektovaná ze stejného důvodu. */
    private val trace: (String) -> Unit = { StartupTrace.mark(it) },
) {
    /** Jediná úloha fronty. [name] je diagnostický tag pro reporty a logy. */
    class StartupTask(val name: String, val run: suspend () -> Unit)

    private val uiReady = CompletableDeferred<Unit>()
    private var scheduled = false

    /**
     * Signál „UI je zobrazené" — volá se z první `onActivityResumed` jakékoli aktivity.
     * Idempotentní (opakované resumy ignoruje).
     */
    fun onUiReady() {
        uiReady.complete(Unit)
    }

    /**
     * Naplánuje sériový běh [tasks] po otevření gate. Volat jednou z `Application.onCreate`.
     */
    fun schedule(tasks: List<StartupTask>) {
        check(!scheduled) { "StartupTaskQueue.schedule se volá jen jednou" }
        scheduled = true
        // Fallback: proces bez UI (čistě background start) nesmí úlohy ztratit.
        scope.launch {
            delayMs(FALLBACK_NO_UI_MS)
            uiReady.complete(Unit)
        }
        scope.launch {
            uiReady.await()
            // Milník pro případnou budoucí diagnostiku post-start konkurence.
            trace("app:startup-queue-gate")
            // Krátká prodleva po prvním resume: první kompozice+scroll má přednost.
            delayMs(GRACE_AFTER_UI_MS)
            trace("app:startup-queue-start")
            for (task in tasks) {
                try {
                    task.run()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Neskrývat chyby: report pod tagem úlohy, fronta pokračuje dál.
                    reportError("startupTask:${task.name}", e)
                }
            }
            trace("app:startup-queue-done")
        }
    }

    companion object {
        /** Prodleva po první resumnuté aktivitě, než fronta odstartuje. */
        const val GRACE_AFTER_UI_MS = 2_500L

        /** Proces bez UI spustí frontu sám po této době od registrace. */
        const val FALLBACK_NO_UI_MS = 30_000L
    }
}
