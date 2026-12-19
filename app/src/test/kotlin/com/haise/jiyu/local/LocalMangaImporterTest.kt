package com.haise.jiyu.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.DownloadStatus
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `copyToWithLimit` je top-level (ne členská metoda [LocalMangaImporter]) právě proto, aby
 * šla otestovat bez Android/Context runtime - viz komentář u definice. Import samotný se tu
 * testuje přes Robolectric/Room, protože JIYU-01 je právě vazba souborů a DB transakce.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LocalMangaImporterTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var importer: LocalMangaImporter

    private val pngBytes: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "local").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        importer = LocalMangaImporter(context, db.mangaDao(), db.chapterDao(), db)
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "local").deleteRecursively()
    }

    @Test
    fun `copies all bytes when within limit`() {
        val data = ByteArray(1000) { it.toByte() }
        val out = ByteArrayOutputStream()
        val copied = ByteArrayInputStream(data).copyToWithLimit(out, limit = 1000)
        assertEquals(1000L, copied)
        assertEquals(1000, out.size())
    }

    @Test
    fun `throws IOException when data exceeds limit instead of copying unbounded`() {
        // Simuluje zip bombu - vstup vetsi nez povoleny limit se nesmi rozbalit cely.
        val data = ByteArray(20_000) { 1 }
        val out = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            ByteArrayInputStream(data).copyToWithLimit(out, limit = 10_000)
        }
    }

    @Test
    fun `exact limit is allowed, one byte over is not`() {
        val exact = ByteArray(500) { 1 }
        val out = ByteArrayOutputStream()
        assertEquals(500L, exact.inputStream().copyToWithLimit(out, limit = 500))

        val overByOne = ByteArray(501) { 1 }
        assertThrows(IOException::class.java) {
            overByOne.inputStream().copyToWithLimit(ByteArrayOutputStream(), limit = 500)
        }
    }

    @Test
    fun `corrupt reimport keeps the previous local import intact in database and on disk`() = runTest {
        val chapterId = importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "Serie.zip",
        )
        val before = db.chapterDao().getById(chapterId)!!
        val beforeDir = File(before.localPath!!)
        assertTrue(beforeDir.isDirectory)
        assertTrue(File(beforeDir, "001.png").isFile)

        val corruptArchive = zipBytes("001.png" to "this is not an image".encodeToByteArray())
        val failure = runCatching {
            importer.importFromStream(corruptArchive.inputStream(), "Serie.zip")
        }.exceptionOrNull()

        assertNotNull(failure)
        val after = db.chapterDao().getById(chapterId)!!
        assertEquals(before.localPath, after.localPath)
        assertEquals(before.pageCount, after.pageCount)
        assertEquals(before.downloadStatus, after.downloadStatus)
        assertTrue("old import directory must survive a failed reimport", beforeDir.isDirectory)
        assertEquals(pngBytes.size.toLong(), File(beforeDir, "001.png").length())
    }

    @Test
    fun `truncated image with valid signature is rejected and previous import survives`() = runTest {
        val chapterId = importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SerieTruncated.zip",
        )
        val before = db.chapterDao().getById(chapterId)!!
        val beforeDir = File(before.localPath!!)
        val truncatedPng = pngBytes.copyOf(16)

        val failure = runCatching {
            importer.importFromStream(
                zipBytes("001.png" to truncatedPng).inputStream(),
                "SerieTruncated.zip",
            )
        }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(before.localPath, db.chapterDao().getById(chapterId)!!.localPath)
        assertTrue(beforeDir.isDirectory)
    }

    @Test
    fun `valid reimport installs a new generation and removes the old one only after commit`() = runTest {
        val chapterId = importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SerieB.zip",
        )
        val oldPath = db.chapterDao().getById(chapterId)!!.localPath!!
        val oldDir = File(oldPath)
        db.chapterDao().updateProgress(chapterId, read = true, lastPageRead = 0, lastReadAt = 123L)
        val mangaId = "local::SerieB"
        val originalManga = db.mangaDao().getById(mangaId)!!
        db.mangaDao().upsert(
            originalManga.copy(
                userRating = 9,
                readingStatus = "READING",
                isFavorite = true,
                readingTimeMs = 999L,
            )
        )

        val reimportedId = importer.importFromStream(
            zipBytes("001.png" to pngBytes, "002.png" to pngBytes).inputStream(),
            "SerieB.zip",
        )

        assertEquals(chapterId, reimportedId)
        val after = db.chapterDao().getById(chapterId)!!
        assertTrue(after.localPath != oldPath)
        assertTrue(File(after.localPath!!).isDirectory)
        assertEquals(2, after.pageCount)
        assertEquals(true, after.read)
        assertEquals(123L, after.lastReadAt)
        assertFalse("old generation is cleaned after the new one is committed", oldDir.exists())
        val afterManga = db.mangaDao().getById(mangaId)!!
        assertEquals(9, afterManga.userRating)
        assertEquals("READING", afterManga.readingStatus)
        assertEquals(true, afterManga.isFavorite)
        assertEquals(999L, afterManga.readingTimeMs)
    }

    @Test
    fun `legacy same-name directory is removed only after a successful reimport`() = runTest {
        val chapterId = importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SerieLegacy.zip",
        )
        val generatedDir = File(db.chapterDao().getById(chapterId)!!.localPath!!)
        val legacyDir = File(context.filesDir, "local/SerieLegacy")
        assertTrue(generatedDir.renameTo(legacyDir))
        db.chapterDao().markDownloaded(
            chapterId,
            DownloadStatus.DOWNLOADED,
            legacyDir.absolutePath,
            1,
        )

        importer.importFromStream(
            zipBytes("001.png" to pngBytes, "002.png" to pngBytes).inputStream(),
            "SerieLegacy.zip",
        )

        val after = db.chapterDao().getById(chapterId)!!
        assertTrue(after.localPath != legacyDir.absolutePath)
        assertTrue(File(after.localPath!!).isDirectory)
        assertFalse("legacy import directory is cleaned after successful replacement", legacyDir.exists())
    }

    @Test
    fun `reimport never deletes an unrelated directory recorded in a corrupted local path`() = runTest {
        val chapterId = importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SerieGuard.zip",
        )
        val foreignDir = File(context.filesDir, "local/OtherSeries")
        foreignDir.mkdirs()
        File(foreignDir, "keep.png").writeBytes(pngBytes)
        db.chapterDao().markDownloaded(
            chapterId,
            DownloadStatus.DOWNLOADED,
            foreignDir.absolutePath,
            1,
        )

        importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SerieGuard.zip",
        )

        assertTrue("unrelated directory must survive even if a corrupted DB row points at it", foreignDir.isDirectory)
        assertTrue(File(foreignDir, "keep.png").isFile)
    }

    @Test
    fun `successful reimport removes orphaned generations but not similarly prefixed foreign directories`() = runTest {
        val chapterId = importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SeriePrefix.zip",
        )
        val activeDir = File(db.chapterDao().getById(chapterId)!!.localPath!!)
        val localRoot = File(context.filesDir, "local")
        val orphanDir = File(localRoot, activeDir.name + "-orphan")
        orphanDir.mkdirs()
        File(orphanDir, "orphan.png").writeBytes(pngBytes)
        val foreignDir = File(localRoot, "SeriePrefix--foreign")
        foreignDir.mkdirs()
        File(foreignDir, "keep.png").writeBytes(pngBytes)

        importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SeriePrefix.zip",
        )

        assertFalse("orphaned generation is cleaned after the next successful import", orphanDir.exists())
        assertTrue("similarly prefixed foreign directory is not a managed generation", foreignDir.isDirectory)
        assertTrue(File(foreignDir, "keep.png").isFile)
    }

    @Test
    fun `duplicate basenames in different zip folders do not overwrite each other`() = runTest {
        val chapterId = importer.importFromStream(
            zipBytes(
                "a/page.png" to pngBytes,
                "b/page.png" to pngBytes,
                "c/other.png" to pngBytes,
            ).inputStream(),
            "SerieC.zip",
        )

        val chapter = db.chapterDao().getById(chapterId)!!
        val files = File(chapter.localPath!!).listFiles()?.toList().orEmpty()
        assertEquals(3, chapter.pageCount)
        assertEquals(3, files.size)
        assertEquals(3, files.map { it.name }.distinct().size)
        assertTrue(files.any { it.name.startsWith("page~2") })
    }

    @Test
    fun `stale staging directories are cleaned before a new import`() = runTest {
        val localRoot = File(context.filesDir, "local")
        localRoot.mkdirs()
        val staleStaging = File(localRoot, ".importing-stale")
        staleStaging.mkdirs()
        File(staleStaging, "partial.png").writeBytes(pngBytes)

        importer.importFromStream(
            zipBytes("001.png" to pngBytes).inputStream(),
            "SerieStaging.zip",
        )

        assertFalse("stale staging directory is removed before import", staleStaging.exists())
    }

    @Test
    fun `zip traversal entries are rejected and staging is cleaned`() = runTest {
        val failure = runCatching {
            importer.importFromStream(
                zipBytes("../evil.png" to pngBytes).inputStream(),
                "SerieD.zip",
            )
        }.exceptionOrNull()

        assertNotNull(failure)
        val localRoot = File(context.filesDir, "local")
        assertTrue(localRoot.listFiles()?.toList().orEmpty().isEmpty())
    }

    @Test
    fun `non-image zip entries count toward the total uncompressed limit`() {
        val outputDir = File(context.filesDir, "extract-limit")
        outputDir.deleteRecursively()
        try {
            assertThrows(IOException::class.java) {
                extractImagesFromZip(
                    input = zipBytes(
                        "notes.txt" to ByteArray(600) { 1 },
                        "001.png" to pngBytes,
                    ).inputStream(),
                    outputDir = outputDir,
                    imageExtensions = setOf("png"),
                    maxEntries = 10,
                    maxTotalBytes = 500,
                    maxSingleImageBytes = 500,
                )
            }

            outputDir.deleteRecursively()
            val extracted = extractImagesFromZip(
                input = zipBytes(
                    "notes.txt" to ByteArray(10) { 1 },
                    "001.png" to pngBytes,
                ).inputStream(),
                outputDir = outputDir,
                imageExtensions = setOf("png"),
                maxEntries = 10,
                maxTotalBytes = 5_000,
                maxSingleImageBytes = 5_000,
            )
            assertEquals(1, extracted.size)
        } finally {
            outputDir.deleteRecursively()
        }
    }

    @Test
    fun `directory entries carrying payload count toward the total uncompressed limit`() {
        val outputDir = File(context.filesDir, "extract-directory-limit")
        outputDir.deleteRecursively()
        try {
            assertThrows(IOException::class.java) {
                extractImagesFromZip(
                    input = zipBytes(
                        "payload-dir/" to ByteArray(600) { 1 },
                        "001.png" to pngBytes,
                    ).inputStream(),
                    outputDir = outputDir,
                    imageExtensions = setOf("png"),
                    maxEntries = 10,
                    maxTotalBytes = 500,
                    maxSingleImageBytes = 500,
                )
            }
        } finally {
            outputDir.deleteRecursively()
        }
    }

    @Test
    fun `zip path validation accepts safe dot segments but rejects absolute and traversal paths`() {
        assertEquals(listOf("dir", "img.png"), validateZipEntryPath("./dir/img.png"))
        assertThrows(IOException::class.java) { validateZipEntryPath("../img.png") }
        assertThrows(IOException::class.java) { validateZipEntryPath("/img.png") }
        assertThrows(IOException::class.java) { validateZipEntryPath("C:/img.png") }
    }

    @Test
    fun `canonical root check rejects the root itself and outside siblings`() {
        val root = File(context.filesDir, "local")
        root.mkdirs()
        assertTrue(isPathInsideRoot(root, File(root, "child")))
        assertFalse(isPathInsideRoot(root, root))
        assertFalse(isPathInsideRoot(root, File(root.parentFile, "outside")))
    }

    private fun zipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }
}
