package com.haise.jiyu.data.repository

import kotlin.math.abs
import kotlin.math.floor

/**
 * Analýza logické kapitolové sekvence napříč edicemi kanonického titulu (JIYU-30/36).
 *
 * Pozadí: edice A má kapitoly 23 a 25, edice B má 24. Čtečka i seznam kapitol se
 * nesmí tvářit, že po 23 následuje 25 - logická kapitola 24 EXISTUJE, jen ji host
 * edice nemá. A pokud ji nemá žádná dostupná edice, je to stav pro uživatele
 * ("skutečně není veřejně dostupná"), ne tichá díra.
 *
 * Sémantika číslování (scanlační konvence, pinnuté testy):
 * - Logická jednotka = celočíselná část. Desetinné x.1..x.4 jsou DÍLY logické x
 *   (rozpůlená/rozložená kapitola) - pokrývají ji, když celočíselná x chybí.
 * - Desetinné x.5 a výš jsou BONUSY (omake, extra, x.5 special) - nikdy nepokrývají
 *   logickou x a samy nikdy nejsou mezerou. Konvence se v divokosti liší i u x.5
 *   jako "druhé půlky" - proto krytí přes díly je označené jako parciální.
 * - Číslo 0 a záporná (prology, bezciselné řady) se mezerologiky neúčastní.
 * - Volume-scoped číslování: některé série restartují čísla per svazek (1..12,
 *   pak zase 1..12 pod volume 2). Detekce: stejné celé číslo s různými neprázdnými
 *   volume tagy v jedné edici - tehdy se mezery počítají per volume run, ne globálně.
 *
 * Vstup má být už jazykově deduplikovaný (EN-preferring, viz ChapterLanguage.kt) -
 * engine jazyky neřeší, pracuje s číselnou strukturou.
 */
object LogicalChapters {

    /** Jedna kapitola jak ji engine vidí - abstrakce nad ChapterEntity/SChapter,
     *  aby šlo testovat bez Room a použít pro oba modely. */
    data class ChapterFact(
        val number: Float,
        val volume: String? = null,
        val scanlator: String? = null,
        val name: String = "",
        val pageCount: Int? = null,
        val dateUpload: Long = 0L,
        /** Identita edice (mangaId) - krytí se reportuje per edice. */
        val editionId: String,
    )

    /** Krytí jedné logické kapitoly. */
    data class Coverage(
        val logicalNumber: Int,
        /** Edice, které logickou kapitolu mají (celočíselně nebo díly). */
        val editionIds: Set<String>,
        /** true = krytá jen desetinnými díly (x.1/x.2), ne celočíselnou kapitolou -
         *  parciální krytí, konvence dílení je scanlačně nestabilní. */
        val partialOnly: Boolean,
    )

    /** Mezera v logické sekvenci. */
    data class Gap(
        val logicalNumber: Int,
        /** Edice, ve kterých je mezera reálně vyplnitelná - prázdné = kapitola
         *  skutečně není dostupná na žádné známé edici (stav pro uživatele). */
        val fillableFromEditions: Set<String>,
    )

    /** Strukturovaný důkazní signál duplicity - lokalizace patří do UI vrstvy,
     *  engine nenese hardcoded jazyk. */
    sealed interface DupEvidence {
        /** Shodný negenerický název kapitoly (generická číselná jména se ignorují). */
        data class SameName(val name: String) : DupEvidence
        /** Stejný scanlator - silný signál: stejná skupina by týž obsah pod dvěma
         *  čísly nevydala, leda reupload/reálnou duplicitu. */
        data object SameScanlator : DupEvidence
        /** Počty stránek v toleranci ±2 (přebal/reklama). */
        data class ClosePageCount(val first: Int, val second: Int) : DupEvidence
        /** Upload ve stejném 48h okně - typicky reupload též série. */
        data object SameUploadWindow : DupEvidence
    }

