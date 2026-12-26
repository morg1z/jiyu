package com.haise.jiyu.translate

import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.GlossaryDao
import com.haise.jiyu.data.db.TranslatedNovelDao
import com.haise.jiyu.data.db.TranslatedPageDao
import com.haise.jiyu.data.db.entity.GlossaryEntity
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tenký wrapper nad [GlossaryDao] - drží pojmy (jména, techniky, přezdívky) svázané na
 * konkrétní mangu a cílový jazyk, aby je [GeminiUltraPrompt] mohl vynutit jako závazné
 * napříč kapitolami (viz Problem F - "Gravity Magic" překládané pokaždé jinak).
 *
 * Audit OCR-14: ruční úprava glosáře ([addManual], [setProtectExact], [delete]) zneplatní
 * kešované překlady kapitol daného titulu, aby se nový pojem předvídatelně projevil.
 * Automatické učení ([upsert]) cache starších kapitol záměrně nemaže, aby nepálilo kvótu.
 */
@Singleton
class GlossaryRepository @Inject constructor(
    private val dao: GlossaryDao,
    private val chapterDao: ChapterDao,
    private val translatedPageDao: TranslatedPageDao,
    private val translatedNovelDao: TranslatedNovelDao,
) {
    fun observeForManga(mangaId: String): Flow<List<GlossaryEntity>> = dao.observeForManga(mangaId)

    suspend fun getMap(mangaId: String, targetLanguage: String): Map<String, String> =
        dao.getForMangaAndLanguage(mangaId, targetLanguage).associate { it.sourceTerm to it.targetTerm }

    /**
     * Plné entity (ne sbalená mapa jako [getMap]) - potřeba pro [GlossaryPlaceholders], které
     * na rozdíl od promptové injekce potřebuje vědět, KTERÉ pojmy mají [GlossaryEntity.protectExact].
     */
    suspend fun getProtectedEntries(mangaId: String, targetLanguage: String): List<GlossaryEntity> =
        dao.getForMangaAndLanguage(mangaId, targetLanguage).filter { it.protectExact }

    /**
     * id je deterministický (ne náhodný) z mangaId+sourceTerm+targetLanguage - stejná
     * konvence jako [com.haise.jiyu.ui.detail.MangaDetailViewModel.addGlossaryEntry], aby
     * upsert stejného pojmu z obou míst přepsal tentýž řádek místo vytvoření duplicity.
     */
    suspend fun upsert(mangaId: String, sourceTerm: String, targetTerm: String, targetLanguage: String, protectExact: Boolean = false) {
        val source = sourceTerm.trim()
        if (source.isBlank() || targetTerm.isBlank()) return
        dao.upsert(
            GlossaryEntity(
                id = "$mangaId::${source.lowercase()}::$targetLanguage",
                mangaId = mangaId,
                sourceTerm = source,
                targetTerm = targetTerm.trim(),
                targetLanguage = targetLanguage,
                protectExact = protectExact,
            ),
        )
    }

    /**
     * Ruční přidání pojmu z UI. Na rozdíl od [upsert] (ten používá i automatické učení) hlídá limity délky/počtu
     * slov - ručně vložený pojem jde přímo do promptu a bez limitu by tam šlo dostat cokoli. `false` = odmítnuto.
     */
    suspend fun addManual(mangaId: String, sourceTerm: String, targetTerm: String, targetLanguage: String, protectExact: Boolean = false): Boolean {
        val source = sourceTerm.trim()
        val target = targetTerm.trim()
        if (source.isBlank() || target.isBlank()) return false
        if (!isWithinGlossaryTermLimits(source, target)) return false
        upsert(mangaId, source, target, targetLanguage, protectExact)
        invalidateMangaTranslationCache(mangaId)
        return true
    }

    suspend fun setProtectExact(entry: GlossaryEntity, protectExact: Boolean) {
        dao.upsert(entry.copy(protectExact = protectExact))
        invalidateMangaTranslationCache(entry.mangaId)
    }

    suspend fun delete(entry: GlossaryEntity) {
        dao.delete(entry)
        invalidateMangaTranslationCache(entry.mangaId)
    }

    private suspend fun invalidateMangaTranslationCache(mangaId: String) {
        val chapterIds = chapterDao.getIdsForManga(mangaId)
        for (chapterId in chapterIds) {
            translatedPageDao.deleteForChapter(chapterId)
            translatedNovelDao.deleteForChapter(chapterId)
        }
    }
}
