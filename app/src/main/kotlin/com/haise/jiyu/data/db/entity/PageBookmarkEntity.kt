package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Visual page bookmark persisted per manga/chapter/page.
 * Unique on `(chapterId, pageIndex)` so toggling a page is idempotent.
 */
@Entity(
    tableName = "page_bookmark",
    indices = [
        Index("mangaId"),
        Index(value = ["chapterId", "pageIndex"], unique = true),
        Index("createdAt"),
    ],
)
data class PageBookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val mangaId: String,
    val chapterId: String,
    val chapterName: String,
    val pageIndex: Int,
    val pageUrl: String,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)
