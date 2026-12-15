package com.haise.jiyu.source.comick

import com.haise.jiyu.settings.FakeDataStore
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.ChapterFeedWatermark
import com.haise.jiyu.source.ChapterFetchMode
import com.haise.jiyu.source.IncrementalChapterContext
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * HTTP-level fixture testy pro [ComicKSource.getChapterListIncremental] (JIYU-109/116)
 * nad [MockWebServer]: ověřuje počet skutečně provedených HTTP requestů, early-exit,
 * eskalaci při backfillu/zrušení/přečíslování, prázdnou odpověď, desetinné díly,
 * 404 fallback při zastaralém HID a zachování částečného výsledku při timeoutu.
 */
class ComicKIncrementalFetchTest {

    private lateinit var server: MockWebServer
    private lateinit var source: ComicKSource
    private val requestedPaths = CopyOnWriteArrayList<String>()

    private val manga = SManga(
        sourceId = "comick",
        url = "https://api.comick.dev/comic/test-series",
        title = "Test Series",
        coverUrl = null,
    )

    private val t0 = 1_700_000_000_000L
    private val oneDayMs = 24L * 60 * 60 * 1000L
    private val sevenDaysMs = ComicKIncrementalPolicy.FULL_SCAN_INTERVAL_MS

    private data class ChapterFixture(
        val hid: String,
        val chap: String?,
        val lang: String? = "en",
        val title: String? = null,
        val createdAt: String = "2026-01-01T00:00:00Z",
    )

    private fun fixtureListDescending(count: Int): List<ChapterFixture> =
        (count downTo 1).map { n -> ChapterFixture(hid = "ch_$n", chap = n.toString()) }

    private fun chapterPageJson(
        allChapters: List<ChapterFixture>,
        page: Int,
        limit: Int = 60,
        includeTotal: Boolean = true,
        overrideTotal: Int? = null,
    ): String {
        val from = (page - 1) * limit
        val slice = if (from >= allChapters.size) emptyList() else allChapters.subList(from, minOf(from + limit, allChapters.size))
        val chaptersArray = slice.joinToString(",") { item ->
            val chapJson = item.chap?.let { "\"$it\"" } ?: "null"
            val langJson = item.lang?.let { "\"$it\"" } ?: "null"
            val titleJson = item.title?.let { "\"$it\"" } ?: "null"
            """{"hid":"${item.hid}","chap":$chapJson,"vol":null,"title":$titleJson,"lang":$langJson,"created_at":"${item.createdAt}"}"""
        }
        val totalPart = if (includeTotal) ""","total":${overrideTotal ?: allChapters.size},"limit":$limit""" else ""
        return """{"chapters":[$chaptersArray]$totalPart}"""
    }

    private fun configureServer(
        hid: String = "hid_main",
        chaptersProvider: () -> List<ChapterFixture>,
        includeTotal: Boolean = true,
        overrideTotal: Int? = null,
        pageDelayMs: (Int) -> Long = { 0L },
    ) {
        requestedPaths.clear()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requestedPaths += path
                return when {
                    path == "/comic/test-series" ->
                        MockResponse().setBody("""{"comic":{"hid":"$hid","title":"Test Series"}}""")
                    path.startsWith("/comic/$hid/chapters") -> {
                        val page = Regex("""[?&]page=(\d+)""").find(path)?.groupValues?.get(1)?.toInt() ?: 1
                        val limit = Regex("""[?&]limit=(\d+)""").find(path)?.groupValues?.get(1)?.toInt() ?: 60
                        val delay = pageDelayMs(page)
                        MockResponse()
                            .setBody(chapterPageJson(chaptersProvider(), page, limit, includeTotal, overrideTotal))
                            .apply { if (delay > 0) setHeadersDelay(delay, TimeUnit.MILLISECONDS) }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        source = ComicKSource(redirectingClient(server), SettingsRepository(FakeDataStore()))
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `first refresh runs scheduled full scan across all pages and populates watermark`() = runTest {
        val archive = fixtureListDescending(200) // 4 stránky (60, 60, 60, 20)
        configureServer(chaptersProvider = { archive })

        val result = source.getChapterListIncremental(
            manga = manga,
            context = IncrementalChapterContext(
                knownChaptersByUrl = emptyMap(),
                watermark = null,
                nowMs = t0,
            ),
        )

        assertEquals(ChapterFetchMode.SCHEDULED_FULL_SCAN, result.mode)
        assertTrue(result.isComplete)
        assertEquals(200, result.chapters.size)
        assertEquals(4, result.pagesFetched)
        val wm = result.updatedWatermark!!
        assertEquals(t0, wm.lastFullScanAt)
        assertEquals(200, wm.lastRemoteTotal)
        assertEquals(200f, wm.lastRemoteTopChapter)
        assertNotNull(wm.lastRemotePage1Fingerprint)
    }

    @Test
    fun `steady-state incremental refresh with known hid sends only ONE http request`() = runTest {
        val archive = fixtureListDescending(200)
        configureServer(chaptersProvider = { archive })

        val baseline = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), watermark = null, knownRemoteId = "hid_main", nowMs = t0),
        )
        val known = baseline.chapters.associate { it.url to it.chapterNumber }

        requestedPaths.clear()
        val incremental = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(
                knownChaptersByUrl = known,
                watermark = baseline.updatedWatermark,
                knownRemoteId = "hid_main",
                nowMs = t0 + oneDayMs,
            ),
        )

