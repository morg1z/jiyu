package com.haise.jiyu.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.haise.jiyu.data.db.entity.CanonicalTitleEntity

/**
 * Kanonické tituly (JIYU-32/34) - grupování a recovery. Všechny operace jsou
 * nedestruktivní: zdrojové záznamy se nikdy nemažou, jen se přeukazuje `canonicalId`.
 * Ungroup = návrat k vlastnímu kanonickému titulu `ct-<mangaId>` (vždy existuje,
 * protože ho založila migrace nebo insert cesta).
 */
@Dao
interface CanonicalTitleDao {

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(entity: CanonicalTitleEntity): Long

    @Query("SELECT * FROM canonical_title WHERE id = :id")
    suspend fun getById(id: String): CanonicalTitleEntity?

    @Query("UPDATE canonical_title SET displayTitle = :title WHERE id = :id")
    suspend fun rename(id: String, title: String)

    @Query("UPDATE manga SET canonicalId = :canonicalId WHERE id = :mangaId")
    suspend fun assignManga(mangaId: String, canonicalId: String)

    @Query("UPDATE manga SET canonicalId = :canonicalId WHERE id IN (:mangaIds)")
    suspend fun assignMangas(mangaIds: List<String>, canonicalId: String)

    /** Počet zdrojových záznamů v kanonickém titulu - grupa je skupina od 2 výš. */
    @Query("SELECT COUNT(*) FROM manga WHERE canonicalId = :canonicalId")
    suspend fun countMangaInCanonical(canonicalId: String): Int

    /** Kanonické tituly se 2+ zdrojovými záznamy v knihovně - skutečné grupy. */
    @Query("""
        SELECT ct.id, ct.displayTitle, COUNT(m.id) as cnt
        FROM canonical_title ct
        JOIN manga m ON m.canonicalId = ct.id
        WHERE m.inLibrary = 1
        GROUP BY ct.id
        HAVING cnt > 1
    """)
    suspend fun getLibraryGroups(): List<CanonicalGroupProjection>

    /** Počet kanonických titulů v knihovně - JIYU-35 počítání díl, ne záznamů. */
    @Query("SELECT COUNT(DISTINCT canonicalId) FROM manga WHERE inLibrary = 1")
    fun observeCanonicalLibraryCount(): kotlinx.coroutines.flow.Flow<Int>

    /** Kanonický titul, který nikdo nepoužívá - ke sběru po ungroup. */
    @Query("DELETE FROM canonical_title WHERE id = :id AND NOT EXISTS (SELECT 1 FROM manga WHERE canonicalId = :id)")
    suspend fun deleteIfUnused(id: String)
}

data class CanonicalGroupProjection(
    val id: String,
    val displayTitle: String,
    val cnt: Int,
)
