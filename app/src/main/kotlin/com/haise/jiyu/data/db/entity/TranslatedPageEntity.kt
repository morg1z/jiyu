package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "translated_page", indices = [Index("createdAt")])
data class TranslatedPageEntity(
    /** Viz TranslateRepository.cacheId: "$chapterId::$pageIndex::$sourceLanguage::$targetLanguage::v$PIPELINE_VERSION" */
    @PrimaryKey val id: String,
    val blocksJson: String,
    val createdAt: Long = System.currentTimeMillis(),
    /**
     * Lehký obsahový otisk zdrojového obrázku stránky (audit OCR-14 - protějšek JIYU-12
     * u novel): délka + začátek + konec lokálního souboru/diskové cache. Když zdroj
     * pod stejným chapterId/pageIndex vymění obrázek (re-release/opravený scan), neshoda
     * zneplatní zastaralé souřadnice a text bez čekání na zvýšení PIPELINE_VERSION.
     * Prázdný řetězec = starší řádek před migrací v60 (při prvním čtení se doplní).
     */
    val contentHash: String = "",
    /**
     * Otisk glosáře titulu v době překladu stránky (audit OCR-14). Ruční úprava glosáře
     * navíc cíleně zneplatní cache daného titulu, aby se změna projevila předvídatelně.
     */
    val glossaryHash: String = "",
)
