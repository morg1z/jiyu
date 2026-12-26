package com.haise.jiyu.translate

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.db.entity.TranslatedNovelEntity
import com.haise.jiyu.data.db.entity.TranslatedPageEntity
import com.haise.jiyu.source.interceptor.ImageProxyConfig
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

/**
 * Ověřuje zneplatnění cache překladů při výměně souboru stránky i při ruční úpravě glosáře,
 * zatímco automatické učení glosáře cache ostatních kapitol nemaže (audit OCR-14).
 */
@RunWith(RobolectricTestRunner::class)
class TranslatePageCacheInvalidationTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = Files.createTempDirectory("ocr14-cache-test").toFile()
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `changing local page bytes invalidates cached translation while unchanged bytes hit cache`() = runTest {
        val pageFile = File(tempDir, "page0.jpg").apply { writeBytes("original-image-v1".toByteArray()) }
        val pageUrl = "file://${pageFile.absolutePath}"
        val block = TranslatedBlock(
            originalText = "Hello",
            translatedText = "Ahoj",
            leftF = 0.1f, topF = 0.1f, rightF = 0.4f, bottomF = 0.2f,
            shape = listOf(BubbleShapePoint(0.1f, 0.1f, 0.4f), BubbleShapePoint(0.2f, 0.1f, 0.4f)),
        )
        val cacheKey = pageCacheKey("src::/ch1", 0, "Czech", "Auto")
        val v1Hash = PageBitmapLoader.fileContentFingerprint(pageFile)!!
        db.translatedPageDao().upsert(
            TranslatedPageEntity(
                id = cacheKey,
                blocksJson = listOf(block).toCacheJson(),
                contentHash = v1Hash,
            ),
        )

        val repo = TranslateRepository(
            context = context,
            ocrEngine = mockk(relaxed = true),
            pageBitmapLoader = PageBitmapLoader(context, ImageProxyConfig()),
            groqClient = mockk(relaxed = true),
            geminiClient = mockk(relaxed = true),
            glossaryRepository = GlossaryRepository(db.glossaryDao(), db.chapterDao(), db.translatedPageDao(), db.translatedNovelDao()),
            glossarySuggestionRepository = null,
            providerHealth = mockk(relaxed = true),
            mangaDao = db.mangaDao(),
            dao = db.translatedPageDao(),
            novelDao = db.translatedNovelDao(),
            manualDao = db.manualTranslationDao(),
            byokClient = mockk(relaxed = true),
            googleWebClient = mockk(relaxed = true),
            visionOcrClient = null,
        )

        // Same file bytes -> cache hit.
        val hit = repo.getCachedPage("src::/ch1", 0, "Czech", "Auto", pageUrl = pageUrl)
        assertNotNull(hit)
        assertEquals("Ahoj", hit!!.single().translatedText)

        // Site re-releases page with updated scan bytes -> cache miss.
        pageFile.writeBytes("re-released-scan-v2-different-content".toByteArray())
        val miss = repo.getCachedPage("src::/ch1", 0, "Czech", "Auto", pageUrl = pageUrl)
        assertNull(miss)
    }

    @Test
    fun `manual glossary edits invalidate manga translation cache while auto-learn upsert preserves it`() = runTest {
        db.mangaDao().upsert(MangaEntity(id = "src::/m1", sourceId = "src", url = "/m1", title = "Manga 1", coverUrl = null, description = null, status = null))
        db.mangaDao().upsert(MangaEntity(id = "src::/m2", sourceId = "src", url = "/m2", title = "Manga 2", coverUrl = null, description = null, status = null))
        db.chapterDao().upsertAll(
            listOf(
                ChapterEntity(id = "src::/m1/ch1", mangaId = "src::/m1", sourceId = "src", url = "/m1/ch1", name = "Ch 1", chapterNumber = 1f, dateUpload = 0L),
                ChapterEntity(id = "src::/m2/ch1", mangaId = "src::/m2", sourceId = "src", url = "/m2/ch1", name = "Ch 1", chapterNumber = 1f, dateUpload = 0L),
            ),
        )
        val m1PageKey = pageCacheKey("src::/m1/ch1", 0, "Czech", "Auto")
        val m2PageKey = pageCacheKey("src::/m2/ch1", 0, "Czech", "Auto")
        val m1NovelKey = novelCacheKey("src::/m1/ch1", "Auto", "Czech")
        db.translatedPageDao().upsert(TranslatedPageEntity(id = m1PageKey, blocksJson = "[]"))
        db.translatedPageDao().upsert(TranslatedPageEntity(id = m2PageKey, blocksJson = "[]"))
        db.translatedNovelDao().upsert(TranslatedNovelEntity(id = m1NovelKey, translatedText = "text"))

        val glossaryRepo = GlossaryRepository(db.glossaryDao(), db.chapterDao(), db.translatedPageDao(), db.translatedNovelDao())

        // Auto-learn upsert must NOT invalidate previously cached chapters (preserves translation quota).
        glossaryRepo.upsert("src::/m1", "Shadow Monarch", "Vládce stínů", "Czech")
        assertNotNull(db.translatedPageDao().getById(m1PageKey))
        assertNotNull(db.translatedNovelDao().getById(m1NovelKey))

        // Manual glossary edit invalidates manga 1 cache only, leaving manga 2 untouched.
        glossaryRepo.addManual("src::/m1", "Hunter", "Lovec", "Czech")
        assertNull(db.translatedPageDao().getById(m1PageKey))
        assertNull(db.translatedNovelDao().getById(m1NovelKey))
        assertNotNull(db.translatedPageDao().getById(m2PageKey))
    }
}
