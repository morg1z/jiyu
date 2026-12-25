package com.haise.jiyu.data.repository

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import java.math.BigDecimal
import java.util.Locale

/**
 * Vybere nejjistějšího kandidáta pro "tohle je stejný titul, jen na nové URL" - viz
 * [MangaRepository.recoverMangaLink]. Radši žádnou shodu než špatnou: pokud je přesných
 * shod (case-insensitive) víc, nebo není žádná přesná a kandidátů je víc než 1, appka se
 * vzdá (vrátí null).
 */
fun findBestTitleMatch(candidates: List<SManga>, originalTitle: String): SManga? {
    val exact = candidates.filter { it.title.equals(originalTitle, ignoreCase = true) }
    return when {
        exact.size == 1 -> exact.first()
        exact.isEmpty() && candidates.size == 1 -> candidates.single()
        else -> null
    }
}

data class ChapterMigrationPlan(
    val relink: List<Pair<ChapterEntity, SChapter>>,
    val newOnly: List<SChapter>,
)

/**
 * Napáruje STARÉ (uložené) a NOVÉ (čerstvě stažené ze zdroje) kapitoly podle klíče
 * `(volume?, chapterNumber, language?)` - viz [MangaRepository.recoverMangaLink] a
 * [MangaRepository.relinkMangaToSource].
 *
 * Bezpečnost proti ztrátě dat (audit SRC-09):
 * - Pokud [newChapters] obsahuje opakovaná čísla kapitol (např. restart číslování po svazcích
 *   nebo vícejazyčný zdroj), musí být každá duplicita jednoznačně odlišena svazkem (`volume`)
 *   nebo jazykem (`language`).
 * - Pokud rozlišení chybí (např. regrese parseru, která všem kapitolám vrátí `0f`, nebo dva
 *   stejné řádky bez svazku/jazyka), vrátí prázdný plán a migrace se neprovede — žádná migrace
 *   je bezpečnější než zahození většiny kapitol nebo prohození čtecího postupu mezi svazky.
 */
