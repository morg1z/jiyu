package com.haise.jiyu.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.CategoryEntity
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.GlossaryEntity
import com.haise.jiyu.data.db.entity.MangaCategoryEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.MangaNoteEntity
import com.haise.jiyu.data.db.entity.MangaTagEntity
import com.haise.jiyu.data.db.entity.PageBookmarkEntity
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.mangadex.MangaDexSource
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MangaMigrationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var sourceManager: SourceManager
    private lateinit var repo: MangaRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        sourceManager = mockk()
        repo = MangaRepository(
            sourceManager,
            db.mangaDao(),
            db.chapterDao(),
            db.categoryDao(),
            db.customSourceDao(),
            mockk<MangaDexSource>(relaxed = true),
            mangaUpdatesRepository = mockk(relaxed = true),
            manualTranslationDao = mockk(relaxed = true),
            readHistoryDao = db.readHistoryDao(),
            translatedPageDao = db.translatedPageDao(),
            translatedNovelDao = db.translatedNovelDao(),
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
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `migrateManga transfers chapters, bookmarks, history, categories, note, tags, glossary, and trackers`() = runTest {
        val oldId = "srcA::https://a.example/m1"
        val oldCh1 = "srcA::https://a.example/m1/1"
        val oldCh2 = "srcA::https://a.example/m1/2"
        val target = SManga("srcB", "https://b.example/m1", "Solo Test", "https://b.example/cover.jpg")
        val targetChapters = listOf(
            SChapter("srcB", target.url, "https://b.example/m1/1", "Ch 1", 1f, 1000L),
            SChapter("srcB", target.url, "https://b.example/m1/2", "Ch 2", 2f, 2000L),
            SChapter("srcB", target.url, "https://b.example/m1/3", "Ch 3", 3f, 3000L),
        )
        val targetSource = mockk<MangaSource> {
            coEvery { getMangaDetails(any()) } returns target
            coEvery { getChapterList(any()) } returns targetChapters
        }
        coEvery { sourceManager.getById("srcB") } returns targetSource

        db.mangaDao().upsert(
            MangaEntity(
                id = oldId,
                sourceId = "srcA",
                url = "https://a.example/m1",
                title = "Solo Test",
                coverUrl = "https://a.example/cover.jpg",
                description = "Desc",
                status = "ongoing",
                inLibrary = true,
                isFavorite = true,
                readingStatus = "READING",
                userRating = 9,
                readingTimeMs = 123_456L,
                malId = 77,
                kitsuId = "k42",
                comickHid = "hid123",
                translationContextNote = "ctx",
                addedAt = 5000L,
                lastReadChapterId = oldCh2,
                lastReadAt = 9000L,
            )
        )
        db.chapterDao().upsertAll(
            listOf(
                ChapterEntity(oldCh1, oldId, "srcA", "https://a.example/m1/1", "Ch 1", 1f, 1000L, read = true, lastPageRead = 10, lastReadAt = 8000L),
                ChapterEntity(oldCh2, oldId, "srcA", "https://a.example/m1/2", "Ch 2", 2f, 2000L, read = true, lastPageRead = 7, lastReadAt = 9000L),
            )
        )
        db.categoryDao().upsert(CategoryEntity("cat-fav", "Action", "#8B5CF6"))
        db.categoryDao().addMangaToCategory(MangaCategoryEntity(oldId, "cat-fav"))
        db.readHistoryDao().record(ReadHistoryEntity(chapterId = oldCh2, mangaId = oldId, mangaTitle = "Solo Test", coverUrl = null, chapterName = "Ch 2", readAt = 9000L))
        db.pageBookmarkDao().upsert(PageBookmarkEntity(mangaId = oldId, chapterId = oldCh2, chapterName = "Ch 2", pageIndex = 4, pageUrl = "https://a.example/p4.jpg"))
        db.mangaNoteDao().upsert(MangaNoteEntity(oldId, "Private note"))
        db.mangaTagDao().insert(MangaTagEntity(oldId, "peak"))
        db.glossaryDao().upsert(GlossaryEntity("$oldId::cs::sung", oldId, "Sung", "Song", "cs"))

        val result = repo.migrateManga(oldId, target, markBelowMaxRead = true, removeOldFromLibrary = true).getOrThrow()
        val newId = result.newMangaId
        assertEquals("srcB::https://b.example/m1", newId)
        assertEquals(2, result.matchedChapters)
        assertEquals(1, result.migratedBookmarks)
        assertEquals(1, result.migratedCategories)
        assertEquals(1, result.migratedGlossaryCount)

        val newManga = db.mangaDao().getById(newId)
        assertNotNull(newManga)
        assertTrue(newManga!!.inLibrary)
        assertTrue(newManga.isFavorite)
        assertEquals("READING", newManga.readingStatus)
        assertEquals(9, newManga.userRating)
        assertEquals(77, newManga.malId)
        assertEquals("k42", newManga.kitsuId)
        assertEquals("hid123", newManga.comickHid)
        assertEquals("ctx", newManga.translationContextNote)
        assertEquals(123_456L, newManga.readingTimeMs)
        assertEquals(5000L, newManga.addedAt)
        assertEquals("srcB::https://b.example/m1/2", newManga.lastReadChapterId)

        val oldMangaAfter = db.mangaDao().getById(oldId)
        assertFalse(oldMangaAfter!!.inLibrary)

        val newChapters = db.chapterDao().getAllForManga(newId).associateBy { it.chapterNumber }
        assertTrue(newChapters[1f]!!.read)
        assertTrue(newChapters[2f]!!.read)
        assertEquals(7, newChapters[2f]!!.lastPageRead)
        assertFalse(newChapters[3f]!!.read)

        assertEquals(listOf("cat-fav"), db.categoryDao().getCategoryIdsForManga(newId))
        assertEquals(1, db.pageBookmarkDao().observeByManga(newId).first().size)
        assertEquals("srcB::https://b.example/m1/2", db.pageBookmarkDao().observeByManga(newId).first().first().chapterId)
        assertEquals("Private note", db.mangaNoteDao().observeForManga(newId).first()?.content)
        assertEquals(listOf("peak"), db.mangaTagDao().observeForManga(newId).first().map { it.tag })
        assertEquals(1, db.glossaryDao().observeForManga(newId).first().size)
        assertEquals(1, db.readHistoryDao().observeForManga(newId).first().size)
    }
}
