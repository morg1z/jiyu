package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.floor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Most mezi DB vrstvou a cistym enginem [LogicalChapters] (JIYU-30/36).
 *
 * Pro dany titul nacte vsechny edice jeho kanonicke grupy a jejich kapitoly,
 * prevede je na [LogicalChapters.ChapterFact] a spusti analyzu. Vystup je
 * read-only report pro UI (detail, ctecka) - engine sam o sobe nic nemeni,
 * akce (fill z jine edice, oznaceni duplicit) jsou az vrstva nad nim.
 *
 * Titul bez kanonicke grupy (canonicalId prazdne) se analyzuje jako
 * jednoedicni - mezery uvnitr jeho vlastni sekvence plati stejne.
 */
@Singleton
class CanonicalChapterAnalyzer @Inject constructor(
    private val mangaDao: MangaDao,
    private val chapterDao: ChapterDao,
) {

    /** Analyza pro titul [mangaId]. Null = titul neexistuje / nema zadne kapitoly. */
    suspend fun analyze(mangaId: String): LogicalChapters.Analysis? = withContext(Dispatchers.IO) {
        val manga = mangaDao.getById(mangaId) ?: return@withContext null
        val editions = if (manga.canonicalId.isNotBlank()) {
            mangaDao.getByCanonicalId(manga.canonicalId)
        } else {
            listOf(manga)
        }
        if (editions.isEmpty()) return@withContext null

        val facts = mutableListOf<LogicalChapters.ChapterFact>()
        for (edition in editions) {
            val chapters = chapterDao.observeForManga(edition.id).first()
            // Dedup jazykovych variant list-completion semantikou (EN preferovana,
            // ne-EN zustava kde EN neni - kompletnost ciselni) - engine pracuje
            // s ciselnou strukturou, viceradkove jazyky agregatoru by zkreslily
            // volume/dup detekci.
            val deduped = chapters.preferEnglishChapters()
                .distinctBy { it.chapterNumber to (it.scanlationGroup ?: "") }
            for (ch in deduped) {
                facts += LogicalChapters.ChapterFact(
                    number = ch.chapterNumber,
                    volume = ch.volume,
                    scanlator = ch.scanlationGroup,
                    name = ch.name,
                    pageCount = ch.pageCount.takeIf { it > 0 },
                    dateUpload = ch.dateUpload,
                    editionId = edition.id,
                )
            }
        }
        if (facts.isEmpty()) return@withContext null
        LogicalChapters.analyze(facts)
    }

    /** Doplnujici pohled: titul edice, ve ktere je mezera vyplnitelna - pro UI
     *  "kapitola 24 je dostupna na zdroji X". Klic = cislo logicke kapitoly. */
    suspend fun gapFillSources(mangaId: String): Map<Int, List<String>> = withContext(Dispatchers.IO) {
        val manga = mangaDao.getById(mangaId) ?: return@withContext emptyMap()
        val editions = if (manga.canonicalId.isNotBlank()) {
            mangaDao.getByCanonicalId(manga.canonicalId)
        } else {
            listOf(manga)
        }
        val titlesByEdition = editions.associate { it.id to it.title }
        val analysis = analyze(mangaId) ?: return@withContext emptyMap()
        analysis.gaps
            .filter { it.fillableFromEditions.isNotEmpty() }
            .associate { gap ->
                gap.logicalNumber to gap.fillableFromEditions.mapNotNull { titlesByEdition[it] }.distinct()
            }
    }
}

/**
 * Sdílené rozlišení konkrétní kapitoly pro zadanou logickou hodnotu v rámci jedné edice
 * (JIYU-30 - sdílí detail i čtečka).
 *
 * Pravidla shodná s [LogicalChapters]:
 * - Přijímá jen řádky pokrývající [logicalNumber] (celočíselnou nebo díly x.1–x.4);
 *   bonusy x.5+ jsou vyloučeny.
 * - Aplikuje jazykovou preferenci [preferEnglishChapters] (v [strictEnglish] režimu
 *   navíc vyžaduje otevřitelnost dle [englishOnlyChapters] s fallbackem jen pokud
 *   kandidáti nemají jedinou EN/neznámou verzi).
 * - Celočíselná kapitola má vždy přednost před desetinnými díly.
 * - U dílů (např. 86.1/86.2) volí při postupu dopředu nejnižší díl (86.1), při
 *   návratu zpět ([preferHighestPart]) nejvyšší díl (86.2).
 * - Mezi řádky se stejným číslem preferuje EN rank, staženou verzi, shodnou
 *   scanlační skupinu a stabilní tie-break podle objevení/id.
 */
fun resolveLogicalChapter(
    chapters: List<ChapterEntity>,
    logicalNumber: Int,
    preferHighestPart: Boolean = false,
    preferredScanlationGroup: String? = null,
    preferDownloaded: Boolean = false,
): ChapterEntity? {
    val candidates = chapters.filter {
        floor(it.chapterNumber).toInt() == logicalNumber &&
            LogicalChapters.coversLogicalChapter(it.chapterNumber)
    }.preferEnglishChapters()
    if (candidates.isEmpty()) return null

    val exact = candidates.filter { LogicalChapters.isExactLogicalNumber(it.chapterNumber) }
    val pool = exact.ifEmpty { candidates }
    val normalizedGroup = preferredScanlationGroup?.trim()?.lowercase()?.ifBlank { null }

    val partOrder: Comparator<ChapterEntity> = if (preferHighestPart) {
        compareByDescending { it.chapterNumber }
    } else {
        compareBy { it.chapterNumber }
    }
    val comparator = partOrder
        .thenBy { if (preferDownloaded && it.downloadStatus == DownloadStatus.DOWNLOADED && !it.localPath.isNullOrBlank()) 0 else 1 }
        .thenBy { languageOpenRank(it.language) }
        .thenBy {
            if (normalizedGroup != null && it.scanlationGroup?.trim()?.lowercase() == normalizedGroup) 0 else 1
        }
        .thenBy { it.discoveredAt }
        .thenBy { it.id }

    return pool.minWithOrNull(comparator)
}
