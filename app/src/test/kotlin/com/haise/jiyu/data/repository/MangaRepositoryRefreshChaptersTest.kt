package com.haise.jiyu.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.mangadex.MangaDexSource
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pokryva [MangaRepository.refreshChapters] razitko `lastChapterRefreshAt` (JIYU-23):
 * smy se zapisovat az PO uspesnem dokonceni DB zapisu. Drive se psalo rovnou po
 * fetchi, takze selhani insertu zanechalo falesne cerstve razitko - a titul by pak
 * auto-refresh-on-open preskocil, pritom data v DB vubec nebyla.
 *
 * Vzor harnessu viz [MangaRepositoryRefreshDetailsTest].
 */
@RunWith(RobolectricTestRunner::class)
class MangaRepositoryRefreshChaptersTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var sourceManager: SourceManager

    private fun sManga() = SManga(
        sourceId = "comick",
        url = "https://comick.dev/comic/test-series",
        title = "Test Series",
        coverUrl = null,
    )

    private fun chapters(vararg numbers: Float) = numbers.map { n ->
        SChapter(
            sourceId = "comick",
            mangaUrl = "https://comick.dev/comic/test-series",
            url = "https://comick.dev/chapter/$n",
            name = "Chapter $n",
            chapterNumber = n,
            dateUpload = 1000L,
        )
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sourceManager = mockk()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun repository(chapterDao: ChapterDao): MangaRepository = MangaRepository(
        sourceManager, db.mangaDao(), chapterDao, db.categoryDao(), db.customSourceDao(),
        mockk<MangaDexSource>(relaxed = true),
        mangaUpdatesRepository = mockk(relaxed = true),
        manualTranslationDao = mockk(relaxed = true),
        readHistoryDao = mockk(relaxed = true),
        translatedPageDao = mockk(relaxed = true),
        translatedNovelDao = mockk(relaxed = true),
        settings = mockk(relaxed = true),
        db = db,
        context = context,
        contentCache = SourceContentCache(),
        pageGapFiller = com.haise.jiyu.source.PageGapFiller(
            crossSourceSearch = mockk(relaxed = true),
            mangaDao = db.mangaDao(),
            chapterDao = db.chapterDao(),
            translatedPageDao = db.translatedPageDao(),
            context = context,
            httpClient = okhttp3.OkHttpClient(),
        ),
    )

    private suspend fun seedManga(id: String) {
        db.mangaDao().upsert(
            com.haise.jiyu.data.db.entity.MangaEntity(
                id = id, sourceId = "comick", url = sManga().url, title = "Test Series",
                coverUrl = null, description = "desc", status = "Vychází",
                inLibrary = true, addedAt = 500L,
            )
        )
    }

    private fun stubSource(items: List<SChapter>) {
        val source = mockk<MangaSource>()
        coEvery { source.getChapterList(any()) } returns items
        coEvery { sourceManager.getById("comick") } returns source
    }

    @Test
    fun `successful refresh writes chapters and only then the refresh timestamp`() = runTest {
        seedManga("m1")
        stubSource(chapters(1f, 2f, 3f))

        repository(db.chapterDao()).refreshChapters("m1", sManga())

        assertEquals(3, db.chapterDao().getAllForManga("m1").size)
        assertTrue(db.mangaDao().getById("m1")!!.lastChapterRefreshAt > 0L)
    }

    @Test
    fun `failed insert leaves refresh timestamp at zero`() = runTest {
        seedManga("m1")
        stubSource(chapters(1f, 2f))
        // insertNewOnly haze vyjimku - simulace crash/IO chyby behem zapisu davky.
        val failingDao = spyk(db.chapterDao())
        coEvery { failingDao.insertNewOnly(any()) } throws RuntimeException("disk full")

        runCatching { repository(failingDao).refreshChapters("m1", sManga()) }

        assertEquals(
            "razitko se nesmi zapsat, kdyz data v DB nejsou",
            0L, db.mangaDao().getById("m1")!!.lastChapterRefreshAt,
        )
    }

    @Test
    fun `empty chapter list is a valid response and still writes the timestamp`() = runTest {
        // Titul bez kapitol je platna odpoved zdroje - razitko se zapisovat ma,
        // jinak by se titul bez kapitol fetchoval donekonecna pri kazdem otevreni.
        seedManga("m1")
        stubSource(emptyList())

        repository(db.chapterDao()).refreshChapters("m1", sManga())

        assertTrue(db.mangaDao().getById("m1")!!.lastChapterRefreshAt > 0L)
    }

    @Test
    fun `discoveredAt baseline semantics survive the timestamp reordering`() = runTest {
        // Prvni naplneni (previousMax = null): zadne "nove" kapitoly se nehlasi.
        seedManga("m1")
        stubSource(chapters(1f, 2f))
        val firstNew = repository(db.chapterDao()).refreshChapters("m1", sManga())
        assertTrue(firstNew.isEmpty())

        // Druhy refresh s novou kapitolou po pridani: hlasi se jen ta nova.
        stubSource(chapters(1f, 2f, 3f))
        val secondNew = repository(db.chapterDao()).refreshChapters("m1", sManga())
        assertEquals(listOf(3f), secondNew.map { it.chapterNumber })
    }
}
