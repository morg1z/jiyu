package com.haise.jiyu.translate

import com.haise.jiyu.data.db.TranslatedNovelDao
import com.haise.jiyu.data.db.entity.TranslatedNovelEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JIYU-12: identita obsahu v cache prekladu novel - klic je pozicni (chapterId), takze bez
 * kontroly sourceHash by se po editaci kapitoly u zdroje serviroval preklad STARE verze.
 * Politika: hash mismatch = miss, legacy radek bez hashe = duvera s backfill (hromadna
 * invalidace by mazala prevazne spravne preklady, coz polozka zakazuje).
 */
class NovelSourceHashValidationTest {

    private fun repository(novelDao: TranslatedNovelDao) = TranslateRepository(
        context = mockk(relaxed = true),
        ocrEngine = mockk(relaxed = true),
        pageBitmapLoader = mockk(relaxed = true),
        groqClient = mockk(relaxed = true),
        geminiClient = mockk(relaxed = true),
        glossaryRepository = mockk(relaxed = true),
        providerHealth = mockk(relaxed = true),
        mangaDao = mockk(relaxed = true),
        dao = mockk(relaxed = true),
        novelDao = novelDao,
        manualDao = mockk(relaxed = true),
        byokClient = mockk(relaxed = true),
        googleWebClient = mockk(relaxed = true),
    )

    private fun rowWithHash(repo: TranslateRepository, text: String, hash: String) = TranslatedNovelEntity(
        id = repo.novelCacheId("ch1", "Auto", "Czech"),
        translatedText = "prelozeno",
        sourceHash = hash,
    )

    @Test
    fun `cache hit with matching source hash is served`() = runTest {
        val novelDao = mockk<TranslatedNovelDao>()
        val repo = repository(novelDao)
        val text = "Kapitola jedna. Neco se deje."
        coEvery { novelDao.getById(any()) } returns rowWithHash(repo, text, repo.novelSourceHash(text))
        coEvery { novelDao.upsert(any()) } returns Unit

        val result = repo.getCachedNovel("ch1", "Czech", "Auto", text)
        assertEquals("prelozeno", result)
    }

    @Test
    fun `cache entry whose hash does not match edited text is a miss`() = runTest {
        val novelDao = mockk<TranslatedNovelDao>()
        val repo = repository(novelDao)
        val storedText = "Kapitola jedna. Puvodni znění."
        val editedText = "Kapitola jedna. Autor opravil preklep."
        coEvery { novelDao.getById(any()) } returns rowWithHash(repo, storedText, repo.novelSourceHash(storedText))

        val result = repo.getCachedNovel("ch1", "Czech", "Auto", editedText)
        assertNull(result)
    }

    @Test
    fun `legacy row without hash is served and backfilled rather than invalidated`() = runTest {
        val novelDao = mockk<TranslatedNovelDao>()
        val repo = repository(novelDao)
        val text = "Kapitola jedna. Neco se deje."
        coEvery { novelDao.getById(any()) } returns rowWithHash(repo, text, "")
        coEvery { novelDao.upsert(any()) } returns Unit

        val result = repo.getCachedNovel("ch1", "Czech", "Auto", text)
        assertEquals("prelozeno", result)
        // Backfill: hash se doplni z aktualniho textu, takze PRISTI editace se uz odchyti.
        coVerify {
            novelDao.upsert(match { it.sourceHash == repo.novelSourceHash(text) })
        }
    }

    @Test
    fun `probe without text serves the entry unvalidated`() = runTest {
        val novelDao = mockk<TranslatedNovelDao>()
        val repo = repository(novelDao)
        coEvery { novelDao.getById(any()) } returns rowWithHash(repo, "cokoli", "libovolnyhash")

        val result = repo.getCachedNovel("ch1", "Czech", "Auto", null)
        assertEquals("prelozeno", result)
    }

    @Test
    fun `hash is stable for identical text and differs for edited text`() {
        val repo = repository(mockk(relaxed = true))
        val text = "Stejny text."
        assertEquals(repo.novelSourceHash(text), repo.novelSourceHash(text))
        org.junit.Assert.assertNotEquals(
            repo.novelSourceHash("Puvodni zneni."),
            repo.novelSourceHash("Puvodni zneni!"),
        )
    }
}
