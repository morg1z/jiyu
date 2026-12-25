package com.haise.jiyu.work

import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import com.haise.jiyu.util.report
import kotlinx.coroutines.CancellationException

/**
 * [CoroutineWorker.setForeground], který neshodí práci, když systém službu na popředí zakáže.
 *
 * Android 12+ ji appce na pozadí nedovolí spustit a hodí `ForegroundServiceStartNotAllowedException`. Ta dřív
 * vypadla z `doWork()`: WorkManager práci označil za trvale neúspěšnou, kapitola zůstala "ve frontě" a při
 * dalším startu se tiše vrátila na nestaženou (audit DATA-14). Bez služby poběží worker jako obyčejná práce -
 * systém ho může po ~10 minutách zastavit, ale sám ho pustí znovu a hotové stránky se přeskočí.
 *
 * @return `true`, když služba na popředí běží.
 */
internal suspend fun CoroutineWorker.trySetForeground(info: ForegroundInfo): Boolean =
    try {
        setForeground(info)
        true
    } catch (e: CancellationException) {
        // Musí být před Exception: CancellationException je potomek IllegalStateException stejně jako
        // výjimka o zakázané službě.
        throw e
    } catch (e: Exception) {
        e.report("work:setForeground")
        false
    }
