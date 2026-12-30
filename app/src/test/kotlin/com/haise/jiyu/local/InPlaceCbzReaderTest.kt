package com.haise.jiyu.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InPlaceCbzReaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `builds and parses cbzpage URI and rejects traversal`() {
        val raw = InPlaceCbzReader.buildCbzPageUri("content://com.example/doc/1", "ch1/001.png")
        val parsed = InPlaceCbzReader.parseCbzPageUri(raw)
        assertEquals("content://com.example/doc/1" to "ch1/001.png", parsed)

        assertFalse(InPlaceCbzReader.isSafeEntryName("../secret.png"))
        assertFalse(InPlaceCbzReader.isSafeEntryName("/etc/passwd.png"))
        assertFalse(InPlaceCbzReader.isSafeEntryName("a\u0000b.png"))
        assertNull(InPlaceCbzReader.parseCbzPageUri("cbzpage://entry?archive=content://a&name=../evil.png"))
        assertNull(InPlaceCbzReader.parseCbzPageUri("cbzpage://entry?archive=content://a&name=notes.txt"))
    }

    @Test
    fun `lists images in natural order and reads individual entry bytes`() {
        val zipFile = File(temp.root, "sample.cbz")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            listOf("10.png" to byteArrayOf(10), "2.jpg" to byteArrayOf(2), "1.webp" to byteArrayOf(1), "notes.txt" to byteArrayOf(9), "../evil.png" to byteArrayOf(8)).forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        val entries = InPlaceCbzReader.listArchiveImageEntries(zipFile)
        assertEquals(listOf("1.webp", "2.jpg", "10.png"), entries)

        val bytes = InPlaceCbzReader.readArchiveEntryBytes(zipFile, "2.jpg")
        assertNotNull(bytes)
        assertEquals(2.toByte(), bytes!![0])
        assertNull(InPlaceCbzReader.readArchiveEntryBytes(zipFile, "../evil.png"))
    }

    @Test
    fun `extracts chapter numbers accurately from filenames`() {
        assertEquals(12f, InPlaceCbzReader.extractChapterNumberFromName("Chapter 12 - Fight.cbz", 0))
        assertEquals(3.5f, InPlaceCbzReader.extractChapterNumberFromName("Ch. 03.5 Extra.cbz", 0))
        assertEquals(14f, InPlaceCbzReader.extractChapterNumberFromName("Vol.2 Ch.14 [2024].cbz", 0))
        assertEquals(7f, InPlaceCbzReader.extractChapterNumberFromName("007.cbz", 0))
        assertEquals(4f, InPlaceCbzReader.extractChapterNumberFromName("Special Bonus", 3))
    }
}