    /** Kandidát obsahové duplicity pod jiným číslem (JIYU-36) - jen detekce
     *  s nejistotou, nikdy automatická akce. */
    data class DuplicationCandidate(
        val firstNumber: Float,
        val firstEditionId: String,
        val secondNumber: Float,
        val secondEditionId: String,
        /** Signály, které kandidáta zdůvodňují (pro zobrazení uživateli). */
        val evidence: List<DupEvidence>,
        /** false = signály slabé/konfliktní, označit jako nejistý a progress
         *  nikdy neposouvat automaticky. */
        val confident: Boolean,
    )

    data class Analysis(
        /** Krytí per logická kapitola, seřazené. */
        val coverage: List<Coverage>,
        /** Mezery v celočíselném běhu sekvence. */
        val gaps: List<Gap>,
        /** true = série čísluje per volume, globální mezerologika je vypnutá. */
        val volumeScoped: Boolean,
        val duplicationCandidates: List<DuplicationCandidate>,
    )

    /** Zda má číslo kapitoly celočíselnou hodnotu (toleranční pás pro float 24.000001). */
    fun isExactLogicalNumber(number: Float): Boolean {
        if (number < 1f) return false
        val fraction = number - floor(number)
        return fraction < 0.001f || fraction > 0.999f
    }

    /** Zda kapitola pokrývá svou logickou jednotku (celočíselná nebo díl x.1–x.4;
     *  bonusy x.5+ a čísla < 1 logickou kapitolu nepokrývají). */
    fun coversLogicalChapter(number: Float): Boolean {
        if (number < 1f) return false
        val fraction = number - floor(number)
        return fraction < 0.45f || fraction > 0.999f || fraction < 0.001f
    }

    /** Zda jde o bonus/extra (x.5+ při čísle >= 1) - nepokrývá logickou x a není mezerou. */
    fun isBonusChapterNumber(number: Float): Boolean {
        if (number < 1f) return false
        val fraction = number - floor(number)
        return fraction >= 0.45f && fraction <= 0.999f
    }

    fun analyze(chapters: List<ChapterFact>): Analysis {
        val meaningful = chapters.filter { it.number > 0f }
        val volumeScoped = detectVolumeScopedNumbering(meaningful)

        val coverage = computeCoverage(meaningful)
        val gaps = if (volumeScoped) {
            computeVolumeScopedGaps(meaningful, coverage)
        } else {
            computeGaps(coverage)
        }
        return Analysis(
            coverage = coverage,
            gaps = gaps,
            volumeScoped = volumeScoped,
            duplicationCandidates = detectDuplications(meaningful),
        )
    }

    /** Stejné celé číslo pod různými neprázdnými volume tagy v jedné edici =
     *  číslování se restartuje per svazek. */
    internal fun detectVolumeScopedNumbering(chapters: List<ChapterFact>): Boolean {
        val seen = mutableMapOf<Pair<String, Int>, MutableSet<String>>()
        for (ch in chapters) {
            val vol = ch.volume?.trim().orEmpty()
            if (vol.isEmpty()) continue
            val key = ch.editionId to floor(ch.number).toInt()
            seen.getOrPut(key) { mutableSetOf() }.add(vol)
            if (seen.getValue(key).size > 1) return true
        }
        return false
    }

    internal fun computeCoverage(chapters: List<ChapterFact>): List<Coverage> {
        // logicalNumber -> (edice s celočíselnou, edice jen s díly)
        val exact = mutableMapOf<Int, MutableSet<String>>()
        val partial = mutableMapOf<Int, MutableSet<String>>()
        for (ch in chapters) {
            val logical = floor(ch.number).toInt()
            val fraction = ch.number - logical
            when {
                // Celočíselná (toleranční pás pro float reprezentaci 24.000001).
                fraction < 0.001f || fraction > 0.999f ->
                    exact.getOrPut(logical) { mutableSetOf() }.add(ch.editionId)
                // Díly x.1-x.4 pokrývají parciálně; x.5+ je bonus (bez krytí).
                fraction < 0.45f ->
                    partial.getOrPut(logical) { mutableSetOf() }.add(ch.editionId)
                else -> Unit
            }
        }
        val allLogicals = (exact.keys + partial.keys).sorted()
        return allLogicals.map { logical ->
            val exactEditions = exact[logical].orEmpty()
            Coverage(
                logicalNumber = logical,
                editionIds = exactEditions + partial[logical].orEmpty(),
                partialOnly = exactEditions.isEmpty(),
            )
        }
    }

