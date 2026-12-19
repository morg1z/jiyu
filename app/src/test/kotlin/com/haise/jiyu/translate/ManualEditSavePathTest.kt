package com.haise.jiyu.translate

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Zápisová cesta ruční opravy přes [TranslateRepository.saveManualEdit] s reálnou Room DB (JIYU-06).
 *
 * Proč integračně: lookup-first logika (re-edit nesmí vyrábět osiřelé řádky, mazání musí trefit
 * správnou bublinu) žije v repository nad DAO - čisté párovací testy ji nepokryjí a chyba tady
 * znamená buď ztrátu opravy, nebo nez mazatelný "duch" záznam.
 */
@RunWith(RobolectricTestRunner::class)
class ManualEditSavePathTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: TranslateRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        repository = TranslateRepository(
            context = context,
            ocrEngine = mockk(relaxed = true),
            pageBitmapLoader = mockk(relaxed = true),
            groqClient = mockk(relaxed = true),
            geminiClient = mockk(relaxed = true),
            glossaryRepository = mockk(relaxed = true),
            providerHealth = mockk(relaxed = true),
            mangaDao = db.mangaDao(),
            dao = db.translatedPageDao(),
            novelDao = db.translatedNovelDao(),
            manualDao = db.manualTranslationDao(),
            byokClient = mockk(relaxed = true),
        googleWebClient = mockk(relaxed = true),
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun rows() = db.manualTranslationDao().forPage("ch1", 0, "Czech")

    @Test
    fun `edits of two same-text bubbles stay two independent rows`() = runTest {
        repository.saveManualEdit("ch1", 0, "HAH", "první", "Czech", centerX = 0.2f, centerY = 0.2f)
        repository.saveManualEdit("ch1", 0, "HAH", "druhá", "Czech", centerX = 0.8f, centerY = 0.8f)

        val rows = rows()
        assertEquals(2, rows.size)
        assertNotEquals(rows[0].id, rows[1].id)
        assertEquals(setOf("první", "druhá"), rows.map { it.text }.toSet())
    }

    @Test
    fun `re-edit within OCR drift updates the same row instead of creating an orphan`() = runTest {
        repository.saveManualEdit("ch1", 0, "HAH", "první", "Czech", centerX = 0.2f, centerY = 0.2f)
        repository.saveManualEdit("ch1", 0, "HAH", "druhá", "Czech", centerX = 0.8f, centerY = 0.8f)
        // Re-edit prvni bubliny s mirne posunutou pozici (OCR jitter) - stale dva radky.
        repository.saveManualEdit("ch1", 0, "HAH", "opraveno", "Czech", centerX = 0.201f, centerY = 0.199f)

        val rows = rows()
        assertEquals(2, rows.size)
        assertTrue(rows.any { it.text == "opraveno" && it.centerX!! < 0.5f })
        assertTrue(rows.any { it.text == "druhá" })
    }

    @Test
    fun `blank text deletes only the matching bubble edit`() = runTest {
        repository.saveManualEdit("ch1", 0, "HAH", "první", "Czech", centerX = 0.2f, centerY = 0.2f)
        repository.saveManualEdit("ch1", 0, "HAH", "druhá", "Czech", centerX = 0.8f, centerY = 0.8f)
        repository.saveManualEdit("ch1", 0, "HAH", "", "Czech", centerX = 0.2f, centerY = 0.2f)

        val rows = rows()
        assertEquals(1, rows.size)
        assertEquals("druhá", rows.single().text)
    }

    @Test
    fun `positioned re-edit hijacks the single legacy row instead of duplicating it`() = runTest {
        // Legacy zaznam (pred v51, bez pozice) pro unikatni text - uzivatel bublinu re-edituje
        // pozicne; kdyby vznikl novy radek vedle legacy, smazani by zachytilo jen jeden a druhy
        // by zustal jako nez mazatelny "duch".
        db.manualTranslationDao().upsert(
            com.haise.jiyu.data.db.entity.ManualTranslationEntity(
                id = manualEditId("ch1", 0, "Czech", "HELLO"),
                chapterId = "ch1", pageIndex = 0, targetLanguage = "Czech",
                originalText = "HELLO", text = "stará oprava", updatedAt = 1L,
            )
        )
        repository.saveManualEdit("ch1", 0, "HELLO", "nová oprava", "Czech", centerX = 0.5f, centerY = 0.5f)

        val rows = rows()
        assertEquals(1, rows.size)
        assertEquals("nová oprava", rows.single().text)
        // Pozice se doplni na existujici radek - priste uz se paruje geometricky.
        assertEquals(0.5f, rows.single().centerX!!, 0.0001f)
    }

    @Test
    fun `positioned edit upgrades the dormant legacy row in place`() = runTest {
        // Legacy zaznam pro duplicitni text je dormant (nejde priradit) - nesmi ale zustat
        // navzdy jako mrtvy odpad vedle noveho pozicniho radku. Upgrade v miste je bezpecny:
        // dormantni radek neni uzivatelem viditelny, takze nicemu opravu neukradne, a pri
        // unikatnim textu (kdy legacy radek vidi) je hijack primo nutny - jinak by re-edit
        // zanechal nemazatelneho ducha. Nasledna editace druhe duplicity uz zalozi novy radek.
        db.manualTranslationDao().upsert(
            com.haise.jiyu.data.db.entity.ManualTranslationEntity(
                id = manualEditId("ch1", 0, "Czech", "HAH"),
                chapterId = "ch1", pageIndex = 0, targetLanguage = "Czech",
                originalText = "HAH", text = "legacy", updatedAt = 1L,
            )
        )
        repository.saveManualEdit("ch1", 0, "HAH", "poziční", "Czech", centerX = 0.8f, centerY = 0.8f)

        val rows = rows()
        assertEquals(1, rows.size)
        assertEquals("poziční", rows.single().text)
        assertEquals(0.8f, rows.single().centerX!!, 0.0001f)

        // Druha duplicitni bublina - vzdalena pozice uz existujici pozicni radek neunese.
        repository.saveManualEdit("ch1", 0, "HAH", "druhá", "Czech", centerX = 0.2f, centerY = 0.2f)
        val two = rows()
        assertEquals(2, two.size)
        assertEquals(setOf("poziční", "druhá"), two.map { it.text }.toSet())
    }

    @Test
    fun `novel edits of duplicate paragraphs stay independent by ordinal`() = runTest {
        repository.saveNovelParagraphEdit("ch1", "Opakovaná věta.", "první", "Czech", occurrenceOrdinal = 0)
        repository.saveNovelParagraphEdit("ch1", "Opakovaná věta.", "druhá", "Czech", occurrenceOrdinal = 1)

        // -1 = NOVEL_MANUAL_EDIT_PAGE_INDEX (private konstanta v TranslateRepository)
        val rows = db.manualTranslationDao().forPage("ch1", -1, "Czech")
        assertEquals(2, rows.size)
        assertEquals(setOf(0, 1), rows.map { it.occurrenceOrdinal }.toSet())
    }
}
