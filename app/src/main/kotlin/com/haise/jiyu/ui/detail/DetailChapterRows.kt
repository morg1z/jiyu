package com.haise.jiyu.ui.detail

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.repository.DuplicatePairKey
import com.haise.jiyu.data.repository.DuplicateVerificationResult
import com.haise.jiyu.data.repository.LogicalChapters
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Prezentační řádky seznamu kapitol detailu (JIYU-30/36 integrace).
 *
 * Seznam zobrazuje kapitoly JEDNÉ edice, ale logická sekvence je kanonická -
 * když edice A má 23 a 25 a edice B má 24, nesmí se uživatel tvářit, že po 23
 * následuje 25. Mezi řádky se proto vloží [DetailChapterRow.Gap] se stavem:
 * buď je kapitola dostupná v jiné edici (akce), nebo není dostupná nikde
 * (jasný stav, žádná tichá díra).
 *
 * Hranice vkládání kopírují engine: mezery jen UVNITŘ běhu zobrazené sekvence,
 * nikdy před první/za poslední kapitolou (u kraje je nejasné, jestli série
 * vůbec dřív začíná). Řádky x.5+ (bonusy) a 0.x/záporné jsou prochůzce průhledné -
 * stejně jako je engin nepočítá do krytí. Volume-scoped série se nevkládají
 * vůbec: čísla se restartují per svazek a pozice mezery je bez volume kontextu
 * nejednoznačná (zobrazují se ve volume-grouped režimu, kam vkládání zatím
 * nesahá - zdokumentovaná degradace, ne chyba).
 */
sealed interface DetailChapterRow {
    data class Chapter(val entity: ChapterEntity) : DetailChapterRow

    /**
     * Logická kapitola [logicalNumber] v zobrazené edici chybí.
     * [fillEditionIds] - edice MIMO aktuální, které ji mají; prázdné = není
     * dostupná na žádné známé edici.
     */
    data class Gap(val logicalNumber: Int, val fillEditionIds: List<String>) : DetailChapterRow
}

/** Zda kapitola participuje na číselném běhu (copíruje pravidla enginu). */
private fun ChapterEntity.participatesInNumbering(): Boolean {
    if (chapterNumber < 1f) return false
    val logical = floor(chapterNumber)
    val fraction = chapterNumber - logical
    // x.5 a výš = bonus - nekryje logickou x a není orientačním bodem běhu.
    return fraction < 0.45f || fraction > 0.999f || fraction < 0.001f
}

fun insertGapRows(
    chapters: List<ChapterEntity>,
    analysis: LogicalChapters.Analysis?,
    currentEditionId: String,
    ascending: Boolean,
): List<DetailChapterRow> {
    if (analysis == null || analysis.volumeScoped || chapters.size < 2) {
        return chapters.map { DetailChapterRow.Chapter(it) }
    }
    val coverage = analysis.coverage.associateBy { it.logicalNumber }
    val result = mutableListOf<DetailChapterRow>()
    var boundaryFloor: Int? = null
    for (entity in chapters) {
        if (entity.participatesInNumbering()) {
            val fl = floor(entity.chapterNumber).toInt()
            val boundary = boundaryFloor
            if (boundary != null && fl != boundary) {
                val lo = min(boundary, fl)
                val hi = max(boundary, fl)
                val missing = ((lo + 1) until hi).toList()
                val ordered = if (ascending) missing else missing.reversed()
                for (n in ordered) {
                    val cov = coverage[n]
                    if (cov == null) {
                        result += DetailChapterRow.Gap(n, emptyList())
                    } else {
                        // Edice samotná se z fill listu vynechává - kdyby byla jediným
                        // zdrojem krytí, kapitola v ní existuje v nějaké skryté formě
                        // (jazyková politika, dedup) a hlásit mezeru by bylo zavádějící.
                        val fills = cov.editionIds.filter { it != currentEditionId }
                        if (fills.isNotEmpty()) result += DetailChapterRow.Gap(n, fills)
                    }
                }
            }
            boundaryFloor = fl
        }
        result += DetailChapterRow.Chapter(entity)
    }
    return result
}

/**
 * Kandidáti duplicit dotýkající se zobrazené edice, klíčovaní číslem kapitoly
 * V TÉTO edici (řádek, který se má označit). Stejnoedicní reupload klíčuje
 * obě čísla. Jen detekce s evidencí - žádná automatická akce s progressem.
 */
fun duplicationMarksForEdition(
    candidates: List<LogicalChapters.DuplicationCandidate>,
    currentEditionId: String,
): Map<Float, List<LogicalChapters.DuplicationCandidate>> {
    val result = mutableMapOf<Float, MutableList<LogicalChapters.DuplicationCandidate>>()
    for (c in candidates) {
        if (c.firstEditionId == currentEditionId) {
            result.getOrPut(c.firstNumber) { mutableListOf() } += c
        }
        if (c.secondEditionId == currentEditionId) {
            result.getOrPut(c.secondNumber) { mutableListOf() } += c
        }
    }
    return result
}

/**
 * Vizuální stav indikátoru duplicity na řádku kapitoly v detailu (JIYU-36).
 *
 * Řízený výhradně už nacachovanými výsledky on-demand obsahové verifikace – nikdy
 * nespouští stahování na pozadí.
 */
enum class DupMarkerStatus {
    /** Alespoň jeden kandidát řádku je obsahem potvrzen jako skutečná duplicita. */
    VERIFIED,
    /** Neověřeno, neprůkazné nebo momentálně nedostupné (výchozí výstražný stav). */
    SUSPECTED,
    /** Všichni kandidáti řádku byli obsahovou verifikací vyvráceni. */
    REFUTED,
}

fun dupMarkerStatusForCandidates(
    candidates: List<LogicalChapters.DuplicationCandidate>,
    verifications: Map<DuplicatePairKey, DuplicateVerificationResult>,
): DupMarkerStatus {
    if (candidates.isEmpty()) return DupMarkerStatus.SUSPECTED
    val results = candidates.map { verifications[DuplicatePairKey.of(it)] }
    if (results.any { it is DuplicateVerificationResult.VerifiedDuplicate }) return DupMarkerStatus.VERIFIED
    if (results.all { it is DuplicateVerificationResult.Refuted }) return DupMarkerStatus.REFUTED
    return DupMarkerStatus.SUSPECTED
}
