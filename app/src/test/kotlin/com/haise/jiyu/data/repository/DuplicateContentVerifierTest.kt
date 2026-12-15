package com.haise.jiyu.data.repository

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.PageImageSource
import com.haise.jiyu.util.RowProfileMatcher
import com.haise.jiyu.util.RowSignature
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Integrační unit testy on-demand obsahové verifikace duplicit kapitol (JIYU-36):
 * - reálné Android Bitmap fixture -> [RowProfileMatcher.of] -> [DuplicateContentVerifier],
 * - symetrická disková i paměťová cache (stejný pár se neověřuje opakovaně),
 * - offline degradace = [DuplicateVerificationResult.Unavailable] (`OFFLINE`), ne chyba,
 * - lokálně stažené kapitoly fungují i 100 % offline,
 * - neměnnost čtenářského pokroku (read/lastPageRead/lastReadAt/progressUpdatedAt).
 */
@RunWith(RobolectricTestRunner::class)
class DuplicateContentVerifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    /** Vygeneruje deterministickou manga-like bitmapu se strukturovanými panely a asymetrií vlevo/vpravo. */
    private fun renderFixtureBitmap(seed: Int, width: Int = 128, height: Int = 192, brightnessShift: Int = 0): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(width * height)
        val phase = seed * 1.31f
        val freqY = 0.055f + (seed % 5) * 0.014f
        for (y in 0 until height) {
            val base = (128f + 70f * sin(y * freqY + phase) + 28f * cos(y * 0.13f + seed)).roundToInt()
            val asym = (44f * sin(y * 0.041f + seed * 0.8f)).roundToInt()
            val half = width / 2
            for (x in 0 until width) {
                val panelMod = if ((x + y / 3 + seed * 7) % 29 < 4) -24 else 0
                val luma = (base + (if (x < half) asym else -asym) + panelMod + brightnessShift).coerceIn(0, 255)
                pixels[y * width + x] = Color.rgb(luma, luma, luma)
            }
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp
    }

    private fun signatureFromBitmapFixture(seed: Int, brightnessShift: Int = 0): RowSignature {
        val bmp = renderFixtureBitmap(seed, brightnessShift = brightnessShift)
        try {
            return RowProfileMatcher.of(bmp)
        } finally {
            bmp.recycle()
        }
    }

    private suspend fun insertManga(
        id: String,
        sourceId: String = "srcA",
        canonicalId: String = "ct-1",
        contentType: String = "MANGA",
        resolvedMangaId: String? = null,
    ) {
        db.mangaDao().upsert(
            MangaEntity(
                id = id,
                sourceId = sourceId,
                url = "https://example.test/$id",
                title = "Title $id",
                coverUrl = null,
                description = null,
                status = null,
                inLibrary = true,
                canonicalId = canonicalId,
                contentType = contentType,
                resolvedMangaId = resolvedMangaId,
            ),
        )
    }

    private suspend fun insertChapter(
        id: String,
        mangaId: String,
        number: Float,
        sourceId: String = "srcA",
        name: String = "The Tower",
        scanlator: String? = "alpha",
        read: Boolean = false,
        lastPageRead: Int = 0,
        lastReadAt: Long = 0L,
        progressUpdatedAt: Long = 0L,
        downloadStatus: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
        localPath: String? = null,
        fallbackChapterId: String? = null,
    ) {
        db.chapterDao().upsertAll(
            listOf(
                ChapterEntity(
                    id = id,
                    mangaId = mangaId,
                    sourceId = sourceId,
                    url = "https://example.test/$mangaId/$id",
                    name = name,
                    chapterNumber = number,
                    dateUpload = 1_000_000L,
                    read = read,
                    lastPageRead = lastPageRead,
                    lastReadAt = lastReadAt,
                    progressUpdatedAt = progressUpdatedAt,
                    downloadStatus = downloadStatus,
                    localPath = localPath,
                    pageCount = 12,
                    scanlationGroup = scanlator,
                    fallbackChapterId = fallbackChapterId,
                ),
            ),
        )
    }

    private fun candidate(
        firstEd: String = "edA",
        firstNum: Float = 26f,
        secondEd: String = "edB",
        secondNum: Float = 28f,
        confident: Boolean = false,
    ) = LogicalChapters.DuplicationCandidate(
        firstNumber = firstNum,
        firstEditionId = firstEd,
        secondNumber = secondNum,
        secondEditionId = secondEd,
        evidence = listOf(LogicalChapters.DupEvidence.SameName("The Tower")),
        confident = confident,
    )

    private class FakePageSource(
        private val pagesByChapterId: Map<String, DuplicateChapterPageSource.PageListResult>,
        private val sigByUri: Map<String, DuplicateChapterPageSource.SignatureResult>,
    ) : DuplicateChapterPageSource {
        val pageListCalls = AtomicInteger(0)
        val signatureCalls = AtomicInteger(0)

        override suspend fun loadPages(
            chapter: ChapterEntity,
            manga: MangaEntity,
        ): DuplicateChapterPageSource.PageListResult {
            pageListCalls.incrementAndGet()
            return pagesByChapterId[chapter.id]
                ?: DuplicateChapterPageSource.PageListResult.Unavailable(DuplicateUnavailableReason.SOURCE_UNAVAILABLE)
        }

        override suspend fun loadSignature(
            handle: DuplicateChapterPageSource.PageHandle,
        ): DuplicateChapterPageSource.SignatureResult {
            signatureCalls.incrementAndGet()
            return sigByUri[handle.uri] ?: DuplicateChapterPageSource.SignatureResult.Failed
        }
    }

    private fun handles(chapterKey: String, count: Int, isLocal: Boolean = false): List<DuplicateChapterPageSource.PageHandle> =
        (0 until count).map { i ->
            DuplicateChapterPageSource.PageHandle(
                index = i,
                uri = "fixture://$chapterKey/$i",
                sourceId = "src",
                referer = null,
                isLocal = isLocal,
            )
        }

    // ─── Test 1: Bitmap fixture shoda (včetně +1 extra cover a jasového šumu) ─

    @Test
    fun `realne bitmap fixture - posunuta kopie s rekompresi je VERIFIED_DUPLICATE`() = runTest {
        insertManga("edA", sourceId = "srcA")
        insertManga("edB", sourceId = "srcB")
        insertChapter("chA26", "edA", 26f, sourceId = "srcA")
        insertChapter("chB28", "edB", 28f, sourceId = "srcB")

        // Kapitola A: 10 stránek (0=coverA, 1..8=děj, 9=outroA)
        // Kapitola B: 11 stránek (0=coverB, 1=introB, 2..9=stejný děj +5 jas, 10=outroB) -> posun +1
        val sigMap = mutableMapOf<String, DuplicateChapterPageSource.SignatureResult>()
        val storySigsA = (1..8).map { signatureFromBitmapFixture(100 + it) }
        val storySigsB = (1..8).map { signatureFromBitmapFixture(100 + it, brightnessShift = 5) }

        sigMap["fixture://A/0"] = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(901))
        storySigsA.forEachIndexed { idx, s -> sigMap["fixture://A/${idx + 1}"] = DuplicateChapterPageSource.SignatureResult.Ok(s) }
        sigMap["fixture://A/9"] = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(902))

        sigMap["fixture://B/0"] = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(911))
        sigMap["fixture://B/1"] = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(912))
        storySigsB.forEachIndexed { idx, s -> sigMap["fixture://B/${idx + 2}"] = DuplicateChapterPageSource.SignatureResult.Ok(s) }
        sigMap["fixture://B/10"] = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(913))

        val fakeSource = FakePageSource(
            pagesByChapterId = mapOf(
                "chA26" to DuplicateChapterPageSource.PageListResult.Ready(handles("A", 10)),
                "chB28" to DuplicateChapterPageSource.PageListResult.Ready(handles("B", 11)),
            ),
            sigByUri = sigMap,
        )
        val cache = DuplicateVerificationCache(File(tempFolder.root, "cache1.json"))
        val verifier = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), fakeSource, cache, isOnline = { true }, clock = { 5000L })

        val result = verifier.verify(candidate())
        assertTrue("expected VerifiedDuplicate, got $result", result is DuplicateVerificationResult.VerifiedDuplicate)
        val verified = result as DuplicateVerificationResult.VerifiedDuplicate
        assertEquals(4, verified.comparedPages)
        assertEquals(4, verified.matchedPages)
        assertTrue("averageScore=${verified.averageScore}", verified.averageScore >= 0.85f)
    }

    // ─── Test 2: Bitmap fixture vyvrácení (stejný cover/outro, jiný děj) ─────

    @Test
    fun `realne bitmap fixture - stejny cover a outro ale jiny dej je REFUTED`() = runTest {
        insertManga("edA", sourceId = "srcA")
        insertManga("edB", sourceId = "srcB")
        insertChapter("chA26", "edA", 26f, sourceId = "srcA")
        insertChapter("chB28", "edB", 28f, sourceId = "srcB")

        val sharedCover = signatureFromBitmapFixture(777)
        val sharedOutro = signatureFromBitmapFixture(888)
        val sigMap = mutableMapOf<String, DuplicateChapterPageSource.SignatureResult>()
        for (i in 0 until 10) {
            sigMap["fixture://A/$i"] = DuplicateChapterPageSource.SignatureResult.Ok(
                when (i) {
                    0 -> sharedCover
                    9 -> sharedOutro
                    else -> signatureFromBitmapFixture(10 + i)
                },
            )
            sigMap["fixture://B/$i"] = DuplicateChapterPageSource.SignatureResult.Ok(
                when (i) {
                    0 -> sharedCover
                    9 -> sharedOutro
                    else -> signatureFromBitmapFixture(400 + i)
                },
            )
        }

        val fakeSource = FakePageSource(
            pagesByChapterId = mapOf(
                "chA26" to DuplicateChapterPageSource.PageListResult.Ready(handles("A", 10)),
                "chB28" to DuplicateChapterPageSource.PageListResult.Ready(handles("B", 10)),
            ),
            sigByUri = sigMap,
        )
        val verifier = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), fakeSource, DuplicateVerificationCache(null), isOnline = { true })

        val result = verifier.verify(candidate())
        assertTrue("expected Refuted, got $result", result is DuplicateVerificationResult.Refuted)
        val refuted = result as DuplicateVerificationResult.Refuted
        assertEquals(0, refuted.matchedPages)
        assertEquals(4, refuted.comparedPages)
    }

    // ─── Test 3: Cache invariant (symetrický pár + disková perzistence) ──────

    @Test
    fun `cache zabrani opakovanemu overeni tehoz paru i po restartu a v opacnem poradi`() = runTest {
        insertManga("edA", sourceId = "srcA")
        insertManga("edB", sourceId = "srcB")
        insertChapter("chA26", "edA", 26f, sourceId = "srcA")
        insertChapter("chB28", "edB", 28f, sourceId = "srcB")

        val sigMap = mutableMapOf<String, DuplicateChapterPageSource.SignatureResult>()
        for (i in 0 until 12) {
            val s = signatureFromBitmapFixture(200 + i)
            sigMap["fixture://A/$i"] = DuplicateChapterPageSource.SignatureResult.Ok(s)
            sigMap["fixture://B/$i"] = DuplicateChapterPageSource.SignatureResult.Ok(s)
        }

        val fakeSource = FakePageSource(
            pagesByChapterId = mapOf(
                "chA26" to DuplicateChapterPageSource.PageListResult.Ready(handles("A", 12)),
                "chB28" to DuplicateChapterPageSource.PageListResult.Ready(handles("B", 12)),
            ),
            sigByUri = sigMap,
        )
        val cacheFile = File(tempFolder.root, "dup_cache.json")
        val verifier1 = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), fakeSource, DuplicateVerificationCache(cacheFile), isOnline = { true }, clock = { 10_000L })

        val first = verifier1.verify(candidate("edA", 26f, "edB", 28f))
        assertTrue(first is DuplicateVerificationResult.VerifiedDuplicate)
        assertEquals("přímá shoda musí skončit v 1. fázi: 4 z A + 4 z B = 8 obrázků", 8, fakeSource.signatureCalls.get())
        assertEquals(2, fakeSource.pageListCalls.get())

        // Opakované volání v původním i prohozeném pořadí -> 0 nových dotazů!
        val second = verifier1.verify(candidate("edA", 26f, "edB", 28f))
        val swapped = verifier1.verify(candidate("edB", 28f, "edA", 26f))
        assertEquals(first, second)
        assertEquals(first, swapped)
        assertEquals(2, fakeSource.pageListCalls.get())
        assertEquals(8, fakeSource.signatureCalls.get())

        // Nová instance po "restartu appky" v offline režimu -> načte verdikt z disku (0 sítě).
        val offlineSource = FakePageSource(emptyMap(), emptyMap())
        val verifier2 = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), offlineSource, DuplicateVerificationCache(cacheFile), isOnline = { false })
        verifier2.preloadCache()
        val fromDisk = verifier2.verify(candidate("edB", 28f, "edA", 26f))
        assertEquals(first, fromDisk)
        assertEquals(0, offlineSource.pageListCalls.get())
        assertEquals(0, offlineSource.signatureCalls.get())
    }

    // ─── Test 4: Offline degradace = Unavailable(OFFLINE), nikoli chyba ──────

    @Test
    fun `offline degradace vraci Unavailable OFFLINE a neblokuje pozdejsi online overeni`() = runTest {
        insertManga("edA", sourceId = "srcA")
        insertManga("edB", sourceId = "srcB")
        insertChapter("chA26", "edA", 26f, sourceId = "srcA")
        insertChapter("chB28", "edB", 28f, sourceId = "srcB")

        var online = false
        val sigMap = (0 until 10).flatMap { i ->
            val s = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(300 + i))
            listOf("fixture://A/$i" to s, "fixture://B/$i" to s)
        }.toMap()

        val switchingSource = object : DuplicateChapterPageSource {
            override suspend fun loadPages(chapter: ChapterEntity, manga: MangaEntity) =
                if (!online) DuplicateChapterPageSource.PageListResult.Unavailable(DuplicateUnavailableReason.OFFLINE)
                else DuplicateChapterPageSource.PageListResult.Ready(
                    handles(if (chapter.id == "chA26") "A" else "B", 10),
                )

            override suspend fun loadSignature(handle: DuplicateChapterPageSource.PageHandle) =
                sigMap[handle.uri] ?: DuplicateChapterPageSource.SignatureResult.Failed
        }

        val cache = DuplicateVerificationCache(File(tempFolder.root, "offline_test.json"))
        val verifier = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), switchingSource, cache, isOnline = { online })

        val offlineResult = verifier.verify(candidate())
        assertEquals(
            DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.OFFLINE),
            offlineResult,
        )
        // Unavailable se nesmí uložit natrvalo do cache.
        assertTrue(verifier.cachedResults.value.isEmpty())

        // Po návratu připojení musí ověření normálně proběhnout a výsledek se nacachuje.
        online = true
        val onlineResult = verifier.verify(candidate())
        assertTrue(onlineResult is DuplicateVerificationResult.VerifiedDuplicate)
        assertTrue(DuplicatePairKey.of(candidate()) in verifier.cachedResults.value)
    }

    // ─── Test 5: Lokálně stažené kapitoly fungují 100 % offline end-to-end ───

    @Test
    fun `lokalne stazene kapitoly na disku se overi realnym dekoderem i offline`() = runTest {
        val dirA = tempFolder.newFolder("dl_A")
        val dirB = tempFolder.newFolder("dl_B")
        for (i in 0 until 8) {
            val bmpA = renderFixtureBitmap(500 + i)
            FileOutputStream(File(dirA, "%03d.png".format(i))).use { bmpA.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmpA.recycle()

            val bmpB = renderFixtureBitmap(500 + i, brightnessShift = 3)
            FileOutputStream(File(dirB, "%03d.png".format(i))).use { bmpB.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmpB.recycle()
        }

        insertManga("edA", sourceId = "srcA")
        insertManga("edB", sourceId = "srcB")
        insertChapter("chA26", "edA", 26f, sourceId = "srcA", downloadStatus = DownloadStatus.DOWNLOADED, localPath = dirA.absolutePath)
        insertChapter("chB28", "edB", 28f, sourceId = "srcB", downloadStatus = DownloadStatus.DOWNLOADED, localPath = dirB.absolutePath)

        val offlineNetwork = mockk<NetworkMonitor>()
        every { offlineNetwork.isOnline } returns false
        val sourceManager = mockk<SourceManager>(relaxed = true)
        val pageImageSource = mockk<PageImageSource>(relaxed = true)

        val realPageSource = DefaultDuplicateChapterPageSource(
            context = context,
            mangaDao = db.mangaDao(),
            chapterDao = db.chapterDao(),
            sourceManager = sourceManager,
            networkMonitor = offlineNetwork,
            pageImageSource = pageImageSource,
            httpClient = OkHttpClient(),
        )
        val verifier = DuplicateContentVerifier(
            mangaDao = db.mangaDao(),
            chapterDao = db.chapterDao(),
            pageSource = realPageSource,
            cache = DuplicateVerificationCache(File(tempFolder.root, "local_offline_cache.json")),
            isOnline = { false },
        )

        val result = verifier.verify(candidate())
        assertTrue("stazene kapitoly musi jit overit i offline, got $result", result is DuplicateVerificationResult.VerifiedDuplicate)
        val verified = result as DuplicateVerificationResult.VerifiedDuplicate
        assertEquals(4, verified.matchedPages)
        assertEquals(4, verified.comparedPages)
    }

    // ─── Test 6: Invariant – verifikace NIKDY nemění čtenářský pokrok ────────

    @Test
    fun `overeni duplicity nikdy neposune read progress ani nemodifikuje kapitoly v DB`() = runTest {
        insertManga("edA", sourceId = "srcA")
        insertManga("edB", sourceId = "srcB")
        insertChapter(
            id = "chA26",
            mangaId = "edA",
            number = 26f,
            sourceId = "srcA",
            read = true,
            lastPageRead = 11,
            lastReadAt = 123_456L,
            progressUpdatedAt = 123_456L,
        )
        insertChapter(
            id = "chB28",
            mangaId = "edB",
            number = 28f,
            sourceId = "srcB",
            read = false,
            lastPageRead = 2,
            lastReadAt = 99_000L,
            progressUpdatedAt = 99_000L,
        )

        val sigMap = (0 until 10).flatMap { i ->
            val s = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(600 + i))
            listOf("fixture://A/$i" to s, "fixture://B/$i" to s)
        }.toMap()
        val fakeSource = FakePageSource(
            pagesByChapterId = mapOf(
                "chA26" to DuplicateChapterPageSource.PageListResult.Ready(handles("A", 10)),
                "chB28" to DuplicateChapterPageSource.PageListResult.Ready(handles("B", 10)),
            ),
            sigByUri = sigMap,
        )
        val verifier = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), fakeSource, DuplicateVerificationCache(null), isOnline = { true })

        val result = verifier.verify(candidate())
        assertTrue(result is DuplicateVerificationResult.VerifiedDuplicate)

        val afterA = db.chapterDao().getById("chA26")!!
        val afterB = db.chapterDao().getById("chB28")!!
        assertTrue(afterA.read)
        assertEquals(11, afterA.lastPageRead)
        assertEquals(123_456L, afterA.lastReadAt)
        assertEquals(123_456L, afterA.progressUpdatedAt)

        assertFalse("progress se nesmí přelít na duplicitní kapitolu B", afterB.read)
        assertEquals(2, afterB.lastPageRead)
        assertEquals(99_000L, afterB.lastReadAt)
        assertEquals(99_000L, afterB.progressUpdatedAt)
    }

    // ─── Test 7: Scrambled, ComicK metadata-only, Novel, poškozená cache ─────

    @Test
    fun `scrambled stranky vraci Unavailable SCRAMBLED_PAGES a ne falesne REFUTED`() = runTest {
        insertManga("edA")
        insertManga("edB")
        insertChapter("chA26", "edA", 26f)
        insertChapter("chB28", "edB", 28f)

        val sigMap = (0 until 10).associate { i ->
            "fixture://A/$i" to DuplicateChapterPageSource.SignatureResult.Scrambled
        } + (0 until 10).associate { i ->
            "fixture://B/$i" to DuplicateChapterPageSource.SignatureResult.Scrambled
        }
        val fakeSource = FakePageSource(
            pagesByChapterId = mapOf(
                "chA26" to DuplicateChapterPageSource.PageListResult.Ready(handles("A", 10)),
                "chB28" to DuplicateChapterPageSource.PageListResult.Ready(handles("B", 10)),
            ),
            sigByUri = sigMap,
        )
        val verifier = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), fakeSource, DuplicateVerificationCache(null), isOnline = { true })

        val result = verifier.verify(candidate())
        assertEquals(DuplicateVerificationResult.Unavailable(DuplicateUnavailableReason.SCRAMBLED_PAGES), result)
    }

    @Test
    fun `comick bez vyreseneho zdroje a novela degraduji na Unavailable`() = runTest {
        insertManga("edComick", sourceId = "comick")
        insertManga("edNovel", sourceId = "novelSrc", contentType = "NOVEL")
        insertChapter("chC", "edComick", 10f, sourceId = "comick")
        insertChapter("chN", "edNovel", 11f, sourceId = "novelSrc")

        val onlineNetwork = mockk<NetworkMonitor>()
        every { onlineNetwork.isOnline } returns true
        val realPageSource = DefaultDuplicateChapterPageSource(
            context = context,
            mangaDao = db.mangaDao(),
            chapterDao = db.chapterDao(),
            sourceManager = mockk(relaxed = true),
            networkMonitor = onlineNetwork,
            pageImageSource = mockk(relaxed = true),
            httpClient = OkHttpClient(),
        )

        val comickRes = realPageSource.loadPages(db.chapterDao().getById("chC")!!, db.mangaDao().getById("edComick")!!)
        assertEquals(
            DuplicateChapterPageSource.PageListResult.Unavailable(DuplicateUnavailableReason.SOURCE_UNAVAILABLE),
            comickRes,
        )

        val novelRes = realPageSource.loadPages(db.chapterDao().getById("chN")!!, db.mangaDao().getById("edNovel")!!)
        assertEquals(
            DuplicateChapterPageSource.PageListResult.Unavailable(DuplicateUnavailableReason.NOT_IMAGE_CHAPTER),
            novelRes,
        )
    }

    @Test
    fun `poskozeny soubor cache nezpusobi pad a umozni normalni zapis`() = runTest {
        val corrupt = File(tempFolder.root, "corrupt.json").apply { writeText("{not-valid-json!!!") }
        val cache = DuplicateVerificationCache(corrupt)
        cache.ensureLoaded()
        assertTrue(cache.entries.value.isEmpty())

        val key = DuplicatePairKey.of("edA", 26f, "edB", 28f)
        val entry = DuplicateVerificationResult.Refuted(0, 4, 0.21f, 1234L, "a|b")
        cache.put(key, entry)

        val reloaded = DuplicateVerificationCache(corrupt)
        reloaded.ensureLoaded()
        assertEquals(entry, reloaded.get(key))
    }

    @Test
    fun `soubezny dvojklik na stejny par spusti overeni jen jednou`() = runTest {
        insertManga("edA", sourceId = "srcA")
        insertManga("edB", sourceId = "srcB")
        insertChapter("chA26", "edA", 26f, sourceId = "srcA")
        insertChapter("chB28", "edB", 28f, sourceId = "srcB")

        val sigMap = (0 until 10).flatMap { i ->
            val s = DuplicateChapterPageSource.SignatureResult.Ok(signatureFromBitmapFixture(610 + i))
            listOf("fixture://A/$i" to s, "fixture://B/$i" to s)
        }.toMap()
        val slowSource = object : DuplicateChapterPageSource {
            val loads = AtomicInteger(0)
            override suspend fun loadPages(chapter: ChapterEntity, manga: MangaEntity): DuplicateChapterPageSource.PageListResult {
                loads.incrementAndGet()
                delay(50)
                return DuplicateChapterPageSource.PageListResult.Ready(
                    handles(if (chapter.id == "chA26") "A" else "B", 10),
                )
            }

            override suspend fun loadSignature(handle: DuplicateChapterPageSource.PageHandle) =
                sigMap[handle.uri] ?: DuplicateChapterPageSource.SignatureResult.Failed
        }

        val verifier = DuplicateContentVerifier(db.mangaDao(), db.chapterDao(), slowSource, DuplicateVerificationCache(null), isOnline = { true })
        val results = listOf(
            async { verifier.verify(candidate("edA", 26f, "edB", 28f)) },
            async { verifier.verify(candidate("edB", 28f, "edA", 26f)) },
        ).awaitAll()

        assertEquals(results[0], results[1])
        assertTrue(results[0] is DuplicateVerificationResult.VerifiedDuplicate)
        assertEquals("druhý souběžný volající musí využít cache bez druhého načtení", 2, slowSource.loads.get())
    }

    @Test
    fun `cache respektuje strop zaznamu a vyhazuje nejstarsi`() = runTest {
        val file = File(tempFolder.root, "evict.json")
        val cache = DuplicateVerificationCache(file, maxEntries = 2)
        val k1 = DuplicatePairKey.of("A", 1f, "B", 2f)
        val k2 = DuplicatePairKey.of("A", 3f, "B", 4f)
        val k3 = DuplicatePairKey.of("A", 5f, "B", 6f)

        cache.put(k1, DuplicateVerificationResult.Refuted(0, 4, 0.2f, checkedAt = 100L))
        cache.put(k2, DuplicateVerificationResult.Refuted(0, 4, 0.2f, checkedAt = 200L))
        cache.put(k3, DuplicateVerificationResult.VerifiedDuplicate(4, 4, 0.95f, checkedAt = 300L))

        assertEquals(2, cache.entries.value.size)
        assertFalse(k1 in cache.entries.value)
        assertTrue(k2 in cache.entries.value)
        assertTrue(k3 in cache.entries.value)
    }

    @Test
    fun `comick kapitola s fallbackChapterId na stazenou kapitolu se uspesne overi offline`() = runTest {
        val dirReal = tempFolder.newFolder("comick_fallback_dl")
        for (i in 0 until 6) {
            val bmp = renderFixtureBitmap(750 + i)
            FileOutputStream(File(dirReal, "%03d.png".format(i))).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        insertManga("edComick", sourceId = "comick")
        insertManga("edReal", sourceId = "srcReal")
        insertChapter("chReal", "edReal", 26f, sourceId = "srcReal", downloadStatus = DownloadStatus.DOWNLOADED, localPath = dirReal.absolutePath)
        insertChapter("chComick", "edComick", 26f, sourceId = "comick", fallbackChapterId = "chReal")

        val offlineNetwork = mockk<NetworkMonitor>()
        every { offlineNetwork.isOnline } returns false
        val realPageSource = DefaultDuplicateChapterPageSource(
            context = context,
            mangaDao = db.mangaDao(),
            chapterDao = db.chapterDao(),
            sourceManager = mockk(relaxed = true),
            networkMonitor = offlineNetwork,
            pageImageSource = mockk(relaxed = true),
            httpClient = OkHttpClient(),
        )
        val res = realPageSource.loadPages(db.chapterDao().getById("chComick")!!, db.mangaDao().getById("edComick")!!)
        assertTrue("fallback na staženou kapitolu má vrátit Ready, got $res", res is DuplicateChapterPageSource.PageListResult.Ready)
        assertEquals(6, (res as DuplicateChapterPageSource.PageListResult.Ready).pages.size)
    }
}