fun planChapterMigration(oldChapters: List<ChapterEntity>, newChapters: List<SChapter>): ChapterMigrationPlan {
    if (newChapters.isEmpty()) return ChapterMigrationPlan(emptyList(), emptyList())

    // Parovani podle zaokrouhleneho klice (tisicina), NE presne Float rovnosti - `chapterNumber`
    // muze do appky prijit dvema ruznymi cestami (String->Float regex parsing ze zivych zdroju,
    // vs. Double->Float konverze pri Tachiyomi/JSON zaloha importu), ktere se u binarne
    // nepresnych desetinnych cisel (napr. 1.005) mohou zaokrouhlit jinak.
    val newByNumber = newChapters.groupBy { chapterMatchKey(it.chapterNumber) }

    // 1) Kontrola jednoznačnosti [newChapters]: opakující se číslo musí mít disambiguátor.
    for ((_, group) in newByNumber) {
        if (group.size <= 1) continue
        val langs = group.map { normalizeMigrationLanguage(it.language) }
        val distinctLangs = langs.distinct()
        // Pokud skupina míchá více jazyků, žádný řádek nesmí mít neznámý (null) jazyk.
        if (distinctLangs.size > 1 && distinctLangs.any { it == null }) {
            return ChapterMigrationPlan(emptyList(), emptyList())
        }
        // V rámci stejného (číslo, jazyk) se číslo smí opakovat jen s neprázdným unikátním svazkem.
        val byLang = group.groupBy { normalizeMigrationLanguage(it.language) }
        for ((_, langGroup) in byLang) {
            if (langGroup.size <= 1) continue
            val vols = langGroup.map { normalizeMigrationVolume(it.volume) }
            if (vols.any { it == null } || vols.distinct().size != langGroup.size) {
                return ChapterMigrationPlan(emptyList(), emptyList())
            }
        }
    }

    val oldByNumber = oldChapters.groupBy { chapterMatchKey(it.chapterNumber) }
    val usedOldIds = HashSet<String>(oldChapters.size)
    val relink = mutableListOf<Pair<ChapterEntity, SChapter>>()
    val newOnly = mutableListOf<SChapter>()

    for (newCh in newChapters) {
        val numberKey = chapterMatchKey(newCh.chapterNumber)
        val newSiblings = newByNumber[numberKey].orEmpty()
        val newVol = normalizeMigrationVolume(newCh.volume)
        val newLang = normalizeMigrationLanguage(newCh.language)
        val disambigByVol = newSiblings.size > 1 &&
            newSiblings.map { normalizeMigrationVolume(it.volume) }.distinct().size > 1
        val disambigByLang = newSiblings.size > 1 &&
            newSiblings.map { normalizeMigrationLanguage(it.language) }.distinct().size > 1

        val candidates = oldByNumber[numberKey].orEmpty().filter { old ->
            if (old.id in usedOldIds) return@filter false
            val oldVol = normalizeMigrationVolume(old.volume)
            val oldLang = normalizeMigrationLanguage(old.language)
            val volOk = when {
                disambigByVol -> oldVol != null && oldVol == newVol
                oldVol != null && newVol != null -> oldVol == newVol
                else -> true
            }
            val langOk = when {
                disambigByLang -> oldLang != null && oldLang == newLang
                oldLang != null && newLang != null -> oldLang == newLang
                else -> true
            }
            volOk && langOk
        }

        // Pokud má starý titul víc různých svazků stejného čísla a nový řádek svazek nese `null`,
        // nelze bezpečně určit, kterému svazku patří postup — raději nepropojovat.
        val distinctOldVols = candidates.mapNotNull { normalizeMigrationVolume(it.volume) }.distinct()
        val matched = when {
            candidates.isEmpty() -> null
            newVol == null && distinctOldVols.size > 1 -> null
            // Dvě bezčíselné (0f) staré kapitoly bez disambiguátoru nesmíme naslepo přiřadit.
            numberKey == 0 && newVol == null && newLang == null && candidates.size > 1 -> null
            else -> {
                // Preferujeme přesnou shodu (volume+language), pak EN řádek (audit #39), jinak první.
                candidates.firstOrNull {
                    normalizeMigrationVolume(it.volume) == newVol &&
                        normalizeMigrationLanguage(it.language) == newLang
                } ?: candidates.firstOrNull { it.isEnglishChapter() }
                    ?: candidates.first()
            }
        }

        if (matched != null) {
            usedOldIds.add(matched.id)
            relink.add(matched to newCh)
        } else {
            newOnly.add(newCh)
        }
    }
    return ChapterMigrationPlan(relink, newOnly)
}

private val VOLUME_PREFIX_REGEX = Regex("""^(?:volume|vol\.?|v\.?)\s*(\d.*)$""", RegexOption.IGNORE_CASE)
private val PURE_NUMBER_REGEX = Regex("""^\d+(?:\.\d+)?$""")

internal fun normalizeMigrationVolume(volume: String?): String? {
    val trimmed = volume?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val stripped = VOLUME_PREFIX_REGEX.matchEntire(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed
    if (PURE_NUMBER_REGEX.matches(stripped)) {
        return try {
            BigDecimal(stripped).stripTrailingZeros().toPlainString()
        } catch (_: NumberFormatException) {
            stripped.lowercase(Locale.ROOT)
        }
    }
    return stripped.lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")
}

internal fun normalizeMigrationLanguage(language: String?): String? =
    language?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

/** Tolerance na tisicinu - vstrebe zaokrouhlovaci sum mezi Double->Float a String->Float cestami, ale porad rozlisi opravdu ruzne kapitoly (1.1 vs 1.2). */
internal fun chapterMatchKey(chapterNumber: Float): Int = Math.round(chapterNumber * 1000f)
