package com.haise.jiyu.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Jediné místo, které plánuje periodickou kontrolu nových kapitol. Sdílí ho [com.haise.jiyu.JiyuApp]
 * (start appky, `KEEP` - nezmění už běžící plán) a nastavení (změna intervalu, `CANCEL_AND_REENQUEUE`);
 * dřív měly každý vlastní kopii requestu a název práce jako řetězec.
 */
object ChapterUpdateScheduler {
    const val WORK_NAME = "chapter_update"
    const val DEFAULT_INTERVAL_HOURS = 12L

    fun schedule(
        context: Context,
        intervalHours: Long = DEFAULT_INTERVAL_HOURS,
        policy: ExistingPeriodicWorkPolicy = ExistingPeriodicWorkPolicy.KEEP,
    ) {
        val request = PeriodicWorkRequestBuilder<ChapterUpdateWorker>(intervalHours, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, policy, request)
    }

    /**
     * JIYU-108: casty priority beh pro AKTIVNE ctene tituly (do 3 dnu od cteni) - 30min
     * periodika je minimum, pri kterem WorkManager inexactness jeste dava smysl (realne
     * 30-60min). Skip logika ve workeru (viz UpdatePriorityPolicy) z nej dela levny pruvodce:
     * neaktivni a cerstve zkontrolovane tituly se preskoci bez sitoveho requestu, takze
     * jedine skutecne zatizeni jsou aktivni tituly za 30min freshness floorem.
     *
     * batteryNotLow constraint = "pri vhodnych podminkach" z polozky - pri nizke baterii
     * system praci zdrzi a cerstvost degraduje na uzivatelsky zaklad z hlavniho workera,
     * zadna dodatecna logika neni treba.
     */
    fun schedulePriority(context: Context) {
        val request = PeriodicWorkRequestBuilder<ChapterUpdateWorker>(30, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PRIORITY_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private const val PRIORITY_WORK_NAME = "chapter_update_priority"
}
