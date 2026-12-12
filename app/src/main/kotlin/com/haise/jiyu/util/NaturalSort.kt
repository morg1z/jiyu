package com.haise.jiyu.util

/**
 * Přirozené číselné řazení názvů souborů stránek (JIYU-10) - "1.jpg", "2.jpg", "10.jpg"
 * místo lexikálního "1", "10", "2". Lokální importy si drží původní názvy z archivu,
 * takže naivní string sort rozbil pořadí čtení u každého archivu s nepadded čísly.
 *
 * Pravidla:
 * - Maximalni souvisle numericke useky se porovnavaji jako cisla (velikostne),
 *   ne znak po znaku. "strana2" < "strana10".
 * - Ostatni se porovnava znakove (case-insensitive pro stabilitu napric FS konvencemi,
 *   case-sensitive tie-break na konci pro deterministickost).
 * - Nepadded i padded varianty tehoz cisla ("1" vs "001") jsou ciselne stejne -
 *   tie-break podle delky (kratsi driv) a pak lexikalne, aby byl vysledek stabilni.
 */
object NaturalSortComparator : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                // Cele ciselne useky obou stran
                var endA = ia
                var endB = ib
                while (endA < a.length && a[endA].isDigit()) endA++
                while (endB < b.length && b[endB].isDigit()) endB++
                val numA = a.substring(ia, endA).trimStart('0').ifEmpty { "0" }
                val numB = b.substring(ib, endB).trimStart('0').ifEmpty { "0" }
                // Ciselne porovnani bez BigIntegeru: nejdriv delka, pak lexikalne
                if (numA.length != numB.length) return numA.length - numB.length
                val numCmp = numA.compareTo(numB)
                if (numCmp != 0) return numCmp
                // Stejna cisla, jine paddingy - kratsi (mene padded) driv
                if ((endA - ia) != (endB - ib)) return (endA - ia) - (endB - ib)
                ia = endA
                ib = endB
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        if (ia < a.length) return 1
        if (ib < b.length) return -1
        // Plny case-sensitive tie-break pro deterministickost ("A.jpg" vs "a.jpg")
        return a.compareTo(b)
    }
}

/** Viz [NaturalSortComparator]. */
fun Iterable<String>.sortedNatural(): List<String> = sortedWith(NaturalSortComparator)
