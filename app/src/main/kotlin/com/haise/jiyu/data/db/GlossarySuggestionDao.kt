package com.haise.jiyu.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.haise.jiyu.data.db.entity.GlossarySuggestionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface GlossarySuggestionDao {
    @Query(
        "SELECT * FROM glossary_suggestion WHERE mangaId = :mangaId AND status = 'pending' " +
            "AND occurrenceCount >= :minOccurrences ORDER BY occurrenceCount DESC",
    )
    fun observePendingForManga(mangaId: String, minOccurrences: Int): Flow<List<GlossarySuggestionEntity>>

    @Query("SELECT * FROM glossary_suggestion WHERE id = :id")
    suspend fun getById(id: String): GlossarySuggestionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: GlossarySuggestionEntity)

    @Query("DELETE FROM glossary_suggestion WHERE id = :id")
    suspend fun deleteById(id: String)

    /** Zamítnutí je trvalé (v1) - záznam zůstává kvůli potlačení znovunabídnutí. */
    @Query("UPDATE glossary_suggestion SET status = 'dismissed' WHERE id = :id")
    suspend fun dismiss(id: String)

    @Query("DELETE FROM glossary_suggestion WHERE mangaId IN (:mangaIds)")
    suspend fun deleteForManga(mangaIds: List<String>)
}
