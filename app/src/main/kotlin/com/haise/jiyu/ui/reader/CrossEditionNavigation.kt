package com.haise.jiyu.ui.reader

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.LogicalChapters
import com.haise.jiyu.data.repository.languageOpenRank
import com.haise.jiyu.data.repository.resolveLogicalChapter
import kotlin.math.floor

/**
 * Čistá rozhodovací logika cross-edition navigace ve čtečce (JIYU-30).
 *
 * Oddělena od [ReaderViewModel], Room i Android Contextu, aby šly všechny
 * scénáře (spec příklad A 23,25 + B 24, nedostupné mezery, bonusy x.5+,
 * díly 86.1/86.2, volume-scoped degradace, jednoediční titul, offline režim)
 * deterministicky ověřit čistými unit testy.
 *
 * Klíčové invarianty:
 * - Titul bez kanonické grupy (`editions.size <= 1`) = současné chování beze změny.
 * - Volume-scoped série (`analysis.volumeScoped == true`) = konzervativně bez
 *   cross-edition navigace: číslování se restartuje per svazek (1..N pod Volume 1
 *   i Volume 2) a bez zaručeného volume kontextu napříč zdroji je mapování podle
 *   čísla nejednoznačné.
 * - Nikdy tiše nepřeskakuje chybějící logickou kapitolu uvnitř série: pokud
 *   chybějící kapitolu nemá žádná dosažitelná edice, vrací [NavigationStep.UnavailableGap]
 *   se stavem a explicitním cílem pro volbu uživatele (přeskočit vs. zůstat).
 * - Nikdy nepřenáší read progress mezi edicemi ani nejedná nad nejistými
 *   duplicitami (JIYU-36 invariant) - jen rozhoduje, kterou existující entitu
 *   [ChapterEntity] čtečka otevře jako další.
 */

enum class NavDirection {
    NEXT,
    PREV,
}

/**
 * Katalog jedné edice v kanonické grupě tak, jak ho čtečka vidí: metadata edice
 * pro UI indikaci a její kapitoly v DESC pořadí podle `chapterNumber`, už
 * přefiltrované sdílenou jazykovou politikou čtečky (EN prefer + strict gate).
 */
data class EditionCatalog(
    val editionId: String,
    val title: String,
    val sourceId: String,
    val displayLabel: String,
    val chapters: List<ChapterEntity>,
)

/** Výsledek jednoho kroku navigace čtečky (vpřed nebo vzad). */
sealed interface NavigationStep {
    /** Běžné pokračování v aktuální edici (beze změny oproti jednoediční čtečce). */
    data class SameEdition(val chapter: ChapterEntity) : NavigationStep

    /**
     * Následující logická kapitola v aktuální edici chybí, ale existuje a je
     * dosažitelná v jiné edici téže kanonické grupy.
     */
    data class CrossEdition(
        val chapter: ChapterEntity,
        val editionId: String,
        val editionLabel: String,
        val logicalNumber: Int,
    ) : NavigationStep

    /**
     * Logická kapitola (nebo souvislý blok [missingFrom]..[missingTo]) uvnitř
     * kanonické série není dosažitelná v žádné edici (veřejně chybí všude, nebo
     * existuje jen online při offline stavu zařízení).
     *
     * Čtečka NESMÍ tiše přeskočit na [skipTarget] - vždy zobrazí stav a nechá
     * uživatele explicitně zvolit přeskočení nebo setrvání.
     */
    data class UnavailableGap(
        val missingFrom: Int,
        val missingTo: Int,
        val direction: NavDirection,
        /** Nejbližší další dosažitelná logická kapitola za mezerou pro explicitní
         *  přeskočení; null, pokud za mezerou není nic dosažitelného (např. offline). */
        val skipTarget: ChapterEntity?,
        /** Popisek cílové edice, pokud [skipTarget] patří do jiné edice než aktuální. */
        val skipEditionLabel: String?,
        /** true = kapitola existuje v jiné edici, ale zařízení je offline a kapitola
         *  není stažená (graceful degradace na nedostupnou větev). */
        val unavailableOffline: Boolean = false,
        /** Popisek edice, která kapitolu má online (pro srozumitelnou offline hlášku). */
        val offlineEditionLabel: String? = null,
    ) : NavigationStep {
        val isRange: Boolean get() = missingFrom != missingTo
    }

