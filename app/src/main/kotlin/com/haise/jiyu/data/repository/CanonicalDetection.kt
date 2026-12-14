package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.util.normalizeMangaTitle

/**
 * Detekce kanonických grup (JIYU-33) - vice-signálové rozpoznávání aliasů.
 *
 * Cisty, deterministicke testovatelny modul. Vstupem zaznamy knihovny, vystupem
 * kandidatske grupy s evidenci a mirou jistoty. NEROZHODUJE o slouceni - to je
 * vzdy na uzivateli (JIYU-34 zakazuje auto-merge).
 *
 * Signály (sestupne podle sily):
 *  1. HARD LINK - shoda stabilniho externiho katalogoveho ID (MAL/Kitsu/MangaUpdates).
 *     Prakticky jisty dukaz tehoz dila.
 *  2. ALT-TITLE crosslink - normalizovany primarni nazev jednoho zaznamu je v
 *     alternativnich nazvech druheho (+ tvurce souhlasi, pokud je znam).
 *  3. EXACT TITLE - shoda normalizovaneho primarniho nazvu + tvurce souhlasi.
 *     Bez tvurce jen LIKELY - stejnojmenna dila existuji (dva "Demon Devourer").
 *
 * Guardy proti false-positive (rozlisuji pokracovani/remake/spin-off/adaptaci):
 *  - contentType NOVEL vs MANGA/COMIC u stejneho nazvu = novelova adaptace, NElze
 *    grupovat - vylouceno uplne.
 *  - rok vydani vzdaleny o 3+ roky pri presne shode nazvu = pravdepodobne remake nebo
 *    stejnojmenne dilo - degraduje CERTAIN na UNCERTAIN s evidenci.
 *  - tvurci se zretelne lisi (oba znami, ruzni) = stejnojmenne dilo - UNCERTAIN.
 *  - NIKDY negrupujeme podle substring containment nazvu - "Solo Leveling" vs
 *    "Solo Leveling: Ragnarok" je spin-off, ne duplicit.
 */
object CanonicalDetection {

    enum class Confidence { CERTAIN, LIKELY, UNCERTAIN }

    data class Candidate(
        val members: List<MangaEntity>,
        val confidence: Confidence,
        /** lidsky citelne dukazy (cs) - zobrazi se v dry-run vyhledu pred potvrzenim. */
        val evidence: List<String>,
    )

    private fun externalIds(m: MangaEntity): Map<String, String> = buildMap {
        m.malId?.let { put("MAL", it.toString()) }
        m.kitsuId?.let { put("Kitsu", it.toString()) }
        m.mangaUpdatesId?.let { put("MangaUpdates", it.toString()) }
    }

    private fun creator(m: MangaEntity): String =
        normalizeMangaTitle(m.author?.takeIf { it.isNotBlank() } ?: m.artist ?: "")

    private fun altTitles(m: MangaEntity): List<String> =
        deserializeAltTitles(m.alternateTitles)

    private val NOVEL_TYPES = setOf("NOVEL")
    private fun isNovel(m: MangaEntity) = m.contentType.uppercase() in NOVEL_TYPES