    /** Mezery v celočíselném běhu - jen uvnitř [min..max] pokrytých čísel,
     *  nikdy před první nebo za poslední kapitolou. */
    internal fun computeGaps(coverage: List<Coverage>): List<Gap> {
        if (coverage.size < 2) return emptyList()
        val covered = coverage.associate { it.logicalNumber to it.editionIds }
        val min = coverage.first().logicalNumber
        val max = coverage.last().logicalNumber
        val gaps = mutableListOf<Gap>()
        for (n in (min + 1) until max) {
            if (n !in covered) {
                gaps += Gap(logicalNumber = n, fillableFromEditions = emptySet())
            }
        }
        return gaps
    }

    /** Volume-scoped varianta: mezery se počítají uvnitř běhu každého svazku zvlášť.
     *  Krytí se ale reportuje globálně - edice B může mít svazek kompletní i když A ne. */
    internal fun computeVolumeScopedGaps(
        chapters: List<ChapterFact>,
        coverage: List<Coverage>,
    ): List<Gap> {
        val coveredNumbers = coverage.map { it.logicalNumber }.toSet()
        // Per (editionId, volume) vlastní celočíselný běh; mezera se hlásí jen když
        // chybí i globálně (jiná edice/svazek ji může pokrýt - pak není mezerou
        // kanonického titulu, jen absence v edici, což je normální stav).
        val runs = mutableMapOf<Pair<String, String>, MutableList<Int>>()
        for (ch in chapters) {
            val fraction = ch.number - floor(ch.number)
            if (fraction >= 0.001f && fraction <= 0.999f) continue
            val vol = ch.volume?.trim().orEmpty()
            val key = ch.editionId to vol
            val logical = floor(ch.number).toInt()
            runs.getOrPut(key) { mutableListOf() }.apply {
                if (logical !in this) add(logical)
            }
        }
        val missing = mutableSetOf<Int>()
        for ((_, numbers) in runs) {
            val sorted = numbers.sorted()
            if (sorted.size < 2) continue
            for (n in (sorted.first() + 1) until sorted.last()) {
                if (n !in numbers) missing.add(n)
            }
        }
        // Mezera kanonického titulu = chybí v nějakém volume-běhu A ZÁROVEŇ ji nemá
        // žádná edice globálně. Pokud ji má jiná edice, je fillable.
        return missing.sorted().map { n ->
            val owners = coverage.firstOrNull { it.logicalNumber == n }?.editionIds.orEmpty()
            Gap(logicalNumber = n, fillableFromEditions = owners)
        }.filter { it.logicalNumber !in coveredNumbers || it.fillableFromEditions.isNotEmpty() }
            .distinctBy { it.logicalNumber }
    }