    /** Žádná další kapitola v aktuální ani žádné jiné edici kanonické grupy. */
    data object NoTarget : NavigationStep
}

/**
 * UI stav mezerového interstitialu (Webtoon karta na konci proudu / Pager dialog).
 */
data class GapInterstitialState(
    val anchorChapterId: String,
    val missingFrom: Int,
    val missingTo: Int,
    val direction: NavDirection,
    val skipTargetChapterId: String?,
    val skipTargetName: String?,
    val skipEditionLabel: String?,
    val unavailableOffline: Boolean = false,
    val offlineEditionLabel: String? = null,
    /** Ve webtoon proudu: uživatel zvolil „Zůstat“ - karta se zkompaktní, ale
     *  informace o chybějící kapitole zůstane jasně čitelná. */
    val stayAcknowledged: Boolean = false,
) {
    val isRange: Boolean get() = missingFrom != missingTo
}

/** Sestaví srozumitelný popisek edice pro UI (rozliší dvě edice se stejným názvem podle zdroje). */
fun formatEditionLabel(title: String, sourceDisplayName: String): String {
    val cleanTitle = title.trim()
    val cleanSource = sourceDisplayName.trim()
    if (cleanSource.isEmpty()) return cleanTitle
    if (cleanTitle.isEmpty()) return cleanSource
    return if (cleanTitle.contains(cleanSource, ignoreCase = true)) {
        cleanTitle
    } else {
        "$cleanTitle ($cleanSource)"
    }
}

/** Je kapitola fyzicky stažená a připravená k offline čtení? */
fun isChapterDownloaded(chapter: ChapterEntity): Boolean =
    chapter.downloadStatus == DownloadStatus.DOWNLOADED && !chapter.localPath.isNullOrBlank()

/**
 * Je kapitola v daném síťovém stavu dosažitelná jako cíl cross-edition navigace?
 * - Stažená kapitola s lokální cestou je dostupná vždy (i offline).
 * - Nevyresolvovaná ComicK katalogová kapitola nemá vlastní stránky (jen metadata),
 *   proto se jako plynulý cross-edition cíl vyřadí (přechod by skončil na wallu).
 * - Online kapitola vyžaduje aktivní síť ([isOnline]).
 */
fun isChapterReachable(chapter: ChapterEntity, isOnline: Boolean): Boolean {
    if (isChapterDownloaded(chapter)) return true
    if (chapter.sourceId == "comick" && chapter.fallbackChapterId.isNullOrBlank()) return false
    return isOnline
}

/**
 * Index sousední kapitoly o [directionStep] (-1 = další/novější, +1 = předchozí/starší)
 * v seznamu [chapters] seřazeném DESC podle `chapterNumber`.
 *
 * Sdílená čistá implementace dřívější `ReaderViewModel.adjacentChapterIndex`:
 * - přeskakuje duplicitní řádky téhož nenulového čísla (různé scanlační skupiny),
 * - u cílového čísla preferuje stejnou scanlační skupinu jako výchozí kapitola,
 * - při [unreadOnly] přeskakuje celá čísla, jejichž některá verze je už přečtená
 *   (včetně [sessionReadIds] dočtených během aktuální relace),
 * - číslo 0 (nečíslovaná kapitola) se nededuplikuje.
 */
fun adjacentChapterInList(
    chapters: List<ChapterEntity>,
    fromIdx: Int,
    directionStep: Int,
    unreadOnly: Boolean,
    sessionReadIds: Set<String> = emptySet(),
): Int {
    if (fromIdx !in chapters.indices) return -1
    val from = chapters[fromIdx]
    val fromGroup = from.scanlationGroup?.trim()?.lowercase()?.ifBlank { null }
    fun sameGroup(i: Int) = fromGroup != null &&
        chapters[i].scanlationGroup?.trim()?.lowercase() == fromGroup
    fun isRead(ch: ChapterEntity) = ch.read || ch.id in sessionReadIds

    var i = fromIdx + directionStep
    if (from.chapterNumber != 0f) {
        while (i in chapters.indices && chapters[i].chapterNumber == from.chapterNumber) {
            i += directionStep
        }
    }
    while (i in chapters.indices) {
        val num = chapters[i].chapterNumber
        var end = i
        if (num != 0f) {
            while (end + directionStep in chapters.indices &&
                chapters[end + directionStep].chapterNumber == num
            ) {
                end += directionStep
            }
        }
        val block = minOf(i, end)..maxOf(i, end)
        val pick = block.firstOrNull(::sameGroup) ?: i
        if (!unreadOnly) return pick
        if (block.none { isRead(chapters[it]) }) return pick
        i = end + directionStep
    }
    return -1
}

