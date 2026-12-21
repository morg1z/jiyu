package com.haise.jiyu.translate

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.GlossarySuggestionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Merge logika akumulace návrhů napříč kapitolami - jádro A1.1b: návrh nabývá významu teprve
 * opakováním, takže inkrementace počítadel musí být přesná.
 */
@RunWith(RobolectricTestRunner::class)
class GlossarySuggestionRepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: GlossarySuggestionRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
        repository = GlossarySuggestionRepository(db.glossarySuggestionDao())
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `novy kandidat vznika jako pending s pocty z kapitoly`() = runTest {
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("POCHITA", 5)), now = 100L)
        val rows = db.glossarySuggestionDao().observePendingForManga("m1", 3).first()
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("POCHITA", row.sourceTerm)
        assertEquals(5, row.occurrenceCount)
        assertEquals(1, row.chapterRunCount)
        assertEquals(100L, row.lastSeenAt)
        assertEquals(GlossarySuggestionEntity.STATUS_PENDING, row.status)
    }

    @Test
    fun `opakovane kapitoly akumuluji vyskyty a run pocitadlo`() = runTest {
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("DENJI", 3)), now = 100L)
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("DENJI", 2)), now = 200L)
        val row = db.glossarySuggestionDao().observePendingForManga("m1", 3).first().single()
        assertEquals(5, row.occurrenceCount)
        assertEquals(2, row.chapterRunCount)
        assertEquals(200L, row.lastSeenAt)
    }

    @Test
    fun `podprahovy kandidat se v pending surfacingu neukaze`() = runTest {
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("RARE", 2)), now = 100L)
        // MIN_SURFACE_OCCURRENCES = 3 - 2 výskyty z jedné kapitoly nestačí k zobrazení,
        // ale další kapitola doplní.
        assertEquals(0, db.glossarySuggestionDao().observePendingForManga("m1", MIN_SURFACE_OCCURRENCES).first().size)
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("RARE", 2)), now = 200L)
        assertEquals(1, db.glossarySuggestionDao().observePendingForManga("m1", MIN_SURFACE_OCCURRENCES).first().size)
    }

    @Test
    fun `consumeIfSuggested maze navrh pri akceptaci - idempotentne`() = runTest {
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("POCHITA", 5)), now = 100L)
        // Akceptace case-variantou - user napíše "Pochita", návrh je "POCHITA".
        repository.consumeIfSuggested("m1", "Pochita")
        assertEquals(0, db.glossarySuggestionDao().observePendingForManga("m1", 3).first().size)
        // Neexistující návrh nesmí hodit.
        repository.consumeIfSuggested("m1", "neexistuje")
    }

    @Test
    fun `dismiss je trvale - navrh se nenabidne ani po dalsich vyskytech`() = runTest {
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("GULA", 5)), now = 100L)
        val row = db.glossarySuggestionDao().observePendingForManga("m1", 3).first().single()
        repository.dismiss(row)
        assertEquals(0, db.glossarySuggestionDao().observePendingForManga("m1", 3).first().size)
        // Další výskyty se sice akumulují, ale status zůstává dismissed.
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("GULA", 5)), now = 200L)
        assertEquals(0, db.glossarySuggestionDao().observePendingForManga("m1", 3).first().size)
        val stored = db.glossarySuggestionDao().getById("m1::gula")!!
        assertEquals(GlossarySuggestionEntity.STATUS_DISMISSED, stored.status)
        assertEquals(10, stored.occurrenceCount)
    }

    @Test
    fun `merge je per manga - stejny termin u dvou titulu je nezavisly`() = runTest {
        repository.mergeChapterCandidates("m1", listOf(GlossaryCandidate("KAISER", 4)), now = 100L)
        repository.mergeChapterCandidates("m2", listOf(GlossaryCandidate("KAISER", 3)), now = 100L)
        assertEquals(4, db.glossarySuggestionDao().observePendingForManga("m1", 3).first().single().occurrenceCount)
        assertEquals(3, db.glossarySuggestionDao().observePendingForManga("m2", 3).first().single().occurrenceCount)
    }
}
