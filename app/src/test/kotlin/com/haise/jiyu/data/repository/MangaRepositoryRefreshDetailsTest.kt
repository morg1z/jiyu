package com.haise.jiyu.data.repository

import kotlinx.coroutines.flow.first
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.settings.FakeDataStore
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.CategoryDao
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.CustomSourceDao
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.DownloadStatus
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.mangadex.MangaDexSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pokrývá [MangaRepository.refreshMangaDetails] - žádný test pro repository dřív
 * neexistoval (jen [SerializeChapterGroupsTest] pro čistou pomocnou funkci). Ověřuje
 * fallback na existující DB hodnotu ((a)/(b), viz `?:` v refreshMangaDetails) a
 * podmíněný upsert přidaný revizí commitu 4f8bac1 (c) - viz komentář u `if (updated
 * != existing)` v [MangaRepository.refreshMangaDetails].
 *
 * Room potřebuje Android SQLite nativní kód, proto RobolectricTestRunner + in-memory
 * DB - stejný vzor jako [com.haise.jiyu.data.db.MangaDaoTest]. sourceManager a
 * mangaDexSource jsou finální třídy bez rozhraní -> mockk (viz komentář u
 * SourceBrowseViewModelTest a build.gradle.kts).
 */
@RunWith(RobolectricTestRunner::class)
class MangaRepositoryRefreshDetailsTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var mangaDao: MangaDao
    private lateinit var chapterDao: ChapterDao
    private lateinit var categoryDao: CategoryDao
    private lateinit var customSourceDao: CustomSourceDao
    private lateinit var sourceManager: SourceManager
    private lateinit var mangaDexSource: MangaDexSource
    private lateinit var repository: MangaRepository

    private fun entity(id: String) = MangaEntity(
        id = id,
        sourceId = "comick",
        url = "https://api.comick.dev/comic/test-series",
        title = "Test Series",
        coverUrl = null,
        description = "Old description",
        status = "Vychází",
        inLibrary = true,
        contentType = "MANHWA",
    )

    private fun sManga() = SManga(
        sourceId = "comick",
        url = "https://api.comick.dev/comic/test-series",
        title = "Test Series",
        coverUrl = null,
        contentType = "MANHWA",
    )

    private lateinit var settings: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        mangaDao = spyk(db.mangaDao())
        chapterDao = db.chapterDao()
        categoryDao = db.categoryDao()
        customSourceDao = db.customSourceDao()
        sourceManager = mockk()
        mangaDexSource = mockk(relaxed = true)
        settings = SettingsRepository(FakeDataStore())
        repository = MangaRepository(
            sourceManager, mangaDao, chapterDao, categoryDao, customSourceDao, mangaDexSource,
            mangaUpdatesRepository = mockk(relaxed = true),
            manualTranslationDao = mockk(relaxed = true),
            readHistoryDao = mockk(relaxed = true),
            translatedPageDao = mockk(relaxed = true),
            translatedNovelDao = mockk(relaxed = true),
            settings = settings,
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
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `null-ish fields from the source keep the existing DB value`() = runTest {
        mangaDao.upsert(entity("m1"))
        val source = mockk<MangaSource>()
        coEvery { source.getMangaDetails(any()) } returns sManga().copy(
            description = null,
            status = null,
            contentType = "MANHWA",
        )
        coEvery { sourceManager.getById("comick") } returns source

        repository.refreshMangaDetails("m1", sManga())

        val result = mangaDao.getById("m1")!!
        assertEquals("Old description", result.description)
        assertEquals("Vychází", result.status)
    }

    @Test
    fun `a real value from the source overwrites the existing DB value`() = runTest {
        mangaDao.upsert(entity("m1"))
        val source = mockk<MangaSource>()
        coEvery { source.getMangaDetails(any()) } returns sManga().copy(
            description = "New description",
            status = "Dokončeno",
            contentType = "MANHWA",
        )
        coEvery { sourceManager.getById("comick") } returns source

        repository.refreshMangaDetails("m1", sManga())

        val result = mangaDao.getById("m1")!!
        assertEquals("New description", result.description)
        assertEquals("Dokončeno", result.status)
    }

    @Test
    fun `a no-op refresh (detail identical to what's already stored) does not trigger a DB write`() = runTest {
        val seeded = entity("m1")
        mangaDao.upsert(seeded)
        val source = mockk<MangaSource>()
        // Detail matches exactly what's already in the DB - the copy() result should equal
        // the existing entity, so refreshMangaDetails must skip the upsert entirely (Fix 4).
        coEvery { source.getMangaDetails(any()) } returns sManga().copy(
            description = seeded.description,
            status = seeded.status,
            contentType = seeded.contentType,
        )
        coEvery { sourceManager.getById("comick") } returns source

        repository.refreshMangaDetails("m1", sManga())

        // exactly 1 = the seeding upsert() above; refreshMangaDetails must not add a second one.
        coVerify(exactly = 1) { mangaDao.upsert(any()) }
    }

    @Test
    fun `an unknown source is a no-op`() = runTest {
        mangaDao.upsert(entity("m1"))
        coEvery { sourceManager.getById("comick") } returns null

        repository.refreshMangaDetails("m1", sManga())

        coVerify(exactly = 1) { mangaDao.upsert(any()) }
    }

    @Test
    fun `recoverMangaLink keeps the relinked last-read chapter and changes made during the network calls`() = runTest {
        val id = "src::/old"
        mangaDao.upsert(entity(id).copy(sourceId = "src", url = "/old", inLibrary = true, lastReadChapterId = "src::/old-ch1"))
        chapterDao.upsertAll(
            listOf(
                com.haise.jiyu.data.db.entity.ChapterEntity(
                    id = "src::/old-ch1", mangaId = id, sourceId = "src", url = "/old-ch1",
                    name = "Chapter 1", chapterNumber = 1f, dateUpload = 0L, pageCount = 0,
                    read = true, lastPageRead = 0,
                ),
            ),
        )
        val source = mockk<MangaSource>()
        val newManga = SManga(sourceId = "src", url = "/new", title = "Test Series", coverUrl = null, contentType = "MANHWA")
        coEvery { sourceManager.getById("src") } returns source
        coEvery { source.search(any(), any(), any()) } returns listOf(newManga)
        coEvery { source.getChapterList(any()) } coAnswers {
            // Uzivatel mezitim odebere titul z knihovny - recovery to nesmi vratit zpet.
            mangaDao.setInLibrary(id, false)
            listOf(
                com.haise.jiyu.source.SChapter(
                    sourceId = "src", mangaUrl = "/new", url = "/new-ch1", name = "Chapter 1",
                    chapterNumber = 1f, dateUpload = 0L,
                ),
            )
        }

        assertEquals(true, repository.recoverMangaLink(id))

        val after = mangaDao.getById(id)!!
        assertEquals("/new", after.url)
        assertEquals(false, after.inLibrary)
        assertEquals("src::/new-ch1", after.lastReadChapterId)
    }
    @Test
    fun `removing a title from the library resets its download columns`() = runTest {
        mangaDao.upsert(entity("m1"))
        chapterDao.upsertAll(
            listOf(
                ChapterEntity(
                    id = "c1", mangaId = "m1", sourceId = "comick", url = "/c1", name = "Ch 1",
                    chapterNumber = 1f, dateUpload = 0L, downloadStatus = DownloadStatus.DOWNLOADED,
                    localPath = "/nonexistent/downloads/m1/c1", pageCount = 12,
                ),
            ),
        )

        repository.removeFromLibrary("m1")

        val c = chapterDao.getAllForManga("m1").single()
        assertEquals(DownloadStatus.NOT_DOWNLOADED, c.downloadStatus)
        assertEquals(null, c.localPath)
        assertEquals(0, c.pageCount)
    }

    @Test
    fun `progress reset by a removal is still picked up by the next push`() = runTest {
        mangaDao.upsertAll(listOf(entity("m1")))
        chapterDao.upsertAll(
            listOf(
                com.haise.jiyu.data.db.entity.ChapterEntity(
                    id = "c1", mangaId = "m1", sourceId = "comick", url = "/c1", name = "1", chapterNumber = 1f,
                    dateUpload = 0L, read = true, lastPageRead = 9, progressUpdatedAt = 1_000L,
                )
            )
        )
        val lastPushAt = System.currentTimeMillis()

        repository.removeFromLibrary("m1")

        assertEquals("odebraný titul už mezi kapitolami knihovny není", emptyList<String>(), repository.getAllLibraryChapters().map { it.id })
        val pushed = com.haise.jiyu.sync.chaptersToPush(repository.getAllChapters("m1"), lastPushAt)
        assertEquals(listOf("c1" to false), pushed.map { it.id to it.read })
    }

    @Test
    fun `only a removal decided on this device is announced to the cloud`() = runTest {
        mangaDao.upsertAll(listOf(entity("local-removal"), entity("remote-removal")))

        repository.removeFromLibrary("local-removal")
        repository.removeFromLibrary("remote-removal", stateChangedAt = 100L, writerId = "device-a", announceToCloud = false)

        assertEquals(setOf("local-removal"), settings.pendingRemovedMangaIds.first())
        val removed = mangaDao.getById("remote-removal")!!
        assertEquals(false, removed.inLibrary)
        assertEquals(100L, removed.libraryStateChangedAt)
        assertEquals("device-a", removed.libraryStateWriterId)
    }

    @Test
    fun `removing a local import from the library does not delete or detach the original files`() = runTest {
        val importDir = java.io.File(context.filesDir, "local/removal-import")
        importDir.mkdirs()
        java.io.File(importDir, "001.png").writeBytes(byteArrayOf(1, 2, 3))
        try {
            mangaDao.upsert(entity("local::removal-import").copy(sourceId = "local", url = "removal-import"))
            chapterDao.upsertAll(
                listOf(
                    ChapterEntity(
                        id = "local_ch::removal-import", mangaId = "local::removal-import", sourceId = "local",
                        url = "", name = "Lokální soubor", chapterNumber = 1f, dateUpload = 0L,
                        read = true, lastPageRead = 4, downloadStatus = DownloadStatus.DOWNLOADED,
                        localPath = importDir.absolutePath, pageCount = 1,
                    ),
                ),
            )

            repository.removeFromLibrary("local::removal-import")

            val chapter = chapterDao.getById("local_ch::removal-import")!!
            assertEquals(false, chapter.read)
            assertEquals(0, chapter.lastPageRead)
            assertEquals(DownloadStatus.DOWNLOADED, chapter.downloadStatus)
            assertEquals(importDir.absolutePath, chapter.localPath)
            assertEquals(true, java.io.File(importDir, "001.png").exists())
        } finally {
            importDir.deleteRecursively()
        }
    }

    @Test
    fun `a poorer listing entry does not overwrite metadata the detail already fetched`() = runTest {
        mangaDao.upsert(entity("comick::https://api.comick.dev/comic/test-series").copy(author = "Known Author"))
        val source = mockk<MangaSource>(relaxed = true)
        coEvery { source.getChapterList(any()) } returns emptyList()
        coEvery { sourceManager.getById("comick") } returns source

        repository.openPreview(sManga().copy(description = null, author = null))

        val m = mangaDao.getById("comick::https://api.comick.dev/comic/test-series")!!
        assertEquals("Old description", m.description)
        assertEquals("Known Author", m.author)
        assertEquals("MANHWA", m.contentType)
    }

    @Test
    fun `seedPreview persists prefetched chapters without calling source getChapterList`() = runTest {
        val source = mockk<MangaSource>(relaxed = true)
        coEvery { sourceManager.getById("asura") } returns source
        val manga = SManga(sourceId = "asura", url = "https://asura.test/m1", title = "Solo Leveling", coverUrl = null)
        val chapters = listOf(
            SChapter("asura", manga.url, "/c/1", "Ch 1", 1f, 1000L, language = "en"),
            SChapter("asura", manga.url, "/c/2", "Ch 2", 2f, 2000L, language = "en"),
        )

        val id = repository.seedPreview(manga, chapters)

        val stored = chapterDao.getAllForManga(id)
        assertEquals(2, stored.size)
        assertEquals(listOf(2f, 1f), stored.map { it.chapterNumber }.sortedDescending())
        io.mockk.coVerify(exactly = 0) { source.getChapterList(any()) }
    }
    private fun storedChapter(id: String, number: Float, read: Boolean = false) = ChapterEntity(
        id = id, mangaId = "m1", sourceId = "mangadex", url = id.substringAfter("::"), name = "Ch $number",
        chapterNumber = number, dateUpload = 0L, read = read, lastPageRead = if (read) 7 else 0,
    )

    private fun sChapter(url: String, number: Float) =
        SChapter(sourceId = "mangadex", mangaUrl = "/manga/x", url = url, name = "Ch $number", chapterNumber = number, dateUpload = 0L)

    private suspend fun refreshWith(sourceId: String, fresh: List<SChapter>): List<ChapterEntity> {
        val source = mockk<MangaSource>()
        coEvery { source.getChapterList(any()) } returns fresh
        coEvery { sourceManager.getById(sourceId) } returns source
        return repository.refreshChapters("m1", SManga(sourceId = sourceId, url = "/manga/x", title = "T", coverUrl = null))
    }

    @Test
    fun `refresh after the source changed its chapter URL scheme keeps read state instead of duplicating`() = runTest {
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex"))
        chapterDao.upsertAll((1..4).map { storedChapter("mangadex::/old/$it", it.toFloat(), read = it <= 2) })

        val newlyAdded = refreshWith("mangadex", (1..4).map { sChapter("/new/$it", it.toFloat()) })

        val all = chapterDao.getAllForManga("m1")
        assertEquals(4, all.size)
        assertEquals(listOf("mangadex::/new/4", "mangadex::/new/3", "mangadex::/new/2", "mangadex::/new/1"), all.map { it.id })
        assertEquals(listOf(false, false, true, true), all.map { it.read })
        assertEquals(emptyList<ChapterEntity>(), newlyAdded)
    }

    @Test
    fun `a single replaced chapter is inserted but not reported as new`() = runTest {
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex"))
        chapterDao.upsertAll((1..4).map { storedChapter("mangadex::/c/$it", it.toFloat(), read = true) })

        // Reupload chapter 4 pod novym URL se vlozi jako radek, ale cislem NEpresahuje
        // max 4 - neni to "nova kapitola" (notifikace ma prijit az u ch5).
        val newlyAdded = refreshWith("mangadex", listOf(sChapter("/c/1", 1f), sChapter("/c/2", 2f), sChapter("/c/3", 3f), sChapter("/other/4", 4f)))

        assertEquals(emptyList<ChapterEntity>(), newlyAdded)
        assertEquals(5, chapterDao.getAllForManga("m1").size)
        assertNotNull(chapterDao.getById("mangadex::/other/4"))
    }

    @Test
    fun `the first chapter fill is a baseline, nothing is reported as new`() = runTest {
        // Titul pridany s 20 kapitolami (nebo baseline naplneny az po selhanem prvnim
        // fetchi) - zadne oznameni, dokud nevyjde 21.
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex"))

        val newlyAdded = refreshWith("mangadex", (1..20).map { sChapter("/c/$it", it.toFloat()) })

        assertEquals(emptyList<ChapterEntity>(), newlyAdded)
        assertEquals(20, chapterDao.getAllForManga("m1").size)
    }

    @Test
    fun `only chapters above the stored max are reported as new`() = runTest {
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex"))
        chapterDao.upsertAll((1..20).map { storedChapter("mangadex::/c/$it", it.toFloat()) })

        // Fetch obsahuje stare kapitoly, 2 nove (21, 22) a jeden backfill cisla 5 pod novym URL.
        val newlyAdded = refreshWith(
            "mangadex",
            (1..22).map { sChapter("/c/$it", it.toFloat()) } + sChapter("/other/5", 5f),
        )

        assertEquals(listOf(21f, 22f), newlyAdded.map { it.chapterNumber })
    }

    @Test
    fun `a chapter published before the title was added is not new even above the max`() = runTest {
        // Uzivatel pridal titul dnes; prvotni seznam byl nekompletni (jen ch1-4), pozdejsi
        // fetch dotahl i ch5-6 vydane v roce 2023 - notifikace na ne nemaji chodit
        // (nahlaseny bug: po pridani mangy prislo upozorneni na kapitoly z r. 2023).
        val addedAt = System.currentTimeMillis()
        val year2023 = addedAt - 1_000L * 24 * 3600 * 1000 // ~3 roky zpet
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex", addedAt = addedAt))
        chapterDao.upsertAll((1..4).map { storedChapter("mangadex::/c/$it", it.toFloat()) })

        val newlyAdded = refreshWith(
            "mangadex",
            (1..4).map { sChapter("/c/$it", it.toFloat()) } +
                sChapter("/c/5", 5f).copy(dateUpload = year2023) +
                sChapter("/c/6", 6f).copy(dateUpload = year2023),
        )

        assertEquals(emptyList<ChapterEntity>(), newlyAdded)
        // Radek se vlozit ma (v knihovne existuje), jen se nehlasi jako novinka.
        assertEquals(6, chapterDao.getAllForManga("m1").size)
    }

    @Test
    fun `a chapter published after the title was added is reported as new`() = runTest {
        val addedAt = System.currentTimeMillis()
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex", addedAt = addedAt))
        chapterDao.upsertAll((1..4).map { storedChapter("mangadex::/c/$it", it.toFloat()) })

        val newlyAdded = refreshWith(
            "mangadex",
            (1..4).map { sChapter("/c/$it", it.toFloat()) } +
                sChapter("/c/5", 5f).copy(dateUpload = addedAt + 3600_000L),
        )

        assertEquals(listOf(5f), newlyAdded.map { it.chapterNumber })
    }

    @Test
    fun `a chapter published earlier the same day survives the day-precision grace`() = runTest {
        // Zdroje udavaji dateUpload s denni presnosti (pulnoc) - kapitola vydana dnes
        // rano ma timestamp pod addedAt odpoledne, ale je to porad "dnesni" novinka.
        val addedAt = System.currentTimeMillis()
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex", addedAt = addedAt))
        chapterDao.upsertAll((1..4).map { storedChapter("mangadex::/c/$it", it.toFloat()) })

        val newlyAdded = refreshWith(
            "mangadex",
            (1..4).map { sChapter("/c/$it", it.toFloat()) } +
                sChapter("/c/5", 5f).copy(dateUpload = addedAt - 2 * 3600_000L),
        )

        assertEquals(listOf(5f), newlyAdded.map { it.chapterNumber })
    }

    @Test
    fun `a chapter without an upload date keeps the plain number rule`() = runTest {
        // dateUpload = 0 (zdroj datum neudava) - gate se necha vypnout, aby se notifikace
        // u bezzdatumovych zdroju neumlčely uplne.
        val addedAt = System.currentTimeMillis()
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex", addedAt = addedAt))
        chapterDao.upsertAll((1..4).map { storedChapter("mangadex::/c/$it", it.toFloat()) })

        val newlyAdded = refreshWith(
            "mangadex",
            (1..4).map { sChapter("/c/$it", it.toFloat()) } + sChapter("/c/5", 5f),
        )

        assertEquals(listOf(5f), newlyAdded.map { it.chapterNumber })
    }

    @Test
    fun `a fallback chapter from another source does not raise the baseline max`() = runTest {
        // Resolver dotahl ch100 z JINEHO zdroje jako fallback - jeho cislo nesmi zvednout
        // baseline, jinak by se skutecna nova kapitola 5 na hlavnim zdroji umlčela.
        val addedAt = System.currentTimeMillis()
        mangaDao.upsert(entity("m1").copy(sourceId = "mangadex", addedAt = addedAt))
        chapterDao.upsertAll(
            (1..4).map { storedChapter("mangadex::/c/$it", it.toFloat()) } +
                storedChapter("other::/fb", 100f).copy(sourceId = "other", isFallbackSource = true),
        )

        val newlyAdded = refreshWith(
            "mangadex",
            (1..4).map { sChapter("/c/$it", it.toFloat()) } +
                sChapter("/c/5", 5f).copy(dateUpload = addedAt + 3600_000L),
        )

        assertEquals(listOf(5f), newlyAdded.map { it.chapterNumber })
    }

    @Test
    fun `text null from a source is treated as a missing value`() = runTest {
        mangaDao.upsert(entity("m1").copy(description = "null", author = "null"))
        val source = mockk<MangaSource>()
        coEvery { source.getMangaDetails(any()) } returns sManga().copy(description = "null", status = "null")
        coEvery { sourceManager.getById("comick") } returns source

        repository.refreshMangaDetails("m1", sManga())

        val saved = mangaDao.getById("m1")!!
        assertNull(saved.description)
        assertNull(saved.author)
        assertEquals("Vychází", saved.status)
    }

    @Test
    fun `opening a title from a listing clears a stored text null`() = runTest {
        val id = repository.registerPreview(sManga().copy(description = "null"))
        assertNull(mangaDao.getById(id)!!.description)

        mangaDao.upsert(mangaDao.getById(id)!!.copy(description = "null"))
        repository.registerPreview(sManga())
        assertNull(mangaDao.getById(id)!!.description)
    }
}
