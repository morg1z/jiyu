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
}
