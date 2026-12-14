package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * JIYU-35: kanonicke tituly a logicke kapitoly se v knihovne, recent a statistikach
 * pocitaji jednou. Fixture scenar: edice A (kap. 23, 24) + edice B (kap. 23, 24, 25)
 * sdlejici canonicalId ct-group-1 - cross-edition duplicity se slucuji, ruzna
 * logicka cisla se scitaji spravne.
 */
@RunWith(RobolectricTestRunner::class)
class CanonicalCountingTest {

    private lateinit var db: AppDatabase

    private fun manga(id: String, canonicalId: String = "", inLibrary: Boolean = true, addedAt: Long = 1_000L, favorite: Boolean = false, rating: Int? = null, lastReadAt: Long = 0L, lastReadChapterId: String? = null) = MangaEntity(
        id = id, sourceId = "src", url = "/$id", title = "T-$id", coverUrl = null,
        description = null, status = null, inLibrary = inLibrary, addedAt = addedAt,
        canonicalId = canonicalId, isFavorite = favorite, userRating = rating,
        lastReadAt = lastReadAt, lastReadChapterId = lastReadChapterId,
    )

    private fun chapter(id: String, mangaId: String, number: Float, read: Boolean = false, discoveredAt: Long = 5_000L) = ChapterEntity(
        id = id, mangaId = mangaId, sourceId = "src", url = "/$id", name = "Ch $number",
        chapterNumber = number, dateUpload = 0L, read = read, discoveredAt = discoveredAt,
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    /** Vlozi edicni fixture: A(23r, 24r) + B(23r, 24, 25) vse read-flag podle suffixu r. */
    private suspend fun seedEditions() {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-group-1"))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-group-1"))
        db.chapterDao().upsertAll(listOf(
            chapter("a-23", "ed-a", 23f, read = true),
            chapter("a-24", "ed-a", 24f, read = true),
            chapter("b-23", "ed-b", 23f, read = true),
            chapter("b-24", "ed-b", 24f),
            chapter("b-25", "ed-b", 25f),
        ))
    }

    // ── Statistiky: read/total pocitaji logicke kapitoly jednou napric edicemi ──

    @Test
    fun `read count dedupuje logicke kapitoly napric edicemi`() = runTest {
        seedEditions()
        // prectene: 23 (v A i B = 1 logicka) + 24 v A (1) = 2 logicke, ne 3 radky
        assertEquals(2, db.chapterDao().observeReadCount().first())
    }

    @Test
    fun `countReadDistinctInLibrary dedupuje cross-edition`() = runTest {
        seedEditions()
        assertEquals(2, db.chapterDao().countReadDistinctInLibrary())
    }

    @Test
    fun `countDistinctInLibrary pocita celkem logickych kapitol jednou`() = runTest {
        seedEditions()
        // celkove: 23 + 24 + 25 = 3 logicke (ne 5 radek)
        assertEquals(3, db.chapterDao().countDistinctInLibrary())
    }

    @Test
    fun `skupinove duplicity uvnitr jedne edice se slucuji jako driv`() = runTest {
        db.mangaDao().upsert(manga("m1"))
        db.chapterDao().upsertAll(listOf(
            chapter("m1-23-grp1", "m1", 23f, read = true),
            chapter("m1-23-grp2", "m1", 23f),
        ))
        // stejna kapitola od dvou scanlation skupin v jednom zdroji = 1
        assertEquals(1, db.chapterDao().countDistinctInLibrary())
        assertEquals(1, db.chapterDao().observeReadCount().first())
    }

    @Test
    fun `bezciselne kapitoly se cross-edition neslucuji`() = runTest {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-group-1"))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-group-1"))
        db.chapterDao().upsertAll(listOf(
            chapter("a-x", "ed-a", 0f, read = true),
            chapter("b-x", "ed-b", 0f, read = true),
        ))
        // obe bez cisla - nelze sparovat, kazda je vlastni entita
        assertEquals(2, db.chapterDao().observeReadCount().first())
    }

    @Test
    fun `titul bez canonicalId se pocita samostatne`() = runTest {
        db.mangaDao().upsert(manga("solo-1"))
        db.mangaDao().upsert(manga("solo-2"))
        db.chapterDao().upsertAll(listOf(
            chapter("s1-1", "solo-1", 1f, read = true),
            chapter("s2-1", "solo-2", 1f, read = true),
        ))
        // dva NEZAVISLE tituly s kapitolou 1 - nesmi se slit
        assertEquals(2, db.chapterDao().observeReadCount().first())
    }

    // ── Read history: distinct kapitoly cross-edition ──

    @Test
    fun `read history dedupuje cross-edition logicke kapitoly`() = runTest {
        seedEditions()
        db.readHistoryDao().record(ReadHistoryEntity(chapterId = "a-23", mangaId = "ed-a", mangaTitle = "T", coverUrl = null, chapterName = "Ch 23", readAt = 1L))
        db.readHistoryDao().record(ReadHistoryEntity(chapterId = "b-23", mangaId = "ed-b", mangaTitle = "T", coverUrl = null, chapterName = "Ch 23", readAt = 2L))
        db.readHistoryDao().record(ReadHistoryEntity(chapterId = "b-25", mangaId = "ed-b", mangaTitle = "T", coverUrl = null, chapterName = "Ch 25", readAt = 3L))
        // 23 v obou edicich = 1 logicka + 25 = 2 celkem (ne 3)
        assertEquals(2, db.readHistoryDao().countDistinctReadChapters())
    }

    @Test
    fun `read history prezije smazanou kapitolu fallbackem`() = runTest {
        db.readHistoryDao().record(ReadHistoryEntity(chapterId = "ghost", mangaId = "ghost-manga", mangaTitle = "T", coverUrl = null, chapterName = "Ch 1", readAt = 1L))
        assertEquals(1, db.readHistoryDao().countDistinctReadChapters())
    }

    // ── Recently added: jeden kanonicky titul jednou ──

    @Test
    fun `recently added dedupuje edice - reprezentant naposledy pridany`() = runTest {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-group-1", addedAt = 1_000L))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-group-1", addedAt = 2_000L))
        db.mangaDao().upsert(manga("solo", addedAt = 1_500L))
        val rows = db.mangaDao().observeRecentlyAdded("ALL", -1).first()
        assertEquals(2, rows.size)
        // ed-b pridana posledni = reprezentant grupy, poradi: ed-b(2000), solo(1500)
        assertEquals("ed-b", rows[0].id)
        assertEquals("solo", rows[1].id)
    }

    @Test
    fun `recently added bez grup chova se jako driv`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        db.mangaDao().upsert(manga("m2", addedAt = 2_000L))
        val rows = db.mangaDao().observeRecentlyAdded("ALL", -1).first()
        assertEquals(listOf("m2", "m1"), rows.map { it.id })
    }

    // ── Counts: oblibene a hodnocene kanonicky ──

    @Test
    fun `favorite count dedupuje edice`() = runTest {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-group-1", favorite = true))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-group-1", favorite = true))
        db.mangaDao().upsert(manga("solo", favorite = true))
        assertEquals(2, db.mangaDao().observeFavoriteCount().first())
    }

    @Test
    fun `rated count dedupuje edice`() = runTest {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-group-1", rating = 8))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-group-1", rating = 9))
        assertEquals(1, db.mangaDao().countRatedInLibrary())
    }

    // ── Recently read / continue reading: kanonicky titul jednou ──

    @Test
    fun `recently read dedupuje edice - reprezentant naposledy cteny`() = runTest {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-1", lastReadAt = 3_000L))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-1", lastReadAt = 9_000L))
        db.mangaDao().upsert(manga("solo", lastReadAt = 5_000L))
        val rows = db.mangaDao().observeRecentlyRead().first()
        assertEquals(2, rows.size)
        assertEquals("ed-b", rows[0].id)
        assertEquals("solo", rows[1].id)
    }

    @Test
    fun `continue reading dedupuje edice - progress aktivni edice`() = runTest {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-1", lastReadAt = 3_000L, lastReadChapterId = "a-23"))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-1", lastReadAt = 9_000L, lastReadChapterId = "b-24"))
        db.chapterDao().upsertAll(listOf(
            chapter("a-23", "ed-a", 23f), chapter("b-24", "ed-b", 24f),
        ))
        val rows = db.mangaDao().observeContinueReading("ALL", -1).first()
        assertEquals(1, rows.size)
        assertEquals("ed-b", rows[0].manga.id)
    }

    @Test
    fun `continue reading bez grup beze zmeny`() = runTest {
        db.mangaDao().upsert(manga("m1", lastReadAt = 3_000L, lastReadChapterId = "m1-1"))
        db.mangaDao().upsert(manga("m2", lastReadAt = 9_000L, lastReadChapterId = "m2-1"))
        db.chapterDao().upsertAll(listOf(chapter("m1-1", "m1", 1f), chapter("m2-1", "m2", 1f)))
        val rows = db.mangaDao().observeContinueReading("ALL", -1).first()
        assertEquals(2, rows.size)
        assertEquals("m2", rows[0].manga.id)
    }
