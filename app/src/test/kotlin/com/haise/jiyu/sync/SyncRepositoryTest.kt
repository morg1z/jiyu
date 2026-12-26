package com.haise.jiyu.sync

import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regresní testy na last-write-wins slučovací logiku ([mergeWithRemote]), propagaci
 * odebrání z knihovny ([shouldRemoveLocally]/[shouldRestoreRemote]) a přírůstkový push
 * ([chaptersToPush]) - viz komentáře u definic v [SyncRepository.kt].
 *
 * JIYU-02/JIYU-05: porovnává se sémantický čas změny progresu (`progressUpdatedAt`) s
 * lexikografickým writer tie-breakem - "označit nepřečteno" už neprohrává kvůli nulovému
 * `lastReadAt` a shodné milisekundové zápisy z dvou zařízení konvergují deterministicky.
 */
class SyncRepositoryTest {

    private val deviceA = "device-aaa"
    private val deviceB = "device-bbb"

    private val local = ChapterEntity(
        id = "ch1", mangaId = "m1", sourceId = "src", url = "/ch1",
        name = "Chapter 1", chapterNumber = 1f, dateUpload = 0L, pageCount = 10,
        read = true, lastPageRead = 5, lastReadAt = 1_000L,
        progressUpdatedAt = 1_000L, progressWriterId = "",
    )

    private fun remoteRow(read: Boolean, lastPageRead: Int, updatedAt: Long, writerId: String = deviceB) = ChapterSyncRow(
        id = "ch1", userId = "u1", mangaId = "m1",
        read = read, lastPageRead = lastPageRead, updatedAt = updatedAt, writerId = writerId,
    )

    @Test
    fun `a strictly newer remote change overwrites local, even inside an already-read chapter`() {
        val remote = remoteRow(read = true, lastPageRead = 9, updatedAt = 2_000L)

        val merged = local.mergeWithRemote(remote, deviceA)

        assertEquals(9, merged?.lastPageRead)
        assertEquals(2_000L, merged?.lastReadAt)
        assertEquals(2_000L, merged?.progressUpdatedAt)
        assertEquals(deviceB, merged?.progressWriterId)
    }

    @Test
    fun `an older remote timestamp never overwrites a newer local change`() {
        val remote = remoteRow(read = true, lastPageRead = 9, updatedAt = 500L)

        val merged = local.mergeWithRemote(remote, deviceA)

        assertNull("starsi remote zmena nesmi prepsat novejsi lokalni stav", merged)
    }

    @Test
    fun `an equal key is treated as no new information, local wins`() {
        // Shodny cas i writer = stejny zapis (echo vlastni zmeny zpet) - nic se nemeni.
        val remote = remoteRow(read = true, lastPageRead = 9, updatedAt = 1_000L, writerId = deviceA)

        val merged = local.mergeWithRemote(remote, deviceA)

        assertNull(merged)
    }

    @Test
    fun `a same-timestamp conflict is resolved deterministically by writer id`() {
        // JIYU-05 tie-break: dve zarizeni zmeni progres ve stejne milisekunde. Bez tie-breaku
        // by si kazde nechalo svuj stav a kapitola divergovala trvale - s nim obe strany
        // vyberou stejneho viteze (lexikograficky vyssi writer), at se merge dela v jakemkoli poradi.
        val remote = remoteRow(read = false, lastPageRead = 0, updatedAt = 1_000L, writerId = deviceB)

        // device-bbb > device-aaa -> remote vyhrava i pri shodnem case
        val merged = local.mergeWithRemote(remote, deviceA)

        assertEquals(false, merged?.read)
    }

    @Test
    fun `a same-timestamp conflict lost by writer id keeps local state`() {
        // Obracena situace: lokalni writer je lexikograficky vyssi -> remote prohrava.
        val remote = remoteRow(read = false, lastPageRead = 0, updatedAt = 1_000L, writerId = deviceA)

        val merged = local.mergeWithRemote(remote, deviceB)

        assertNull(merged)
    }

    @Test
    fun `tie-break is symmetric - both devices converge to the same winner`() {
        // Stejny konflikt z pohledu obou zarizeni musi dopadnout stejne: vzdy vyhraje
        // vyssi writer id, bez ohledu na to, ktery merge zrovna pocitame.
        val stateOnA = local.copy(read = true, progressUpdatedAt = 1_000L, progressWriterId = "")
        val stateOnB = local.copy(read = false, lastPageRead = 0, progressUpdatedAt = 1_000L, progressWriterId = "")

        // A pulluje zapis od B
        val mergedOnA = stateOnA.mergeWithRemote(remoteRow(read = false, lastPageRead = 0, updatedAt = 1_000L, writerId = deviceB), deviceA)
        // B pulluje zapis od A
        val mergedOnB = stateOnB.mergeWithRemote(remoteRow(read = true, lastPageRead = 5, updatedAt = 1_000L, writerId = deviceA), deviceB)

        // device-bbb vyhrava -> A remote prevezme, B si necha sve
        assertEquals(false, mergedOnA?.read)
        assertNull(mergedOnB)
    }

