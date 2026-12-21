package com.haise.jiyu.data.db.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Strojem nalezený kandidát do glosáře (viz [com.haise.jiyu.translate.extractGlossaryCandidates])
 * - opakovaný neslovníkový token v OCR zdrojovém textu kapitol, pravděpodobně vlastní jméno.
 *
 * Na rozdíl od [GlossaryEntity] tohle NENÍ závazná instrukce pro překladač - je to jen návrh
 * čekající na uživatelovo odsouhlasení (glosář ovlivňuje překlad, takže do něj bez odsouhlasení
 * nic nepatří). Když uživatel návrh přijme, vznikne z něj [GlossaryEntity] (přes addManual,
 * tedy se slovníkovými limity) a suggestion se smaže; když ho zamítne, zůstane tu status
 * "dismissed" a už se nikdy nenabídne (čísla se ale dál akumulují - kdyby se někdy přidala
 * re-surface logika, má z čeho počítat).
 *
 * Není svázaný s cílovým jazykem překladu - zdrojové jméno je stejné bez ohledu na to, do
 * jakého jazyka se překládá.
 *
 * Není v backupu (v1) - obsah je strojově regenerovatelný znovupřečtením kapitol; ztráta
 * dismissals po obnově znamená jen jednorázové znovunabídnutí.
 */
@Entity(
    tableName = "glossary_suggestion",
    indices = [Index(value = ["mangaId"])],
)
data class GlossarySuggestionEntity(
    /** "$mangaId::${termLower}" - deterministický, merge napříč kapitolami jde přes upsert. */
    @PrimaryKey val id: String,
    val mangaId: String,
    /** Zobrazovaná podoba termínu (nejčastější surface forma z OCR - typicky ALL-CAPS). */
    val sourceTerm: String,
    /** Kumulativní počet výskytů napříč všemi zpracováními kapitol. */
    val occurrenceCount: Int,
    /**
     * Počet zpracování kapitol (runů), ve kterých se term objevil. Není to počet unikátních
     * kapitol - re-read kapitoly v jiné session počítá znovu; pro ranking návrhů je ta
     * aproximace postačující a per-session dedupe (viz TranslateRepository) drží zdvojení
     * v rozumných mezích.
     */
    val chapterRunCount: Int,
    val lastSeenAt: Long,
    /** "pending" | "dismissed" - dismissed se v UI nenabízí. */
    val status: String,
) {
    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_DISMISSED = "dismissed"
    }
}