// ── Widget snapshot: dedup edici + razeni podle lastReadAt ──

    @Test
    fun `widget snapshot dedupuje edice a vraci reprezentanta s nejnovejsim ctenim`() = runTest {
        db.mangaDao().upsert(manga("ed-a", canonicalId = "ct-group-1", lastReadAt = 100L, lastReadChapterId = "a-23"))
        db.mangaDao().upsert(manga("ed-b", canonicalId = "ct-group-1", lastReadAt = 200L, lastReadChapterId = "b-23"))
        db.mangaDao().upsert(manga("solo", canonicalId = "", lastReadAt = 150L, lastReadChapterId = "s-1"))
        db.chapterDao().upsertAll(listOf(
            chapter("a-23", "ed-a", 23f),
            chapter("b-23", "ed-b", 23f),
            chapter("s-1", "solo", 1f),
        ))
        val items = db.mangaDao().getContinueReadingSnapshot(4)
        // 2 radky (ne 3): kanonicka grupa je jedna polozka + solo titul
        assertEquals(2, items.size)
        // reprezentant grupy = ed-b (lastReadAt 200), razeni: ed-b(200), solo(150)
        assertEquals("ed-b", items[0].manga.id)
        assertEquals("solo", items[1].manga.id)
        // chapter metadata z LEFT JOINu nalezena
        assertEquals(23f, items[0].lastChapterNumber)
    }

    @Test
    fun `widget snapshot ignoruje tituly bez progressu a mimo knihovnu`() = runTest {
        db.mangaDao().upsert(manga("no-progress", lastReadAt = 0L))
        db.mangaDao().upsert(manga("not-in-lib", inLibrary = false, lastReadAt = 100L, lastReadChapterId = "x-1"))
        db.mangaDao().upsert(manga("reading", lastReadAt = 50L, lastReadChapterId = "r-1"))
        db.chapterDao().upsertAll(listOf(chapter("r-1", "reading", 5f), chapter("x-1", "not-in-lib", 1f)))
        val items = db.mangaDao().getContinueReadingSnapshot(4)
        assertEquals(1, items.size)
        assertEquals("reading", items[0].manga.id)
    }

    @Test
    fun `widget snapshot respektuje limit`() = runTest {
        for (i in 1..5) {
            db.mangaDao().upsert(manga("m-$i", lastReadAt = i * 10L, lastReadChapterId = "c-$i"))
            db.chapterDao().upsertAll(listOf(chapter("c-$i", "m-$i", 1f)))
        }
        val items = db.mangaDao().getContinueReadingSnapshot(3)
        assertEquals(3, items.size)
        assertEquals("m-5", items[0].manga.id)
    }

}