    @Test
    fun `a newer remote can mark an already-read chapter back to unread`() {
        val remote = remoteRow(read = false, lastPageRead = 0, updatedAt = 2_000L)

        val merged = local.mergeWithRemote(remote, deviceA)

        assertEquals(false, merged?.read)
    }

    @Test
    fun `applying a remote unread does not rewrite lastReadAt reading time`() {
        // lastReadAt = cas posledniho CTENI - aplikace "neprecteno" z remote neni cteni,
        // takze lokalni cas cteni zustava (inflace by klamala razeni/statistiky).
        val remote = remoteRow(read = false, lastPageRead = 0, updatedAt = 2_000L)

        val merged = local.mergeWithRemote(remote, deviceA)

        assertEquals(1_000L, merged?.lastReadAt)
        assertEquals(2_000L, merged?.progressUpdatedAt)
    }

    @Test
    fun `JIYU-02 - a local unread with zeroed lastReadAt still wins over an older remote read`() {
        // Akceptacni kriterium JIYU-02: "oznacit neprecteno" nuluje lastReadAt, ale porovnava
        // se progressUpdatedAt - lokalni unread z casu 3000 NESMI prohrat se starsi remote
        // zmenou z casu 2000 jen proto, ze lastReadAt je 0.
        val localUnread = local.copy(
            read = false, lastPageRead = 0, lastReadAt = 0L,
            progressUpdatedAt = 3_000L, progressWriterId = "",
        )
        val remote = remoteRow(read = true, lastPageRead = 7, updatedAt = 2_000L)

        val merged = localUnread.mergeWithRemote(remote, deviceA)

        assertNull("lokalni unread je novejsi - remote ho nesmi vratit zpet na precteno", merged)
    }

    @Test
    fun `JIYU-02 - a newer remote read does overwrite a local unread`() {
        val localUnread = local.copy(
            read = false, lastPageRead = 0, lastReadAt = 0L,
            progressUpdatedAt = 2_000L, progressWriterId = "",
        )
        val remote = remoteRow(read = true, lastPageRead = 7, updatedAt = 3_000L)

        val merged = localUnread.mergeWithRemote(remote, deviceA)

        assertEquals(true, merged?.read)
        assertEquals(7, merged?.lastPageRead)
    }

    @Test
    fun `a row merged from remote keeps the original writer for echo convergence`() {
        // Radek prejamaty z remote si nese writer id puvodniho zapisu - kdyz ho treti zarizeni
        // pushne zpet na server, CAS na serveru vidi shodny klic a nic nemeni.
        val remote = remoteRow(read = true, lastPageRead = 9, updatedAt = 2_000L, writerId = deviceB)

        val merged = local.mergeWithRemote(remote, deviceA)

        assertEquals(deviceB, merged?.progressWriterId)
    }

    // ── odebrání / obnovení titulů ────────────────────────────────────────────

    private fun manga(id: String, inLibrary: Boolean = true, addedAt: Long = 0L, stateChangedAt: Long = 0L, writerId: String = "") = MangaEntity(
        id = id, sourceId = "src", url = "/$id", title = "T-$id", coverUrl = null,
        description = null, status = null, inLibrary = inLibrary, addedAt = addedAt,
        libraryStateChangedAt = stateChangedAt, libraryStateWriterId = writerId,
    )

    private fun mangaRow(id: String, inLibrary: Boolean, updatedAt: Long, writerId: String = deviceB) = MangaSyncRow(
        id = id, userId = "u1", sourceId = "src", url = "/$id", title = "T-$id",
        inLibrary = inLibrary, updatedAt = updatedAt, writerId = writerId,
    )

    @Test
    fun `manga still marked in_library=true remotely is never removed locally`() {
        assertEquals(false, mangaRow("m1", inLibrary = true, updatedAt = 1_000L).removedFromLibraryRemotely())
    }

    @Test
    fun `manga marked in_library=false remotely is flagged for local removal`() {
        assertEquals(true, mangaRow("m1", inLibrary = false, updatedAt = 1_000L).removedFromLibraryRemotely())
    }

    @Test
    fun `a manga with no remote row at all is never removed locally`() {
        // null = manga jeste nikdy nebyla pushnuta na server (napr. jina synchronizacni
        // vetev), ne ze byla explicitne odebrana - nesmi se zamenit se skutecnym inLibrary=false.
        val noRemoteRow: MangaSyncRow? = null

        assertEquals(false, noRemoteRow.removedFromLibraryRemotely())
    }

    @Test
    fun `locally removed titles are pushed as in_library=false tombstones`() {
        val rows = buildMangaPushRows(
            libraryManga = listOf(manga("a", stateChangedAt = 4_000L)),
            removedManga = listOf(manga("b", inLibrary = false)),
            now = 5_000L,
        )

        assertEquals(listOf("a" to true, "b" to false), rows.map { it.id to it.inLibrary })
    }

    @Test
    fun `library rows carry the real state-change time, not the push time`() {
        // JIYU-05: kdyby se posilal cas pushe, kazdy push by infloval updatedAt a LWW
        // by vyhravalo zarizeni, ktere zrovna pushovalo - ne to se skutecne novejsi zmenou.
        val rows = buildMangaPushRows(
            libraryManga = listOf(manga("a", addedAt = 2_000L, stateChangedAt = 3_000L)),
            removedManga = emptyList(),
            now = 9_999L,
        )

        assertEquals(3_000L, rows.single().updatedAt)
    }