/**
 * Čistá rozhodovací funkce pro jeden krok navigace čtečky (JIYU-30).
 *
 * @param currentChapter právě otevřená (nebo koncová segmentová) kapitola
 * @param direction směr pohybu ([NavDirection.NEXT] / [NavDirection.PREV])
 * @param localAdjacent strukturální soused v aktuální edici (`unreadOnly = false`)
 * @param analysis výstup [LogicalChapters.analyze] nad kanonickou grupou (null = jednoediční)
 * @param editions mapa edic kanonické grupy podle `editionId`
 * @param isOnline zda má zařízení síťové připojení (řídí dostupnost nestažených cross-edition kapitol)
 * @param preferredEditionId „domovská“ edice, ve které uživatel čtečku otevřel - při návratu
 *   z dočasného cross-edition můstku má přednost před ostatními rovnocennými edicemi
 * @param excludedChapterIds ID kapitol, které už selhaly (např. při síťovém výpadku) a nemají se zkoušet znovu
 */
fun resolveNavigationStep(
    currentChapter: ChapterEntity,
    direction: NavDirection,
    localAdjacent: ChapterEntity?,
    analysis: LogicalChapters.Analysis?,
    editions: Map<String, EditionCatalog>,
    isOnline: Boolean,
    preferredEditionId: String? = null,
    excludedChapterIds: Set<String> = emptySet(),
): NavigationStep {
    fun sameOrNone(): NavigationStep =
        if (localAdjacent != null) NavigationStep.SameEdition(localAdjacent) else NavigationStep.NoTarget

    // 1) Titul bez kanonické grupy (1 edice) nebo bez analýzy = současné chování beze změny.
    // 2) Volume-scoped série: čísla se restartují per svazek (1..N pod Volume 1 i Volume 2);
    //    bez zaručeného volume kontextu napříč zdroji je cross-edition mapování nejednoznačné,
    //    proto konzervativně degradujeme na jednoediční navigaci.
    if (analysis == null || editions.size <= 1 || analysis.volumeScoped) {
        return sameOrNone()
    }

    // Nečíslované kapitoly / prology (< 1) se mezerologiky neúčastní.
    if (currentChapter.chapterNumber < 1f) {
        return sameOrNone()
    }

    val minCanonical = analysis.coverage.firstOrNull()?.logicalNumber ?: return sameOrNone()
    val maxCanonical = analysis.coverage.lastOrNull()?.logicalNumber ?: return sameOrNone()
    val coverageByLogical = analysis.coverage.associateBy { it.logicalNumber }

    val currentLogical = floor(currentChapter.chapterNumber).toInt()
    val currentEditionId = currentChapter.mangaId

    // Krok uvnitř TÉŽE logické kapitoly v aktuální edici (např. 86.1 -> 86.2,
    // 23 -> 23.5, nebo zpět 86.2 -> 86.1 / 23.5 -> 23) nepřeskakuje žádnou logickou kapitolu.
    if (localAdjacent != null &&
        localAdjacent.chapterNumber >= 1f &&
        floor(localAdjacent.chapterNumber).toInt() == currentLogical
    ) {
        return NavigationStep.SameEdition(localAdjacent)
    }

    // Očekávaná následující logická kapitola ve směru čtení.
    // Speciál pro bonus (x.5+) při cestě ZPĚT: 23.5 leží ZA logickou 23, takže
    // před přesunem na 22 je třeba projít logickou 23.
    val expectedLogical = when (direction) {
        NavDirection.NEXT -> currentLogical + 1
        NavDirection.PREV ->
            if (LogicalChapters.isBonusChapterNumber(currentChapter.chapterNumber)) currentLogical
            else currentLogical - 1
    }

    // Aktuální edice má očekávanou logickou kapitolu přímo jako další řádek -> žádná mezera.
    if (localAdjacent != null && localAdjacent.chapterNumber >= 1f) {
        val adjLogical = floor(localAdjacent.chapterNumber).toInt()
        val matchesExpected = when (direction) {
            // Dopředu: bonus x.5+ NEPOKRÝVÁ logickou x (23 -> 24.5 by přeskočilo logickou 24!).
            NavDirection.NEXT -> adjLogical == expectedLogical &&
                LogicalChapters.coversLogicalChapter(localAdjacent.chapterNumber)
            // Zpět: z 25 do 24.5 leží bonus 24.5 mezi 25 a 24, takže 24 ještě nepřeskakuje
            // (hned další krok PREV z 24.5 pak ověří expectedLogical = 24).
            NavDirection.PREV -> adjLogical == expectedLogical && (
                LogicalChapters.coversLogicalChapter(localAdjacent.chapterNumber) ||
                    (!LogicalChapters.isBonusChapterNumber(currentChapter.chapterNumber) &&
                        LogicalChapters.isBonusChapterNumber(localAdjacent.chapterNumber))
                )
        }
        if (matchesExpected) {
            return NavigationStep.SameEdition(localAdjacent)
        }
    }

    // Za koncem / před začátkem celé kanonické série nikdy nevymýšlíme mezery.
    if (direction == NavDirection.NEXT && expectedLogical > maxCanonical) {
        return sameOrNone()
    }
    if (direction == NavDirection.PREV && expectedLogical < minCanonical) {
        return sameOrNone()
    }

    // Očekávaná logická kapitola je UVNITŘ kanonického rozsahu a v aktuální edici chybí.
    val fillResult = resolveLogicalAcrossEditions(
        logicalNumber = expectedLogical,
        direction = direction,
        coverageByLogical = coverageByLogical,
        editions = editions,
        excludeEditionId = currentEditionId,
        currentEditionId = currentEditionId,
        preferredEditionId = preferredEditionId,
        preferredScanlationGroup = currentChapter.scanlationGroup,
        isOnline = isOnline,
        excludedChapterIds = excludedChapterIds,
    )
    if (fillResult.bestReachable != null) {
        val (catalog, chapter) = fillResult.bestReachable
        return NavigationStep.CrossEdition(
            chapter = chapter,
            editionId = catalog.editionId,
            editionLabel = catalog.displayLabel,
            logicalNumber = expectedLogical,
        )
    }

    // Očekávaná logická kapitola není dosažitelná nikde -> NIKDY nesilent-skip!
    // Zjistíme souvislý nedostupný rozsah a nejbližší další dosažitelnou logickou kapitolu
    // pro explicitní volbu uživatele.
    val stepDelta = if (direction == NavDirection.NEXT) 1 else -1
    var cursor = expectedLogical
    var skipCandidate: Pair<EditionCatalog, ChapterEntity>? = null
    while (cursor in minCanonical..maxCanonical) {
        if (cursor != expectedLogical) {
            val found = resolveLogicalAcrossEditions(
                logicalNumber = cursor,
                direction = direction,
                coverageByLogical = coverageByLogical,
                editions = editions,
                excludeEditionId = null, // skip cíl smí být v aktuální i jiné edici
                currentEditionId = currentEditionId,
                preferredEditionId = preferredEditionId,
                preferredScanlationGroup = currentChapter.scanlationGroup,
                isOnline = isOnline,
                excludedChapterIds = excludedChapterIds,
            ).bestReachable
            if (found != null) {
                skipCandidate = found
                break
            }
        }
        cursor += stepDelta
    }

    val lastMissing = if (skipCandidate != null) cursor - stepDelta else {
        if (direction == NavDirection.NEXT) maxCanonical else minCanonical
    }
    val missingFrom = minOf(expectedLogical, lastMissing)
    val missingTo = maxOf(expectedLogical, lastMissing)

    val skipTarget = skipCandidate?.second
    val skipEditionLabel = skipCandidate?.first
        ?.takeIf { it.editionId != currentEditionId }
        ?.displayLabel

    return NavigationStep.UnavailableGap(
        missingFrom = missingFrom,
        missingTo = missingTo,
        direction = direction,
        skipTarget = skipTarget,
        skipEditionLabel = skipEditionLabel,
        unavailableOffline = fillResult.offlineBlockedEditionLabel != null,
        offlineEditionLabel = fillResult.offlineBlockedEditionLabel,
    )
}