        assertEquals(ChapterFetchMode.INCREMENTAL_EARLY_EXIT, incremental.mode)
        assertTrue(incremental.isComplete)
        assertEquals(1, incremental.pagesFetched)
        // Přesně 1 HTTP request (page=1), žádný /comic/{slug} ani page=2..4!
        assertEquals(listOf("/comic/hid_main/chapters?page=1&limit=60"), requestedPaths.toList())
        // Safety-net razítko lastFullScanAt zůstává z t0 (neposouvá se při early-exitu).
        assertEquals(t0, incremental.updatedWatermark!!.lastFullScanAt)
        assertEquals(200, incremental.updatedWatermark!!.lastRemoteTotal)
    }

    @Test
    fun `new decimal chapters at head are fetched in 1 page with early exit`() = runTest {
        var archive = fixtureListDescending(200)
        configureServer(chaptersProvider = { archive })

        val baseline = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )
        val known = baseline.chapters.associate { it.url to it.chapterNumber }

        archive = listOf(
            ChapterFixture("ch_201", "201"),
            ChapterFixture("ch_200_5", "200.5"),
            ChapterFixture("ch_200_25", "200.25"),
        ) + archive

        requestedPaths.clear()
        val result = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(
                knownChaptersByUrl = known,
                watermark = baseline.updatedWatermark,
                knownRemoteId = "hid_main",
                nowMs = t0 + oneDayMs,
            ),
        )

        assertEquals(ChapterFetchMode.INCREMENTAL_EARLY_EXIT, result.mode)
        assertEquals(1, result.pagesFetched)
        assertEquals(1, requestedPaths.size)
        val newNumbers = result.chapters.filter { it.url !in known }.map { it.chapterNumber }
        assertEquals(listOf(201f, 200.5f, 200.25f), newNumbers)
        assertEquals(203, result.updatedWatermark!!.lastRemoteTotal)
        assertEquals(201f, result.updatedWatermark!!.lastRemoteTopChapter)
        assertEquals(t0, result.updatedWatermark!!.lastFullScanAt)
    }

    @Test
    fun `deep backfill insert of older chapter escalates to full scan and discovers it immediately`() = runTest {
        var archive = fixtureListDescending(200)
        configureServer(chaptersProvider = { archive })

        val baseline = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )
        val known = baseline.chapters.associate { it.url to it.chapterNumber }

        // Backfill: starší kapitola 42.5 doplněna hluboko v archivu (na 4. stránce).
        val mutable = archive.toMutableList()
        val idxAfter43 = mutable.indexOfFirst { it.chap == "43" } + 1
        mutable.add(idxAfter43, ChapterFixture("ch_42_5_backfill", "42.5"))
        archive = mutable

        requestedPaths.clear()
        val result = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(
                knownChaptersByUrl = known,
                watermark = baseline.updatedWatermark,
                knownRemoteId = "hid_main",
                nowMs = t0 + oneDayMs,
            ),
        )

        assertEquals(ChapterFetchMode.ESCALATED_FULL_SCAN, result.mode)
        assertTrue(result.isComplete)
        assertEquals(4, result.pagesFetched)
        val found = result.chapters.filter { it.url !in known }
        assertEquals(listOf(42.5f), found.map { it.chapterNumber })
        assertEquals(t0 + oneDayMs, result.updatedWatermark!!.lastFullScanAt)
        assertEquals(201, result.updatedWatermark!!.lastRemoteTotal)
    }

    @Test
    fun `deep backfill without total field is caught by 7-day periodic full-scan safety net`() = runTest {
        var archive = fixtureListDescending(200)
        configureServer(chaptersProvider = { archive }, includeTotal = false)

        val baseline = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )
        val known = baseline.chapters.associate { it.url to it.chapterNumber }
        assertNull(baseline.updatedWatermark!!.lastRemoteTotal)

        // Hluboký backfill Ch. 15 na 4. stránce bez `total` pole v API odpovědi.
        val mutable = archive.toMutableList()
        mutable.add(mutable.indexOfFirst { it.chap == "15" } + 1, ChapterFixture("ch_14_5_backfill", "14.5"))
        archive = mutable

        // Den 1: inkrementální fast-path (bez `total` nemůže vidět str. 4).
        val day1 = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, baseline.updatedWatermark, knownRemoteId = "hid_main", nowMs = t0 + oneDayMs),
        )
        assertEquals(ChapterFetchMode.INCREMENTAL_EARLY_EXIT, day1.mode)
        assertEquals(1, day1.pagesFetched)

        // Den 7: periodický safety-net full scan se spustí a najde Ch. 14.5.
        val day7 = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, day1.updatedWatermark, knownRemoteId = "hid_main", nowMs = t0 + sevenDaysMs),
        )
        assertEquals(ChapterFetchMode.SCHEDULED_FULL_SCAN, day7.mode)
        assertTrue(day7.isComplete)
        assertEquals(4, day7.pagesFetched)
        assertTrue(day7.chapters.any { it.chapterNumber == 14.5f && it.url.endsWith("/ch_14_5_backfill") })
        assertEquals(t0 + sevenDaysMs, day7.updatedWatermark!!.lastFullScanAt)
    }

    @Test
    fun `cancelled chapter triggers one safety full scan and converges without thrashing`() = runTest {
        var archive = fixtureListDescending(200)
        configureServer(chaptersProvider = { archive })

        val baseline = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )
        // Lokální DB se NIKDY nemaže -> zůstává 200 záznamů i po smazání Ch. 200 na serveru.
        val known = baseline.chapters.associate { it.url to it.chapterNumber }

        // Zrušená vrcholová kapitola 200 (zůstává 199..1).
        archive = archive.drop(1)

        val afterDelete = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, baseline.updatedWatermark, knownRemoteId = "hid_main", nowMs = t0 + oneDayMs),
        )
        assertEquals(ChapterFetchMode.ESCALATED_FULL_SCAN, afterDelete.mode)
        assertTrue(afterDelete.isComplete)
        assertEquals(199, afterDelete.updatedWatermark!!.lastRemoteTotal)
        assertEquals(199f, afterDelete.updatedWatermark!!.lastRemoteTopChapter)

        // Další refresh: lokální DB má pořád 200 kapitol (Ch. 200 nesmazána), ale watermark má 199 -> 1 stránka!
        requestedPaths.clear()
        val nextRefresh = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, afterDelete.updatedWatermark, knownRemoteId = "hid_main", nowMs = t0 + 2 * oneDayMs),
        )
        assertEquals(ChapterFetchMode.INCREMENTAL_EARLY_EXIT, nextRefresh.mode)
        assertEquals(1, nextRefresh.pagesFetched)
        assertEquals(1, requestedPaths.size)
    }

    @Test
    fun `in-place renumbered chapter escalates once and then converges via page1 fingerprint`() = runTest {
        var archive = fixtureListDescending(200)
        configureServer(chaptersProvider = { archive })

        val baseline = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )
        val known = baseline.chapters.associate { it.url to it.chapterNumber }

        // Přečíslování Ch. 195 -> 195.5 pod stejným HID.
        archive = archive.map { if (it.hid == "ch_195") it.copy(chap = "195.5") else it }

        val firstAfterRenumber = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, baseline.updatedWatermark, knownRemoteId = "hid_main", nowMs = t0 + oneDayMs),
        )
        assertEquals(ChapterFetchMode.ESCALATED_FULL_SCAN, firstAfterRenumber.mode)
        assertTrue(firstAfterRenumber.isComplete)

        // Další refresh (lokální DB stále drží původní 195f): díky shodnému otisku 1. stránky netrashuje!
        requestedPaths.clear()
        val secondAfterRenumber = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, firstAfterRenumber.updatedWatermark, knownRemoteId = "hid_main", nowMs = t0 + 2 * oneDayMs),
        )
        assertEquals(ChapterFetchMode.INCREMENTAL_EARLY_EXIT, secondAfterRenumber.mode)
        assertEquals(1, secondAfterRenumber.pagesFetched)
    }

    @Test
    fun `empty response over existing local archive preserves previous watermark`() = runTest {
        var archive = fixtureListDescending(120)
        configureServer(chaptersProvider = { archive })

        val baseline = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )
        val known = baseline.chapters.associate { it.url to it.chapterNumber }

        // Dočasná prázdná odpověď API.
        archive = emptyList()
        val emptyResp = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, baseline.updatedWatermark, knownRemoteId = "hid_main", nowMs = t0 + oneDayMs),
        )

        assertTrue(emptyResp.chapters.isEmpty())
        assertFalse(emptyResp.isComplete)
        assertNull("podezřelá prázdná odpověď nesmí přepsat platný watermark", emptyResp.updatedWatermark)
        assertEquals(1, emptyResp.pagesFetched)
    }

    @Test
    fun `empty response for brand-new title without local chapters is valid baseline`() = runTest {
        configureServer(chaptersProvider = { emptyList() })

        val result = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), watermark = null, knownRemoteId = "hid_main", nowMs = t0),
        )

        assertTrue(result.chapters.isEmpty())
        assertTrue(result.isComplete)
        assertEquals(0, result.updatedWatermark!!.lastRemoteTotal)
        assertEquals(t0, result.updatedWatermark!!.lastFullScanAt)
    }

    @Test
    fun `exact 60-chapter multiple fetches page 2 empty and completes cleanly`() = runTest {
        val archive = fixtureListDescending(60)
        configureServer(chaptersProvider = { archive })

        val result = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), watermark = null, knownRemoteId = "hid_main", nowMs = t0),
        )

        assertTrue(result.isComplete)
        assertEquals(60, result.chapters.size)
        assertEquals(2, result.pagesFetched)
        assertEquals(60, result.updatedWatermark!!.lastRemoteTotal)
    }

    @Test
    fun `stale knownRemoteId returning 404 falls back to slug lookup and caches resolved hid`() = runTest {
        val archive = fixtureListDescending(25)
        configureServer(hid = "fresh_hid", chaptersProvider = { archive })

        val first = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "stale_hid", nowMs = t0),
        )

        assertTrue(first.isComplete)
        assertEquals(25, first.chapters.size)
        assertTrue(requestedPaths.contains("/comic/stale_hid/chapters?page=1&limit=60"))
        assertTrue(requestedPaths.contains("/comic/test-series"))
        assertTrue(requestedPaths.contains("/comic/fresh_hid/chapters?page=1&limit=60"))

        // Další volání bez hintu využije in-memory LRU cache (žádný nový /comic/test-series!).
        requestedPaths.clear()
        val known = first.chapters.associate { it.url to it.chapterNumber }
        val second = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(known, first.updatedWatermark, knownRemoteId = null, nowMs = t0 + oneDayMs),
        )
        assertEquals(ChapterFetchMode.INCREMENTAL_REACHED_END, second.mode)
        assertEquals(listOf("/comic/fresh_hid/chapters?page=1&limit=60"), requestedPaths.toList())
    }

    @Test
    fun `null chap value does not turn into string literal null and mixes safely with numbered chapters`() = runTest {
        val archive = listOf(
            ChapterFixture("ch_extra", null, title = "Oneshot"),
            ChapterFixture("ch_2_5", "2.5"),
            ChapterFixture("ch_2", "2"),
            ChapterFixture("ch_1", "1"),
        )
        configureServer(chaptersProvider = { archive })

        val result = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )

        assertEquals(4, result.chapters.size)
        assertEquals("Ch.0 – Oneshot", result.chapters[0].name)
        assertEquals(0f, result.chapters[0].chapterNumber)
        assertEquals(2.5f, result.chapters[1].chapterNumber)
        assertEquals(2.5f, result.updatedWatermark!!.lastRemoteTopChapter)
    }

    @Test
    fun `timeout during full scan returns partial chapters and leaves watermark null`() = runTest {
        val archive = fixtureListDescending(300) // 5 stránek
        configureServer(
            chaptersProvider = { archive },
            pageDelayMs = { page -> if (page >= 2) 500L else 0L },
        )
        source.chapterListTimeoutMs = 150L

        val result = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )

        assertFalse(result.isComplete)
        assertNull("nedokončený full scan nesmí certifikovat watermark", result.updatedWatermark)
        assertEquals(60, result.chapters.size) // Stránka 1 před timeoutem zachována (audit #5).
    }

    @Test
    fun `underestimated remote total during full scan never truncates remaining pages`() = runTest {
        val archive = fixtureListDescending(150) // 3 stránky (60, 60, 30), ale `total` hlásí podhodnoceně 65
        configureServer(chaptersProvider = { archive }, overrideTotal = 65)

        val result = source.getChapterListIncremental(
            manga,
            IncrementalChapterContext(emptyMap(), knownRemoteId = "hid_main", nowMs = t0),
        )

        assertTrue(result.isComplete)
        assertEquals(150, result.chapters.size)
        assertEquals(3, result.pagesFetched)
    }
}
