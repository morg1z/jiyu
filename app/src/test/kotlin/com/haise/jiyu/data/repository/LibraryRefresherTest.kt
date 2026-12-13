package com.haise.jiyu.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.download.DownloadQueue
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.data.repository.SourceContentCache
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.mangadex.MangaDexSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LibraryRefresherTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var sourceManager: SourceManager
    private lateinit var downloadQueue: DownloadQueue

    private fun sManga() = SManga(
        sourceId = "testsrc",
        url = "https://test/series/x",
        title = "Test Series",
        coverUrl = null,
    )

    private fun chapters(vararg numbers: Float) = numbers.map { n ->
        SChapter(
            sourceId = "testsrc",
            mangaUrl = "https://test/series/x",
            url = "https://test/chapter/$n",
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
        downloadQueue = mockk(relaxed = true)
    }

    @After
    fun tearDown() { db.close() }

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

    private fun refresher(repo: MangaRepository) = LibraryRefresher(repo, downloadQueue)

    private suspend fun seedManga(id: String, autoDownload: Boolean = false) {
        db.mangaDao().upsert(
            MangaEntity(
                id = id, sourceId = "testsrc", url = sManga().url, title = "Test Series",
                coverUrl = null, description = "desc", status = "Vychází",
                inLibrary = true, addedAt = 500L, autoDownload = autoDownload,
            )
        )
    }

    private fun mangaEntity(id: String, autoDownload: Boolean = false) = MangaEntity(
        id = id, sourceId = "testsrc", url = sManga().url, title = "Test Series",
        coverUrl = null, description = "desc", status = "Vychází",
        inLibrary = true, addedAt = 500L, autoDownload = autoDownload,
    )

    private fun stubSource(items: List<SChapter>, latencyMs: Long = 0) {
        val source = mockk<MangaSource>()
        coEvery { source.getChapterList(any()) } coAnswers {
            if (latencyMs > 0) delay(latencyMs)
            items
        }
        coEvery { sourceManager.getById("testsrc") } returns source
    }

    @Test
    fun `concurrent refresh of same title runs the fetch only once`() = runTest {
        // JIYU-113: sdilene per-title zamky - dva soubezne refresh pozadavky (worker +
        // rucni sweep) titul nestahnou dvakrat; druhy se preskoci jako locked.
        seedManga("m1")
        stubSource(chapters(1f, 2f), latencyMs = 300)
        // prvni naplneni - baseline
        refresher(repository(db.chapterDao())).refreshTitle(mangaEntity("m1"))
        stubSource(chapters(1f, 2f, 3f), latencyMs = 300)

        val r = refresher(repository(db.chapterDao()))
        val results = listOf(
            async { r.refreshTitle(mangaEntity("m1")) },
            async { r.refreshTitle(mangaEntity("m1")) },
        ).awaitAll()
        val locked = results.count { it.skippedLocked }
        val fetched = results.count { !it.skippedLocked }
        assertEquals("prave jeden z dvojice muze provest fetch", 1, fetched)
        assertEquals("druhy musi byt skippedLocked", 1, locked)
    }

    @Test
    fun `auto download enqueues deduped new chapters from any path`() = runTest {
        // JIYU-113: auto-download se spousti ze sdilene pipeline, ne jen z workera -
        // rucni refresh tak titul s autoDownload nespotrebovava novinky bez stazeni.
        seedManga("m1", autoDownload = true)
        stubSource(chapters(1f, 2f))
        refresher(repository(db.chapterDao())).refreshTitle(mangaEntity("m1", autoDownload = true))
        coVerify(exactly = 0) { downloadQueue.enqueue(any(), any()) }

        stubSource(chapters(1f, 2f, 3f, 4f))
        val result = refresher(repository(db.chapterDao())).refreshTitle(mangaEntity("m1", autoDownload = true))
        assertEquals(2, result.uniqueNewChapters.size)
        coVerify(exactly = 2) { downloadQueue.enqueue(any(), any()) }
    }

    @Test
    fun `aggregator variants are deduped per chapter number in the result`() = runTest {
        seedManga("m1")
        stubSource(chapters(1f))
        refresher(repository(db.chapterDao())).refreshTitle(mangaEntity("m1"))

        // dve varianty tehoz cisla (ruzne skupiny/URL) - vysledek hlasi jednu novinku
        val variants = chapters(2f) + chapters(2f).map {
            it.copy(url = it.url + "-g2", scanlationGroup = "other")
        }
        stubSource(chapters(1f) + variants)
        val result = refresher(repository(db.chapterDao())).refreshTitle(mangaEntity("m1"))
        assertEquals(1, result.uniqueNewChapters.size)
    }

    @Test
    fun `batch isolates failures per title`() = runTest {
        // Jeden padly zdroj nezabiji davku - uspesny titul se refreshne, chyba se
        // hlasi jen u toho padleho.
        seedManga("m1")
        db.mangaDao().upsert(mangaEntity("m2").copy(sourceId = "deadsrc"))
        val okSource = mockk<MangaSource>()
        coEvery { okSource.getChapterList(any()) } returns chapters(1f)
        val badSource = mockk<MangaSource>()
        coEvery { badSource.getChapterList(any()) } throws RuntimeException("dead source")
        coEvery { sourceManager.getById("testsrc") } returns okSource
        coEvery { sourceManager.getById("deadsrc") } returns badSource

        val results = refresher(repository(db.chapterDao())).refreshBatch(
            listOf(mangaEntity("m1"), mangaEntity("m2").copy(sourceId = "deadsrc"))
        )
        assertEquals(2, results.size)
        val ok = results.first { it.manga.id == "m1" }
        val bad = results.first { it.manga.id == "m2" }
        assertTrue("uspesny titul nema chybu", !ok.failed)
        assertTrue("padly titul hlasi chybu", bad.failed)
        assertTrue("padly titul nese vyjimku", bad.error != null)
    }

}