    @Test
    fun `library rows fall back to addedAt when the state timestamp is unknown`() {
        val rows = buildMangaPushRows(
            libraryManga = listOf(manga("a", addedAt = 2_000L, stateChangedAt = 0L)),
            removedManga = emptyList(),
            now = 9_999L,
        )

        assertEquals(2_000L, rows.single().updatedAt)
    }

    @Test
    fun `a removed title that is back in the library is not pushed as a tombstone`() {
        val rows = buildMangaPushRows(
            libraryManga = listOf(manga("a")),
            removedManga = listOf(manga("a", inLibrary = false)),
            now = 5_000L,
        )

        assertEquals(listOf("a" to true), rows.map { it.id to it.inLibrary })
    }

    @Test
    fun `a newer remote tombstone removes the local title`() {
        assertEquals(true, shouldRemoveLocally(manga("a", addedAt = 1_000L), mangaRow("a", inLibrary = false, updatedAt = 2_000L), emptySet(), deviceA))
    }

    @Test
    fun `a remote tombstone older than the local add does not remove a re-added title`() {
        assertEquals(false, shouldRemoveLocally(manga("a", addedAt = 3_000L), mangaRow("a", inLibrary = false, updatedAt = 2_000L), emptySet(), deviceA))
    }

    @Test
    fun `a re-add after the original add is protected by the state-change time, not addedAt`() {
        // JIYU-02: titul pridan v case 1000, odebran a znovu pridan v case 5000 - addedAt zustava
        // 1000, ale libraryStateChangedAt je 5000. Nahrobek z casu 3000 proti addedAt=1000 by
        // podle stare logiky vyhral a smazal legitimni re-add.
        val reAdded = manga("a", addedAt = 1_000L, stateChangedAt = 5_000L)
        assertEquals(false, shouldRemoveLocally(reAdded, mangaRow("a", inLibrary = false, updatedAt = 3_000L), emptySet(), deviceA))
        // A nahrobek NOVEJSI nez re-add vyhrat musi:
        assertEquals(true, shouldRemoveLocally(reAdded, mangaRow("a", inLibrary = false, updatedAt = 6_000L), emptySet(), deviceA))
    }

    @Test
    fun `a title waiting to push its own removal is never removed by the pull`() {
        assertEquals(false, shouldRemoveLocally(manga("a", addedAt = 1_000L), mangaRow("a", inLibrary = false, updatedAt = 2_000L), setOf("a"), deviceA))
    }

    @Test
    fun `a remote re-add newer than the local removal restores the title`() {
        // JIYU-05: zarizeni A odebere titul v case 1000, zarizeni B ho v case 2000 znovu prida.
        // Pull na A nesmi zahodit re-add jen proto, ze A ma cekajici nahrobek - LWW rozhodne.
        val remote = mangaRow("a", inLibrary = true, updatedAt = 2_000L)
        assertEquals(true, shouldRestoreRemote(remote, pendingRemovalAt = 1_000L, localWriterId = deviceA))
    }

    @Test
    fun `a remote re-add older than the local removal does not restore the title`() {
        val remote = mangaRow("a", inLibrary = true, updatedAt = 1_000L)
        assertEquals(false, shouldRestoreRemote(remote, pendingRemovalAt = 2_000L, localWriterId = deviceA))
    }

    @Test
    fun `a legacy removal without a timestamp never restores conservatively`() {
        // Stary format cekajicich polozek cas nema - nevime, kdy k odebrani doslo, takze
        // obnovu nepovolujeme a push odebrani rozsirene rozsiri (konzervativni jako driv).
        val remote = mangaRow("a", inLibrary = true, updatedAt = 9_999L)
        assertEquals(false, shouldRestoreRemote(remote, pendingRemovalAt = 0L, localWriterId = deviceA))
        assertEquals(true, shouldRestoreRemote(remote, pendingRemovalAt = null, localWriterId = deviceA))
    }

    @Test
    fun `the account that owns the local library just proceeds`() {
        assertEquals(OwnershipDecision.PROCEED, decideOwnership("u1", "u1", libraryEmpty = false))
    }

    @Test
    fun `a library with an unknown owner is adopted by the signed in account`() {
        assertEquals(OwnershipDecision.ADOPT, decideOwnership(null, "u1", libraryEmpty = false))
    }

    @Test
    fun `a different account on an empty library adopts it without asking`() {
        assertEquals(OwnershipDecision.ADOPT, decideOwnership("u1", "u2", libraryEmpty = true))
    }

    @Test
    fun `a different account on a non-empty library is a conflict, nothing is pushed`() {
        assertEquals(OwnershipDecision.CONFLICT, decideOwnership("u1", "u2", libraryEmpty = false))
    }

    // ── stránkování stahování + přírůstkový push ─────────────────────────────

