package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import kotlinx.coroutines.test.runTest
import org.junit.After
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * insertNewOnly() se pouziva pri kazdem refreshi kapitol z API - MUSI zachovat
 * read/downloadStatus existujicich kapitol. upsertAll() se pouziva jen pri
 * importu zalohy, kde chceme prepsat i tyto stavy. Regrese v tomhle uz jednou
 * nastala (viz project_jiyu_implemented pamet), proto testovano explicitne.
 */
@RunWith(RobolectricTestRunner::class)
class ChapterDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ChapterDao

    private fun chapter(
        id: String,
        read: Boolean = false,
        status: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
        chapterNumber: Float = 1f,
    ) = ChapterEntity(
        id = id,
        mangaId = "manga-1",
        sourceId = "mangadex",
        url = "https://example.com/$id",
        name = "Chapter $chapterNumber",
        chapterNumber = chapterNumber,
        dateUpload = 0L,
        read = read,
        downloadStatus = status,
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.chapterDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `insertNewOnly preserves existing read and download state on refresh`() = runTest {
        dao.insertNewOnly(listOf(chapter("ch-1", read = true, status = DownloadStatus.DOWNLOADED)))

        // API refresh vraci stejnou kapitolu jako nepřečtenou a nestazenou
        dao.insertNewOnly(listOf(chapter("ch-1", read = false, status = DownloadStatus.NOT_DOWNLOADED)))

        val result = dao.getById("ch-1")!!
        assertEquals(true, result.read)
        assertEquals(DownloadStatus.DOWNLOADED, result.downloadStatus)
    }

    @Test
    fun `insertNewOnly still inserts genuinely new chapters`() = runTest {
        dao.insertNewOnly(listOf(chapter("ch-1")))
        dao.insertNewOnly(listOf(chapter("ch-1"), chapter("ch-2")))

        assertEquals(2, dao.countForManga("manga-1"))
    }

    @Test
    fun `upsertAll overwrites read and download state (backup restore)`() = runTest {
        dao.insertNewOnly(listOf(chapter("ch-1", read = true, status = DownloadStatus.DOWNLOADED)))

        dao.upsertAll(listOf(chapter("ch-1", read = false, status = DownloadStatus.NOT_DOWNLOADED)))

        val result = dao.getById("ch-1")!!
        assertEquals(false, result.read)
        assertEquals(DownloadStatus.NOT_DOWNLOADED, result.downloadStatus)
    }

    @Test
    fun `relink preserves read and download state while changing id and url`() = runTest {
        dao.insertNewOnly(listOf(chapter("old-id", read = true, status = DownloadStatus.DOWNLOADED, chapterNumber = 5f)))

        dao.relink(
            oldId = "old-id",
            newId = "new-id",
            newSourceId = "test",
            newUrl = "https://new.example.com/ch5",
            newName = "Chapter 5 (renamed)",
            dateUpload = 123456L,
            scanlationGroup = "Some Group",
            volume = "2",
            language = "en",
            groupsJson = null,
        )

        val relinked = dao.getById("new-id")!!
        assertEquals(true, relinked.read)
        assertEquals(DownloadStatus.DOWNLOADED, relinked.downloadStatus)
        assertEquals("https://new.example.com/ch5", relinked.url)
        assertEquals("Chapter 5 (renamed)", relinked.name)
        assertEquals("Some Group", relinked.scanlationGroup)
        assertEquals("en", relinked.language)
        assertNull(dao.getById("old-id"))
    }

    @Test
    fun `relink onto an already existing chapter id survives the collision`() = runTest {
        // Audit DB-2: canonical kapitola se mezitim objevila samostatne (napr. paraleni
        // refresh), takze UPDATE pk->pk narazi na existujici radek. Bez OR REPLACE by
        // SQLITE_CONSTRAINT_PRIMARYKEY shodila celou relink transakci v MangaRepository
        // a nechala polovicne prelinkovana data.
        dao.insertNewOnly(listOf(chapter("old-id", read = true, status = DownloadStatus.DOWNLOADED, chapterNumber = 5f)))
        dao.insertNewOnly(listOf(chapter("new-id", chapterNumber = 5f)))

        dao.relink(
            oldId = "old-id",
            newId = "new-id",
            newSourceId = "test",
            newUrl = "https://new.example.com/ch5",
            newName = "Chapter 5",
            dateUpload = 123456L,
            scanlationGroup = null,
            volume = null,
            language = null,
            groupsJson = null,
        )

        val relinked = dao.getById("new-id")!!
        // Prelinkovany radek vyhral a udrzel si svuj uzivatelsky stav.
        assertEquals(true, relinked.read)
        assertEquals(DownloadStatus.DOWNLOADED, relinked.downloadStatus)
        assertEquals("https://new.example.com/ch5", relinked.url)
        assertNull(dao.getById("old-id"))
    }

    @Test
    fun `setVerifiedPageCount writes count and isFallback without touching other fields`() = runTest {
        dao.insertNewOnly(listOf(chapter("ch-1", read = true, status = DownloadStatus.DOWNLOADED)))

        dao.setVerifiedPageCount("ch-1", count = 5, isFallback = false)

        val result = dao.getById("ch-1")!!
        assertEquals(5, result.verifiedPageCount)
        assertEquals(false, result.isFallbackSource)
        assertNull(result.fallbackChapterId)
        assertEquals(true, result.read)
        assertEquals(DownloadStatus.DOWNLOADED, result.downloadStatus)
    }

    @Test
    fun `setVerifiedPageCount can record a redirect to a better chapter`() = runTest {
        dao.insertNewOnly(listOf(chapter("short-ch", chapterNumber = 19f)))
        dao.insertNewOnly(listOf(chapter("better-ch", chapterNumber = 19f)))

        dao.setVerifiedPageCount("short-ch", count = 5, isFallback = false, fallbackChapterId = "better-ch")
        dao.setVerifiedPageCount("better-ch", count = 13, isFallback = true)

        val short = dao.getById("short-ch")!!
        assertEquals(5, short.verifiedPageCount)
        assertEquals(false, short.isFallbackSource)
        assertEquals("better-ch", short.fallbackChapterId)

        val better = dao.getById("better-ch")!!
        assertEquals(13, better.verifiedPageCount)
        assertEquals(true, better.isFallbackSource)
        assertNull(better.fallbackChapterId)
    }
    @Test
    fun `updateProgress persists verifiedPageCount only when a real page count is provided`() = runTest {
        dao.insertNewOnly(listOf(chapter("ch-1")))

        // Čtečka zná skutečný počet vykreslených stránek - zapíše ho jako online ověření.
        dao.updateProgress("ch-1", read = false, lastPageRead = 4, lastReadAt = 1000L, pageCount = 12)
        var result = dao.getById("ch-1")!!
        assertEquals(12, result.verifiedPageCount)
        assertEquals(4, result.lastPageRead)
        assertEquals(false, result.read)

        // Ruční označení (pageCount = 0) verifiedPageCount nemění - jinak by "označit
        // přečtené" z detailu přepsalo známý počet stránek nulou.
        dao.updateProgress("ch-1", read = true, lastPageRead = 0, lastReadAt = 0L)
        result = dao.getById("ch-1")!!
        assertEquals(12, result.verifiedPageCount)
        assertEquals(true, result.read)
    }

    @Test
    fun `propagateProgressToFallbackParents copies reader progress to the linked comick chapter`() = runTest {
        dao.insertNewOnly(listOf(chapter("comick-ch", chapterNumber = 12f).copy(sourceId = "comick")))
        dao.insertNewOnly(listOf(chapter("resolved-ch", chapterNumber = 12f)))
        dao.insertNewOnly(listOf(chapter("other-ch", chapterNumber = 7f)))
        dao.setFallbackTarget("comick-ch", "resolved-ch")

        // Rozčteno uprostřed - rodič dostane pozici, ale zůstane nepřečtený.
        dao.propagateProgressToFallbackParents("resolved-ch", read = false, lastPageRead = 5, lastReadAt = 100L, pageCount = 30)
        var parent = dao.getById("comick-ch")!!
        assertEquals(false, parent.read)
        assertEquals(5, parent.lastPageRead)
        assertEquals(30, parent.verifiedPageCount)

        // Dočteno - rodič se označí přečtený (dřív se to stalo hned při výběru zdroje).
        dao.propagateProgressToFallbackParents("resolved-ch", read = true, lastPageRead = 29, lastReadAt = 200L, pageCount = 30)
        parent = dao.getById("comick-ch")!!
        assertEquals(true, parent.read)
        assertEquals(29, parent.lastPageRead)

        // read se nikdy nesníží - pozdější zápis s read=false dočtené nerozbije.
        dao.propagateProgressToFallbackParents("resolved-ch", read = false, lastPageRead = 3, lastReadAt = 300L, pageCount = 30)
        parent = dao.getById("comick-ch")!!
        assertEquals(true, parent.read)

        // Kapitoly bez linku se propagace netýká.
        val other = dao.getById("other-ch")!!
        assertEquals(false, other.read)
        assertEquals(0, other.lastPageRead)
    }

    @Test
    fun `propagateProgressToFallbackParents ignores non-comick fallback links`() = runTest {
        // Propagace je urcena metadatovym ComicK rodicum - ne-ComicK radek s
        // fallback linkem (napr. obnoveny link z jineho toku) nesmi dostat
        // ComicK postupove zapisy (audit #16).
        dao.insertNewOnly(listOf(chapter("resolved-ch", chapterNumber = 12f)))
        dao.insertNewOnly(listOf(chapter("noncomick-ch", chapterNumber = 12f)))
        dao.setFallbackTarget("noncomick-ch", "resolved-ch")

        dao.propagateProgressToFallbackParents("resolved-ch", read = true, lastPageRead = 29, lastReadAt = 200L, pageCount = 30)
        val row = dao.getById("noncomick-ch")!!
        assertEquals(false, row.read)
        assertEquals(0, row.lastPageRead)
    }

    @Test
    fun `setFallbackTarget relinks the redirect and clears it on null`() = runTest {
        dao.insertNewOnly(listOf(chapter("comick-ch"), chapter("r1"), chapter("r2")))

        dao.setFallbackTarget("comick-ch", "r1")
        assertEquals("r1", dao.getById("comick-ch")!!.fallbackChapterId)

        // Pozdější výběr jiného zdroje link prostě přepíše.
        dao.setFallbackTarget("comick-ch", "r2")
        assertEquals("r2", dao.getById("comick-ch")!!.fallbackChapterId)

        dao.setFallbackTarget("comick-ch", null)
        assertNull(dao.getById("comick-ch")!!.fallbackChapterId)
    }

    @Test
    fun `chapters without a parsed number are counted individually, numbered duplicates still merge`() = runTest {
        dao.upsertAll(
            listOf(
                chapter("a", chapterNumber = 0f),
                chapter("b", chapterNumber = 0f),
                chapter("c", chapterNumber = 5f),
                chapter("d", chapterNumber = 5f, read = true), // stejné číslo od jiné skupiny, jedna už přečtená
            ),
        )

        val counts = dao.observeChapterCounts().first().single { it.mangaId == "manga-1" }

        assertEquals(3, counts.total)  // dvě bezčíselné + jedna kapitola 5
        assertEquals(2, counts.unread) // kapitola 5 je díky přečtené kopii přečtená
    }

    private fun manga(id: String, inLibrary: Boolean) = com.haise.jiyu.data.db.entity.MangaEntity(
        id = id, sourceId = "mangadex", url = "https://example.com/$id",
        title = "Test $id", coverUrl = null, description = null, status = null,
        inLibrary = inLibrary,
    )

    @Test
    fun `observeReadCount dedupes group duplicates and counts library manga only`() = runTest {
        // StatsDialog v Seznamu sdili stejny dedup+library scope jako rozsirene
        // Statistiky (countReadDistinctInLibrary) - driv prosty COUNT(read=1) nafukoval
        // ComicK skupinove duplicity a pocital i mimo knihovnu.
        db.mangaDao().upsert(manga("manga-1", inLibrary = true))
        db.mangaDao().upsert(manga("manga-2", inLibrary = false))
        dao.upsertAll(
            listOf(
                chapter("a", chapterNumber = 5f, read = true),  // skupina A kapitoly 5
                chapter("b", chapterNumber = 5f, read = true),  // skupina B - ta sama
                chapter("c", chapterNumber = 6f, read = true),  // samostatna kapitola 6
                chapter("d", chapterNumber = 7f),               // neprectena - nepocita
                chapter("e", chapterNumber = 1f, read = true).copy(mangaId = "manga-2"),
            ),
        )

        // 5 (sloucena skupinova duplicita) + 6 = 2; manga-2 neni v knihovne.
        assertEquals(2, dao.observeReadCount().first())
    }

    @Test
    fun `observeChapterCounts flat rewrite matches legacy nested group-by across duplicates, zeros, negatives and mixed read state`() = runTest {
        db.mangaDao().upsert(manga("m-mixed", inLibrary = true))
        db.mangaDao().upsert(manga("m-all-read", inLibrary = true))
        db.mangaDao().upsert(manga("m-browsed", inLibrary = false))
        dao.upsertAll(
            listOf(
                // m-mixed: 2x ch0 (one read, one unread), negative ch, fractional dupes, 3-copy ch5 (1 read), 2-copy ch6 (both read), 2-copy ch7 (both unread)
                chapter("z1", chapterNumber = 0f, read = true).copy(mangaId = "m-mixed", language = null),
                chapter("z2", chapterNumber = 0f, read = false).copy(mangaId = "m-mixed", language = "en"),
                chapter("neg1", chapterNumber = -1f, read = false).copy(mangaId = "m-mixed"),
                chapter("neg2", chapterNumber = -1f, read = true).copy(mangaId = "m-mixed"),
                chapter("f1", chapterNumber = 1.5f, read = false).copy(mangaId = "m-mixed", scanlationGroup = "G1"),
                chapter("f2", chapterNumber = 1.5f, read = true).copy(mangaId = "m-mixed", scanlationGroup = "G2"),
                chapter("c5a", chapterNumber = 5f, read = false).copy(mangaId = "m-mixed", language = "en"),
                chapter("c5b", chapterNumber = 5f, read = true).copy(mangaId = "m-mixed", language = "es"),
                chapter("c5c", chapterNumber = 5f, read = false).copy(mangaId = "m-mixed", language = null),
                chapter("c6a", chapterNumber = 6f, read = true).copy(mangaId = "m-mixed"),
                chapter("c6b", chapterNumber = 6f, read = true).copy(mangaId = "m-mixed"),
                chapter("c7a", chapterNumber = 7f, read = false).copy(mangaId = "m-mixed"),
                chapter("c7b", chapterNumber = 7f, read = false).copy(mangaId = "m-mixed"),
                // m-all-read: all distinct keys read -> unread = 0
                chapter("r1", chapterNumber = 1f, read = true).copy(mangaId = "m-all-read"),
                chapter("r2", chapterNumber = 2f, read = true).copy(mangaId = "m-all-read"),
                // m-browsed: out-of-library rows must still be included by observeChapterCounts
                chapter("b1", chapterNumber = 10f, read = false).copy(mangaId = "m-browsed"),
            ),
        )

        val actual = dao.observeChapterCounts().first().sortedBy { it.mangaId }

        val legacySql = """
            SELECT mangaId,
                   COUNT(*) AS total,
                   SUM(CASE WHEN anyRead = 0 THEN 1 ELSE 0 END) AS unread
            FROM (
                SELECT mangaId,
                       (CASE WHEN chapterNumber > 0 THEN CAST(chapterNumber AS TEXT) ELSE id END) AS chapterKey,
                       MAX(CASE WHEN read = 1 THEN 1 ELSE 0 END) AS anyRead
                FROM chapter
                GROUP BY mangaId, chapterKey
            )
            GROUP BY mangaId
            ORDER BY mangaId ASC
        """.trimIndent()
        val expected = buildList {
            db.openHelper.readableDatabase.query(legacySql).use { c ->
                while (c.moveToNext()) {
                    add(MangaChapterCount(mangaId = c.getString(0), total = c.getInt(1), unread = c.getInt(2)))
                }
            }
        }

        assertEquals(expected, actual)
        val byManga = actual.associateBy { it.mangaId }
        assertEquals(MangaChapterCount("m-mixed", total = 8, unread = 3), byManga["m-mixed"])
        assertEquals(MangaChapterCount("m-all-read", total = 2, unread = 0), byManga["m-all-read"])
        assertEquals(MangaChapterCount("m-browsed", total = 1, unread = 1), byManga["m-browsed"])

        // Library-scoped variant excludes non-library browsed manga while preserving exact counts.
        val libraryOnly = dao.observeLibraryChapterCounts().first().sortedBy { it.mangaId }
        assertEquals(
            listOf(
                MangaChapterCount("m-all-read", total = 2, unread = 0),
                MangaChapterCount("m-mixed", total = 8, unread = 3),
            ),
            libraryOnly,
        )
    }

    @Test
    fun `observeNonEmptyDownloads IN predicate covers every non-NOT_DOWNLOADED DownloadStatus and preserves ordering`() = runTest {
        // Guard against future enum additions silently omitted from the IN (...) list in ChapterDao.
        assertEquals(
            setOf(
                DownloadStatus.NOT_DOWNLOADED,
                DownloadStatus.QUEUED,
                DownloadStatus.DOWNLOADING,
                DownloadStatus.DOWNLOADED,
                DownloadStatus.ERROR,
            ),
            DownloadStatus.entries.toSet(),
        )

        dao.upsertAll(
            listOf(
                chapter("b-none", status = DownloadStatus.NOT_DOWNLOADED, chapterNumber = 1f).copy(mangaId = "manga-b"),
                chapter("b-err", status = DownloadStatus.ERROR, chapterNumber = 2f).copy(mangaId = "manga-b"),
                chapter("b-dl", status = DownloadStatus.DOWNLOADED, chapterNumber = 5f).copy(mangaId = "manga-b"),
                chapter("a-q", status = DownloadStatus.QUEUED, chapterNumber = 1f).copy(mangaId = "manga-a"),
                chapter("a-ing", status = DownloadStatus.DOWNLOADING, chapterNumber = 3f).copy(mangaId = "manga-a"),
                chapter("a-none", status = DownloadStatus.NOT_DOWNLOADED, chapterNumber = 4f).copy(mangaId = "manga-a"),
            ),
        )

        val actual = dao.observeNonEmptyDownloads().first()
        assertEquals(listOf("a-ing", "a-q", "b-dl", "b-err"), actual.map { it.id })
    }

    @Test
    fun `DATA-04 getLibraryChaptersForSyncPush filters by library membership and timestamp in SQL`() = runTest {
        fun testManga(id: String, inLibrary: Boolean) = com.haise.jiyu.data.db.entity.MangaEntity(
            id = id, sourceId = "mangadex", url = "/$id", title = "Title $id",
            coverUrl = null, description = null, status = null, inLibrary = inLibrary,
        )
        db.mangaDao().upsertAll(listOf(testManga("lib", inLibrary = true), testManga("browsed", inLibrary = false)))
        dao.upsertAll(
            listOf(
                chapter("old-lib", chapterNumber = 1f).copy(mangaId = "lib", progressUpdatedAt = 1_000L),
                chapter("new-lib", chapterNumber = 2f).copy(mangaId = "lib", progressUpdatedAt = 5_000L, read = true, lastPageRead = 4),
                chapter("new-browsed", chapterNumber = 1f).copy(mangaId = "browsed", progressUpdatedAt = 6_000L),
            ),
        )

        val incremental = dao.getLibraryChaptersForSyncPush(minProgressUpdatedAt = 3_000L)
        assertEquals(listOf("new-lib"), incremental.map { it.id })
        assertEquals(true, incremental.single().read)
        assertEquals(4, incremental.single().lastPageRead)

        val full = dao.getLibraryChaptersForSyncPush(minProgressUpdatedAt = 0L)
        assertEquals(setOf("old-lib", "new-lib"), full.map { it.id }.toSet())

        val removed = dao.getChaptersForSyncPushByMangaIds(listOf("browsed"), minProgressUpdatedAt = 3_000L)
        assertEquals(listOf("new-browsed"), removed.map { it.id })
    }

    @Test
    fun `DATA-17 updateProgress heals a poisoned +24h future progressUpdatedAt back to real time`() = runTest {
        val realNow = 1_800_000_000_000L
        val poisonedFuture = realNow + 86_400_000L
        db.mangaDao().upsertAll(
            listOf(
                com.haise.jiyu.data.db.entity.MangaEntity(
                    id = "m1", sourceId = "mangadex", url = "/m1", title = "M1",
                    coverUrl = null, description = null, status = null, inLibrary = true,
                ),
            ),
        )
        dao.upsertAll(
            listOf(
                chapter("c1", chapterNumber = 1f).copy(mangaId = "m1", read = true, progressUpdatedAt = poisonedFuture),
            ),
        )

        // Po opravě hodin uživatele další zápis vyhojí `progressUpdatedAt` místo nekonečného `poisoned + 1`
        dao.updateProgress(id = "c1", read = false, lastPageRead = 0, lastReadAt = 0L, progressChangedAt = realNow)
        assertEquals(realNow, dao.getById("c1")?.progressUpdatedAt)

        // Normální zápis ve stejné milisekundě ale dál zachovává monotónní +1 ms
        dao.updateProgress(id = "c1", read = true, lastPageRead = 2, lastReadAt = realNow, progressChangedAt = realNow)
        assertEquals(realNow + 1L, dao.getById("c1")?.progressUpdatedAt)
    }

    @Test
    fun `observeLibraryChapterCounts deduplicates positive chapter numbers and keeps unnumbered chapters distinct`() = runTest {
        db.mangaDao().upsertAll(
            listOf(
                com.haise.jiyu.data.db.entity.MangaEntity(
                    id = "m-lib", sourceId = "comick", url = "/m-lib", title = "Lib",
                    coverUrl = null, description = null, status = null, inLibrary = true,
                ),
                com.haise.jiyu.data.db.entity.MangaEntity(
                    id = "m-out", sourceId = "comick", url = "/m-out", title = "Out",
                    coverUrl = null, description = null, status = null, inLibrary = false,
                ),
            ),
        )
        dao.upsertAll(
            listOf(
                // Two editions of chapter 1: one read, one unread -> counts as 1 total, 0 unread
                chapter("c1-a", read = true, chapterNumber = 1f).copy(mangaId = "m-lib"),
                chapter("c1-b", read = false, chapterNumber = 1f).copy(mangaId = "m-lib"),
                // Chapter 2 unread -> +1 total, +1 unread
                chapter("c2", read = false, chapterNumber = 2f).copy(mangaId = "m-lib"),
                // Two distinct unnumbered chapters (0f): one read, one unread -> +2 total, +1 unread
                chapter("sp-a", read = true, chapterNumber = 0f).copy(mangaId = "m-lib"),
                chapter("sp-b", read = false, chapterNumber = 0f).copy(mangaId = "m-lib"),
                // Non-library manga must be excluded
                chapter("out-1", read = false, chapterNumber = 1f).copy(mangaId = "m-out"),
            ),
        )

        val libCounts = dao.observeLibraryChapterCounts().first()
        assertEquals(1, libCounts.size)
        assertEquals("m-lib", libCounts.single().mangaId)
        assertEquals(4, libCounts.single().total)
        assertEquals(2, libCounts.single().unread)

        val allCounts = dao.observeChapterCounts().first().associateBy { it.mangaId }
        assertEquals(2, allCounts.size)
        assertEquals(4, allCounts["m-lib"]?.total)
        assertEquals(2, allCounts["m-lib"]?.unread)
        assertEquals(1, allCounts["m-out"]?.total)
        assertEquals(1, allCounts["m-out"]?.unread)
    }
}
