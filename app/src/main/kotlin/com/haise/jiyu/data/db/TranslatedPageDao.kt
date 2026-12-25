package com.haise.jiyu.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.haise.jiyu.data.db.entity.TranslatedPageEntity

@Dao
interface TranslatedPageDao {
    @Query("SELECT * FROM translated_page WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TranslatedPageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: TranslatedPageEntity)

    @Query("SELECT COUNT(*) FROM translated_page")
    suspend fun count(): Int

    /** Existuje pro kapitolu aspoň jedna zkasírovaná přeložená stránka v daném jazykovém
     *  páru a aktuální PIPELINE_VERSION? Slouží obnově translateMode po reopenu (A1.4) -
     *  překlad se obnoví jen když je co zobrazit, jinak by reopen tiše pálil kvótu za
     *  retranslaci něčeho, co uživatel před týdny zapnul v jiné pipeline erře.
     *  [langVersionSuffix] je tvaru "::$sourceLanguage::$targetLanguage::v$PIPELINE_VERSION"
     *  (viz pageCacheKey) - sedí na konec klíče v nesfx variantě; sfx varianta končí "::sfx".
     *  Prefix match rozsahem místo LIKE - chapterId obsahuje URL s %/_ (viz relinkChapter). */
    @Query(
        """
        SELECT COUNT(*) FROM translated_page
        WHERE id >= :chapterId || '::' AND id < :chapterId || ':;'
          AND (
            substr(id, -length(:langVersionSuffix)) = :langVersionSuffix
            OR substr(id, -length(:langVersionSuffix || '::sfx')) = :langVersionSuffix || '::sfx'
          )
        LIMIT 1
        """
    )
    suspend fun countForChapterLanguage(chapterId: String, langVersionSuffix: String): Int

    @Query("DELETE FROM translated_page")
    suspend fun deleteAll()

    @Query("DELETE FROM translated_page WHERE createdAt < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long)

    /** Protějšek [com.haise.jiyu.data.db.ManualTranslationDao.relinkChapter] - `id` je tvaru
     * "$chapterId::$pageIndex::$sourceLanguage::$targetLanguage::v$PIPELINE_VERSION"
     * (viz [com.haise.jiyu.data.db.entity.TranslatedPageEntity]), žádný samostatný chapterId
     * sloupec neexistuje, takže se přemapuje `substr`-ovým odříznutím staré předpony. Bez
     * tohohle by po relinku (viz MangaRepository.recoverMangaLink) cache přeložených stránek
     * ukazovala na neexistující staré id kapitoly.
     * `LIKE` schválně ne - chapterId je "$sourceId::$url" (viz MangaRepository.chapterId) a URL
     * běžně obsahuje `%`/`_`, což by LIKE vyhodnotil jako wildcard místo doslovného znaku.
     * Rozsah `>= 'X::' AND < 'X:;'` je přesně "začíná na X::" (`;` je v bajtovém řazení SQLite
     * hned za `:`) a na rozdíl od `substr(id, …) = …` umí použít index primárního klíče - čte
     * jen řádky kapitoly, ne celou cache. */
    // OR REPLACE - viz ChapterDao.relink (audit DB-2): kolize noveho id by jinak
    // shodila celou transakci; cacha stranka se da vzdy pregenerovat.
    @Query("""
        UPDATE OR REPLACE translated_page
        SET id = :newChapterId || substr(id, length(:oldChapterId) + 1)
        WHERE id >= :oldChapterId || '::' AND id < :oldChapterId || ':;'
    """)
    suspend fun relinkChapter(oldChapterId: String, newChapterId: String)

    /** Smaže všechny překlady kapitoly - id má předponu "$chapterId::" (viz relinkChapter).
     * Používá PageGapFiller: vložené stránky posunou pageIndex uprostřed seznamu,
     * takže strojové překlady starého uspořádání by se aplikovaly na špatné obrázky. */
    @Query("DELETE FROM translated_page WHERE id >= :chapterId || '::' AND id < :chapterId || ':;'")
    suspend fun deleteForChapter(chapterId: String)
}
