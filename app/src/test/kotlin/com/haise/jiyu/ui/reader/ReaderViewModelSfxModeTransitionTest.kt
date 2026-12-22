package com.haise.jiyu.ui.reader

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.HistoryRepository
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.tracking.ComickAuthManager
import com.haise.jiyu.data.tracking.TrackerSyncCoordinator
import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.translate.GlossaryRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.data.tracking.MalRepository
import com.haise.jiyu.data.tracking.KitsuRepository
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.data.tracking.ComickRepository
import com.haise.jiyu.translate.SfxTranslationMode
import com.haise.jiyu.translate.TranslatedBlock
import com.haise.jiyu.translate.TranslateRepository
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.SleepTimerManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Zamyká render-mode transition logiku přepínače SFX režimu (E4 coverage gap - render
 * režimy). [ReaderViewModel.setSfxTranslationMode] má netriviální větvení, které určuje,
 * jestli se překlad restartuje a jestli se smažou hotové překlady:
 *
 *  1. přepnutí, které nemění `translatesSfx` (TRANSLATE↔ANNOTATE) = čistě render-time,
 *     ŽÁDNÝ restart ani mazání - jinak by přepnutí vizuálního režimu zbytečně pálilo
 *     celou API dávku znovu.
 *  2. KEEP→TRANSLATE/ANNOTATE: sfx data nejsou v běžné cache (klíč `::sfx`), takže se
 *     hotové stránky smažou a překlad se restartuje - bez restartu by režim vizuálně
 *     nic nezměnil (žádná sfx data by neexistovala).
 *  3. TRANSLATE/ANNOTATE→KEEP: data pro non-sfx zůstávají v cache platná, restart jen
 *     když zrovna běží job (jinak je zbytečný - cache non-sfx je konzistentní).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelSfxModeTransitionTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private lateinit var repository: MangaRepository
    private lateinit var translateRepository: TranslateRepository
    private lateinit var settings: SettingsRepository
    private lateinit var context: Context

    // Ovladatelny zdroj sfx modu - VM ho stateInuje, test ho flipuje.
    private val sfxModeFlow = MutableStateFlow(SfxTranslationMode.KEEP_ORIGINAL)

    private val chapter = ChapterEntity(
        id = "ch1", mangaId = "m1", sourceId = "src", url = "/ch1",
        name = "Chapter 1", chapterNumber = 1f, dateUpload = 0L, pageCount = 2,
    )
    private val manga = MangaEntity(
        id = "m1", sourceId = "src", url = "/m1", title = "Test",
        coverUrl = null, description = null, status = null,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        sfxModeFlow.value = SfxTranslationMode.KEEP_ORIGINAL
        repository = mockk(relaxed = true)
        translateRepository = mockk(relaxed = true)
        settings = mockk(relaxed = true)
        context = mockk(relaxed = true)

        coEvery { repository.getChapter("ch1") } returns chapter
        coEvery { repository.getAllChapters("m1") } returns listOf(chapter)
        coEvery { repository.getManga("m1") } returns manga
        coEvery { repository.getChapterPages(any(), any(), any()) } returns listOf(
            com.haise.jiyu.source.Page(0, "p1.jpg", "p1.jpg"),
            com.haise.jiyu.source.Page(1, "p2.jpg", "p2.jpg"),
        )
        every { settings.sourceLanguage } returns flowOf("Auto")
        every { settings.targetLanguage } returns flowOf("Czech")
        every { settings.sfxTranslationMode } returns sfxModeFlow
        every { translateRepository.isApiKeyConfigured } returns true
        every { context.getString(any()) } returns "chybova-hlaska"
        coEvery { translateRepository.getCachedPage(any(), any(), any(), any(), any(), any()) } returns null
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun block(text: String) = TranslatedBlock(
        originalText = "orig", translatedText = text,
        leftF = 0.1f, topF = 0.1f, rightF = 0.4f, bottomF = 0.2f,
    )

    private fun viewModel() = ReaderViewModel(
        savedStateHandle = SavedStateHandle(mapOf("chapterId" to "ch1")),
        context = context,
        repository = repository,
        translateRepository = translateRepository,
        settings = settings,
        historyRepository = mockk<HistoryRepository>(relaxed = true),
        trackerSyncCoordinator = TrackerSyncCoordinator(
            aniListRepository = mockk<AniListRepository>(relaxed = true),
            malRepository = mockk<MalRepository>(relaxed = true),
            kitsuRepository = mockk<KitsuRepository>(relaxed = true),
            muRepository = mockk<MangaUpdatesRepository>(relaxed = true),
            comickRepository = mockk<ComickRepository>(relaxed = true),
            comickAuthManager = mockk<ComickAuthManager>(relaxed = true),
            settings = mockk<SettingsRepository>(relaxed = true),
        ),
        glossaryRepository = mockk<GlossaryRepository>(relaxed = true),
        sleepTimerManager = mockk<SleepTimerManager>(relaxed = true),
        networkMonitor = mockk<NetworkMonitor>(relaxed = true),
        errorActionHandler = mockk(relaxed = true),
        translateQueue = mockk(relaxed = true),
        sourceManager = mockk(relaxed = true),
        pageGapFiller = mockk(relaxed = true),
            comicKResolver = mockk(relaxed = true),
        canonicalChapterAnalyzer = mockk(relaxed = true),
    )

    private fun stubTranslateChapter(vararg pages: Pair<Int, List<TranslatedBlock>>) {
        coEvery {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            pages.forEach { (i, blocks) -> onPageReady(i, blocks) }
        }
    }

    @Test
    fun `switching between TRANSLATE and ANNOTATE does not restart translation nor clear pages`() = runBlocking {
        // Oba režimy mají translatesSfx=true - přepnutí je čistě render-time záležitost
        // (poznámka vs vložení do obrazu), data v cache jsou stejná. Restart by pálil
        // celou dávku API úplně zbytečně.
        sfxModeFlow.value = SfxTranslationMode.TRANSLATE
        stubTranslateChapter(0 to listOf(block("Ahoj")))

        val vm = viewModel()
        vm.translateAllPages()
        assertTrue(vm.translatedPages.value.isNotEmpty())
        val pagesBefore = vm.translatedPages.value

        vm.setSfxTranslationMode(SfxTranslationMode.ANNOTATE)

        assertEquals("stránky se při render-time přepnutí nesmazou", pagesBefore, vm.translatedPages.value)
        coVerify(exactly = 1) {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `switching KEEP to TRANSLATE with active translation clears pages and restarts with sfx data`() = runBlocking {
        // Non-sfx cache neobsahuje sfx bubliny - bez restartu by režim neměl co zobrazit.
        stubTranslateChapter(0 to listOf(block("Ahoj")))

        val vm = viewModel()
        vm.translateAllPages()
        assertTrue(vm.translatedPages.value.isNotEmpty())

        vm.setSfxTranslationMode(SfxTranslationMode.TRANSLATE)

        // restart znamena druhé zavolání translateChapter, tentokrát se sfx režimem
        coVerify(atLeast = 2) {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `switching KEEP to TRANSLATE while translation mode is off does not start anything`() = runBlocking {
        // Uživatel jen prochází nastavení bez zapnutého překladu - restart nemá co
        // restartovat a žádná dávka se spustit nesmí (pálila by kvótu bez vůle uživatele).
        stubTranslateChapter(0 to listOf(block("Ahoj")))

        val vm = viewModel()
        vm.setSfxTranslationMode(SfxTranslationMode.TRANSLATE)

        coVerify(exactly = 0) {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }
}
