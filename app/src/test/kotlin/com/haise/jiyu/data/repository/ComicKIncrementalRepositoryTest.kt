package com.haise.jiyu.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.settings.FakeDataStore
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comick.ComicKIncrementalPolicy
import com.haise.jiyu.source.comick.ComicKSource
import com.haise.jiyu.source.mangadex.MangaDexSource
import com.haise.jiyu.source.redirectingClient
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end integrační testy (JIYU-109/116): reálná [ComicKSource] nad [MockWebServer]
 * + [MangaRepository.refreshChaptersInternal] + reálná in-memory Room DB.
 * Ověřuje persistenci watermarku, bezpečnostní invariant proti ztrátě kapitol (backfill,
 * zrušení, prázdná odpověď, desetinné díly, 7denní safety net), zákaz mazání DB záznamů
 * a atomické odložení zápisu watermarku až po úspěšném DB insertu.
 */
@RunWith(RobolectricTestRunner::class)
class ComicKIncrementalRepositoryTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var server: MockWebServer
    private lateinit var comicKSource: ComicKSource
    private lateinit var sourceManager: SourceManager
    private val requestedPaths = CopyOnWriteArrayList<String>()

    private val mangaId = "comick::https://api.comick.dev/comic/test-series"
    private val sManga = SManga(
        sourceId = "comick",
        url = "https://api.comick.dev/comic/test-series",
        title = "Test Series",
        coverUrl = null,
    )

    private val t0 = 1_700_000_000_000L
    private val oneDayMs = 24L * 60 * 60 * 1000L
    private val sevenDaysMs = ComicKIncrementalPolicy.FULL_SCAN_INTERVAL_MS

    private data class ChapterRow(val hid: String, val chap: String, val lang: String = "en")

    private var remoteChapters: List<ChapterRow> = emptyList()
    private var includeTotal: Boolean = true

    private fun pageJson(page: Int, limit: Int): String {
        val from = (page - 1) * limit
        val slice = if (from >= remoteChapters.size) emptyList() else remoteChapters.subList(from, minOf(from + limit, remoteChapters.size))
        val items = slice.joinToString(",") { r ->
            """{"hid":"${r.hid}","chap":"${r.chap}","vol":null,"title":null,"lang":"${r.lang}","created_at":"2026-01-01T00:00:00Z"}"""
        }
        val totalPart = if (includeTotal) ""","total":${remoteChapters.size},"limit":$limit""" else ""
        return """{"chapters":[$items]$totalPart}"""
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when {
                    path == "/comic/test-series" ->
                        MockResponse().setBody("""{"comic":{"hid":"hid_1","title":"Test Series"}}""")
                    path.startsWith("/comic/hid_1/chapters") -> {
                        val page = Regex("""[?&]page=(\d+)""").find(path)?.groupValues?.get(1)?.toInt() ?: 1
                        val limit = Regex("""[?&]limit=(\d+)""").find(path)?.groupValues?.get(1)?.toInt() ?: 60
                        MockResponse().setBody(pageJson(page, limit))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        comicKSource = ComicKSource(redirectingClient(server), SettingsRepository(FakeDataStore()))
        sourceManager = mockk()
        coEvery { sourceManager.getById("comick") } returns comicKSource
    }

    @After
    fun tearDown() {
        server.shutdown()
        db.close()
    }

    private fun repository(chapterDao: ChapterDao = db.chapterDao()): MangaRepository = MangaRepository(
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

    private suspend fun seedComickManga(comickHid: String? = "hid_1") {
        db.mangaDao().upsert(
            MangaEntity(
                id = mangaId,
                sourceId = "comick",
                url = sManga.url,
                title = sManga.title,
                coverUrl = null,
                description = "desc",
                status = "Vychází",
                inLibrary = true,
                addedAt = 500L,
                comickHid = comickHid,
            )
        )
    }

    @Test
    fun `full lifecycle - incremental head update, deep backfill, non-destructive cancel, empty guard, and safety net`() = runTest {
        seedComickManga(comickHid = "hid_1")
        val repo = repository()

        // 1. Baseline (200 kapitol = 4 stránky): full scan, nic se nehlásí jako nové.
        remoteChapters = (200 downTo 1).map { n -> ChapterRow("ch_$n", n.toString()) }
        requestedPaths.clear()
        val baselineNew = repo.refreshChaptersInternal(mangaId, sManga, nowMs = t0)
        assertTrue(baselineNew.isEmpty())
        assertEquals(200, db.chapterDao().countForManga(mangaId))
        val stateAfterBaseline = db.chapterDao().getChapterFeedState(mangaId)!!
        assertEquals(t0, stateAfterBaseline.lastFullScanAt)
        assertEquals(200, stateAfterBaseline.lastRemoteTotal)
        // comickHid byl známý -> žádný /comic/test-series dotaz.
        assertTrue(requestedPaths.none { it == "/comic/test-series" })

        // Označíme Ch. 150 jako přečtenou - nesmí se nikdy smazat ani při zrušení na serveru!
        val ch150Id = "comick::https://api.comick.dev/chapter/ch_150"
        db.chapterDao().updateProgress(ch150Id, read = true, lastPageRead = 12, lastReadAt = t0 + 100L)

        // 2. Den 1: nová desetinná kapitola 200.5 na hlavě -> JEN 1 HTTP request!
        remoteChapters = listOf(ChapterRow("ch_200_5", "200.5")) + remoteChapters
        requestedPaths.clear()
        val day1New = repo.refreshChaptersInternal(mangaId, sManga, nowMs = t0 + oneDayMs)
        assertEquals(listOf(200.5f), day1New.map { it.chapterNumber })
        assertEquals(1, requestedPaths.size)
        assertEquals(201, db.chapterDao().countForManga(mangaId))
        assertEquals(t0, db.chapterDao().getChapterFeedState(mangaId)!!.lastFullScanAt)
        assertEquals(201, db.chapterDao().getChapterFeedState(mangaId)!!.lastRemoteTotal)

        // 3. Den 2: hluboký backfill Ch. 42.5 na 4. stránce -> eskalace na full scan, JIYU-112 hlásí 42.5!
        val withBackfill = remoteChapters.toMutableList()
        withBackfill.add(withBackfill.indexOfFirst { it.chap == "43" } + 1, ChapterRow("ch_42_5", "42.5"))
        remoteChapters = withBackfill
        requestedPaths.clear()
        val day2New = repo.refreshChaptersInternal(mangaId, sManga, nowMs = t0 + 2 * oneDayMs)
        assertEquals(listOf(42.5f), day2New.map { it.chapterNumber })
        assertEquals(4, requestedPaths.size)
        assertEquals(202, db.chapterDao().countForManga(mangaId))
        assertEquals(t0 + 2 * oneDayMs, db.chapterDao().getChapterFeedState(mangaId)!!.lastFullScanAt)
        assertEquals(202, db.chapterDao().getChapterFeedState(mangaId)!!.lastRemoteTotal)

        // 4. Den 3: server zrušil Ch. 150 -> full scan, ale Ch. 150 i její read stav v DB zůstávají nedotčené!
        remoteChapters = remoteChapters.filterNot { it.hid == "ch_150" }
        requestedPaths.clear()
        val day3New = repo.refreshChaptersInternal(mangaId, sManga, nowMs = t0 + 3 * oneDayMs)
        assertTrue(day3New.isEmpty())
        assertEquals(202, db.chapterDao().countForManga(mangaId))
        val ch150AfterCancel = db.chapterDao().getById(ch150Id)!!
        assertTrue("zrušená kapitola nesmí ztratit čtecí pokrok", ch150AfterCancel.read)
        assertEquals(12, ch150AfterCancel.lastPageRead)
        assertEquals(201, db.chapterDao().getChapterFeedState(mangaId)!!.lastRemoteTotal)

        // 5. Den 4: dočasná prázdná odpověď -> žádná kapitola nesmazána, watermark nedotčen!
        val savedArchive = remoteChapters
        val stateBeforeEmpty = db.chapterDao().getChapterFeedState(mangaId)!!
        remoteChapters = emptyList()
        val day4New = repo.refreshChaptersInternal(mangaId, sManga, nowMs = t0 + 4 * oneDayMs)
        assertTrue(day4New.isEmpty())
        assertEquals(202, db.chapterDao().countForManga(mangaId))
        assertEquals(stateBeforeEmpty, db.chapterDao().getChapterFeedState(mangaId))

        // 6. Den 10 (safety net po 7+ dnech): server současně smazal Ch. 10 a backfiloval Ch. 77.5
        //    (čistá změna `total` = 0!). Periodický full scan ji spolehlivě objeví!
        remoteChapters = savedArchive.filterNot { it.hid == "ch_10" }.toMutableList().apply {
            add(indexOfFirst { it.chap == "78" } + 1, ChapterRow("ch_77_5", "77.5"))
        }
        requestedPaths.clear()
        val day10New = repo.refreshChaptersInternal(mangaId, sManga, nowMs = t0 + 3 * oneDayMs + sevenDaysMs)
        assertEquals(listOf(77.5f), day10New.map { it.chapterNumber })
        assertEquals(4, requestedPaths.size)
        assertEquals(203, db.chapterDao().countForManga(mangaId))
        assertEquals(t0 + 3 * oneDayMs + sevenDaysMs, db.chapterDao().getChapterFeedState(mangaId)!!.lastFullScanAt)
    }

    @Test
    fun `failed DB insert does not write watermark state`() = runTest {
        seedComickManga(comickHid = "hid_1")
        remoteChapters = (10 downTo 1).map { n -> ChapterRow("ch_$n", n.toString()) }
        val failingDao = spyk(db.chapterDao())
        coEvery { failingDao.insertNewOnly(any()) } throws RuntimeException("disk full")

        runCatching { repository(failingDao).refreshChaptersInternal(mangaId, sManga, nowMs = t0) }

        assertNull(db.chapterDao().getChapterFeedState(mangaId))
        assertEquals(0L, db.mangaDao().getById(mangaId)!!.lastChapterRefreshAt)
    }

    @Test
    fun `relinkMangaToSource clears stale chapter feed watermark`() = runTest {
        seedComickManga(comickHid = "hid_1")
        remoteChapters = (10 downTo 1).map { n -> ChapterRow("ch_$n", n.toString()) }
        val repo = repository()
        repo.refreshChaptersInternal(mangaId, sManga, nowMs = t0)
        assertNotNull(db.chapterDao().getChapterFeedState(mangaId))

        val target = SManga("mangadex", "https://mangadex.org/title/1", "Test Series", null)
        val relinked = repo.relinkMangaToSource(
            mangaId = mangaId,
            target = target,
            newChapters = listOf(
                com.haise.jiyu.source.SChapter("mangadex", target.url, "https://mangadex.org/chapter/1", "Ch.1", 1f, 1000L)
            ),
        )
        assertTrue(relinked)
        assertNull(db.chapterDao().getChapterFeedState(mangaId))
    }
}