    @Test
    fun `fetchAllPages keeps asking until a page is not full`() = kotlinx.coroutines.runBlocking {
        val ranges = mutableListOf<Pair<Long, Long>>()
        val rows = (1..2500).toList()
        val all = fetchAllPages(pageSize = 1000) { from, to ->
            ranges += from to to
            rows.drop(from.toInt()).take((to - from + 1).toInt())
        }
        assertEquals(rows, all)
        assertEquals(listOf(0L to 999L, 1000L to 1999L, 2000L to 2999L), ranges)
    }

    @Test
    fun `fetchAllPages makes one more request when the last page is exactly full`() = kotlinx.coroutines.runBlocking {
        var calls = 0
        val all = fetchAllPages(pageSize = 2) { from, _ ->
            calls++
            if (from < 4) listOf(1, 2) else emptyList()
        }
        assertEquals(4, all.size)
        assertEquals(3, calls)
    }

    @Test
    fun `fetchAllPages of an empty table is a single request`() = kotlinx.coroutines.runBlocking {
        var calls = 0
        assertEquals(0, fetchAllPages<Int> { _, _ -> calls++; emptyList() }.size)
        assertEquals(1, calls)
    }

    @Test
    fun `the first push sends every chapter, later pushes only the changed ones`() {
        val a = local.copy(id = "a", progressUpdatedAt = 100_000L)
        val b = local.copy(id = "b", progressUpdatedAt = 500_000L)
        val untouched = local.copy(id = "c", progressUpdatedAt = 0L)
        val all = listOf(a, b, untouched)

        assertEquals(listOf("a", "b", "c"), chaptersToPush(all, lastPushAt = 0L).map { it.id })
        assertEquals(listOf("b"), chaptersToPush(all, lastPushAt = 300_000L).map { it.id })
    }

    @Test
    fun `JIYU-02 - an unread chapter with zeroed lastReadAt is still pushed`() {
        // Akceptace JIYU-02: unread nuluje lastReadAt, takze drive se zmena podle filtru
        // lastReadAt >= lastPushAt NIKDY neodeslala a pull ji mohl prepsat zpet.
        // progressUpdatedAt nese skutecny cas zmeny, takze se odesle.
        val unread = local.copy(id = "u", read = false, lastReadAt = 0L, progressUpdatedAt = 400_000L)

        assertEquals(listOf("u"), chaptersToPush(listOf(unread), lastPushAt = 300_000L).map { it.id })
    }

    @Test
    fun `a chapter changed just before the last push is still resent within the clock slack`() {
        val edge = local.copy(id = "edge", progressUpdatedAt = 299_000L)
        assertEquals(listOf("edge"), chaptersToPush(listOf(edge), lastPushAt = 300_000L).map { it.id })
    }

    // ── DATA-04: inkrementální delta pull + bez full-table getAllLibraryChapters() ──

    @Test
    fun `fetchDeltaPages paginates by server_seq and stops cleanly`() = kotlinx.coroutines.runBlocking {
        val calls = mutableListOf<Long>()
        val rows = listOf(
            remoteRow(true, 1, 1000L).copy(id = "c1", serverSeq = 11),
            remoteRow(true, 2, 1000L).copy(id = "c2", serverSeq = 12),
            remoteRow(true, 3, 1000L).copy(id = "c3", serverSeq = 15),
        )
        val result = fetchDeltaPages(afterSeq = 10L, pageSize = 2, seqOf = { it.serverSeq }) { after, limit ->
            calls += after
            rows.filter { it.serverSeq > after }.take(limit)
        }
        assertEquals(listOf("c1", "c2", "c3"), result.rows.map { it.id })
        assertEquals(15L, result.maxServerSeq)
        assertEquals(listOf(10L, 12L), calls)
    }

    @Test
    fun `DATA-04 - unchanged second sync transfers zero chapter rows and never scans getAllLibraryChapters`() =
        kotlinx.coroutines.runBlocking {
            val now = 1_800_000_000_000L
            val server = InMemorySyncServer(serverNowMs = { now })
            val localManga = mutableMapOf("m1" to manga("m1", inLibrary = true, addedAt = now - 10_000L, stateChangedAt = now - 10_000L))
            val localChapters = mutableMapOf(
                "ch1" to local.copy(id = "ch1", mangaId = "m1", read = true, lastPageRead = 4, progressUpdatedAt = now - 5_000L),
                "ch2" to local.copy(id = "ch2", mangaId = "m1", read = false, lastPageRead = 0, progressUpdatedAt = now - 5_000L),
            )
            server.seedManga("u1", "m1", inLibrary = true, updatedAt = now - 10_000L, writerId = deviceB)
            server.seedChapter("u1", "ch1", "m1", read = true, lastPageRead = 4, updatedAt = now - 5_000L, writerId = deviceB)
            server.seedChapter("u1", "ch2", "m1", read = true, lastPageRead = 8, updatedAt = now - 2_000L, writerId = deviceB)

            val harness = SyncHarness(server, localManga, localChapters, nowProvider = { now })

            // Sync #1: inicializace — stáhne obě kapitoly a uloží watermarky
            assertEquals(SyncOutcome.SYNCED, harness.repo.sync())
            assertEquals(2, server.lastChapterDeltaReturned)
            assertEquals(true, localChapters.getValue("ch2").read)
            assertEquals(8, localChapters.getValue("ch2").lastPageRead)

            // Sync #2 bez změn: 0 přenesených kapitol a 0 volání getAllLibraryChapters()!
            server.resetCounters()
            assertEquals(SyncOutcome.SYNCED, harness.repo.sync())
            assertEquals(0, server.totalChapterRowsPulled)
            assertEquals(0, server.totalMangaRowsPulled)
            assertEquals(0, harness.getAllLibraryChaptersCalls)

            // Sync #3 po 1 změně na druhém zařízení: stáhne se PŘESNĚ 1 řádek
            server.seedChapter("u1", "ch1", "m1", read = true, lastPageRead = 12, updatedAt = now - 1_000L, writerId = deviceB)
            server.resetCounters()
            assertEquals(SyncOutcome.SYNCED, harness.repo.sync())
            assertEquals(1, server.totalChapterRowsPulled)
            assertEquals(12, localChapters.getValue("ch1").lastPageRead)
            assertEquals(0, harness.getAllLibraryChaptersCalls)
        }

