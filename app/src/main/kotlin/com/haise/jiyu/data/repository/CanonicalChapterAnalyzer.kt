package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.MangaDao
import javax.inject.Inject
import javax.inject.Singleton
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
