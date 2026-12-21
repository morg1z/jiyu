package com.haise.jiyu.source

/**
 * Detekce mezer v číslování URL stránek kapitoly.
 *
 * Proč: některé agregátory (audit comick.art, RWS ch.215) publikují seznam obrázků,
 * kde číslování souborů má díry - `.../144.webp` pak `.../146.webp` - protože upload
 * skupiny soubor 145 nikdy nedostal (na CDN vrací 404) nebo byl smazán. Výsledek:
 * stránka příběhu UPROSTŘED kapitoly chybí a čtenář to pozná až narrativním skokem.
 *
 * Poznávací heuristika: název souboru (poslední segment cesty) končí číslem -
 * `145.webp`, `page_145.webp`, `0145.jpg`. Když ≥ [MIN_PARSE_FRACTION] stránek
 * číslo má a sekvence je ostře rostoucí, mezery v číslování = chybějící stránky.
 * Omezení jsou konzervativní - radši mezeru neohlásit, než vložit cizí obsah:
 * - díra se hlásí jen uvnitř sekvence (chybějící kraj čísla netušíme - pokryje to
 *   až případná evidence z donoru přes sousedy),
 * - díry větší než [MAX_GAP_SIZE] se ignorují (asi jiné číslování/extras, ne
 *   smazané stránky),
 * - stejně tak nekonzistentní sekvence (duplicity, poklesy - viz níže).
 */
object PageGapDetector {

    /** Kam vložit doplněné stránky (index do stávajícího seznamu) + kolik schází. */
    data class PageGap(
        /** Index v původním seznamu stránek, před který se má vložit obsah mezery. */
        val insertIndex: Int,
        /** Čísla souborů, která chybí (např. 145..145). Jen pro diagnostiku/log. */
        val missingNumbers: IntRange,
    ) {
        val missingCount: Int get() = missingNumbers.last - missingNumbers.first + 1
    }

    private val NUMERIC_STEM = Regex("""(?:^|[^0-9])(\d{1,6})$""")
    private const val MIN_PARSE_FRACTION = 0.8f
    private const val MAX_GAP_SIZE = 30
    private const val MAX_TOTAL_MISSING = 60

    /** Poslední číselná skupina v názvu souboru (`.../page_0145.webp` → 145), nebo null. */
    internal fun stemNumber(url: String): Int? {
        val fileName = url.substringAfterLast('/')
            .substringBefore('?')
            .substringBefore('#')
        val stem = fileName.substringBeforeLast('.')
        val match = NUMERIC_STEM.find(stem) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    /** Vysledek [analyze] - numericke mezery + vedlejsi evidence o anomaliich sekvence. */
    data class GapReport(
        val gaps: List<PageGap>,
        /** Duplicitni cisla v sekvenci jako (cislo, index duplicitniho vyskytu) - anomalie
         *  uploaderu (stranka vlozena 2x). Samo o sobe neznamena mezeru, ale je to signal
         *  nekvality uploadu - JIYU-25 evidence pro pripadne dalsi vyuziti/log. */
        val duplicates: List<Pair<Int, Int>>,
    )

    /**
     * Najde vnitřní díry v číslování. Prázdný výsledek = žádná mezera NEBO sekvence
     * nedetikovatelná (málo číslovaných URL, neostrost) - obojí znamená "nechat být".
     * Zpetne kompatibilni wrapper nad [analyze].
     */
    fun detect(urls: List<String>): List<PageGap> = analyze(urls).gaps

    /**
     * JIYU-25: analyza sekvence s toleranci duplicit. Driv jakakoli duplicita/pokles
     * zabila celou detekci (`step <= 0 -> emptyList`) - u realnych uploadu s jednim
     * zdvojenym souborem se tak mezery nedetikovaly vubec. Pravidla:
     * - osamocena duplicita (step == 0) se eviduje a preskoci, sekvence pokracuje,
     * - retez 2+ duplicit za sebou (3+ stejnych cisel) zabije detekci - to uz typicky
     *   neni cislovani souboru, ale strankovaci artefakt/extras,
     * - pokles (step < 0) zabije detekci porad - znamena jine cislovani (rady/extras).
     */
    fun analyze(urls: List<String>): GapReport {
        if (urls.size < 3) return GapReport(emptyList(), emptyList())
        val numbers = urls.map { stemNumber(it) }
        val parsed = numbers.count { it != null }
        if (parsed < urls.size * MIN_PARSE_FRACTION) return GapReport(emptyList(), emptyList())

        val gaps = mutableListOf<PageGap>()
        val duplicates = mutableListOf<Pair<Int, Int>>()
        var totalMissing = 0
        var prevNum: Int? = null
        var dupStreak = 0
        numbers.forEachIndexed { idx, num ->
            if (num == null) return@forEachIndexed
            val prev = prevNum
            if (prev != null) {
                val step = num - prev
                when {
                    step < 0 -> return GapReport(emptyList(), duplicates) // pokles = jine cislovani
                    step == 0 -> {
                        duplicates += num to idx
                        dupStreak++
                        if (dupStreak >= 2) return GapReport(emptyList(), duplicates)
                        return@forEachIndexed // duplicitu preskocit - prevNum zustava
                    }
                    step == 1 -> {}
                    step - 1 > MAX_GAP_SIZE -> return GapReport(emptyList(), duplicates) // příliš velká díra = jiný schéma
                    else -> {
                        totalMissing += step - 1
                        if (totalMissing > MAX_TOTAL_MISSING) return GapReport(emptyList(), duplicates)
                        gaps += PageGap(insertIndex = idx, missingNumbers = prev + 1..num - 1)
                    }
                }
            }
            dupStreak = 0
            prevNum = num
        }
        return GapReport(gaps, duplicates)
    }
}