    @Test
    fun `DATA-04 - incomplete page failure does not advance watermark so retry fetches missed rows`() =
        kotlinx.coroutines.runBlocking {
            val now = 1_800_000_000_000L
            val server = InMemorySyncServer(serverNowMs = { now })
            val localManga = mutableMapOf("m1" to manga("m1", inLibrary = true, addedAt = now - 10_000L, stateChangedAt = now - 10_000L))
            val localChapters = mutableMapOf<String, ChapterEntity>()
            // 1005 kapitol -> vyžádá si 2 stránky po SYNC_PAGE_SIZE (1000)
            for (i in 1..1005) {
                val id = "ch-%04d".format(i)
                localChapters[id] = local.copy(id = id, mangaId = "m1", read = false, lastPageRead = 0, progressUpdatedAt = 0L)
                server.seedChapter("u1", id, "m1", read = true, lastPageRead = i, updatedAt = now - 1_000L, writerId = deviceB)
            }
            server.failChapterDeltaOnCall = 2
            val harness = SyncHarness(server, localManga, localChapters, nowProvider = { now })

            var failed = false
            try {
                harness.repo.sync()
            } catch (_: IllegalStateException) {
                failed = true
            }
            assertEquals(true, failed)
            assertEquals("watermark nesmí poskočit po selhání druhé stránky", 0L, harness.state.chapterPullSeq)

            // Retry po obnovení sítě: stáhne všech 1005 řádků a nic nechybí
            server.failChapterDeltaOnCall = null
            assertEquals(SyncOutcome.SYNCED, harness.repo.sync())
            assertEquals(true, localChapters.getValue("ch-1005").read)
            assertEquals(1005, localChapters.getValue("ch-1005").lastPageRead)
            assertEquals(true, harness.state.chapterPullSeq > 0L)
        }

    @Test
    fun `DATA-04 - fresh device backfills chapters once manga chapter list is fetched locally`() =
        kotlinx.coroutines.runBlocking {
            val now = 1_800_000_000_000L
            val server = InMemorySyncServer(serverNowMs = { now })
            server.seedManga("u1", "m1", inLibrary = true, updatedAt = now - 10_000L, writerId = deviceB)
            server.seedChapter("u1", "ch1", "m1", read = true, lastPageRead = 7, updatedAt = now - 5_000L, writerId = deviceB)

            // Čerstvé zařízení: prázdná DB (žádné mangy ani kapitoly)
            val localManga = mutableMapOf<String, MangaEntity>()
            val localChapters = mutableMapOf<String, ChapterEntity>()
            val harness = SyncHarness(server, localManga, localChapters, nowProvider = { now })

            // Sync #1: obnoví m1, ch1 zatím lokálně neexistuje -> zapíše m1 do pending backfill
            assertEquals(SyncOutcome.SYNCED, harness.repo.sync())
            assertEquals(true, localManga.containsKey("m1"))
            assertEquals(setOf("m1"), harness.state.pendingChapterMangaIds)

            // Uživatel otevře m1 a stáhne seznam kapitol ze zdroje (read=false, progressUpdatedAt=0)
            localChapters["ch1"] = local.copy(id = "ch1", mangaId = "m1", read = false, lastPageRead = 0, progressUpdatedAt = 0L)

            // Sync #2: cílený backfill obnoví read=true/page=7 a vyčistí pending množinu
            server.resetCounters()
            assertEquals(SyncOutcome.SYNCED, harness.repo.sync())
            assertEquals(true, localChapters.getValue("ch1").read)
            assertEquals(7, localChapters.getValue("ch1").lastPageRead)
            assertEquals(emptySet<String>(), harness.state.pendingChapterMangaIds)
            assertEquals(1, server.perMangaBackfillCalls)

            // Sync #3: už 0 přenesených kapitol a 0 backfill volání
            server.resetCounters()
            assertEquals(SyncOutcome.SYNCED, harness.repo.sync())
            assertEquals(0, server.totalChapterRowsPulled)
            assertEquals(0, server.perMangaBackfillCalls)
        }

