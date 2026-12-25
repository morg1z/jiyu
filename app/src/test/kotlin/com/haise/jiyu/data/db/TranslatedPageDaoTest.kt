package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * [TranslatedPageDao.countForChapterLanguage] - existence cache překladu pro obnovu
 * translateMode po reopenu čtečky (A1.4). SQL matche je netriviální (substr prefix
 * chapterId kvůli %/_ v URL, suffix jazykový pár + pipeline verze, sfx varianta klíče),
 * takže se testuje proti reálnému SQLite, ne odhadem.
 */
@RunWith(RobolectricTestRunner::class)
class TranslatedPageDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: TranslatedPageDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        dao = db.translatedPageDao()
    }

    @After
    fun tearDown() = db.close()

    private fun key(chapterId: String, page: Int, src: String, tgt: String, version: Int, sfx: Boolean = false) =
        "$chapterId::$page::$src::$tgt::v$version" + if (sfx) "::sfx" else ""

    private val suffix = "::Auto::Czech::v69"

    @Test
    fun `counts rows of the chapter in the exact language pair and pipeline version`() = runTest {
        dao.upsert(TranslatedPageEntity(id = key("src::/ch1", 0, "Auto", "Czech", 69), blocksJson = "[]"))
        dao.upsert(TranslatedPageEntity(id = key("src::/ch1", 1, "Auto", "Czech", 69), blocksJson = "[]"))

        assertEquals(2, dao.countForChapterLanguage("src::/ch1", suffix))
    }

    @Test
    fun `ignores rows of a different language pair`() = runTest {
        dao.upsert(TranslatedPageEntity(id = key("src::/ch1", 0, "Auto", "English", 69), blocksJson = "[]"))

        // Po přepnutí jazyka se překlad neobnovuje - v novém páru cache neexistuje
        // (konzistentní s resetem translateMode při změně jazyka v session).
        assertEquals(0, dao.countForChapterLanguage("src::/ch1", suffix))
    }

    @Test
    fun `ignores rows from an older pipeline version`() = runTest {
        dao.upsert(TranslatedPageEntity(id = key("src::/ch1", 0, "Auto", "Czech", 68), blocksJson = "[]"))

        // Zkasírovaný překlad ze staré pipeline je invalidovaný - obnova na něj nesmí
        // střílet, jinak by reopen po bumpu retransloval všechno na novo za kvótu.
        assertEquals(0, dao.countForChapterLanguage("src::/ch1", suffix))
    }

    @Test
    fun `matches sfx-variant keys too`() = runTest {
        dao.upsert(TranslatedPageEntity(id = key("src::/ch1", 0, "Auto", "Czech", 69, sfx = true), blocksJson = "[]"))

        assertEquals(1, dao.countForChapterLanguage("src::/ch1", suffix))
    }

    @Test
    fun `does not leak into another chapter sharing the id prefix`() = runTest {
        // "src::/ch1" je prefixem "src::/ch10" - naive LIKE/startsWith by chybně započetl
        // i stránky cizí kapitoly. Oddělovač '::' za chapterId v prefix matchi tomu brání.
        dao.upsert(TranslatedPageEntity(id = key("src::/ch10", 0, "Auto", "Czech", 69), blocksJson = "[]"))

        assertEquals(0, dao.countForChapterLanguage("src::/ch1", suffix))
        assertEquals(1, dao.countForChapterLanguage("src::/ch10", suffix))
    }

    @Test
    fun `chapter ids containing LIKE wildcards match literally`() = runTest {
        // URL běžně obsahují % a _ - v LIKE by šlo o wildcards, proto query porovnává rozsah.
        val tricky = "src::/ch%20_1"
        dao.upsert(TranslatedPageEntity(id = key(tricky, 0, "Auto", "Czech", 69), blocksJson = "[]"))

        assertEquals(1, dao.countForChapterLanguage(tricky, suffix))
        // a wildcard nesmí matchnout cizí kapitolu, která by pod LIKE pattern seděla
        assertEquals(0, dao.countForChapterLanguage("src::/chX20_1", suffix))
    }

    @Test
    fun `delete and relink touch only rows of the exact chapter`() = runTest {
        val target = "src::/ch1"
        // Sousedé v řazení klíčů: delší číslo, jednoduchá dvojtečka, znak hned za ':' a diakritika.
        val neighbours = listOf("src::/ch10", "src::/ch1:x", "src::/ch1;", "src::/ch1é", "src::/ch", "src::/CH1")
        (neighbours + target).forEach { dao.upsert(TranslatedPageEntity(id = key(it, 0, "Auto", "Czech", 69), blocksJson = "[]")) }
        dao.upsert(TranslatedPageEntity(id = key(target, 1, "Auto", "Czech", 69), blocksJson = "[]"))

        dao.relinkChapter(target, "src::/new")
        assertEquals(0, dao.countForChapterLanguage(target, suffix))
        assertEquals(2, dao.countForChapterLanguage("src::/new", suffix))
        neighbours.forEach { assertEquals(it, 1, dao.countForChapterLanguage(it, suffix)) }

        dao.deleteForChapter("src::/new")
        assertEquals(neighbours.size, dao.count())
    }
}