/**
 * Varianta [resolveNavigationStep] respektující nastavení „Přeskočit přečtené kapitoly“
 * ([unreadOnly]).
 *
 * Prochází logickou sekvenci krok po kroku: přečtené kapitoly přeskočí i napříč edicemi,
 * ale NIKDY tiše nepřeskočí [NavigationStep.UnavailableGap] (u mezery se zastaví a vrátí
 * ji uživateli). Pokud jsou všechny zbývající kapitoly už přečtené, degraduje zpět na
 * bezprostřední krok (`unreadOnly = false`) stejně jako původní `navigateNext`/`navigatePrev`.
 */
fun resolveNavigationWithSkipRead(
    currentChapter: ChapterEntity,
    direction: NavDirection,
    analysis: LogicalChapters.Analysis?,
    editions: Map<String, EditionCatalog>,
    currentEditionChapters: List<ChapterEntity>,
    isOnline: Boolean,
    unreadOnly: Boolean,
    preferredEditionId: String? = null,
    sessionReadIds: Set<String> = emptySet(),
    excludedChapterIds: Set<String> = emptySet(),
): NavigationStep {
    val directionStep = if (direction == NavDirection.NEXT) -1 else +1

    fun localAdjFor(chapter: ChapterEntity, onlyUnread: Boolean): ChapterEntity? {
        val list = editions[chapter.mangaId]?.chapters
            ?: if (chapter.mangaId == currentChapter.mangaId) currentEditionChapters else return null
        val idx = list.indexOfFirst { it.id == chapter.id }
        if (idx < 0) return null
        val targetIdx = adjacentChapterInList(list, idx, directionStep, onlyUnread, sessionReadIds)
        return list.getOrNull(targetIdx)
    }

    // Jednoediční / volume-scoped / bez analýzy: přesná shoda s původní logikou ReaderViewModelu.
    if (analysis == null || editions.size <= 1 || analysis.volumeScoped) {
        val pick = if (unreadOnly) {
            localAdjFor(currentChapter, onlyUnread = true) ?: localAdjFor(currentChapter, onlyUnread = false)
        } else {
            localAdjFor(currentChapter, onlyUnread = false)
        }
        return if (pick != null) NavigationStep.SameEdition(pick) else NavigationStep.NoTarget
    }

    val immediate = resolveNavigationStep(
        currentChapter = currentChapter,
        direction = direction,
        localAdjacent = localAdjFor(currentChapter, onlyUnread = false),
        analysis = analysis,
        editions = editions,
        isOnline = isOnline,
        preferredEditionId = preferredEditionId,
        excludedChapterIds = excludedChapterIds,
    )
    if (!unreadOnly) return immediate

    fun isChapterConsideredRead(ch: ChapterEntity): Boolean {
        if (ch.read || ch.id in sessionReadIds) return true
        if (ch.chapterNumber == 0f) return false
        val list = editions[ch.mangaId]?.chapters ?: return false
        return list.any { it.chapterNumber == ch.chapterNumber && (it.read || it.id in sessionReadIds) }
    }

    val maxSteps = editions.values.sumOf { it.chapters.size }.coerceIn(1, 2_000)
    val visited = HashSet<String>().apply { add(currentChapter.id) }
    var step = immediate
    var guard = 0
    while (guard++ < maxSteps) {
        val candidate = when (step) {
            is NavigationStep.SameEdition -> step.chapter
            is NavigationStep.CrossEdition -> step.chapter
            is NavigationStep.UnavailableGap -> return step
            NavigationStep.NoTarget -> return immediate
        }
        if (!isChapterConsideredRead(candidate)) {
            return if (step is NavigationStep.CrossEdition && step.editionId == currentChapter.mangaId) {
                NavigationStep.SameEdition(step.chapter)
            } else {
                step
            }
        }
        if (!visited.add(candidate.id)) return immediate
        step = resolveNavigationStep(
            currentChapter = candidate,
            direction = direction,
            localAdjacent = localAdjFor(candidate, onlyUnread = false),
            analysis = analysis,
            editions = editions,
            isOnline = isOnline,
            preferredEditionId = preferredEditionId,
            excludedChapterIds = excludedChapterIds,
        )
    }
    return immediate
}

