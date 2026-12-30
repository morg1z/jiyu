package com.haise.jiyu.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.haise.jiyu.data.db.entity.PageBookmarkEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PageBookmarkDao {
    @Query("SELECT * FROM page_bookmark WHERE mangaId = :mangaId ORDER BY createdAt DESC")
    fun observeByManga(mangaId: String): Flow<List<PageBookmarkEntity>>

    @Query("SELECT * FROM page_bookmark ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<PageBookmarkEntity>>

    @Query("SELECT * FROM page_bookmark WHERE chapterId = :chapterId AND pageIndex = :pageIndex LIMIT 1")
    fun observeForChapterPage(chapterId: String, pageIndex: Int): Flow<PageBookmarkEntity?>

    @Query("SELECT * FROM page_bookmark WHERE chapterId = :chapterId AND pageIndex = :pageIndex LIMIT 1")
    suspend fun getForChapterPage(chapterId: String, pageIndex: Int): PageBookmarkEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(bookmark: PageBookmarkEntity): Long

    @Query("DELETE FROM page_bookmark WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM page_bookmark WHERE chapterId = :chapterId AND pageIndex = :pageIndex")
    suspend fun deleteForChapterPage(chapterId: String, pageIndex: Int)
}
