package com.haise.jiyu.data.tracking

import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.ComickProgressTarget
import com.haise.jiyu.settings.ComickSyncMode
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.settings.TrackerWatermarkPrefix
import com.haise.jiyu.util.report
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Jediné místo, které posílá postup čtení do trackerů (AniList, MAL, Kitsu, MangaUpdates). Dřív tuhle logiku
 * včetně čtyř injektovaných repozitářů nesl přímo `ReaderViewModel`. Každý tracker selhává samostatně - pád
 * jednoho (síť, vypršený token) nesmí zabránit odeslání do ostatních.
 */
@Singleton
class TrackerSyncCoordinator @Inject constructor(
    private val aniListRepository: AniListRepository,
    private val malRepository: MalRepository,
    private val kitsuRepository: KitsuRepository,
    private val muRepository: MangaUpdatesRepository,
    private val comickRepository: ComickRepository,
    private val comickAuthManager: ComickAuthManager,
    private val settings: SettingsRepository,
) {
    /**
     * Pruhované zámky per tracker+manga klíč (pevná velikost bez neomezeného růstu paměti):
     * dva souběžné zápisy pro stejný tracker+titul se vždy provedou postupně, takže nemůže
     * starší požadavek dorazit až po novějším a snížit na serveru progres, ani nemůže selhání
     * jednoho požadavku zkazit návratový stav druhého (audit DATA-09).
     */
    private val keyLocks = Array(64) { Mutex() }
    private val stateLock = Any()

    /**
     * In-memory zrcadlo potvrzených high-watermarků pro aktuální účtovou epochu. Trvalý stav
     * žije v [SettingsRepository.trackerHighWatermarks], takže ani restart aplikace nepustí
     * starší kapitolu (např. znovuotevření kap. 5 po dočtení kap. 20) dolů na tracker.
     */
    private val confirmedWatermarks = mutableMapOf<String, Int>()
    private var observedResetVersion: Long = Long.MIN_VALUE

    private fun lockFor(key: String): Mutex = keyLocks[(key.hashCode() and Int.MAX_VALUE) % keyLocks.size]

    /**
     * Spustí [block] pod per-key zámkem jen tehdy, když je [value] vyšší než dosud potvrzený
     * high-watermark (z DataStore i běžící relace). Watermark se zapisuje až PO úspěchu
     * (`block() == true`); selhání ani zrušení korutiny ho neposune, takže příští pokus projde.
     */
    private fun CoroutineScope.push(key: String, value: Int, context: String, block: suspend () -> Boolean) {
        if (value < 0) return
        launch {
            lockFor(key).withLock {
                val resetVersion = settings.trackerWatermarksResetVersion()
                val persisted = settings.getTrackerHighWatermarks()[key]
                val currentHigh = synchronized(stateLock) {
                    if (observedResetVersion != resetVersion) {
                        confirmedWatermarks.clear()
                        observedResetVersion = resetVersion
                    }
                    val inMemory = confirmedWatermarks[key]
                    when {
                        persisted != null && inMemory != null -> maxOf(persisted, inMemory)
                        persisted != null -> persisted
                        else -> inMemory
                    }
                }
                if (value <= (currentHigh ?: -1)) return@withLock

                var sent = false
                try {
                    sent = block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e.report(context)
                }

                if (sent) {
                    // Jakmile vzdálený tracker aktualizaci přijal, uložení watermarku nesmí
                    // zahodit bezprostřední zavření obrazovky (zrušení caller scope).
                    withContext(NonCancellable) {
                        settings.recordTrackerHighWatermark(key, value, expectedResetVersion = resetVersion)
                        synchronized(stateLock) {
                            if (settings.trackerWatermarksResetVersion() == resetVersion && observedResetVersion == resetVersion) {
                                val prev = confirmedWatermarks[key]
                                if (prev == null || value > prev) {
                                    confirmedWatermarks[key] = value
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /** Odešle číslo přečtené [chapter] do všech trackerů, na které je [manga] napojená; běží souběžně. */
    suspend fun syncReadProgress(manga: MangaEntity, chapter: ChapterEntity) = coroutineScope {
        val number = chapter.chapterNumber.toInt()
        push("${TrackerWatermarkPrefix.ANILIST}${manga.id}", number, "reader:anilist:updateProgress") {
            aniListRepository.updateProgress(chapter.mangaId, manga.title, chapter.chapterNumber)
        }
        manga.malId?.let { malId ->
            push("${TrackerWatermarkPrefix.MAL}$malId", number, "reader:mal:updateMangaStatus") {
                malRepository.updateMangaStatus(malId = malId, status = "reading", numChaptersRead = number)
            }
        }
        manga.kitsuId?.let { kitsuId ->
            push("${TrackerWatermarkPrefix.KITSU}$kitsuId", number, "reader:kitsu:updateProgress") {
                kitsuRepository.updateProgress(kitsuId, number)
            }
        }
        manga.mangaUpdatesId?.let { seriesId ->
            push("${TrackerWatermarkPrefix.MANGA_UPDATES}$seriesId", number, "reader:mangaupdates:updateProgress") {
                muRepository.updateProgress(seriesId, number)
            }
        }
        manga.comickHid?.let { hid ->
            // x1000 -> fractional kapitoly ("12.5") zustanou monotonicke i v Int klici; ostatni
            // trackery dostavaji schvalne zaokrouhlene toInt() (jejich API fractional neumi).
            push("${TrackerWatermarkPrefix.COMICK}$hid", (chapter.chapterNumber * 1000).toInt(), "reader:comick:updateProgress") {
                if (!canPushComick()) return@push false
                // Comick-source kapitoly maji v url chapter HID - presny zaznam i pres prejmenovani.
                val chapterHid = chapter.url.removePrefix(COMICK_CHAPTER_URL_PREFIX)
                    .takeIf { it != chapter.url }
                comickRepository.updateProgress(hid, chapter.chapterNumber, chapterHid)
            }
        }
    }

    /**
     * Push postupu na Comick pro katalogove rodice resolved kapitoly. Reader cte realny
     * zdroj (jehoz manga `comickHid` nema - ten ma jen comick katalogovy radek), takze
     * hlavni [syncReadProgress] Comick v pripade importovane knihovny nikdy nezasahne.
     * Cile dodava `MangaRepository.propagateReadProgressToLinkedChapters`, ktery comick
     * rodice pri cteni uz stejne hleda kvuli propagaci read-stavu.
     */
    suspend fun syncComickParentProgress(targets: List<ComickProgressTarget>) = coroutineScope {
        for (target in targets) {
            push("${TrackerWatermarkPrefix.COMICK}${target.mangaHid}", (target.chapterNumber * 1000).toInt(), "reader:comick:updateProgress") {
                if (!canPushComick()) return@push false
                comickRepository.updateProgress(target.mangaHid, target.chapterNumber, target.chapterHid)
            }
        }
    }

    /** Twoway + skutecne udeleny write scope (user ho mohl na consentu odmitnout). */
    private suspend fun canPushComick(): Boolean =
        settings.comickSyncMode.first() == ComickSyncMode.TWOWAY && comickAuthManager.hasWriteScope.first()
}
