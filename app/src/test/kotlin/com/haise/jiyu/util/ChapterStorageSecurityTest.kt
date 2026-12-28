package com.haise.jiyu.util

import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import io.mockk.every
import io.mockk.mockk
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class ChapterStorageSecurityTest {

    private lateinit var context: Context

    private fun createTestLink(link: File, target: File) {
        try {
            Files.createSymbolicLink(link.toPath(), target.toPath())
        } catch (e: FileSystemException) {
            // Windows needs Developer Mode or explicit symlink privileges. Never skip on CI/Linux.
            if (File.separatorChar != '\\') throw e
            assumeNoException("Windows cannot create the symlink fixture", e)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanup()
    }

    @After
    fun tearDown() = cleanup()

    private fun cleanup() {
        File(context.filesDir, "downloads/security-src").deleteRecursively()
        File(context.filesDir, "downloads/security::legacy").deleteRecursively()
        File(context.filesDir, "local/security-import").deleteRecursively()
    }

    @Test
    fun `current internal download chapter directory is managed and can be deleted`() {
        val dir = File(context.filesDir, "downloads/security-src/Manga/0001 - Chapter")
        dir.mkdirs()
        File(dir, "001.jpg").writeBytes(byteArrayOf(1))

        assertTrue(ChapterStorage.isManagedStoragePath(context, dir.absolutePath))
        assertTrue(ChapterStorage.deleteRecursively(context, dir.absolutePath))
        assertFalse(dir.exists())
    }

    @Test
    fun `legacy download directory containing chapter id separator remains managed`() {
        assertTrue(ChapterStorage.isManagedDownloadRelativePath(listOf("security::legacy")))
        if (File.separatorChar == '\\') return // NTFS cannot represent this Android filename.
        val dir = File(context.filesDir, "downloads/security::legacy")
        dir.mkdirs()
        File(dir, "001.jpg").writeBytes(byteArrayOf(1))

        assertTrue(ChapterStorage.isManagedStoragePath(context, dir.absolutePath))
    }

    @Test
    fun `downloads root and source parent directories are never managed deletion targets`() {
        val sourceDir = File(context.filesDir, "downloads/security-src")
        sourceDir.mkdirs()
        File(sourceDir, "001.jpg").writeBytes(byteArrayOf(1))
        val root = File(context.filesDir, "downloads")

        assertFalse(ChapterStorage.isManagedStoragePath(context, root.absolutePath))
        assertFalse(ChapterStorage.isManagedStoragePath(context, sourceDir.absolutePath))
        assertFalse(ChapterStorage.deleteRecursively(context, root.absolutePath))
        assertFalse(ChapterStorage.deleteRecursively(context, sourceDir.absolutePath))
        assertTrue(File(sourceDir, "001.jpg").isFile)
    }

    @Test
    fun `a file inside downloads is not a managed chapter deletion target`() {
        val dir = File(context.filesDir, "downloads/security-src/Manga")
        dir.mkdirs()
        val file = File(dir, "chapter-file")
        file.writeBytes(byteArrayOf(1))

        assertFalse(ChapterStorage.isManagedStoragePath(context, file.absolutePath))
        assertFalse(ChapterStorage.deleteRecursively(context, file.absolutePath))
        assertTrue(file.isFile)
    }

    @Test
    fun `foreign existing directory is not managed and is not deleted`() {
        val foreign = java.nio.file.Files.createTempDirectory("jiyu-foreign").toFile()
        try {
            File(foreign, "important.txt").writeText("keep")

            assertFalse(ChapterStorage.isManagedStoragePath(context, foreign.absolutePath))
            assertFalse(ChapterStorage.deleteRecursively(context, foreign.absolutePath))
            assertTrue(File(foreign, "important.txt").isFile)
        } finally {
            foreign.deleteRecursively()
        }
    }

    @Test
    fun `symlinked chapter directory is rejected even when it points outside managed storage`() {
        val foreign = java.nio.file.Files.createTempDirectory("jiyu-symlink-target").toFile()
        val link = File(context.filesDir, "downloads/security-src/Manga/chapter-link")
        try {
            File(foreign, "important.txt").writeText("keep")
            link.parentFile?.mkdirs()
            createTestLink(link, foreign)

            assertFalse(ChapterStorage.isManagedStoragePath(context, link.absolutePath))
            assertFalse(ChapterStorage.deleteRecursively(context, link.absolutePath))
            assertTrue(File(foreign, "important.txt").isFile)
            assertTrue(Files.isSymbolicLink(link.toPath()))
        } finally {
            link.delete()
            foreign.deleteRecursively()
        }
    }

    @Test
    fun `direct child of local import root is managed but local root itself is not`() {
        val dir = File(context.filesDir, "local/security-import")
        dir.mkdirs()
        File(dir, "001.png").writeBytes(byteArrayOf(1))
        val root = File(context.filesDir, "local")

        assertTrue(ChapterStorage.isManagedStoragePath(context, dir.absolutePath))
        assertFalse(ChapterStorage.isManagedStoragePath(context, root.absolutePath))
    }

    @Test
    fun `saf document ids must stay below their tree root and current chapters use three levels`() {
        val tree = "primary:Download/Jiyu"

        assertEquals(
            listOf("source", "manga", "chapter"),
            ChapterStorage.relativeSafPathSegments(tree, "$tree/source/manga/chapter"),
        )
        assertEquals(emptyList<String>(), ChapterStorage.relativeSafPathSegments(tree, tree))
        assertNull(ChapterStorage.relativeSafPathSegments(tree, "primary:Download/Other/source/manga/chapter"))
        assertNull(ChapterStorage.relativeSafPathSegments(tree, "$tree/source/../chapter"))
        assertTrue(ChapterStorage.isManagedDownloadRelativePath(listOf("source", "manga", "chapter")))
        assertTrue(ChapterStorage.isManagedDownloadRelativePath(listOf("manga", "chapter")))
        assertFalse(ChapterStorage.isManagedDownloadRelativePath(listOf("source")))
        assertFalse(ChapterStorage.isManagedDownloadRelativePath(listOf("source", "manga", "chapter", "too-deep")))
        assertTrue(ChapterStorage.isManagedDownloadRelativePath(listOf("source::https:")))
    }

    @Test
    fun `local imports are protected by source id or by managed local path`() {
        val localDir = File(context.filesDir, "local/security-import")
        localDir.mkdirs()
        val downloadDir = File(context.filesDir, "downloads/security-src/Manga/0001 - Chapter")
        downloadDir.mkdirs()

        assertTrue(ChapterStorage.isProtectedLocalImport(context, "local", null))
        assertTrue(ChapterStorage.isProtectedLocalImport(context, "other", localDir.absolutePath))
        assertFalse(ChapterStorage.isProtectedLocalImport(context, "other", downloadDir.absolutePath))
    }

    @Test
    fun `SAF rejects unavailable incomplete and ambiguous listings and recognizes archives`() {
        val ctx = mockk<Context>()
        val resolver = mockk<android.content.ContentResolver>()
        every { ctx.contentResolver } returns resolver
        val id = "primary:Download/Jiyu/s/m/c"
        val dir = DocumentsContract.buildDocumentUriUsingTree(
            DocumentsContract.buildTreeDocumentUri("test.provider", "primary:Download/Jiyu"), id,
        )
        var cursor: MatrixCursor? = null
        every { resolver.query(any<Uri>(), any(), null, null, null) } answers { cursor }
        fun listing() = MatrixCursor(arrayOf("document_id", "_display_name", "mime_type"))
        assertNull(ChapterStorage.listDeletionTargets(ctx, dir))
        cursor = listing().apply { extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) } }
        assertNull(ChapterStorage.listDeletionTargets(ctx, dir))
        cursor = listing().apply { addRow(arrayOf("$id/cbz", null, "application/zip")) }
        assertNull(ChapterStorage.listDeletionTargets(ctx, dir))
        cursor = listing().apply { addRow(arrayOf("primary:Download/other", "001.jpg", "image/jpeg")) }
        assertNull(ChapterStorage.listDeletionTargets(ctx, dir))
        cursor = listing().apply { addRow(arrayOf("$id/1.cbz", "1.cbz", "application/zip")) }
        assertEquals("1.cbz", ChapterStorage.listDeletionTargets(ctx, dir)!!.single().second)
        cursor = listing()
        assertTrue(ChapterStorage.listDeletionTargets(ctx, dir)!!.isEmpty())
    }

    @Test
    fun `cleanup never follows a link inside the chapter and preserves uppercase archives`() {
        val dir = File(context.filesDir, "downloads/security-src/Manga/Chapter").apply { mkdirs() }
        val foreign = File(context.filesDir, "local/security-import").apply { mkdirs() }
        val original = File(foreign, "image.jpg").apply { writeText("keep") }
        val archive = File(dir, "chapter.CBZ").apply { writeText("keep") }
        val link = File(dir, "other")
        try {
            createTestLink(link, foreign)
            assertFalse(ChapterStorage.deleteRecursively(context, dir.absolutePath))
            assertTrue(original.isFile)
            assertTrue(archive.isFile)
        } finally {
            link.delete()
        }
    }
}