    /**
     * Union-find grupovani nad zaznamy. Vstupem libovolna mnozina zaznamu (typicky
     * knihovna), vystupem jen grupy 2+ s alespon jednim dukaznim signalem.
     */
    fun detectGroups(library: List<MangaEntity>): List<Candidate> {
        // 1) hard-link grupy: klic = externi id
        val hardGroups = mutableMapOf<Pair<String, String>, MutableList<MangaEntity>>()
        for (m in library) {
            for ((kind, id) in externalIds(m)) {
                hardGroups.getOrPut(kind to id) { mutableListOf() }.add(m)
            }
        }

        // union-find nad indexy zaznamu
        val parent = library.indices.toMutableList()
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }
            return r
        }
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        val indexOf = library.mapIndexed { i, m -> m.id to i }.toMap()

        // evidence accumulator per dvojice
        val evidenceMap = mutableMapOf<Int, MutableList<String>>()

        fun addEvidence(m1: MangaEntity, m2: MangaEntity, text: String) {
            val root = indexOf[m1.id]?.let { find(it) } ?: return
            evidenceMap.getOrPut(root) { mutableListOf() }.add(text)
        }

        // hard link union
        for ((kind, id) in hardGroups.keys) {
            val members = hardGroups[kind to id]!!
            if (members.size > 1) {
                for (i in 1 until members.size) {
                    union(indexOf.getValue(members[0].id), indexOf.getValue(members[i].id))
                    addEvidence(members[0], members[i], "stejné $kind ID $id")
                }
            }
        }

        // 2) novela-adaptace vylouceni: zapamatat pary novel x non-novel, ktere se
        // nesmi sloucit ani pri shode nazvu. Pro jednoduchost: titulni grupy stavime
        // jen vramci stejne "novelovosti".
        // 3) nazvove signaly - grupovani podle normalizovaneho primarniho nazvu + alt crosslink
        val byNormTitle = library.groupBy { normalizeMangaTitle(it.title) }

        // alt-title index: normalizovany alt nazev -> zaznamy
        val altIndex = mutableMapOf<String, MutableList<MangaEntity>>()
        for (m in library) {
            for (alt in altTitles(m)) {
                val key = normalizeMangaTitle(alt)
                if (key.isNotBlank()) altIndex.getOrPut(key) { mutableListOf() }.add(m)
            }
        }

        // exact-title union (jen v ramci stejne novelovosti) S creator-splittingem:
        // stejnojmenne serie ruznych autoru NEJSOU duplicit (dva "Demon Devourer" na
        // ComicK - produkcni nahlaska). Hard-link/alt-crosslink signaly tvurce prebiji
        // (spatne prepsana metadata jsou castejsi nez skutecna kolize).
        fun creatorCompatibleSubgroups(members: List<MangaEntity>): List<List<MangaEntity>> {
            val byCreator = members.groupBy { creator(it) }
            val known = byCreator.filterKeys { it.isNotBlank() }
            if (known.size <= 1) return listOf(members)
            val largest = known.values.maxBy { it.size }
            return known.map { (_, v) -> if (v === largest) v + byCreator[""].orEmpty() else v }
        }

        for ((norm, members) in byNormTitle) {
            if (norm.isBlank() || members.size < 2) continue
            val compatible = members.groupBy { isNovel(it) }
            for ((_, sameType) in compatible) {
                if (sameType.size < 2) continue
                for (group in creatorCompatibleSubgroups(sameType)) {
                    if (group.size < 2) continue
                    for (i in 1 until group.size) {
                        val before = find(indexOf.getValue(group[0].id)) != find(indexOf.getValue(group[i].id))
                        union(indexOf.getValue(group[0].id), indexOf.getValue(group[i].id))
                        if (before) addEvidence(group[0], group[i], "stejný název")
                    }
                }
            }
        }

        // alt-title crosslink union: primarni nazev jednoho = alt druheho. Tvurce
        // konflikt NEblokuje (alt nazev je silny signal), jen degraduje confidence.
        for (m in library) {
            val norm = normalizeMangaTitle(m.title)
            val cross = altIndex[norm].orEmpty().filter { it.id != m.id && isNovel(it) == isNovel(m) }
            for (other in cross) {
                val before = find(indexOf.getValue(m.id)) != find(indexOf.getValue(other.id))
                union(indexOf.getValue(m.id), indexOf.getValue(other.id))
                if (before) addEvidence(m, other, "název jednoho je alternativním názvem druhého")
            }
        }

        // 4) sestavit grupy a ohodnotit
        val groups = library.indices.groupBy { find(it) }.values
            .map { idx -> idx.map { library[it] } }
            .filter { it.size > 1 }

        return groups.map { members ->
            val evidence = mutableListOf<String>()
            // sesbírat evidence od korenoveho zaznamu
            val root = find(indexOf.getValue(members[0].id))
            evidenceMap[root]?.let { evidence.addAll(it) }
            // dedup evidence textu
            val ev = evidence.distinct().ifEmpty { listOf("shodné signály identity") }

            val sorted = members.sortedBy { it.sourceId }
            Candidate(sorted, confidence(members), ev + guardNotes(members))
        }
            // confidence UNCERTAIN grupy bez tvrdeho dukazu a s konfliktem tvurce
            // porad reportujeme - uzivatel rozhodne (dry-run ukazuje evidenci).
            .sortedBy { it.members.first().title }
    }

    /** Poznamky guardu - proc muze byt grupa spatne (remake, stejnojmenne dilo, novela). */
    private fun guardNotes(members: List<MangaEntity>): List<String> {
        val notes = mutableListOf<String>()
        val years = members.mapNotNull { it.year }.distinct()
        if (years.size > 1 && years.max() - years.min() >= 3) {
            notes.add("roky vydání se liší (${years.sorted().joinToString("/")}) - možný remake nebo stejnojmené dílo")
        }
        val creators = members.map { creator(it) }.filter { it.isNotBlank() }.distinct()
        if (creators.size > 1) {
            notes.add("tvůrci se liší - možná stejnojmená díla různých autorů")
        }
        val types = members.map { it.contentType.uppercase() }.distinct()
        if (types.size > 1) notes.add("liší se typ obsahu (${types.joinToString("/")})")
        return notes
    }

    private fun confidence(members: List<MangaEntity>): Confidence {
        // CERTAIN: sdili externi id, nebo alt-crosslink bez guard konfliktu
        val sharedExternal = members.flatMap { externalIds(it).entries }
            .groupBy({ it.key to it.value }, { 1 }).any { it.value.size > 1 }
        val creators = members.map { creator(it) }.filter { it.isNotBlank() }.distinct()
        val creatorConflict = creators.size > 1
        val years = members.mapNotNull { it.year }.distinct()
        val yearGap = years.size > 1 && years.max() - years.min() >= 3

        return when {
            sharedExternal && !creatorConflict && !yearGap -> Confidence.CERTAIN
            creatorConflict || yearGap -> Confidence.UNCERTAIN
            else -> Confidence.LIKELY
        }
    }
}