private data class EditionFillLookup(
    val bestReachable: Pair<EditionCatalog, ChapterEntity>?,
    val offlineBlockedEditionLabel: String?,
)

/**
 * Vybere nejlepší edici a kapitolu pokrývající [logicalNumber].
 *
 * Deterministické pořadí preference dosažitelných kandidátů:
 * 1. Aktuální edice (pokud není vyloučená - tj. při hledání skip cíle za mezerou)
 * 2. Stažená kapitola před online
 * 3. Celočíselná kapitola před desetinným dílem (x.1–x.4)
 * 4. Jazykový rank (EN < neznámý < ostatní)
 * 5. Domovská edice ([preferredEditionId]) - přirozený návrat po dočasném můstku
 * 6. Stabilní tie-break podle `editionId`
 */
private fun resolveLogicalAcrossEditions(
    logicalNumber: Int,
    direction: NavDirection,
    coverageByLogical: Map<Int, LogicalChapters.Coverage>,
    editions: Map<String, EditionCatalog>,
    excludeEditionId: String?,
    currentEditionId: String,
    preferredEditionId: String?,
    preferredScanlationGroup: String?,
    isOnline: Boolean,
    excludedChapterIds: Set<String>,
): EditionFillLookup {
    val cov = coverageByLogical[logicalNumber] ?: return EditionFillLookup(null, null)
    val preferHighestPart = direction == NavDirection.PREV

    val reachable = mutableListOf<Pair<EditionCatalog, ChapterEntity>>()
    val offlineBlocked = mutableListOf<Pair<EditionCatalog, ChapterEntity>>()

    for (edId in cov.editionIds) {
        if (edId == excludeEditionId) continue
        val catalog = editions[edId] ?: continue
        val availableChapters = if (excludedChapterIds.isEmpty()) {
            catalog.chapters
        } else {
            catalog.chapters.filter { it.id !in excludedChapterIds }
        }
        val reachableChapters = availableChapters.filter { isChapterReachable(it, isOnline) }
        val resolvedReachable = resolveLogicalChapter(
            chapters = reachableChapters,
            logicalNumber = logicalNumber,
            preferHighestPart = preferHighestPart,
            preferredScanlationGroup = preferredScanlationGroup,
            preferDownloaded = true,
        )
        if (resolvedReachable != null) {
            reachable += catalog to resolvedReachable
        } else if (!isOnline) {
            val offlineCandidate = resolveLogicalChapter(
                chapters = availableChapters.filter {
                    it.sourceId != "comick" || !it.fallbackChapterId.isNullOrBlank()
                },
                logicalNumber = logicalNumber,
                preferHighestPart = preferHighestPart,
                preferredScanlationGroup = preferredScanlationGroup,
            )
            if (offlineCandidate != null) {
                offlineBlocked += catalog to offlineCandidate
            }
        }
    }

    val comparator = compareBy<Pair<EditionCatalog, ChapterEntity>>(
        { (cat, _) -> if (cat.editionId == currentEditionId) 0 else 1 },
        { (_, ch) -> if (isChapterDownloaded(ch)) 0 else 1 },
        { (_, ch) -> if (LogicalChapters.isExactLogicalNumber(ch.chapterNumber)) 0 else 1 },
        { (_, ch) -> languageOpenRank(ch.language) },
        { (cat, _) -> if (preferredEditionId != null && cat.editionId == preferredEditionId) 0 else 1 },
        { (cat, _) -> cat.editionId },
    )

    val best = reachable.minWithOrNull(comparator)
    val blockedLabel = if (best == null) {
        offlineBlocked.minWithOrNull(comparator)?.first?.displayLabel
    } else null

    return EditionFillLookup(bestReachable = best, offlineBlockedEditionLabel = blockedLabel)
}
