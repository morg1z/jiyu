package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Per-manga watermark pro bezpečný inkrementální fetch kapitol (JIYU-109/116).
 *
 * Uloženo mimo tabulku `manga` záměrně: nejde o uživatelská data a aktualizace
 * watermarku při refreshi neinvaliduje Room Flow dotazy nad tabulkou `manga`
 * (observeLibrary / observeContinueReading / widgety).
 */
@Entity(tableName = "chapter_feed_state")
data class ChapterFeedStateEntity(
    @PrimaryKey val mangaId: String,
    /** Čas (epoch ms) posledního ověřeného KOMPLETNÍHO full scanu archivu (0 = nikdy). */
    val lastFullScanAt: Long = 0L,
    /** Serverem hlášený celkový počet kapitol (`total`) z posledního ověřeného syncu (null = neznámý). */
    val lastRemoteTotal: Int? = null,
    /** Nejvyšší kladné číslo kapitoly na 1. stránce při posledním ověřeném syncu (null = prázdné / bezčíselné). */
    val lastRemoteTopChapter: Float? = null,
    /** Deterministický otisk 1. stránky (URL + čísla kapitol) pro detekci in-place přečíslování bez thrashingu. */
    val lastRemotePage1Fingerprint: String? = null,
)
