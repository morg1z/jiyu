package com.haise.jiyu.ui.reader

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.repository.LogicalChapters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit testy čisté rozhodovací logiky cross-edition navigace ve čtečce (JIYU-30).
 *
 * Pokrývá spec příklad (A 23,25; B 24 oběma směry), nedostupné mezery (jedno- i
 * vícekapitolové, bez tichého přeskočení), bonusy x.5+, desetinné díly 86.1/86.2,
 * volume-scoped degradaci, jednoediční titul, offline režim, jazykovou politiku,
 * ComicK katalog, preferenci domovské edice a skipReadChapters.
 */
class CrossEditionNavigationTest {

    private fun ch(
        number: Float,
        editionId: String = "A",
        id: String = "$editionId-$number",
        sourceId: String = "src-$editionId",
        volume: String? = null,
        language: String? = "en",
        scanlator: String? = null,
        read: Boolean = false,
        downloaded: Boolean = false,
        fallbackChapterId: String? = null,
    ) = ChapterEntity(
        id = id,
        mangaId = editionId,
        sourceId = sourceId,
        url = "/$id",
        name = "Chapter $number",
        chapterNumber = number,
        dateUpload = 0L,
        volume = volume,
        language = language,
        scanlationGroup = scanlator,
        read = read,
        downloadStatus = if (downloaded) DownloadStatus.DOWNLOADED else DownloadStatus.NOT_DOWNLOADED,
        localPath = if (downloaded) "/files/downloads/$id" else null,
        fallbackChapterId = fallbackChapterId,
    )

    private fun catalog(
        editionId: String,
        chapters: List<ChapterEntity>,
        title: String = "Edition $editionId",
        sourceId: String = "src-$editionId",
    ) = EditionCatalog(
        editionId = editionId,
        title = title,
        sourceId = sourceId,
        displayLabel = title,
        chapters = chapters.sortedByDescending { it.chapterNumber },
    )

    private fun analyze(vararg catalogs: EditionCatalog): LogicalChapters.Analysis =
        LogicalChapters.analyze(
            catalogs.flatMap { cat ->
                cat.chapters.map {
                    LogicalChapters.ChapterFact(
                        number = it.chapterNumber,
                        volume = it.volume,
                        scanlator = it.scanlationGroup,
                        name = it.name,
                        editionId = cat.editionId,
                    )
                }
            },
        )

    private fun stepFrom(
        current: ChapterEntity,
        direction: NavDirection,
        vararg catalogs: EditionCatalog,
        analysis: LogicalChapters.Analysis? = analyze(*catalogs),
        isOnline: Boolean = true,
        preferredEditionId: String? = null,
        unreadOnly: Boolean = false,
        sessionReadIds: Set<String> = emptySet(),
        excludedChapterIds: Set<String> = emptySet(),
    ): NavigationStep {
        val map = catalogs.associateBy { it.editionId }
        val currentList = map[current.mangaId]?.chapters ?: emptyList()
        return resolveNavigationWithSkipRead(
            currentChapter = current,
            direction = direction,
            analysis = analysis,
            editions = map,
            currentEditionChapters = currentList,
            isOnline = isOnline,
            unreadOnly = unreadOnly,
            preferredEditionId = preferredEditionId,
            sessionReadIds = sessionReadIds,
            excludedChapterIds = excludedChapterIds,
        )
    }

    // ── Spec příklad JIYU-30: A 23,25; B 24 ──────────────────────────────────

