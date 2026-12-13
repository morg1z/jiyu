package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "translated_novel", indices = [Index("createdAt")])
data class TranslatedNovelEntity(
    /** "$chapterId::$sourceLang::$targetLang" */
    @PrimaryKey val id: String,
    val translatedText: String,
    val createdAt: Long = System.currentTimeMillis(),
    /**
     * Hash zdrojového textu, ze kterého překlad vznikl (JIYU-12 - viz
     * TranslateRepository.novelSourceHash). Kapitola novel je u zdroje EDITABLE obsah
     * (autor opraví překlep/zkompletuje rozdělanou kapitolu pod stejnou URL) - bez
     * kontroly identity by se po změně textu servíroval překlad STARÉ verze navždy
     * (klíč je poziční chapterId, obsah v něm není). Prázdný řetězec = řádek vznikl
     * před zavedením validace - viz politika důvěry v getCachedNovel.
     */
    val sourceHash: String = "",
)
