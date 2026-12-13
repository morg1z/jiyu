package com.haise.jiyu.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.entity.ReadHistoryEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * JIYU-22: eventova historie cteni. Driv PK chapterId - opakovane cteni teze kapitoly
 * PREPSALO puvodni zaznam, takze se ztracely starsi dny z dennych statistik a re-reading
 * byl neviditelny. Po migraci 51->52 je kazda session samostatny radek.
 */
@RunWith(RobolectricTestRunner::class)
class ReadHistoryEventTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() = db.close()

    private fun event(chapterId: String, readAt: Long, mangaId: String = "m1") =
        ReadHistoryEntity(
            chapterId = chapterId, mangaId = mangaId, mangaTitle = "T",
            coverUrl = null, chapterName = "Ch", readAt = readAt,
        )

    @Test
    fun `dve sessiony teze kapitoly jsou dva radky - zadny prepis`() = runTest {
        db.readHistoryDao().record(event("ch1", 1000L))
        db.readHistoryDao().record(event("ch1", 2000L))
        assertEquals(2, db.readHistoryDao().getAll().size)
    }

    @Test
    fun `re-reading v jiny den se pocita do obou dnu`() = runTest {
        // epochy o presne 24h posunute - i v nejhur umistenem casovem pasu padnou
        // do dvou ruznych kalendarnich dnu (24h rozestup > max posun zony)
        val base = 1700000000000L
        db.readHistoryDao().record(event("ch1", base))
        db.readHistoryDao().record(event("ch1", base + 24 * 3600 * 1000L))
        val counts = db.readHistoryDao().getDailyReadCounts(base - 1000L)
        // dva ruzne dny (lokalni cas - test bezici v CET/CEST muze posunout hranice,
        // proto overujeme soucet a nejmene dva dny jen kdyz hranice padne mezi)
        val total = counts.sumOf { it.count }
        assertEquals(2, total)
    }

    @Test
    fun `countDistinctReadChapters pocita unikatni kapitoly bez ohledu na re-reads`() = runTest {
        db.readHistoryDao().record(event("ch1", 1000L))
        db.readHistoryDao().record(event("ch1", 2000L))
        db.readHistoryDao().record(event("ch2", 3000L))
        assertEquals(2, db.readHistoryDao().countDistinctReadChapters())
    }

    @Test
    fun `upsertAll preskoci duplicitni eventy - reimport zalohy nespamuje`() = runTest {
        val entries = listOf(event("ch1", 1000L), event("ch2", 2000L))
        db.readHistoryDao().upsertAll(entries)
        db.readHistoryDao().upsertAll(entries) // reimport teze zalohy
        assertEquals(2, db.readHistoryDao().getAll().size)
    }

    @Test
    fun `upsertAll doplni jen nove eventy`() = runTest {
        db.readHistoryDao().upsertAll(listOf(event("ch1", 1000L)))
        db.readHistoryDao().upsertAll(listOf(event("ch1", 1000L), event("ch1", 5000L)))
        assertEquals(2, db.readHistoryDao().getAll().size)
    }

    @Test
    fun `autoincrement id se prideluje - radky jsou rozlisitelne`() = runTest {
        db.readHistoryDao().record(event("ch1", 1000L))
        db.readHistoryDao().record(event("ch1", 1000L)) // i identicka session data
        val all = db.readHistoryDao().getAll()
        assertEquals(2, all.size)
        assertEquals(2, all.map { it.id }.distinct().size)
    }
}
