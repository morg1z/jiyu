package com.haise.jiyu.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * JIYU-30/36: integrace logical-chapter enginu nad skutecnou Room databazi -
 * kanonicka grupa sdruzuje edice a analyza bezi nad sjednocenim jejich kapitol.
 */
@RunWith(RobolectricTestRunner::class)
class CanonicalChapterAnalyzerTest {

    private lateinit var db: AppDatabase
    private lateinit var analyzer: CanonicalChapterAnalyzer

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        analyzer = CanonicalChapterAnalyzer(db.mangaDao(), db.chapterDao())
    }

    @After
    fun teardown() = db.close()

    private suspend fun insertManga(id: String, title: String, canonicalId: String) {
        db.mangaDao().upsert(
            MangaEntity(
                id = id, sourceId = "src", url = "https://x/$id", title = title,
                coverUrl = null, description = null, status = null,
                inLibrary = true, canonicalId = canonicalId,
            ),
        )
    }

    private suspend fun insertChapter(
        mangaId: String,
        number: Float,
        scanlator: String? = null,
        pages: Int = 0,
        name: String = "Chapter $number",
    ) {
        db.chapterDao().upsertAll(
            listOf(
                ChapterEntity(
                    id = "$mangaId-ch$number-$scanlator",
                    mangaId = mangaId, sourceId = "src", url = "https://x/$mangaId/$number/$scanlator",
                    name = name, chapterNumber = number, dateUpload = 1_000_000L,
                    pageCount = pages, scanlationGroup = scanlator,
                ),
            ),
        )
    }

    @Test
    fun `spec priklad - edice A ma 23 a 25, edice B ma 24, zadna mezera`() = runTest {
        insertManga("a", "Title (source A)", canonicalId = "ct-1")
        insertManga("b", "Title (source B)", canonicalId = "ct-1")
        insertChapter("a", 23f)
        insertChapter("a", 25f)
        insertChapter("b", 24f)

        val analysis = analyzer.analyze("a")
        assertNotNull(analysis)
        assertTrue("sjednoceni edic pokryva 24 - zadna mezera", analysis!!.gaps.isEmpty())
        val cov24 = analysis.coverage.first { it.logicalNumber == 24 }
        assertEquals(setOf("b"), cov24.editionIds)
    }

    @Test
    fun `mezera bez pokryti zadnou edici se hlasi`() = runTest {
        insertManga("a", "Title", canonicalId = "ct-1")
        insertChapter("a", 23f)
        insertChapter("a", 25f)

        val analysis = analyzer.analyze("a")!!
        assertEquals(listOf(24), analysis.gaps.map { it.logicalNumber })
        assertTrue(analysis.gaps.first().fillableFromEditions.isEmpty())
    }

    @Test
    fun `titul bez kanonicke grupy se analyzuje jako jednoedicni`() = runTest {
        insertManga("solo", "Solo", canonicalId = "")
        insertChapter("solo", 1f)
        insertChapter("solo", 3f)

        val analysis = analyzer.analyze("solo")!!
        assertEquals(listOf(2), analysis.gaps.map { it.logicalNumber })
    }

    @Test
    fun `jazykove varianty agregatoru nezkresli analyzu`() = runTest {
        insertManga("a", "Title", canonicalId = "ct-1")
        // EN + PT varianta tehoz cisla - bez dedupu by se chovaly jako dve entity.
        db.chapterDao().upsertAll(
            listOf(
                ChapterEntity(
                    id = "a-ch24-en", mangaId = "a", sourceId = "src", url = "u1",
                    name = "Ch.24", chapterNumber = 24f, dateUpload = 1L, language = "en",
                ),
                ChapterEntity(
                    id = "a-ch24-pt", mangaId = "a", sourceId = "src", url = "u2",
                    name = "Ch.24", chapterNumber = 24f, dateUpload = 1L, language = "pt-br",
                ),
            ),
        )
        insertChapter("a", 23f)
        insertChapter("a", 25f)

        val analysis = analyzer.analyze("a")!!
        assertTrue("24 existuje v EN variante - zadna mezera", analysis.gaps.isEmpty())
    }

    @Test
    fun `gapFillSources hlasi titul edice s vyplnitelnou mezerou`() = runTest {
        insertManga("a", "Title A", canonicalId = "ct-1")
        insertManga("b", "Title B", canonicalId = "ct-1")
        // A: 1,3 - chybi 2. B: kompletni 1,2,3. Ve volume-scoped svete by 2 byla
        // fillable z B; v globalni analyze je 2 pokryta, takze mezera nevznikne.
        insertChapter("a", 1f)
        insertChapter("a", 3f)
        insertChapter("b", 1f)
        insertChapter("b", 2f)
        insertChapter("b", 3f)

        val fills = analyzer.gapFillSources("a")
        assertTrue("kanonicky titul nema mezeru - nic k vyplneni", fills.isEmpty())
    }

    @Test
    fun `neznamy titul vraci null`() = runTest {
        assertNull(analyzer.analyze("nonexistent"))
    }

    @Test
    fun `duplikaty pod jinym cislem se detekuji napric edicemi grupy`() = runTest {
        insertManga("a", "Title A", canonicalId = "ct-1")
        insertManga("b", "Title B", canonicalId = "ct-1")
        insertChapter("a", 24f, scanlator = "x-scan", pages = 32, name = "The Tower")
        insertChapter("b", 25f, scanlator = "x-scan", pages = 33, name = "The Tower")
        insertChapter("a", 1f)
        insertChapter("b", 2f)

        val analysis = analyzer.analyze("a")!!
        assertEquals(1, analysis.duplicationCandidates.size)
        assertTrue(analysis.duplicationCandidates.first().confident)
    }
}