    // ── DATA-17: ochrana proti rozhozeným hodinám zařízení (+24h) ────────────

    @Test
    fun `DATA-17 - +24h skewed device does not permanently block real-time edits from second device`() =
        kotlinx.coroutines.runBlocking {
            val realNow = 1_800_000_000_000L
            val skewedNow = realNow + 86_400_000L // +24 hodin napřed
            var deviceAClock = skewedNow
            var serverClock = realNow
            val server = InMemorySyncServer(serverNowMs = { serverClock })

            val localMangaA = mutableMapOf("m1" to manga("m1", inLibrary = true, addedAt = realNow - 10_000L, stateChangedAt = realNow - 10_000L))
            val localChaptersA = mutableMapOf(
                "ch1" to local.copy(id = "ch1", mangaId = "m1", read = true, lastPageRead = 3, progressUpdatedAt = skewedNow),
            )
            val harnessA = SyncHarness(server, localMangaA, localChaptersA, writerId = deviceA, nowProvider = { deviceAClock })

            // 1) Zařízení A (+24h) pushne čtení -> server ořízne updated_at na realNow
            assertEquals(SyncOutcome.SYNCED, harnessA.repo.sync())
            val storedOnServer = server.chapters.getValue("ch1")
            assertEquals("server nesmí uložit budoucí razítko", realNow, storedOnServer.updatedAt)

            // 2) Hodiny na A se opraví; o 10 s později zařízení B zapíše novější reálnou změnu (read=false)
            serverClock = realNow + 10_000L
            deviceAClock = realNow + 20_000L
            server.seedChapter("u1", "ch1", "m1", read = false, lastPageRead = 0, updatedAt = realNow + 10_000L, writerId = deviceB)

            // 3) Zařízení A synchronizuje s opravenými hodinami -> reálná změna z B zvítězí a vyhojí lokální +24h řádek!
            assertEquals(SyncOutcome.SYNCED, harnessA.repo.sync())
            assertEquals(false, localChaptersA.getValue("ch1").read)
            assertEquals(realNow + 10_000L, localChaptersA.getValue("ch1").progressUpdatedAt)
        }

    @Test
    fun `DATA-17 - fresh device quarantines absurd future remote timestamps instead of adopting them`() {
        val now = 1_800_000_000_000L
        val poisonedRemote = remoteRow(read = true, lastPageRead = 9, updatedAt = now + 86_400_000L)
        val freshLocal = local.copy(read = false, lastPageRead = 0, progressUpdatedAt = 0L)

        assertNull(
            "absurdní budoucí razítko ze vzdáleného řádku nesmí přepsat čerstvé zařízení",
            freshLocal.mergeWithRemote(poisonedRemote, deviceA, referenceNowMs = now),
        )
        assertEquals(
            false,
            shouldRestoreRemote(mangaRow("m1", inLibrary = true, updatedAt = now + 86_400_000L), null, deviceA, referenceNowMs = now),
        )
    }

    // ── Testovací infrastruktura pro SyncRepository ──────────────────────────