    /**
     * Detekce opakování skutečného obsahu pod jiným číslem/URL (JIYU-36).
     * Pouze metadata-signály (obsahová verifikace přes stránky je nákladná a patří
     * až na vyžádání) - proto výstup vždy nese evidence a příznak jistoty:
     * - stejné normalizované jméno kapitoly ("Chapter 24" vs číselné varianty se
     *   ignorují - generická jména nedokazují nic),
     * - shodný scanlator (podpůrný signál; naopak KONFLIKTNÍ scanlator je silný
     *   negativní - různé skupiny by stejný obsah pod shodným názvem spíš znamenalo
     *   nezávislé scanlace, ne duplicitu),
     * - blízký pageCount (±2 stránky tolerance na přebal/reklamu),
     * - blízký dateUpload (do 48h - typicky reupload též série).
     * Konfliktní signál (různý scanlator NEBO výrazně jiný pageCount) = nejistý.
     */
    internal fun detectDuplications(chapters: List<ChapterFact>): List<DuplicationCandidate> {
        val result = mutableListOf<DuplicationCandidate>()
        // Kandidátní páry: různé číslo, různá edice NEBO stejná edice - duplicita
        // pod jiným číslem se stává i uvnitř zdroje (reupload s posunem čísla).
        for (i in chapters.indices) {
            for (j in i + 1 until chapters.size) {
                val a = chapters[i]
                val b = chapters[j]
                if (a.number == b.number) continue
                if (floor(a.number) == floor(b.number)) continue // díly téže logické nejsou duplicita
                evaluatePair(a, b)?.let { result += it }
            }
        }
        return result
    }

    private fun evaluatePair(a: ChapterFact, b: ChapterFact): DuplicationCandidate? {
        val evidence = mutableListOf<DupEvidence>()
        var negative = false

        val nameA = normalizeChapterName(a.name)
        val nameB = normalizeChapterName(b.name)
        val nameMatch = nameA != null && nameA == nameB
        if (nameMatch) evidence += DupEvidence.SameName(a.name)

        val scanA = a.scanlator?.trim()?.lowercase()
        val scanB = b.scanlator?.trim()?.lowercase()
        val scanlatorMatch = !scanA.isNullOrEmpty() && scanA == scanB
        if (scanlatorMatch) evidence += DupEvidence.SameScanlator
        if (!scanA.isNullOrEmpty() && !scanB.isNullOrEmpty() && scanA != scanB) negative = true

        var pageClose = false
        if (a.pageCount != null && b.pageCount != null) {
            val diff = abs(a.pageCount - b.pageCount)
            if (diff <= 2) {
                pageClose = true
                evidence += DupEvidence.ClosePageCount(a.pageCount, b.pageCount)
            } else if (diff >= 8) negative = true
        }

        var timeClose = false
        if (a.dateUpload > 0 && b.dateUpload > 0) {
            val hours = abs(a.dateUpload - b.dateUpload) / 3_600_000.0
            if (hours <= 48.0) {
                timeClose = true
                evidence += DupEvidence.SameUploadWindow
            }
        }

        // Aspoň dva pozitivní nezávislé signály, jinak kandidát nestojí za hlášení -
        // samotný generický počet stránek nebo čas jsou u sériového vydání normální.
        // Silným signálem je POUZE negenerický název. Scanlator zůstává podpůrný:
        // stejný scanlator + podobný počet stránek + blízký upload je normální
        // signatura každé dvojice sousedních kapitol též série (batch uploady),
        // takže metadata-only detekce by jinak označila skoro každou řadu -
        // genericky pojmenovaný mislabeled reupload opravdu rozeznat nejde a na
        // něj je až obsahová verifikace stránek (on-demand vrstva dle spec).
        val positives = listOf(nameMatch, scanlatorMatch, pageClose, timeClose).count { it }
        if (positives < 2 || !nameMatch) return null

        return DuplicationCandidate(
            firstNumber = a.number,
            firstEditionId = a.editionId,
            secondNumber = b.number,
            secondEditionId = b.editionId,
            evidence = evidence,
            confident = !negative && positives >= 3,
        )
    }

    /** Normalizace jména kapitoly pro porovnání - generická číselná jména
     *  ("Chapter 24", "Ch. 24", "Kapitola 24") se zahodí (dokazují jen číslo,
     *  které už víme že je různé). Zbyde-li negenerický text, porovnává se. */
    internal fun normalizeChapterName(name: String): String? {
        val lower = name.trim().lowercase()
        val stripped = lower
            .replace(Regex("""\b(chapter|chap|ch\.?|kapitola|kap\.?|episode|ep\.?|part| díl)\b"""), "")
            .replace(Regex("""[\d.,:\-_]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return stripped.ifBlank { null }
    }
}
