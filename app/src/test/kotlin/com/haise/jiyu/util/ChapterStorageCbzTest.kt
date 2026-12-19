package com.haise.jiyu.util

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.mockk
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
import java.io.File
import java.util.zip.ZipFile

/**
 * JIYU-07/08/10 - File-větev [ChapterStorage.createCbz]/[ChapterStorage.deleteRecursively]/
 * [ChapterStorage.listPageUrls]. SAF větev sdílí stejnou sémantiku, ale vyžaduje DocumentFile.
 */
@RunWith(RobolectricTestRunner::class)
class ChapterStorageCbzTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var chapterDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        chapterDir = File(context.filesDir, "downloads/cbz-src/Manga/0001 - Test")
        chapterDir.mkdirs()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "downloads/cbz-src").deleteRecursively()
    }

    private fun writePages(names: List<String>) {
        names.forEach { File(chapterDir, it).writeBytes(byteArrayOf(1, 2, 3)) }
    }

    // ---- JIYU-07: kolize a regenerace ----

    @Test
    fun `cbz se vytvari uvnitr slozky kapitoly ne jako sourozenec`() {
        writePages(listOf("001.jpg", "002.jpg"))
        ChapterStorage.createCbz(context, chapterDir.absolutePath, "0001 - Test")
        assertTrue(File(chapterDir, "0001 - Test.cbz").exists())
        assertFalse("žádný sibling archiv v rodiči", File(chapterDir.parent, "0001 - Test.cbz").exists())
    }

    @Test
    fun `opakovane vytvoreni cbz regeneruje soubor bez duplicit`() {
        writePages(listOf("001.jpg"))
        ChapterStorage.createCbz(context, chapterDir.absolutePath, "0001 - Test")
        ChapterStorage.createCbz(context, chapterDir.absolutePath, "0001 - Test")
        val cbzFiles = chapterDir.listFiles { f -> f.name.endsWith(".cbz") }!!
        assertEquals("žádné name (1).cbz ani ~2 duplicity", 1, cbzFiles.size)
    }

    @Test
    fun `cbz neobsahuje sam sebe ani zadny jiny archiv`() {
        writePages(listOf("001.jpg", "002.jpg"))
        File(chapterDir, "stary-export.cbz").writeBytes(byteArrayOf(9))
        ChapterStorage.createCbz(context, chapterDir.absolutePath, "0001 - Test")
        ZipFile(File(chapterDir, "0001 - Test.cbz")).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(listOf("001.jpg", "002.jpg"), names.sorted())
        }
    }

    @Test
    fun `tmp soubory se do cbz nikdy nezabali`() {
        writePages(listOf("001.jpg", "002.jpg.tmp123"))
        ChapterStorage.createCbz(context, chapterDir.absolutePath, "0001 - Test")
        ZipFile(File(chapterDir, "0001 - Test.cbz")).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(listOf("001.jpg"), names)
        }
    }

    // ---- JIYU-10: natural sort ----

    @Test
    fun `stranky v cbz jsou v natural sort poradi`() {
        writePages(listOf("10.jpg", "2.jpg", "1.jpg"))
        ChapterStorage.createCbz(context, chapterDir.absolutePath, "0001 - Test")
        ZipFile(File(chapterDir, "0001 - Test.cbz")).use { zip ->
            val names = zip.entries().toList().map { it.name }
            assertEquals(listOf("1.jpg", "2.jpg", "10.jpg"), names)
        }
    }

    @Test
    fun `listPageUrls radi natural sortem a vyrazuje cbz`() {
        writePages(listOf("10.jpg", "2.jpg", "1.jpg", "0001 - Test.cbz"))
        val urls = ChapterStorage.listPageUrls(context, chapterDir.absolutePath)
        assertEquals(
            listOf("1.jpg", "2.jpg", "10.jpg"),
            urls.map { it.removePrefix("file://").substringAfterLast('/') },
        )
    }

    // ---- JIYU-08: zachovani uzivatelskych archivu pri mazani ----

    @Test
    fun `mazani downloadu zachova cbz archiv a smaze stranky`() {
        writePages(listOf("001.jpg", "002.jpg"))
        ChapterStorage.createCbz(context, chapterDir.absolutePath, "0001 - Test")

        assertTrue(ChapterStorage.deleteRecursively(context, chapterDir.absolutePath))

        assertTrue("uživatelský archiv přežije", File(chapterDir, "0001 - Test.cbz").exists())
        assertFalse("stránky jsou smazané", File(chapterDir, "001.jpg").exists())
        assertFalse(File(chapterDir, "002.jpg").exists())
        assertTrue("slozka zustane, protoze obsahuje zachovany archiv", chapterDir.exists())
    }

    @Test
    fun `mazani downloadu bez cbz smaze slozku celou`() {
        writePages(listOf("001.jpg", "002.jpg"))
        assertTrue(ChapterStorage.deleteRecursively(context, chapterDir.absolutePath))
        assertFalse("bez archivu není co zachovávat", chapterDir.exists())
    }

    @Test
    fun `mazani nikdy nesahejje mimo spravovane uloziste`() {
        val foreign = File(tempFolder.root, "foreign")
        foreign.mkdirs()
        File(foreign, "x.cbz").writeBytes(byteArrayOf(1))
        assertFalse(ChapterStorage.deleteRecursively(context, foreign.absolutePath))
        assertTrue(foreign.exists())
    }

    // placeholder aby mockk import zustal vyuzity i kdyby se signatura zmenila
    @Suppress("unused")
    private val unusedMock: Context = mockk(relaxed = true)
}