    private class InMemorySyncServer(
        private val serverNowMs: () -> Long,
    ) : SyncCloudGateway {
        private var seq = 0L
        val mangas = LinkedHashMap<String, MangaSyncRow>()
        val chapters = LinkedHashMap<String, ChapterSyncRow>()

        var totalMangaRowsPulled = 0
        var totalChapterRowsPulled = 0
        var lastChapterDeltaReturned = 0
        var perMangaBackfillCalls = 0
        var failChapterDeltaOnCall: Int? = null
        private var chapterDeltaCalls = 0

        fun resetCounters() {
            totalMangaRowsPulled = 0
            totalChapterRowsPulled = 0
            lastChapterDeltaReturned = 0
            perMangaBackfillCalls = 0
        }

        fun seedManga(userId: String, id: String, inLibrary: Boolean, updatedAt: Long, writerId: String) {
            mangas[id] = MangaSyncRow(
                id = id, userId = userId, sourceId = "src", url = "/$id", title = "T-$id",
                inLibrary = inLibrary, updatedAt = updatedAt, writerId = writerId,
                revision = (mangas[id]?.revision ?: 0L) + 1L, serverSeq = ++seq,
            )
        }

        fun seedChapter(userId: String, id: String, mangaId: String, read: Boolean, lastPageRead: Int, updatedAt: Long, writerId: String) {
            chapters[id] = ChapterSyncRow(
                id = id, userId = userId, mangaId = mangaId, read = read, lastPageRead = lastPageRead,
                updatedAt = updatedAt, writerId = writerId,
                revision = (chapters[id]?.revision ?: 0L) + 1L, serverSeq = ++seq,
            )
        }

        override suspend fun rpcSyncPush(
            userId: String,
            mangaRows: List<MangaPushRow>,
            chapterRows: List<ChapterPushRow>,
        ): SyncPushResponse {
            val now = serverNowMs()
            var appliedManga = 0
            var clampedManga = 0
            for (r in mangaRows) {
                val safeTs = sanitizeSyncTimestamp(r.updatedAt, now)
                if (safeTs != r.updatedAt) clampedManga++
                val existing = mangas[r.id]
                val existingTime = existing?.updatedAt?.coerceAtMost(now + MAX_SYNC_FUTURE_SKEW_MS) ?: -1L
                if (existing == null || lwwRemoteWins(safeTs, r.writerId, existingTime, existing.writerId)) {
                    mangas[r.id] = MangaSyncRow(
                        id = r.id, userId = userId, sourceId = r.sourceId, url = r.url, title = r.title,
                        coverUrl = r.coverUrl, inLibrary = r.inLibrary, updatedAt = safeTs, writerId = r.writerId,
                        revision = (existing?.revision ?: 0L) + 1L, serverSeq = ++seq,
                    )
                    appliedManga++
                }
            }
            var appliedChapters = 0
            var clampedChapters = 0
            for (r in chapterRows) {
                val safeTs = sanitizeSyncTimestamp(r.updatedAt, now)
                if (safeTs != r.updatedAt) clampedChapters++
                val existing = chapters[r.id]
                val existingTime = existing?.updatedAt?.coerceAtMost(now + MAX_SYNC_FUTURE_SKEW_MS) ?: -1L
                if (existing == null || lwwRemoteWins(safeTs, r.writerId, existingTime, existing.writerId)) {
                    chapters[r.id] = ChapterSyncRow(
                        id = r.id, userId = userId, mangaId = r.mangaId, read = r.read, lastPageRead = r.lastPageRead,
                        updatedAt = safeTs, writerId = r.writerId,
                        revision = (existing?.revision ?: 0L) + 1L, serverSeq = ++seq,
                    )
                    appliedChapters++
                }
            }
            return SyncPushResponse(appliedManga, appliedChapters, clampedManga, clampedChapters, now)
        }

        override suspend fun legacyUpsertManga(dtos: List<MangaSyncDto>) = error("unused in delta test")
        override suspend fun legacyFetchChapterTimestamps(userId: String, ids: List<String>) = error("unused in delta test")
        override suspend fun legacyUpsertChapters(dtos: List<ChapterSyncDto>) = error("unused in delta test")

        override suspend fun pullMangaDelta(afterSeq: Long, limit: Int): List<MangaSyncRow> {
            val page = mangas.values.filter { it.serverSeq > afterSeq }.sortedBy { it.serverSeq }.take(limit)
            totalMangaRowsPulled += page.size
            return page
        }

        override suspend fun pullChapterDelta(afterSeq: Long, limit: Int): List<ChapterSyncRow> {
            chapterDeltaCalls++
            if (failChapterDeltaOnCall == chapterDeltaCalls) throw IllegalStateException("simulated page failure")
            val page = chapters.values.filter { it.serverSeq > afterSeq }.sortedBy { it.serverSeq }.take(limit)
            totalChapterRowsPulled += page.size
            lastChapterDeltaReturned = page.size
            return page
        }

        override suspend fun pullChaptersForManga(mangaIds: List<String>, afterId: String, limit: Int): List<ChapterSyncRow> {
            perMangaBackfillCalls++
            val set = mangaIds.toSet()
            val page = chapters.values.filter { it.mangaId in set && it.id > afterId }.sortedBy { it.id }.take(limit)
            totalChapterRowsPulled += page.size
            return page
        }

        override suspend fun legacyPullMangaPage(userId: String, from: Long, to: Long) = error("unused in delta test")
        override suspend fun legacyPullChapterPage(userId: String, from: Long, to: Long) = error("unused in delta test")
    }

    private class InMemorySyncSettingsState(var writerId: String) {
        var ownerId: String? = "u1"
        var lastChapterPushAt: Long = 0L
        var mangaPullSeq: Long = 0L
        var chapterPullSeq: Long = 0L
        var pendingChapterMangaIds: Set<String> = emptySet()
        var pendingRemoved: Set<String> = emptySet()
        var pendingRemovedTs: Map<String, Long> = emptyMap()
    }

