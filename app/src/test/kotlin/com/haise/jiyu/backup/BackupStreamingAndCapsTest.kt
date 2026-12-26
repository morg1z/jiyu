package com.haise.jiyu.backup

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.backup.TachiyomiBackupImporter
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.util.CustomSourceUrlValidator
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Testy pro streamovaný import/export záloh, bajtové stropy bez znalosti velikosti od SAF
 * a validaci URL vlastních zdrojů (audity DATA-05, SEC-06, SRC-14).
 */
@RunWith(RobolectricTestRunner::class)
class BackupStreamingAndCapsTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repository: MangaRepository
    private lateinit var manager: BackupManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = mockk(relaxed = true)
        manager = BackupManager(
            context = context,
            repository = repository,
            mangaNoteDao = db.mangaNoteDao(),
            mangaTagDao = db.mangaTagDao(),
            readHistoryDao = db.readHistoryDao(),
            glossaryDao = db.glossaryDao(),
            manualTranslationDao = db.manualTranslationDao(),
            sourceResolutionDao = db.sourceResolutionDao(),
            db = db,
        )
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `streaming restore flushes chapters in bounded chunks without holding all chapters at once`() = runTest {
        val totalChapters = BackupManager.IMPORT_FLUSH_BATCH_SIZE * 2 + 123
        val chapterJson = (1..totalChapters).joinToString(",") { i ->
            """{"id":"src::/c$i","mangaId":"src::/m1","sourceId":"src","url":"/c$i","name":"Ch $i","chapterNumber":$i}"""
        }
        val backup = """
            {
              "version": ${BackupManager.BACKUP_VERSION},
              "categories": [],
              "customSources": [],
              "manga": [{"id":"src::/m1","sourceId":"src","url":"/m1","title":"Big Manga"}],
              "chapters": [$chapterJson],
              "notes": [],
              "tags": [],
              "readHistory": []
            }
        """.trimIndent()

        val batchSizes = mutableListOf<Int>()
        coEvery { repository.upsertAllChapters(any()) } answers {
            batchSizes += firstArg<List<ChapterEntity>>().size
        }

        val result = manager.importFromStream(backup.byteInputStream(Charsets.UTF_8))
        assertTrue(result.isSuccess)
        assertEquals(totalChapters, result.getOrThrow().chapterCount)
        assertEquals(listOf(500, 500, 123), batchSizes)
    }

    @Test
    fun `oversized stream with unknown size fails fast before unbounded reading`() = runTest {
        val bytesRead = AtomicLong(0L)
        // Simuluje škodlivého SAF providera bez hlavičky SIZE — nekonečný proud mezer uvnitř JSON.
        val endlessJson = object : InputStream() {
            private val prefix = """{"version":5,"manga":[""".toByteArray()
            private var pos = 0
            override fun read(): Int {
                bytesRead.incrementAndGet()
                return if (pos < prefix.size) prefix[pos++].toInt() else ' '.code
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = minOf(len, 256)
                for (i in 0 until n) {
                    b[off + i] = if (pos < prefix.size) prefix[pos++] else ' '.code.toByte()
                }
                bytesRead.addAndGet(n.toLong())
                return n
            }
        }

        val result = manager.importFromStream(endlessJson, maxBytes = 4096L)
        assertTrue("nadlimitní proud musí selhat", result.isFailure)
        assertTrue(result.exceptionOrNull() is BackupFileTooLargeException)
        assertTrue("čtení se musí zastavit hned po překročení limitu (přečteno ${bytesRead.get()} B)", bytesRead.get() <= 8192L)
    }

    @Test
    fun `TachiyomiBackupImporter streams entries and rejects streams over byte cap`() = runTest {
        val importer = TachiyomiBackupImporter(repository, db)
        val validJson = """
            {
              "mangas": [
                {
                  "source": 2499283573021220255,
                  "url": "https://mangadex.org/title/abc",
                  "title": "Test Title",
                  "favorite": true,
                  "chapters": [{"url": "/ch/1", "name": "Ch 1", "chapterNumber": 1, "read": true}]
                }
              ]
            }
        """.trimIndent()
        coEvery { repository.getMangaBySourceAndUrl(any(), any()) } returns null
        coEvery { repository.getAllChapters(any()) } returns emptyList()

        val ok = importer.importFromStream(validJson.byteInputStream(Charsets.UTF_8), maxBytes = 64 * 1024L)
        assertEquals(1, ok.imported)
        assertTrue(ok.errors.isEmpty())

        val tooBig = importer.importFromStream(validJson.byteInputStream(Charsets.UTF_8), maxBytes = 32L)
        assertEquals(0, tooBig.imported)
        assertTrue(tooBig.errors.any { it.contains("příliš velký", ignoreCase = true) })
    }

    @Test
    fun `readUtf8Bounded enforces settings backup byte cap (SEC-06)`() {
        val ok = readUtf8Bounded(ByteArrayInputStream("""{"version":1,"settings":[]}""".toByteArray()), 1024L)
        assertTrue(ok.contains("\"version\":1"))

        assertThrows(BackupFileTooLargeException::class.java) {
            readUtf8Bounded(ByteArrayInputStream(ByteArray(2048) { 'a'.code.toByte() }), 1024L)
        }
    }

    @Test
    fun `backup restore skips invalid and local-network custom sources (SRC-14)`() = runTest {
        val json = """
            {
              "version": 5,
              "categories": [],
              "customSources": [
                {"id": "ok", "name": "Good", "baseUrl": "https://good.example.org", "language": "es", "nsfw": true},
                {"id": "bad1", "name": "Bad", "baseUrl": "not a url"},
                {"id": "bad2", "name": "Local", "baseUrl": "http://127.0.0.1:8080"},
                {"id": "bad3", "name": "Meta", "baseUrl": "http://169.254.169.254/latest"}
              ],
              "manga": [], "chapters": [], "notes": [], "tags": [], "readHistory": []
            }
        """.trimIndent()

        val stats = manager.importFromJson(json).getOrThrow()
        assertEquals(3, stats.skippedCount)
        coVerify {
            repository.upsertAllCustomSources(
                match { list ->
                    list.size == 1 &&
                        list[0].id == "ok" &&
                        list[0].language == "es" &&
                        list[0].nsfw
                },
            )
        }
    }

    @Test
    fun `CustomSourceUrlValidator blocks loopback, private, link-local and non-http schemes`() {
        assertTrue(CustomSourceUrlValidator.isAllowed("https://asuracomic.net"))
        assertTrue(CustomSourceUrlValidator.isAllowed("http://example.org/manga"))

        listOf(
            "",
            "not a url",
            "file:///etc/passwd",
            "ftp://example.org",
            "http://localhost:8080",
            "http://sub.localhost",
            "http://printer.local",
            "http://127.0.0.1:8080",
            "http://127.255.0.1",
            "http://10.0.0.1",
            "http://172.16.0.5",
            "http://192.168.1.1",
            "http://169.254.169.254/latest/meta-data",
            "http://100.64.0.1",
            "http://0.0.0.0",
            "http://[::1]:8080",
            "http://[fe80::1]",
            "http://[fc00::1]",
            "http://[::ffff:127.0.0.1]",
            "http://2130706433",
        ).forEach { bad ->
            assertFalse("must reject $bad", CustomSourceUrlValidator.isAllowed(bad))
        }
    }

    @Test
    fun `ChapterDao getForLibraryAfter paginates deterministically in keyset batches`() = runTest {
        db.mangaDao().upsert(MangaEntity("m1", "s", "/m1", "In Lib", null, null, null, inLibrary = true))
        db.mangaDao().upsert(MangaEntity("m2", "s", "/m2", "Out Lib", null, null, null, inLibrary = false))
        db.chapterDao().upsertAll(
            listOf(
                ChapterEntity("c1", "m1", "s", "/c1", "1", 1f, 0L),
                ChapterEntity("c2", "m1", "s", "/c2", "2", 2f, 0L),
                ChapterEntity("c3", "m1", "s", "/c3", "3", 3f, 0L),
                ChapterEntity("c4", "m2", "s", "/c4", "4", 4f, 0L),
            ),
        )

        val first = db.chapterDao().getForLibraryAfter("", 2)
        assertEquals(listOf("c1", "c2"), first.map { it.id })
        val second = db.chapterDao().getForLibraryAfter(first.last().id, 2)
        assertEquals(listOf("c3"), second.map { it.id })
    }
}
