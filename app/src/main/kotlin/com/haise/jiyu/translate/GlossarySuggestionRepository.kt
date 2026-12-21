package com.haise.jiyu.translate

import com.haise.jiyu.data.db.GlossarySuggestionDao
import com.haise.jiyu.data.db.entity.GlossarySuggestionEntity
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Akumulace strojových kandidátů do glosáře (viz [extractGlossaryCandidates]) napříč kapitolami
 * a jejich surfacing uživateli. Návrh nikdy nevstupuje do glosáře sám - přijetí = uživatel
 * doplní překlad a projde to standardní cestou [GlossaryRepository.addManual] se slovníkovými
 * limity.
 */
@Singleton
class GlossarySuggestionRepository @Inject constructor(
    private val dao: GlossarySuggestionDao,
) {
    fun observePending(mangaId: String): Flow<List<GlossarySuggestionEntity>> =
        dao.observePendingForManga(mangaId, MIN_SURFACE_OCCURRENCES)

    /**
     * Zapracuje kandidáty z jednoho zpracování kapitoly. Nový termín vzniká jako pending;
     * existujícímu (i dismissed - čísla se vedou dál) se přičtou výskyty a zvedne run počítadlo.
     * Termíny, co už v glosáři jsou, se sem nedostávají už ve filtru extraktoru.
     */
    suspend fun mergeChapterCandidates(mangaId: String, candidates: List<GlossaryCandidate>, now: Long = System.currentTimeMillis()) {
        for (candidate in candidates) {
            val id = "$mangaId::${candidate.displayForm.lowercase()}"
            val existing = dao.getById(id)
            if (existing == null) {
                dao.upsert(
                    GlossarySuggestionEntity(
                        id = id,
                        mangaId = mangaId,
                        sourceTerm = candidate.displayForm,
                        occurrenceCount = candidate.occurrences,
                        chapterRunCount = 1,
                        lastSeenAt = now,
                        status = GlossarySuggestionEntity.STATUS_PENDING,
                    ),
                )
            } else {
                dao.upsert(
                    existing.copy(
                        sourceTerm = candidate.displayForm,
                        occurrenceCount = existing.occurrenceCount + candidate.occurrences,
                        chapterRunCount = existing.chapterRunCount + 1,
                        lastSeenAt = now,
                    ),
                )
            }
        }
    }

    /**
     * Uživatel návrh přijal - překlad už je uložený v glosáři (volající přes addManual),
     * návrh smažeme. Zamítnutí není potřeba hlídat: nic dalšího se neděje.
     * Idempotentní - volá se při KAŽDÉM ručním přidání do glosáře, i když návrh neexistuje.
     */
    suspend fun consumeIfSuggested(mangaId: String, sourceTerm: String) {
        dao.deleteById("$mangaId::${sourceTerm.trim().lowercase()}")
    }

    /** Zamítnutí je trvalé (v1) - návrh se už v UI nenabídne, počítadla se ale vedou dál. */
    suspend fun dismiss(suggestion: GlossarySuggestionEntity) = dao.dismiss(suggestion.id)
}
