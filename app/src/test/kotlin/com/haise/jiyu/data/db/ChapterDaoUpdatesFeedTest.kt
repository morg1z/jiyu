package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Sémantika feedu Novinek ([ChapterDao.observeUpdates]) - hlídá, že výkonnostní přepis
 * na window funkce (JIYU-107) zachoval přesná pravidla: vyloučení zakladního naplnění,
 * deduplikace skupinových verzí na nejdřív objeveného reprezentanta, filtr knihovny
 * a pravidlo "nejvýše 20 nejnovějších kapitol na titul".
 */
@RunWith(RobolectricTestRunner::class)
class ChapterDaoUpdatesFeedTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ChapterDao

    private fun manga(id: String, inLibrary: Boolean = true, addedAt: Long = 1_000L) = MangaEntity(
        id = id, sourceId = "src", url = "/$id", title = "T-$id", coverUrl = null,
        description = null, status = null, inLibrary = inLibrary, addedAt = addedAt,
    )

    private fun chapter(id: String, mangaId: String, number: Float, discoveredAt: Long, language: String? = null) = ChapterEntity(
        id = id, mangaId = mangaId, sourceId = "src", url = "/$id", name = "Ch $number",
        chapterNumber = number, dateUpload = 0L, discoveredAt = discoveredAt, language = language,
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
    fun `update download indicator tracks the displayed edition`() = runTest {
        db.mangaDao().upsert(manga("m1"))
        dao.insertNewOnly(listOf(
            chapter("baseline", "m1", 1f, 1_001L),
            chapter("first", "m1", 2f, 2_000L, "fr"),
            chapter("english", "m1", 2f, 2_001L, "en"),
        ))
        dao.setDownloadStatus("first", DownloadStatus.DOWNLOADED)
        assertEquals(DownloadStatus.NOT_DOWNLOADED, dao.observeUpdates().first().single().downloadStatus)
        dao.setDownloadStatus("english", DownloadStatus.QUEUED)
        assertEquals(DownloadStatus.QUEUED, dao.observeUpdates().first().single().downloadStatus)
    }

    @Test
    fun `baseline batch discovered with the title never appears, later discoveries do`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        // Zakladni naplneni: prvni davka sdili minimalni discoveredAt.
        dao.insertNewOnly((1..5).map { chapter("c$it", "m1", it.toFloat(), discoveredAt = 1_005L) })
        // Nove objevene kapitoly pozdeji.
        dao.insertNewOnly(listOf(
            chapter("c6", "m1", 6f, discoveredAt = 2_000L),
            chapter("c7", "m1", 7f, discoveredAt = 3_000L),
        ))

        val feed = dao.observeUpdates().first()

        assertEquals(listOf("c7", "c6"), feed.map { it.chapterId })
    }

    @Test
    fun `scanlation group duplicates collapse to the earliest discovered representative`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        dao.insertNewOnly(listOf(chapter("c1", "m1", 1f, discoveredAt = 1_005L)))
        // Kapitola 7 ve dvou skupinovych verzich - ve feedu smi byt jen ta nejdriv objevena.
        dao.insertNewOnly(listOf(
            chapter("c7-groupA", "m1", 7f, discoveredAt = 2_000L),
            chapter("c7-groupB", "m1", 7f, discoveredAt = 2_100L),
        ))

        val feed = dao.observeUpdates().first()

        assertEquals(listOf("c7-groupA"), feed.map { it.chapterId })
    }

    @Test
    fun `chapters of titles outside the library never appear`() = runTest {
        db.mangaDao().upsert(manga("m-out", inLibrary = false, addedAt = 1_000L))
        dao.insertNewOnly(listOf(
            chapter("c1", "m-out", 1f, discoveredAt = 1_005L),
            chapter("c2", "m-out", 2f, discoveredAt = 2_000L),
        ))

        assertTrue(dao.observeUpdates().first().isEmpty())
    }

    @Test
    fun `only the 20 newest chapters per title stay in the feed`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        dao.insertNewOnly(listOf(chapter("c-base", "m1", 1f, discoveredAt = 1_005L)))
        // 25 kapitol objevenych postupne po baseline - kazda s vlastnim cislem i timestampem.
        val discovered = (1..25).map { chapter("c-n$it", "m1", (it + 1).toFloat(), discoveredAt = 2_000L + it) }
        dao.insertNewOnly(discovered)

        val feed = dao.observeUpdates().first().map { it.chapterId }

        // Nejnovjsich 20 (c-n25 az c-n6); c-n5 a starsi maji >= 20 novejsich cisel a vypadnou.
        assertEquals((25 downTo 6).map { "c-n$it" }, feed)
    }

    @Test
    fun `a chapter rediscovered in a later batch does not reappear with a new timestamp`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        dao.insertNewOnly(listOf(
            chapter("c1", "m1", 1f, discoveredAt = 1_005L),
            chapter("c2", "m1", 2f, discoveredAt = 2_000L),
        ))
        // Ta sama kapitola (stejne id) se pri refreshi znovu nevlozi - insertNewOnly ji zachova;
        // feed tak ukazuje jen skutecne nove objeveni.
        dao.insertNewOnly(listOf(chapter("c2", "m1", 2f, discoveredAt = 9_999L)))

        val feed = dao.observeUpdates().first()

        assertEquals(listOf("c2"), feed.map { it.chapterId })
        assertEquals(2_000L, feed.single().let { dao.getById(it.chapterId)!!.discoveredAt })
    }

    // ── JIYU-111: jazykove aware dedup reprezentant ──────────────────────────

    @Test
    fun `english variant represents the chapter even when discovered after a foreign one`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        dao.insertNewOnly(listOf(chapter("c1", "m1", 1f, discoveredAt = 1_005L)))
        // Indoneska verze objevena DRIV, anglicka pozdeji - reprezentant musi byt EN,
        // jinak feed ukazuje cizojazycny nazev a tapnuti otevre kapitolu, kterou by
        // strict EN gate v agregatu vubec neotevrel.
        dao.insertNewOnly(listOf(
            chapter("c7-id", "m1", 7f, discoveredAt = 2_000L, language = "id"),
            chapter("c7-en", "m1", 7f, discoveredAt = 2_100L, language = "en"),
        ))

        val feed = dao.observeUpdates().first()

        assertEquals(listOf("c7-en"), feed.map { it.chapterId })
    }

    @Test
    fun `null language outranks an explicitly foreign variant`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        dao.insertNewOnly(listOf(chapter("c1", "m1", 1f, discoveredAt = 1_005L)))
        dao.insertNewOnly(listOf(
            chapter("c7-pt", "m1", 7f, discoveredAt = 2_000L, language = "pt-br"),
            chapter("c7-unknown", "m1", 7f, discoveredAt = 2_100L, language = null),
        ))

        val feed = dao.observeUpdates().first()

        assertEquals(listOf("c7-unknown"), feed.map { it.chapterId })
    }

    @Test
    fun `explicit english outranks null language`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        dao.insertNewOnly(listOf(chapter("c1", "m1", 1f, discoveredAt = 1_005L)))
        dao.insertNewOnly(listOf(
            chapter("c7-unknown", "m1", 7f, discoveredAt = 2_000L, language = null),
            chapter("c7-en", "m1", 7f, discoveredAt = 2_100L, language = "en-us"),
        ))

        val feed = dao.observeUpdates().first()

        assertEquals(listOf("c7-en"), feed.map { it.chapterId })
    }

    @Test
    fun `foreign-only chapter keeps its earliest discovered representative`() = runTest {
        db.mangaDao().upsert(manga("m1", addedAt = 1_000L))
        dao.insertNewOnly(listOf(chapter("c1", "m1", 1f, discoveredAt = 1_005L)))
        // Zadna EN/null varianta - kompletnost cislovani (stejne jako preferEnglishChapters
        // v detailu): reprezentant zustava nejdriv objeveny radek.
        dao.insertNewOnly(listOf(
            chapter("c7-id", "m1", 7f, discoveredAt = 2_000L, language = "id"),
            chapter("c7-vi", "m1", 7f, discoveredAt = 2_100L, language = "vi"),
        ))

        val feed = dao.observeUpdates().first()

        assertEquals(listOf("c7-id"), feed.map { it.chapterId })
    }
}
