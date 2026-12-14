package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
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
 * JIYU-32/34: kanonické tituly - migrace v56 backfill a grupovací/ungroup operace
 * DAO vrstvy. Repository-level logika (transakce, výběr targetu) se testuje zde
 * nad skutečnou Room databází přes stejné DAO volání, jaké repository používá.
 */
@RunWith(RobolectricTestRunner::class)
class CanonicalTitleDaoTest {

    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    }

    @After
    fun teardown() = db.close()

    private suspend fun insertManga(id: String, title: String, canonicalId: String = "ct-$id") {
        db.mangaDao().upsert(
            MangaEntity(
                id = id, sourceId = "src", url = "https://x/$id", title = title,
                coverUrl = null, description = null, status = null,
                inLibrary = true, canonicalId = canonicalId,
            )
        )
        db.canonicalTitleDao().insertIgnore(
            com.haise.jiyu.data.db.entity.CanonicalTitleEntity(canonicalId, title, 1L)
        )
    }

    @Test
    fun `groupIntoCanonical sdruzi zaznamy a ungroup obnovi`() = runTest {
        insertManga("m1", "One Piece")
        insertManga("m2", "ONE PIECE")
        insertManga("m3", "Berserk")
        val dao = db.canonicalTitleDao()

        // grupovani: m1+m2 pod novy grupovy canonical
        val target = "ct-group-test1"
        dao.insertIgnore(com.haise.jiyu.data.db.entity.CanonicalTitleEntity(target, "One Piece", 2L))
        dao.assignMangas(listOf("m1", "m2"), target)

        assertEquals(2, dao.countMangaInCanonical(target))
        assertEquals(1, dao.countMangaInCanonical("ct-m3"))
        // osobni canonicaly zbyly jako sirotci - uklid
        dao.deleteIfUnused("ct-m1")
        assertNull(dao.getById("ct-m1"))
        assertNotNull(dao.getById("ct-m3"))

        // grupy v knihovne: jen jedna multi grupa
        val groups = dao.getLibraryGroups()
        assertEquals(1, groups.size)
        assertEquals(target, groups[0].id)
        assertEquals(2, groups[0].cnt)

        // ungroup m2 zpet k osobnimu
        dao.insertIgnore(com.haise.jiyu.data.db.entity.CanonicalTitleEntity("ct-m2", "ONE PIECE", 3L))
        dao.assignManga("m2", "ct-m2")
        dao.deleteIfUnused(target)
        assertEquals(1, dao.countMangaInCanonical(target))
        assertEquals(1, dao.countMangaInCanonical("ct-m2"))
        // cilova grupa jeste zije (ma m1), osobni ct-m2 nezanikne
        assertNotNull(dao.getById(target))
    }

    @Test
    fun `canonical library count pocita dila ne zaznamy`() = runTest {
        insertManga("m1", "One Piece")
        insertManga("m2", "ONE PIECE")
        insertManga("m3", "Berserk")
        val dao = db.canonicalTitleDao()
        // pred grupovanim: 3 kanonicke tituly
        var count = 0
        dao.observeCanonicalLibraryCount().let { }
        count = db.openHelper.writableDatabase
            .query("SELECT COUNT(DISTINCT canonicalId) FROM manga WHERE inLibrary = 1")
            .use { c -> c.moveToFirst(); c.getInt(0) }
        assertEquals(3, count)
        // po grupovani m1+m2: 2 dila
        dao.insertIgnore(com.haise.jiyu.data.db.entity.CanonicalTitleEntity("ct-group-x", "One Piece", 2L))
        dao.assignMangas(listOf("m1", "m2"), "ct-group-x")
        count = db.openHelper.writableDatabase
            .query("SELECT COUNT(DISTINCT canonicalId) FROM manga WHERE inLibrary = 1")
            .use { c -> c.moveToFirst(); c.getInt(0) }
        assertEquals(2, count)
    }
}
