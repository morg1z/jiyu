package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.entity.PageBookmarkEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PageBookmarkDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: PageBookmarkDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.pageBookmarkDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `upsert, observe, unique replace, and delete work cleanly`() = runBlocking {
        val b1 = PageBookmarkEntity(
            mangaId = "m1", chapterId = "ch1", chapterName = "Chapter 1",
            pageIndex = 4, pageUrl = "https://img/p4.jpg", createdAt = 100L,
        )
        val b2 = PageBookmarkEntity(
            mangaId = "m1", chapterId = "ch2", chapterName = "Chapter 2",
            pageIndex = 0, pageUrl = "https://img/p0.jpg", createdAt = 200L,
        )
        dao.upsert(b1)
        dao.upsert(b2)

        val list = dao.observeByManga("m1").first()
        assertEquals(2, list.size)
        // Ordered newest first.
        assertEquals("ch2", list[0].chapterId)
        assertEquals("ch1", list[1].chapterId)

        // Unique (chapterId, pageIndex) replaces rather than duplicating.
        dao.upsert(b1.copy(note = "Great panel", createdAt = 300L))
        val afterReplace = dao.observeByManga("m1").first()
        assertEquals(2, afterReplace.size)
        assertEquals("Great panel", dao.getForChapterPage("ch1", 4)?.note)

        assertNotNull(dao.observeForChapterPage("ch1", 4).first())
        dao.deleteForChapterPage("ch1", 4)
        assertNull(dao.getForChapterPage("ch1", 4))
        assertEquals(1, dao.observeAll().first().size)
    }
}
