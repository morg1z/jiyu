package com.haise.jiyu.translate

/**
 * Sdílená placeholder substituce glosářových pojmů pro MT lanes (Google Web, ML Kit).
 *
 * ## Proč existuje
 * Obě MT lanes implementovaly substituci každá svým robocopy blokem a obě měly STEJNÝ
 * bug: `String.replace` bez `ignoreCase` - case-sensitive shoda. Manga lettering je ale
 * skoro vždy ALL-CAPS ("POCHITA, POJĎME!") a glosářový pojem je uložený v normálním
 * casingu ("Pochita"), takže substituce nikdy nevstřelila a GT/ML Kit pojem přeložilo/
 * zkomolilo jako běžné slovo - odtud produkční "POPOCHITA"/"BOCHITĚ"/"DEDENJI"/
 * TRAUMEREI→"traumatizující"/LIGHT BEARER→"lehký bobr" (validace v68, U1). LLM lane
 * měla tentýž bug opravený dřív (viz [GlossaryPlaceholders.substitute] - "nahlášeno
 * v auditu"), pro MT lanes se fix neportnul.
 *
 * ## Proč placeholdery a ne postprocess
 * GT web API neumí glosář v promptu a výstupní zkomoleninu nelze zpětně spolehlivě
 * poznat (POPOCHITA vs POCHITA vs BOCHITĚ - nekonečná variantační množina). Placeholder
 * je neprůhledný token, který MT engine nemá co překládat - garance na úrovni řetězce,
 * stejný princip jako [GlossaryPlaceholders] pro LLM lanes.
 *
 * ## Známá mez (dokumentovaná, akceptovaná)
 * Restore vloží cílový pojem vždy v nominativu - české skloňování se v MT cestě
 * nedobere. To je ale přísně lepší než stav před opravou (zkomolenina/rozpadlá věta)
 * a konzistence je pro čtenáře důležitější než gramatická dokonalost koncovek.
 */
internal object MtGlossaryPlaceholders {

    data class Entry(
        val source: String,
        val target: String,
        val placeholder: String,
    )

    /**
     * Nejdřív nejdelší termíny, aby kratší nezničily podslova delších ("Pochita" vs
     * "Pochita the Dog"). Token `__Gn__` - jednoduchý tvar, který MT engines historicky
     * přenášejí (viz produkční evidence case/space mutací v restore).
     */
    fun prepare(glossary: Map<String, String>): List<Entry> {
        if (glossary.isEmpty()) return emptyList()
        return glossary.entries
            .sortedByDescending { it.key.length }
            .mapIndexed { index, entry ->
                Entry(entry.key, entry.value, "__G${index}__")
            }
    }

    /**
     * Nahradí výskyty zdrojových pojmů placeholdery. Case-INsensitive shoda - manga
     * bubliny pojem často napíšou celý verzálkami ("POCHITA") a přesně taková bublina
     * má být chráněná stejně jako běžně psaná (stejný princip jako
     * [GlossaryPlaceholders.substitute]). Pro CJK pojmy je ignoreCase no-op (skript
     * case nemá), takže se chování pro čínštinu/japonštinu nemění.
     */
    fun substitute(text: String, entries: List<Entry>): String {
        if (entries.isEmpty()) return text
        var result = text
        for (entry in entries) {
            result = result.replace(entry.source, entry.placeholder, ignoreCase = true)
        }
        return result
    }

    /**
     * Obnoví placeholdery na cílové pojmy - tolerantní na mutace, které MT engine
     * provede: produkčně pozorované case-varianty ("__g0__") a mezery uvnitř tokenu
     * ("__G 0__", "__ G0 __"). Token s indexem mimo rozsah se nechává nedotčený
     * (konzervativní zamítnutí - radši leak surového tokenu do render gate než
     * tiše zkorumpovat text). Regex vyžaduje aspoň jedno podtržítko na obou stranách,
     * takže do přirozeného textu nezasáhne.
     */
    fun restore(text: String, entries: List<Entry>): String {
        if (entries.isEmpty()) return text
        return TOKEN_VARIANT_REGEX.replace(text) { m ->
            val entry = m.groupValues[1].toIntOrNull()?.let { entries.getOrNull(it) }
            entry?.target ?: m.value
        }
    }

    private val TOKEN_VARIANT_REGEX = Regex(
        "_+\\s*G\\s*(\\d+)\\s*_+",
        RegexOption.IGNORE_CASE,
    )
}
