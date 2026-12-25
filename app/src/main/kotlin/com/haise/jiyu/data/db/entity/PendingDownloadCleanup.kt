package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Lokální žurnál mazání. Záznam musí přežít i odstranění kapitoly, proto nemá
 * kaskádový cizí klíč. Do přenositelné zálohy ani synchronizace nepatří.
 */
@Entity(tableName = "pending_download_cleanup")
data class PendingDownloadCleanup(
    @PrimaryKey val chapterId: String,
    val path: String,
    val automatic: Boolean = false,
    val detached: Boolean = false,
)