    @Test
    fun `spec example forward - A 23 bridges to B 24 and returns to A 25`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val b24 = ch(24f, "B")
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24))

        val step1 = stepFrom(a23, NavDirection.NEXT, catA, catB, preferredEditionId = "A")
        assertTrue(step1 is NavigationStep.CrossEdition)
        step1 as NavigationStep.CrossEdition
        assertEquals(b24.id, step1.chapter.id)
        assertEquals("B", step1.editionId)
        assertEquals(24, step1.logicalNumber)

        val step2 = stepFrom(b24, NavDirection.NEXT, catA, catB, preferredEditionId = "A")
        assertTrue(step2 is NavigationStep.CrossEdition)
        step2 as NavigationStep.CrossEdition
        assertEquals(a25.id, step2.chapter.id)
        assertEquals("A", step2.editionId)
        assertEquals(25, step2.logicalNumber)

        val step3 = stepFrom(a25, NavDirection.NEXT, catA, catB, preferredEditionId = "A")
        assertEquals(NavigationStep.NoTarget, step3)
    }

    @Test
    fun `spec example backward - A 25 bridges back to B 24 and returns to A 23`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val b24 = ch(24f, "B")
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24))

        val back1 = stepFrom(a25, NavDirection.PREV, catA, catB, preferredEditionId = "A")
        assertTrue(back1 is NavigationStep.CrossEdition)
        assertEquals(b24.id, (back1 as NavigationStep.CrossEdition).chapter.id)

        val back2 = stepFrom(b24, NavDirection.PREV, catA, catB, preferredEditionId = "A")
        assertTrue(back2 is NavigationStep.CrossEdition)
        assertEquals(a23.id, (back2 as NavigationStep.CrossEdition).chapter.id)

        val back3 = stepFrom(a23, NavDirection.PREV, catA, catB, preferredEditionId = "A")
        assertEquals(NavigationStep.NoTarget, back3)
    }

    @Test
    fun `contiguous sequence in current edition stays in same edition`() {
        val a23 = ch(23f, "A")
        val a24 = ch(24f, "A")
        val b24 = ch(24f, "B")
        val catA = catalog("A", listOf(a23, a24))
        val catB = catalog("B", listOf(b24))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB)
        assertEquals(NavigationStep.SameEdition(a24), step)
    }

    // ── Nedostupná mezera (nikdy silent-skip) ────────────────────────────────

    @Test
    fun `unavailable gap in all editions returns UnavailableGap with explicit skip target`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val b20 = ch(20f, "B")
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b20))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB)
        assertTrue(step is NavigationStep.UnavailableGap)
        step as NavigationStep.UnavailableGap
        assertEquals(24, step.missingFrom)
        assertEquals(24, step.missingTo)
        assertFalse(step.isRange)
        assertFalse(step.unavailableOffline)
        assertEquals(a25.id, step.skipTarget?.id)
        assertNull("skip cíl je v aktuální edici A -> skipEditionLabel null", step.skipEditionLabel)
    }

    @Test
    fun `multi-chapter unavailable gap reports full range and next available chapter`() {
        val a23 = ch(23f, "A")
        val a26 = ch(26f, "A")
        val b20 = ch(20f, "B")
        val catA = catalog("A", listOf(a23, a26))
        val catB = catalog("B", listOf(b20))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB)
        assertTrue(step is NavigationStep.UnavailableGap)
        step as NavigationStep.UnavailableGap
        assertEquals(24, step.missingFrom)
        assertEquals(25, step.missingTo)
        assertTrue(step.isRange)
        assertEquals(a26.id, step.skipTarget?.id)
    }

    @Test
    fun `unavailable gap skip target prefers nearer chapter in another edition over farther in current`() {
        val a23 = ch(23f, "A")
        val a26 = ch(26f, "A")
        val b25 = ch(25f, "B")
        val catA = catalog("A", listOf(a23, a26))
        val catB = catalog("B", listOf(b25))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB)
        assertTrue(step is NavigationStep.UnavailableGap)
        step as NavigationStep.UnavailableGap
        assertEquals(24, step.missingFrom)
        assertEquals(24, step.missingTo)
        assertEquals("přeskočení nesmí přeskočit B:25", b25.id, step.skipTarget?.id)
        assertEquals("Edition B", step.skipEditionLabel)
    }

    @Test
    fun `unavailable gap also works symmetrically in backward direction`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val b20 = ch(20f, "B")
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b20))

        val step = stepFrom(a25, NavDirection.PREV, catA, catB)
        assertTrue(step is NavigationStep.UnavailableGap)
        step as NavigationStep.UnavailableGap
        assertEquals(24, step.missingFrom)
        assertEquals(24, step.missingTo)
        assertEquals(NavDirection.PREV, step.direction)
        assertEquals(a23.id, step.skipTarget?.id)
    }

    // ── Desetinné díly (86.1 / 86.2) ─────────────────────────────────────────

    @Test
    fun `decimal parts in current edition cover logical chapter without false cross-edition jump`() {
        val a85 = ch(85f, "A")
        val a861 = ch(86.1f, "A")
        val a862 = ch(86.2f, "A")
        val a87 = ch(87f, "A")
        val b86 = ch(86f, "B")
        val catA = catalog("A", listOf(a85, a861, a862, a87))
        val catB = catalog("B", listOf(b86))

        assertEquals(NavigationStep.SameEdition(a861), stepFrom(a85, NavDirection.NEXT, catA, catB))
        assertEquals(NavigationStep.SameEdition(a862), stepFrom(a861, NavDirection.NEXT, catA, catB))
        assertEquals(NavigationStep.SameEdition(a87), stepFrom(a862, NavDirection.NEXT, catA, catB))
    }

    @Test
    fun `decimal parts in another edition fill missing logical chapter in order forward and backward`() {
        val a85 = ch(85f, "A")
        val a87 = ch(87f, "A")
        val b861 = ch(86.1f, "B")
        val b862 = ch(86.2f, "B")
        val catA = catalog("A", listOf(a85, a87))
        val catB = catalog("B", listOf(b861, b862))

        // Dopředu: A:85 -> B:86.1 -> B:86.2 -> A:87
        val fwd1 = stepFrom(a85, NavDirection.NEXT, catA, catB)
        assertEquals(b861.id, (fwd1 as NavigationStep.CrossEdition).chapter.id)
        val fwd2 = stepFrom(b861, NavDirection.NEXT, catA, catB)
        assertEquals(NavigationStep.SameEdition(b862), fwd2)
        val fwd3 = stepFrom(b862, NavDirection.NEXT, catA, catB)
        assertEquals(a87.id, (fwd3 as NavigationStep.CrossEdition).chapter.id)

        // Zpět: A:87 -> B:86.2 -> B:86.1 -> A:85
        val bwd1 = stepFrom(a87, NavDirection.PREV, catA, catB)
        assertEquals(b862.id, (bwd1 as NavigationStep.CrossEdition).chapter.id)
        val bwd2 = stepFrom(b862, NavDirection.PREV, catA, catB)
        assertEquals(NavigationStep.SameEdition(b861), bwd2)
        val bwd3 = stepFrom(b861, NavDirection.PREV, catA, catB)
        assertEquals(a85.id, (bwd3 as NavigationStep.CrossEdition).chapter.id)
    }

    @Test
    fun `exact integer chapter in edition C is preferred over decimal parts in edition B`() {
        val a85 = ch(85f, "A")
        val a87 = ch(87f, "A")
        val b861 = ch(86.1f, "B")
        val b862 = ch(86.2f, "B")
        val c86 = ch(86f, "C")
        val catA = catalog("A", listOf(a85, a87))
        val catB = catalog("B", listOf(b861, b862))
        val catC = catalog("C", listOf(c86))

        val step = stepFrom(a85, NavDirection.NEXT, catA, catB, catC)
        assertTrue(step is NavigationStep.CrossEdition)
        assertEquals(c86.id, (step as NavigationStep.CrossEdition).chapter.id)
        assertEquals("C", step.editionId)
    }

    // ── Bonusy (x.5+) ────────────────────────────────────────────────────────

    @Test
    fun `bonus x5 in another edition never fills missing logical chapter`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val b245 = ch(24.5f, "B")
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b245))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB)
        assertTrue("24.5 je bonus - logická 24 zůstává nedostupná", step is NavigationStep.UnavailableGap)
        step as NavigationStep.UnavailableGap
        assertEquals(24, step.missingFrom)
        assertEquals(a25.id, step.skipTarget?.id)
    }

    @Test
    fun `attached bonus in current edition is read before bridging to next logical chapter`() {
        val a23 = ch(23f, "A")
        val a235 = ch(23.5f, "A")
        val a25 = ch(25f, "A")
        val b24 = ch(24f, "B")
        val catA = catalog("A", listOf(a23, a235, a25))
        val catB = catalog("B", listOf(b24))

        // 23 -> 23.5 (stejná edice) -> B:24 (cross-edition) -> A:25
        assertEquals(NavigationStep.SameEdition(a235), stepFrom(a23, NavDirection.NEXT, catA, catB))
        val fromBonus = stepFrom(a235, NavDirection.NEXT, catA, catB)
        assertTrue(fromBonus is NavigationStep.CrossEdition)
        assertEquals(b24.id, (fromBonus as NavigationStep.CrossEdition).chapter.id)
    }

    @Test
    fun `bonus of missing logical chapter in current edition does not hide missing integer`() {
        val a23 = ch(23f, "A")
        val a245 = ch(24.5f, "A")
        val a25 = ch(25f, "A")
        val b24 = ch(24f, "B")
        val catA = catalog("A", listOf(a23, a245, a25))
        val catB = catalog("B", listOf(b24))

        // Z A:23 nesmí přejít rovnou na A:24.5 a přeskočit existující B:24.
        val step = stepFrom(a23, NavDirection.NEXT, catA, catB)
        assertTrue(step is NavigationStep.CrossEdition)
        assertEquals(b24.id, (step as NavigationStep.CrossEdition).chapter.id)
    }

    @Test
    fun `trailing bonus after last logical chapter is still reachable without inventing a gap`() {
        val a23 = ch(23f, "A")
        val a245 = ch(24.5f, "A")
        val b23 = ch(23f, "B")
        val catA = catalog("A", listOf(a23, a245))
        val catB = catalog("B", listOf(b23))

        assertEquals(NavigationStep.SameEdition(a245), stepFrom(a23, NavDirection.NEXT, catA, catB))
    }

    // ── Volume-scoped a jednoediční degradace ────────────────────────────────

    @Test
    fun `volume-scoped series conservatively disables cross-edition navigation`() {
        val aV1C1 = ch(1f, "A", id = "a-v1-1", volume = "1")
        val aV1C3 = ch(3f, "A", id = "a-v1-3", volume = "1")
        val aV2C1 = ch(1f, "A", id = "a-v2-1", volume = "2")
        val bV1C2 = ch(2f, "B", id = "b-v1-2", volume = "1")
        val catA = catalog("A", listOf(aV1C3, aV1C1, aV2C1))
        val catB = catalog("B", listOf(bV1C2))
        val analysis = analyze(catA, catB)
        assertTrue(analysis.volumeScoped)

        // Volume-scoped: zůstává čistě v aktuální edici A bez skoku do B a bez mezerového dialogu.
        val step = stepFrom(aV1C1, NavDirection.NEXT, catA, catB, analysis = analysis)
        assertEquals(NavigationStep.SameEdition(aV1C3), step)
    }

    @Test
    fun `single edition without canonical group keeps existing navigation unchanged`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val catA = catalog("A", listOf(a23, a25))

        val step = stepFrom(a23, NavDirection.NEXT, catA)
        assertEquals(
            "jednoediční titul bez grupy nesmí měnit stávající navigaci",
            NavigationStep.SameEdition(a25),
            step,
        )
    }

    @Test
    fun `prologue or unnumbered chapter under 1 falls back to same-edition navigation`() {
        val a0 = ch(0f, "A")
        val a3 = ch(3f, "A")
        val b1 = ch(1f, "B")
        val catA = catalog("A", listOf(a0, a3))
        val catB = catalog("B", listOf(b1))

        assertEquals(NavigationStep.SameEdition(a3), stepFrom(a0, NavDirection.NEXT, catA, catB))
    }

    // ── Offline režim a dostupnost zdrojů ────────────────────────────────────

    @Test
    fun `offline mode uses downloaded cross-edition chapter`() {
        val a23 = ch(23f, "A", downloaded = true)
        val a25 = ch(25f, "A", downloaded = true)
        val b24 = ch(24f, "B", downloaded = true)
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB, isOnline = false)
        assertTrue(step is NavigationStep.CrossEdition)
        assertEquals(b24.id, (step as NavigationStep.CrossEdition).chapter.id)
    }

    @Test
    fun `offline mode degrades non-downloaded cross-edition chapter to UnavailableGap with offline reason`() {
        val a23 = ch(23f, "A", downloaded = true)
        val a25 = ch(25f, "A", downloaded = true)
        val b24 = ch(24f, "B", downloaded = false)
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB, isOnline = false)
        assertTrue(step is NavigationStep.UnavailableGap)
        step as NavigationStep.UnavailableGap
        assertEquals(24, step.missingFrom)
        assertTrue("offline důvod je jasně označen", step.unavailableOffline)
        assertEquals("Edition B", step.offlineEditionLabel)
        assertEquals("stažená A:25 je dostupná pro explicitní přeskočení", a25.id, step.skipTarget?.id)
    }

    @Test
    fun `offline mode omits skip target when subsequent chapters are also not downloaded`() {
        val a23 = ch(23f, "A", downloaded = true)
        val a25 = ch(25f, "A", downloaded = false)
        val b24 = ch(24f, "B", downloaded = false)
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB, isOnline = false)
        assertTrue(step is NavigationStep.UnavailableGap)
        step as NavigationStep.UnavailableGap
        assertTrue(step.unavailableOffline)
        assertNull("offline bez stažené A:25 nenabízí rozbitý skip cíl", step.skipTarget)
    }

    @Test
    fun `offline mode prefers edition C with downloaded chapter over edition B online only`() {
        val a23 = ch(23f, "A", downloaded = true)
        val a25 = ch(25f, "A", downloaded = true)
        val b24 = ch(24f, "B", downloaded = false)
        val c24 = ch(24f, "C", downloaded = true)
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24))
        val catC = catalog("C", listOf(c24))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB, catC, isOnline = false)
        assertTrue(step is NavigationStep.CrossEdition)
        assertEquals(c24.id, (step as NavigationStep.CrossEdition).chapter.id)
    }

    @Test
    fun `unresolved comick catalog chapter is skipped in favor of real source or degraded to unavailable`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val comick24 = ch(24f, "B", sourceId = "comick", fallbackChapterId = null)
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(comick24), sourceId = "comick")

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB, isOnline = true)
        assertTrue("nevyresolvovaná ComicK kapitola se nesmí otevřít jako cross-edition cíl", step is NavigationStep.UnavailableGap)
        assertEquals(a25.id, (step as NavigationStep.UnavailableGap).skipTarget?.id)
    }

    // ── Domovská edice, skipReadChapters, popisky ────────────────────────────

    @Test
    fun `preferred home edition wins when returning from cross-edition bridge`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A")
        val b24 = ch(24f, "B")
        val c25 = ch(25f, "C")
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24))
        val catC = catalog("C", listOf(c25))

        // Bez ohledu na abecední pořadí: domovská je C -> z B:24 vrátí C:25; domovská A -> vrátí A:25.
        val backToC = stepFrom(b24, NavDirection.NEXT, catA, catB, catC, preferredEditionId = "C")
        assertEquals("C", (backToC as NavigationStep.CrossEdition).editionId)

        val backToA = stepFrom(b24, NavDirection.NEXT, catA, catB, catC, preferredEditionId = "A")
        assertEquals("A", (backToA as NavigationStep.CrossEdition).editionId)
    }

    @Test
    fun `skipReadChapters skips read cross-edition chapter and lands back in same edition without false banner`() {
        val a23 = ch(23f, "A")
        val a25 = ch(25f, "A", read = false)
        val b24Read = ch(24f, "B", read = true)
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24Read))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB, unreadOnly = true, preferredEditionId = "A")
        assertEquals(
            "přečtená B:24 přeskočena, výsledek A:25 je ve stejné edici jako výchozí A:23",
            NavigationStep.SameEdition(a25),
            step,
        )
    }

    @Test
    fun `skipReadChapters still stops at unavailable gap instead of silent skipping`() {
        val a23 = ch(23f, "A")
        val a24Read = ch(24f, "A", read = true)
        val a26 = ch(26f, "A", read = false)
        val b20 = ch(20f, "B")
        val catA = catalog("A", listOf(a23, a24Read, a26))
        val catB = catalog("B", listOf(b20))

        // 24 je přečtená -> přeskočí se, ale 25 chybí všude -> musí zastavit na UnavailableGap(25).
        val step = stepFrom(a23, NavDirection.NEXT, catA, catB, unreadOnly = true)
        assertTrue(step is NavigationStep.UnavailableGap)
        assertEquals(25, (step as NavigationStep.UnavailableGap).missingFrom)
        assertEquals(a26.id, step.skipTarget?.id)
    }

    @Test
    fun `language policy prefers explicit EN over unknown and never selects filtered foreign chapter`() {
        val a23 = ch(23f, "A", language = "en")
        val a25 = ch(25f, "A", language = "en")
        val b24Unknown = ch(24f, "B", id = "b24-null", language = null)
        val b24En = ch(24f, "B", id = "b24-en", language = "en")
        val catA = catalog("A", listOf(a23, a25))
        val catB = catalog("B", listOf(b24Unknown, b24En))

        val step = stepFrom(a23, NavDirection.NEXT, catA, catB)
        assertTrue(step is NavigationStep.CrossEdition)
        assertEquals("b24-en", (step as NavigationStep.CrossEdition).chapter.id)

        // Pokud agregátorová edice B měla 24 jen v PT-BR a čtečka ji EN politikou odfiltrovala
        // z katalogu (zatímco analýza krytí 24 vidí), čtečka nesmí otevřít cizojazyčnou kapitolu
        // a degraduje na nedostupnou mezeru (JIYU-38 + JIYU-30).
        val analysisWithForeign = LogicalChapters.analyze(
            listOf(
                LogicalChapters.ChapterFact(23f, editionId = "A"),
                LogicalChapters.ChapterFact(25f, editionId = "A"),
                LogicalChapters.ChapterFact(24f, editionId = "B"),
            ),
        )
        val catBFiltered = catalog("B", listOf(ch(23f, "B", language = "en")))
        val blocked = stepFrom(a23, NavDirection.NEXT, catA, catBFiltered, analysis = analysisWithForeign)
        assertTrue(blocked is NavigationStep.UnavailableGap)
        assertEquals(24, (blocked as NavigationStep.UnavailableGap).missingFrom)
        assertEquals(a25.id, blocked.skipTarget?.id)
    }

    @Test
    fun `formatEditionLabel disambiguates identical titles with source name`() {
        assertEquals("Solo Leveling (MangaDex)", formatEditionLabel("Solo Leveling", "MangaDex"))
        assertEquals("Solo Leveling (MangaDex)", formatEditionLabel("Solo Leveling (MangaDex)", "MangaDex"))
        assertEquals("Solo Leveling", formatEditionLabel("Solo Leveling", ""))
    }
}