    private class SyncHarness(
        server: InMemorySyncServer,
        localManga: MutableMap<String, MangaEntity>,
        localChapters: MutableMap<String, ChapterEntity>,
        writerId: String = "device-aaa",
        nowProvider: () -> Long,
    ) {
        val state = InMemorySyncSettingsState(writerId)
        var getAllLibraryChaptersCalls = 0

        private val authRepository: com.haise.jiyu.auth.AuthRepository = io.mockk.mockk {
            io.mockk.every { currentUserId() } returns "u1"
        }

        private val mangaRepository: com.haise.jiyu.data.repository.MangaRepository = io.mockk.mockk {
            io.mockk.coEvery { getAllLibraryManga() } answers { localManga.values.filter { it.inLibrary } }
            io.mockk.coEvery { getManga(any()) } answers { localManga[firstArg()] }
            io.mockk.coEvery { getMangasByIds(any()) } answers {
                firstArg<List<String>>().mapNotNull { localManga[it] }
            }
            io.mockk.coEvery { upsertAllManga(any()) } answers {
                firstArg<List<MangaEntity>>().forEach { localManga[it.id] = it }
            }
            io.mockk.coEvery { addExistingToLibrary(any(), any(), any()) } answers {
                val id = firstArg<String>()
                val ts = secondArg<Long>()
                val w = thirdArg<String>()
                localManga[id]?.let {
                    localManga[id] = it.copy(inLibrary = true, libraryStateChangedAt = ts, libraryStateWriterId = w)
                }
            }
            io.mockk.coEvery { removeFromLibrary(any(), any(), any(), any()) } answers {
                val id = firstArg<String>()
                val ts = secondArg<Long>()
                val w = thirdArg<String>()
                localManga[id]?.let {
                    localManga[id] = it.copy(inLibrary = false, libraryStateChangedAt = ts, libraryStateWriterId = w)
                }
            }
            io.mockk.coEvery { getAllLibraryChapters() } answers {
                getAllLibraryChaptersCalls++
                val libIds = localManga.values.filter { it.inLibrary }.map { it.id }.toSet()
                localChapters.values.filter { it.mangaId in libIds }
            }
            io.mockk.coEvery { getLibraryChaptersForSyncPush(any()) } answers {
                val minTs = firstArg<Long>()
                val libIds = localManga.values.filter { it.inLibrary }.map { it.id }.toSet()
                localChapters.values
                    .filter { it.mangaId in libIds && (minTs <= 0L || it.progressUpdatedAt >= minTs) }
                    .map {
                        com.haise.jiyu.data.db.ChapterSyncPushProjection(
                            it.id, it.mangaId, it.read, it.lastPageRead, it.progressUpdatedAt, it.progressWriterId,
                        )
                    }
            }
            io.mockk.coEvery { getChaptersForSyncPushByMangaIds(any(), any()) } answers {
                val ids = firstArg<List<String>>().toSet()
                val minTs = secondArg<Long>()
                localChapters.values
                    .filter { it.mangaId in ids && (minTs <= 0L || it.progressUpdatedAt >= minTs) }
                    .map {
                        com.haise.jiyu.data.db.ChapterSyncPushProjection(
                            it.id, it.mangaId, it.read, it.lastPageRead, it.progressUpdatedAt, it.progressWriterId,
                        )
                    }
            }
            io.mockk.coEvery { getChaptersByIds(any()) } answers {
                firstArg<List<String>>().mapNotNull { localChapters[it] }
            }
            io.mockk.coEvery { upsertAllChapters(any()) } answers {
                firstArg<List<ChapterEntity>>().forEach { localChapters[it.id] = it }
            }
            io.mockk.coEvery { countChaptersForMangas(any()) } answers {
                val ids = firstArg<List<String>>().toSet()
                localChapters.values.filter { it.mangaId in ids }.groupingBy { it.mangaId }.eachCount()
            }
        }

        private val settings: com.haise.jiyu.settings.SettingsRepository = io.mockk.mockk {
            io.mockk.every { localDataOwnerId } answers { kotlinx.coroutines.flow.flowOf(state.ownerId) }
            io.mockk.coEvery { setLocalDataOwnerId(any()) } answers {
                state.ownerId = firstArg()
                androidx.datastore.preferences.core.emptyPreferences()
            }
            io.mockk.every { syncLastChapterPushAt } answers { kotlinx.coroutines.flow.flowOf(state.lastChapterPushAt) }
            io.mockk.coEvery { setSyncLastChapterPushAt(any()) } answers {
                state.lastChapterPushAt = firstArg()
                androidx.datastore.preferences.core.emptyPreferences()
            }
            io.mockk.every { syncLastMangaPullSeq } answers { kotlinx.coroutines.flow.flowOf(state.mangaPullSeq) }
            io.mockk.every { syncLastChapterPullSeq } answers { kotlinx.coroutines.flow.flowOf(state.chapterPullSeq) }
            io.mockk.every { syncPendingChapterMangaIds } answers { kotlinx.coroutines.flow.flowOf(state.pendingChapterMangaIds) }
            io.mockk.coEvery { updateSyncPullState(any(), any(), any()) } answers {
                state.mangaPullSeq = firstArg()
                state.chapterPullSeq = secondArg()
                state.pendingChapterMangaIds = thirdArg()
                androidx.datastore.preferences.core.emptyPreferences()
            }
            io.mockk.coEvery { resetSyncPullState() } answers {
                state.mangaPullSeq = 0L
                state.chapterPullSeq = 0L
                state.pendingChapterMangaIds = emptySet()
                androidx.datastore.preferences.core.emptyPreferences()
            }
            io.mockk.every { pendingRemovedMangaIds } answers { kotlinx.coroutines.flow.flowOf(state.pendingRemoved) }
            io.mockk.every { pendingRemovedMangaTimestamps } answers { kotlinx.coroutines.flow.flowOf(state.pendingRemovedTs) }
            io.mockk.coEvery { clearPendingRemovedMangaIds(any()) } answers {
                val clear = firstArg<Set<String>>()
                state.pendingRemoved = state.pendingRemoved - clear
                state.pendingRemovedTs = state.pendingRemovedTs - clear
                androidx.datastore.preferences.core.emptyPreferences()
            }
            io.mockk.coEvery { getOrCreateSyncWriterId() } answers { state.writerId }
        }

        val repo = SyncRepository(server, authRepository, mangaRepository, settings, nowProvider)
    }
}
