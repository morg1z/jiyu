package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.interceptor.InteractiveChallengePolicy
import com.haise.jiyu.util.report
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Sdílená aktualizační pipeline pro všechny cesty refresh kapitol (JIYU-113):
 * background worker, swipe-refresh v Novinkách, pull-to-refresh v knihovně i tiché
 * dotahování na detailu. Před refactorovaním každá cesta implementovala vlastní
 * semaforovou smyčku přes knihovnu a per-title zámky existovaly jen uvnitř workera -
 * souběžný běh workera a ručního refresh tak titul stáhnul dvakrát a auto-download
 * se spouštěl jen z jedné cesty.
 *
 * Sdílené části:
 *  - per-title zámek napříč VŠEMI cestami (tryLock+skip - práci udělá ten první,
 *    druhý běh nemá smysl zdržovat; UI je reaktivní přes Room, takže výsledek
 *    prvního běhu se ukáže i tomu druhému)
 *  - dedup novinek per číslo kapitoly s EN-aware volbou varianty (compareChapterVariants)
 *  - auto-download enqueue pro tituly s autoDownload (kromě agregátoru comick -
 *    zachovaná záměrná výjimka: multijazyčný archiv by zaplavil frontu variantami)
 *  - chybová izolace per titul (jeden padlý zdroj nezabije davku)
 *
 * Záměrně NESDÍLENÉ (zůstává na volajícím): freshness politika (worker má adaptivní
 * podlahy, ruční refresh jede force), notifikace a badge (jen worker - ruční refresh
 * je uživatel přítomen), refreshMangaDetails (kosmetika konkrétních obrazovek).
 */
@Singleton
class LibraryRefresher @Inject constructor(
    private val repository: MangaRepository,
    private val downloadQueue: DownloadQueue,
) {
    /** Výsledek refresh jednoho titulu. [uniqueNewChapters] jsou už deduplikované
     * per číslo s EN-aware volbou varianty - tedy "co je nového pro uživatele",
     * ne surové řádky insertu. */
    data class TitleResult(
        val manga: MangaEntity,
        val uniqueNewChapters: List<ChapterEntity>,
        val skippedLocked: Boolean,
        val error: Throwable?,
    ) {
        val failed: Boolean get() = error != null
    }

    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Refresh jednoho titulu se sdíleným zámkem. Titul aktualizovaný jinou cestou
     * právě teď se přeskočí (skippedLocked=true) - ne čeká se, protože Room flow
     * výsledek probíhajícího refresh doručí reaktivně oběma stranám. */
    suspend fun refreshTitle(manga: MangaEntity): TitleResult {
        val lock = locks.getOrPut(manga.id) { Mutex() }
        if (!lock.tryLock()) {
            return TitleResult(manga, emptyList(), skippedLocked = true, error = null)
        }
        try {
            val sManga = SManga(
                manga.sourceId, manga.url, manga.title, manga.coverUrl,
                manga.description, manga.status, contentType = manga.contentType,
            )
            val newChapters = repository.refreshChapters(manga.id, sManga)
            // Agregovane zdroje (ComicK) umi vydat stejne cislo kapitoly vic
            // prekladatelskymi skupinami zaraz - bez dedup by jedna nova kapitola
            // znamenala 2-3 radky vysledku. Per-cislo EN/otevritelna varianta podle
            // sdileneho languageOpenRanku (JIYU-111).
            val unique = newChapters
                .groupBy { it.chapterNumber }
                .map { (_, rows) -> rows.minWithOrNull(compareChapterVariants())!! }
            // Auto-download patri sem (ne do workera): ma se spoustet bez ohledu na to,
            // ktera cesta novinky objevila - jinak rucni refresh titul s autoDownload
            // "spotreboval" novinky bez stazeni a worker uz je nikdy neznovuobjevil.
            // Agregator comick je zamerne vynechan (multijazyčny archiv - zaplavil by
            // frontu variantami), zachovano z puvodni worker logiky.
            if (manga.autoDownload && unique.isNotEmpty() && manga.sourceId != "comick") {
                unique.forEach { ch ->
                    repository.setDownloadStatus(ch.id, com.haise.jiyu.data.db.entity.DownloadStatus.QUEUED)
                    downloadQueue.enqueue(ch, manga.url)
                }
            }
            return TitleResult(manga, unique, skippedLocked = false, error = null)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            e.report("refresh:title")
            return TitleResult(manga, emptyList(), skippedLocked = false, error = e)
        } finally {
            lock.unlock()
        }
    }

    /** Sdílená davkova smycka - az 5 soubezne, chyby izolovane per titul (jeden
     * pomaly/Cloudflare-chraneny zdroj nezdrzi ostatni a nevycanceluje davku). Vyzvy se
     * resi jen tise: davka jde pres desitky webu a dialog za dialogem by zablokoval appku. */
    suspend fun refreshBatch(candidates: List<MangaEntity>): List<TitleResult> = InteractiveChallengePolicy.suppressed {
        coroutineScope {
            val semaphore = Semaphore(5)
            candidates.map { manga ->
                async { semaphore.withPermit { refreshTitle(manga) } }
            }.map { it.await() }
        }
    }
}
