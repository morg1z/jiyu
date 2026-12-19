package com.haise.jiyu.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Ruční oprava přeloženého textu jedné bubliny.
 *
 * ## Proč to má vlastní tabulku a nesedí to rovnou v cache překladu
 * Přeložené stránky se ukládají do `translated_page` pod klíčem, který obsahuje
 * `PIPELINE_VERSION` (viz TranslateRepository) - jakmile se pipeline změní, celý záznam se
 * zahodí a stránka se přeloží znovu. To je správně pro strojový překlad, ale ruční oprava je
 * jediná věc na té stránce, kterou stroj nevyrobí a nedokáže obnovit. Kdyby žila v cache,
 * zmizela by při každém zvednutí verze - jen během jednoho dne se zvedala třikrát.
 *
 * ## Podle čeho se bublina pozná po přepočtu
 * Ne podle pořadí - OCR může příště najít jiný počet bloků a indexy se posunou. Identitou je
 * PŮVODNÍ TEXT bubliny (viz [originalText]): ten vzniká rozpoznáním pořád stejného obrázku,
 * takže je napříč přepočty nejstabilnější, co je k dispozici. Když se i ten změní (jiný OCR
 * model, jinak oříznutá stránka), oprava se prostě nenaparuje a zůstane ležet - degraduje to
 * tiše a bezpečně, nikdy to nepřepíše cizí bublinu.
 */
@Entity(
    tableName = "manual_translation",
    indices = [Index(value = ["chapterId", "pageIndex"])],
)
data class ManualTranslationEntity(
    /** `chapterId::pageIndex::targetLanguage::originalText` - viz [com.haise.jiyu.translate.manualEditId]. */
    @PrimaryKey val id: String,
    val chapterId: String,
    val pageIndex: Int,
    /**
     * Cílový jazyk překladu, pro který oprava vznikla - bez něj se česká oprava
     * aplikovala i na anglický/německý přepočet téže stránky (audit TR-5). Sloupec
     * přibyl v MIGRATION_43_44; řádky starší verze se osvojí výchozím cílem appky
     * ("Czech") - opravy zůstanou viditelné tam, kde nejspíš vznikly, a do cizích
     * jazyků nikdy neproniknou. `defaultValue` na sloupci existuje jen kvůli té
     * migraci (ALTER TABLE ... DEFAULT 'Czech' se musí shodovat se schématem) -
     * kód vždy posílá jazyk explicitně.
     */
    @ColumnInfo(defaultValue = "Czech") val targetLanguage: String,
    /** Původní (nepřeložený) text bubliny - identita napříč přepočty, viz komentář u třídy. */
    val originalText: String,
    /** Co tam má být místo strojového překladu. */
    val text: String,
    val updatedAt: Long,
    /**
     * Ruční posun vykresleného boxu bubliny (viz [com.haise.jiyu.ui.reader.TranslationOverlay])
     * v Dp od jeho vypočtené pozice - null = beze změny (nejčastější případ, drtivá většina
     * oprav mění jen text). Nezávislé na [text]: uživatel může posunout bublinu, aniž by měnil
     * překlad, proto se při ukládání jen textu existující posun zachovává (viz
     * [com.haise.jiyu.translate.TranslateRepository.saveManualEdit]), ne přepisuje na null.
     */
    val offsetXDp: Float? = null,
    val offsetYDp: Float? = null,
    /**
     * Relativni stred bubliny na strance (0..1) v okamzik ukladani opravy - geometricka
     * identita pro rozliseni duplicitnich replik se stejnym textem (JIYU-06). Geometrie je
     * napric OCR prepocu stabilnejsi nez index (detekce se muze preusporadat), paruje se
     * nearest-neighbor v okruhu, ne presnou shodou. NULL = legacy zaznam z doby pred
     * geometrii - ten se naparuje jen pri unikatnim textu na strance, u duplicit zustava
     * dormantni (migrace nesmi potichu priradit nejednoznacnou opravu jinam).
     */
    val centerX: Float? = null,
    val centerY: Float? = null,
    /**
     * Occurrence ordinal (0-based) odstavce mezi vyskyty tehoz textu - identita pro novel
     * opravy, kde geometrie neexistuje, ale zdrojovy text je deterministicky (parser,
     * ne OCR). NULL = manga bublina nebo legacy novel zaznam.
     */
    val occurrenceOrdinal: Int? = null,
)
