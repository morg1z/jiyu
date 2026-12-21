package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * JIYU-22: historie cteni je EVENTOVA - jeden radek = jedna cteci session kapitoly.
 * Driv byl PK `chapterId`, takze opakovane precteni te same kapitoly PREPSALO puvodni
 * zaznam: statistiky dennych poctu ztratily starsi dny a re-reading byl neviditelny.
 * `id` autoincrement umoznuje vice zaznamu teze kapitoly; `readAt` = zacatek session.
 */
@Entity(
    tableName = "read_history",
    indices = [Index("mangaId"), Index("readAt"), Index("chapterId")],
)
data class ReadHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val chapterId: String,
    val mangaId: String,
    val mangaTitle: String,
    val coverUrl: String?,
    val chapterName: String,
    val readAt: Long,
)
