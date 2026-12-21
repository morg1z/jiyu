package com.haise.jiyu.ui.reader

import com.haise.jiyu.translate.GlossaryRepository
import com.haise.jiyu.data.tracking.TrackerSyncCoordinator
import com.haise.jiyu.data.repository.HistoryRepository
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.anilist.AniListRepository
import com.haise.jiyu.data.db.GlossaryDao
import com.haise.jiyu.data.db.ReadHistoryDao
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.data.tracking.ComickAuthManager
import com.haise.jiyu.data.tracking.ComickRepository
import com.haise.jiyu.data.tracking.KitsuRepository
import com.haise.jiyu.data.tracking.MalRepository
import com.haise.jiyu.data.tracking.MangaUpdatesRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.translate.RateLimitedException
import com.haise.jiyu.translate.TranslateRepository
import com.haise.jiyu.translate.TranslatedBlock
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.util.SleepTimerManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Testy hromadného překladu v [ReaderViewModel].
 *
 * Proč zrovna tohle: `translateMode` přepíná UI z tlačítka "Přeložit vše" na přepínač
 * Originál/Překlad. Jakmile jednou zůstane `true` BEZ skutečného překladu, uživatel nemá
 * žádnou cestu zpět - tlačítko zmizí natrvalo. Přesně tohle se v praxi stalo (viz
 * uživatelská zpětná vazba o minimalizované appce, která po návratu tvrdila "hotovo",
 * ale nic přeloženého nebylo). Testy drží podmínku, která to hlídá.
 *
 * Pozn.: `init` ViewModelu má nekonečnou smyčku `while(true) { delay(1000) }` pro počítadlo
 * času čtení. Proto UnconfinedTestDispatcher (korutiny běží eagerně až k prvnímu suspendu)
 * ve dvojici s `runBlocking`, NE `runTest`: runTest na konci dotáčí virtuální čas, dokud
 * jsou nějaké úkoly - a ta smyčka jich generuje nekonečno, takže by se test zasekl.
 * S runBlocking virtuální čas nikdo neposouvá a smyčka jen zůstane viset na prvním delay.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReaderViewModelBatchTranslateTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private lateinit var repository: MangaRepository
    private lateinit var translateRepository: TranslateRepository
    private lateinit var settings: SettingsRepository
    private lateinit var context: Context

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
        every { translateRepository.isApiKeyConfigured } returns true
        every { context.getString(any()) } returns "chybova-hlaska"
        // Room keš je v testech prázdná - bez stubu ji relaxed mockk naplní syntetickými
        // bloky a preloadCachedTranslations by je pak nasypal do translatedPages.
        coEvery { translateRepository.getCachedPage(any(), any(), any(), any(), any(), any()) } returns null
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun block(text: String, sfx: Boolean = false, sfxTranslated: Boolean = false) = TranslatedBlock(
        originalText = "orig", translatedText = text,
        leftF = 0.1f, topF = 0.1f, rightF = 0.4f, bottomF = 0.2f,
        isSfx = sfx, sfxTranslated = sfxTranslated,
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

    /** Nasimuluje průběh translateChapter - pro každou dvojici (index, bloky) zavolá callback. */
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
    fun `a real translation switches the reader into translate mode`() = runBlocking {
        stubTranslateChapter(0 to listOf(block("Ahoj")))

        val vm = viewModel()
        vm.translateAllPages()

        assertTrue(vm.translateMode.value)
        assertNull("pri uspechu se nema hlasit chyba", vm.translationError.value)
    }

    @Test
    fun `a batch that translated nothing keeps the button available and reports why`() = runBlocking {
        // JADRO NAHLASENEHO BUGU: smycka dobehla, ale zadna stranka nema obsah. Driv se
        // translateMode nastavil bezpodminecne -> tlacitko "Prelozit vse" zmizelo natrvalo.
        stubTranslateChapter(0 to emptyList(), 1 to emptyList())

        val vm = viewModel()
        vm.translateAllPages()

        assertFalse("tlacitko musi zustat dostupne", vm.translateMode.value)
        assertNotNull("a uzivatel ma dostat konkretni hlasku", vm.translationError.value)
    }

    @Test
    fun `pages containing only sfx do not count as a successful translation`() = runBlocking {
        // Záměrně nepřeložené SFX (sfxTranslated = false) se nevykreslují, takže stránka
        // složená jen z nich je pro uživatele vizuálně stejná jako nepřeložená.
        stubTranslateChapter(0 to listOf(block("BOOM", sfx = true), block("BANG", sfx = true)))

        val vm = viewModel()
        vm.translateAllPages()

        assertFalse(vm.translateMode.value)
        assertNotNull(vm.translationError.value)
    }

    @Test
    fun `pages containing translated sfx count as a successful translation`() = runBlocking {
        // JIYU-94: pokud uživatel zapne překlad/anotaci SFX a SFX se přeloží (sfxTranslated = true),
        // stránka má viditelný překlad a započítává se jako úspěch.
        stubTranslateChapter(0 to listOf(block("BUM", sfx = true, sfxTranslated = true)))

        val vm = viewModel()
        vm.translateAllPages()

        assertTrue(vm.translateMode.value)
        assertNull(vm.translationError.value)
    }

    @Test
    fun `a single real bubble among sfx is enough to count as translated`() = runBlocking {
        stubTranslateChapter(0 to listOf(block("BOOM", sfx = true), block("Ahoj")))

        val vm = viewModel()
        vm.translateAllPages()

        assertTrue(vm.translateMode.value)
    }

    @Test
    fun `hitting the rate limit shows the rate-limit message, not the generic failure`() = runBlocking {
        every { context.getString(com.haise.jiyu.R.string.reader_error_rate_limited) } returns "limit"
        coEvery {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } throws RateLimitedException()

        val vm = viewModel()
        vm.translateAllPages()

        assertEquals("limit", vm.translationError.value)
        assertFalse("po limitu se nesmi tvarit jako prelozeno", vm.translateMode.value)
    }

    @Test
    fun `the batch flag is cleared once the run finishes`() = runBlocking {
        stubTranslateChapter(0 to listOf(block("Ahoj")))

        val vm = viewModel()
        vm.translateAllPages()

        assertFalse("jinak by sel preklad spustit uz jen jednou", vm.batchTranslating.value)
        assertNull("ukazatel prubehu ma po dobehnuti zmizet", vm.batchProgress.value)
    }

    @Test
    fun `navigating to another chapter cancels a stale batch translation instead of leaking its results`() = runBlocking {
        val chapter2 = ChapterEntity(
            id = "ch2", mangaId = "m1", sourceId = "src", url = "/ch2",
            name = "Chapter 2", chapterNumber = 2f, dateUpload = 0L, pageCount = 1,
        )
        coEvery { repository.getChapter("ch2") } returns chapter2
        coEvery { repository.getAllChapters("m1") } returns listOf(chapter, chapter2)
        coEvery { repository.getChapterPages("src", "/ch2", any()) } returns listOf(
            com.haise.jiyu.source.Page(0, "q1.jpg", "q1.jpg"),
        )

        // Simuluje "Prelozit vse" kapitoly 1 zaseknute uprostred - napr. pomaly OCR/LLM
        // pozadavek, ktery jeste nedobehl v okamziku, kdy uzivatel odejde na dalsi kapitolu.
        val ch1Gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery {
            translateRepository.translateChapter(any(), eq("ch1"), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            ch1Gate.await()
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("STARY PREKLAD Z KAPITOLY 1")))
        }
        coEvery {
            translateRepository.translateChapter(any(), eq("ch2"), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("Nova kapitola")))
        }

        val vm = viewModel()
        vm.translateAllPages()
        assertTrue("preklad kapitoly 1 bezi na pozadi", vm.batchTranslating.value)

        vm.jumpToChapter("ch2")

        // Stary batchJob kapitoly 1 tu jeste visi na ch1Gate - kdyby ho navigace nezrusila,
        // dobehne AZ TEO a jeho onPageReady zapise blok "STARY PREKLAD..." do _translatedPages,
        // ktere uz UI cte jako obsah kapitoly 2 (obe kapitoly maji stranku s indexem 0).
        ch1Gate.complete(Unit)

        assertTrue(
            "navigace na jinou kapitolu musi zrusit rozjety batch preklad predchozi kapitoly",
            vm.translatedPages.value.values.none { pages -> pages.any { it.translatedText == "STARY PREKLAD Z KAPITOLY 1" } },
        )
        assertFalse(
            "stary batchTranslating flag nesmi zustat viset a blokovat preklad nove kapitoly",
            vm.batchTranslating.value,
        )
    }

    @Test
    fun `scrolling into the next webtoon segment lets the previous chapter's batch finish safely in background`() = runBlocking {
        // "Nekonecne cteni" prepina aktivni kapitolu pres
        // onWebtoonVisibleChapterChanged, ne pres loadChapter. Puvodne tahle cesta
        // volala cancelActiveTranslation() - to zabilo rozjete "Prelozit vse" jen proto,
        // ze uzivatel doscrolloval do napojene kapitoly (audit Vagabond ch2). Dnes se
        // batch NECHAVA DOBEHNOUT na pozadi - jeho zapis je bezpecny pres chapterId
        // guard v putTranslatedPage (pozdni onPageReady dopadne do per-chapter mapy
        // pod spravne chapterId, ne do plochy mapy nove kapitoly).
        val chapter2 = ChapterEntity(
            id = "ch2", mangaId = "m1", sourceId = "src", url = "/ch2",
            name = "Chapter 2", chapterNumber = 2f, dateUpload = 0L, pageCount = 1,
        )
        coEvery { repository.getChapter("ch2") } returns chapter2
        // allChapters jsou DESC (nejnovejsi napred) - appendNextWebtoonSegment bere allChapters[idx-1].
        coEvery { repository.getAllChapters("m1") } returns listOf(chapter2, chapter)
        coEvery { repository.getChapterPages("src", "/ch2", any()) } returns listOf(
            com.haise.jiyu.source.Page(0, "q1.jpg", "q1.jpg"),
        )
        every { settings.infiniteScrollEnabled } returns flowOf(true)

        // Preklad kapitoly 1 zaseknuty na gate; po uvolneni zavola onPageReady I PRES zruseni
        // jobu - simuluje callback, ktery se stihl naplanovat driv, nez cancel dosel (job uz
        // je mrtvy, ale kod callbacku se jeste vykona). Ochranu ma zajistit chapterId guard
        // v putTranslatedPage, ne jen samotny cancel.
        val ch1Gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        coEvery {
            translateRepository.translateChapter(any(), eq("ch1"), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            try {
                ch1Gate.await()
            } catch (_: kotlinx.coroutines.CancellationException) {
                // Job byl zrusen, ale naplany callback se stejne jeste vykona.
            }
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("STARY PREKLAD Z KAPITOLY 1")))
        }

        val vm = viewModel()
        // appendNextWebtoonSegment bezi na Dispatchers.IO (realne vlakno) - pockat na segment.
        vm.appendNextWebtoonSegment()
        kotlinx.coroutines.withTimeout(5_000) {
            while (vm.webtoonSegments.value.none { it.chapterId == "ch2" }) kotlinx.coroutines.delay(10)
        }

        vm.translateAllPages()
        assertTrue("preklad kapitoly 1 bezi na pozadi", vm.batchTranslating.value)

        vm.onWebtoonVisibleChapterChanged("ch2", 0, 0)
        ch1Gate.complete(Unit)
        // Gate otevreny -> batch ch1 normalne dobehne na pozadi (zadny cancel) a jeho
        // finally _batchTranslating shodi; pozdni zapis dopadne jen do per-chapter mapy.
        kotlinx.coroutines.withTimeout(5_000) {
            while (vm.batchTranslating.value) kotlinx.coroutines.delay(10)
        }

        assertEquals("ch2", vm.currentChapterId.value)
        assertFalse(
            "dobehnuty batch stary kapitoly nesmi blokovat preklad nove kapitoly",
            vm.batchTranslating.value,
        )
        assertTrue(
            "pozdni zapis stareho jobu nesmi dopadnout do plochy mapy nove kapitoly",
            vm.translatedPages.value.values.none { pages -> pages.any { it.translatedText == "STARY PREKLAD Z KAPITOLY 1" } },
        )
        // Per-chapter mapa je klicovana spravne - vysledek kapitoly 1 tam zustat muze,
        // WebtoonReader ho pri scrollu zpatky spravne priradi zpet k jejimu segmentu.
        assertEquals(
            "STARY PREKLAD Z KAPITOLY 1",
            vm.translatedPagesByChapter.value["ch1"]?.get(0)?.first()?.translatedText,
        )
    }

    @Test
    fun `scrolling back to a translated webtoon segment restores its flat translatedPages`() = runBlocking {
        val chapter2 = ChapterEntity(
            id = "ch2", mangaId = "m1", sourceId = "src", url = "/ch2",
            name = "Chapter 2", chapterNumber = 2f, dateUpload = 0L, pageCount = 1,
        )
        coEvery { repository.getChapter("ch2") } returns chapter2
        coEvery { repository.getAllChapters("m1") } returns listOf(chapter2, chapter)
        coEvery { repository.getChapterPages("src", "/ch2", any()) } returns listOf(
            com.haise.jiyu.source.Page(0, "q1.jpg", "q1.jpg"),
        )
        every { settings.infiniteScrollEnabled } returns flowOf(true)
        stubTranslateChapter(0 to listOf(block("Ahoj")), 1 to listOf(block("Svete")))

        val vm = viewModel()
        vm.translateAllPages()
        vm.appendNextWebtoonSegment()
        kotlinx.coroutines.withTimeout(5_000) {
            while (vm.webtoonSegments.value.none { it.chapterId == "ch2" }) kotlinx.coroutines.delay(10)
        }

        vm.onWebtoonVisibleChapterChanged("ch2", 0, 0)
        assertTrue("plocha mapa kapitoly 2 je prazdna", vm.translatedPages.value.isEmpty())

        vm.onWebtoonVisibleChapterChanged("ch1", 0, 0)
        assertEquals(
            "navratem k segmentu kapitoly 1 se jeji preklady maji obnovit i do plochy mapy",
            "Ahoj", vm.translatedPages.value[0]?.first()?.translatedText,
        )
    }

    @Test
    fun `translated pages are exposed to the UI as they arrive`() = runBlocking {
        stubTranslateChapter(0 to listOf(block("Prvni")), 1 to listOf(block("Druha")))

        val vm = viewModel()
        vm.translateAllPages()

        assertEquals(2, vm.translatedPages.value.size)
        assertEquals("Prvni", vm.translatedPages.value[0]?.first()?.translatedText)
        assertEquals("Druha", vm.translatedPages.value[1]?.first()?.translatedText)
    }

    @Test
    fun `translatedPagesByChapter keeps two chapters' page-0 translations separate for WebtoonReader`() = runBlocking {
        // JADRO NAHLASENEHO BUGU (audit): WebtoonReader v "Nekonecnem cteni" muze mit
        // soucasne rozpracovane/vykreslene dve kapitoly, kazda cislovana lokalne od 0.
        // Plocha _translatedPages by na indexu 0 drzela jen JEDNU z nich - druha kapitola
        // by ukazala cizi bubliny. translatedPagesByChapter musi drzet obe zaroven, oddelene
        // podle chapterId.
        val chapter2 = ChapterEntity(
            id = "ch2", mangaId = "m1", sourceId = "src", url = "/ch2",
            name = "Chapter 2", chapterNumber = 2f, dateUpload = 0L, pageCount = 1,
        )
        coEvery { repository.getChapter("ch2") } returns chapter2
        coEvery { repository.getAllChapters("m1") } returns listOf(chapter, chapter2)
        coEvery { repository.getChapterPages("src", "/ch2", any()) } returns listOf(
            com.haise.jiyu.source.Page(0, "q1.jpg", "q1.jpg"),
        )
        coEvery {
            translateRepository.translateChapter(any(), eq("ch1"), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("Kapitola 1")))
        }
        coEvery {
            translateRepository.translateChapter(any(), eq("ch2"), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("Kapitola 2")))
        }

        val vm = viewModel()
        vm.translateAllPages()
        vm.jumpToChapter("ch2")
        vm.translateAllPages()

        assertEquals(
            "Kapitola 1",
            vm.translatedPagesByChapter.value["ch1"]?.get(0)?.first()?.translatedText,
        )
        assertEquals(
            "Kapitola 2",
            vm.translatedPagesByChapter.value["ch2"]?.get(0)?.first()?.translatedText,
        )
    }

    @Test
    fun `pages where OCR found no text surface in translateNoTextPages`() = runBlocking {
        // Wiring test: repository hlasi no-text stranky pres onPageNoText callback a VM je
        // musi nasypat do translateNoTextPages, jinak chip nikdy nezazna (A1.2 surfacing).
        coEvery {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageNoText = arg<suspend (Int) -> Unit>(8)
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("Kapitola")))
            onPageNoText(1)
        }

        val vm = viewModel()
        vm.translateAllPages()

        assertEquals(setOf(1), vm.translateNoTextPages.value["ch1"])
    }

    @Test
    fun `a successful retry clears the no-text chip for that page`() = runBlocking {
        // Flaky OCR: prvni pokus nic nenasel, retry se trefi - chip musi zhasnout,
        // jinak by visel i nad prelozenymi bublinami (stejne pravidlo jako fail chip).
        coEvery {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageNoText = arg<suspend (Int) -> Unit>(8)
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("Kapitola")))
            onPageNoText(1)
        }

        val vm = viewModel()
        vm.translateAllPages()
        assertEquals(setOf(1), vm.translateNoTextPages.value["ch1"])

        // Simulace uspesneho retry: stranka 1 emituje realny obsah.
        coEvery {
            translateRepository.translatePage(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns listOf(block("Nakonec prelozeno"))
        vm.retranslatePage("ch1", 1)

        assertTrue(
            "no-text chip musi zhasnout po uspesnem retry",
            vm.translateNoTextPages.value["ch1"].orEmpty().isEmpty(),
        )
    }

    @Test
    fun `image-ready edge auto-retries a failed page once per session`() = runBlocking {
        // Dead-page validace (C1b): bitmap load padne pri hromadnem prekladu na prehlcene
        // siti -> stranka failed. Kdyz se jeji obrazek pozdeji nacte, preklad se ma zkusit
        // sam - ale jen JEDNOU za session, jinak by trvale neprelozitelna stranka palila
        // kvotu pri kazdem odscrollovani a navratu.
        coEvery {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageFailed = arg<suspend (Int) -> Unit>(7)
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("Kapitola")))
            onPageFailed(1)
        }

        val vm = viewModel()
        vm.translateAllPages()
        assertEquals(setOf(1), vm.translateFailedPages.value["ch1"])

        vm.autoRetranslateOnImageReady("ch1", 1)
        coVerify(exactly = 1) {
            translateRepository.translatePage(any(), any(), any(), eq(1), any(), any(), any(), any(), any())
        }

        // Druhy edge (recompose po odscrollovani) uz retry nespusti - session guard.
        vm.autoRetranslateOnImageReady("ch1", 1)
        coVerify(exactly = 1) {
            translateRepository.translatePage(any(), any(), any(), eq(1), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `image-ready edge ignores pages that are not marked failed`() = runBlocking {
        // Bez guardu na failed-stav by se auto-retry poustel pro KAZDOU nactenou stranku -
        // zbytecny OCR+API naklad u stranek, co jsou davno prelozene nebo zadne selhani nemely.
        stubTranslateChapter(0 to listOf(block("Kapitola")), 1 to listOf(block("Druha")))

        val vm = viewModel()
        vm.translateAllPages()

        vm.autoRetranslateOnImageReady("ch1", 0)
        vm.autoRetranslateOnImageReady("ch1", 1)
        coVerify(exactly = 0) {
            translateRepository.translatePage(any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `manual retranslatePage is not limited by the auto-retry session guard`() = runBlocking {
        // Vule uzivatele je silnejsi signal nez guard - manualni klepnuti na chip musi
        // vzdy spustit retry, i kdyz auto-retry uz svuj pokus spotreboval.
        coEvery {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            @Suppress("UNCHECKED_CAST")
            val onPageFailed = arg<suspend (Int) -> Unit>(7)
            @Suppress("UNCHECKED_CAST")
            val onPageReady = arg<suspend (Int, List<TranslatedBlock>) -> Unit>(9)
            onPageReady(0, listOf(block("Kapitola")))
            onPageFailed(1)
        }

        val vm = viewModel()
        vm.translateAllPages()

        vm.autoRetranslateOnImageReady("ch1", 1)
        vm.retranslatePage("ch1", 1)
        coVerify(exactly = 2) {
            translateRepository.translatePage(any(), any(), any(), eq(1), any(), any(), any(), any(), any())
        }
    }
@Test
    fun `translate mode restores on reopen when cached translation exists`() = runBlocking {
        // Jadro A1.4: uzivatel kapitolu prekladal, zavrel reader, vrati se - cache je plna,
        // ale driv se translateMode resetoval na OFF a preklad "zmizel" z obrazovky.
        coEvery { translateRepository.hasCachedChapterTranslation(any(), any(), any()) } returns true
        stubTranslateChapter(0 to listOf(block("Kapitola")), 1 to listOf(block("Druha")))

        val vm = viewModel()

        assertTrue("cache existuje -> rezim se obnovi", vm.translateMode.value)
    }

    @Test
    fun `translate mode stays off on reopen when nothing is cached`() = runBlocking {
        // Nova kapitola zacina OFF - bez cache neni co obnovovat a nesmi se spustit
        // preklad (palil by kvotu bez explicitniho pozadavku v teto session).
        coEvery { translateRepository.hasCachedChapterTranslation(any(), any(), any()) } returns false

        val vm = viewModel()

        assertFalse(vm.translateMode.value)
        coVerify(exactly = 0) {
            translateRepository.translateChapter(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `explicit user opt-out blocks the restore despite a full cache`() = runBlocking {
        // Uzivatel preklad vypnul SAM - existence cache nesmi jeho rozhodnuti prehlasit,
        // jinak by se vypinac choval jako rozbitý (zapina se sam po kazdem reopenu).
        coEvery { translateRepository.hasCachedChapterTranslation(any(), any(), any()) } returns true
        coEvery { settings.isChapterTranslateDisabled(any()) } returns true

        val vm = viewModel()

        assertFalse(vm.translateMode.value)
    }

    @Test
    fun `turning translation on clears the opt-out so a later reopen restores it`() = runBlocking {
        // Doplnek persistence smycky: zapnuti musi opt-out smazat, jinak by jedno davne
        // vypnuti blokovalo obnovu navzdy i kdyz uzivatel znovu preklada.
        coEvery { translateRepository.hasCachedChapterTranslation(any(), any(), any()) } returns false
        stubTranslateChapter(0 to listOf(block("Kapitola")))

        val vm = viewModel()
        vm.toggleTranslate()

        coVerify { settings.setChapterTranslateDisabled("ch1", false) }
    }

    @Test
    fun `turning translation off writes the opt-out flag`() = runBlocking {
        coEvery { translateRepository.hasCachedChapterTranslation(any(), any(), any()) } returns false
        stubTranslateChapter(0 to listOf(block("Kapitola")))

        val vm = viewModel()
        vm.toggleTranslate() // ON
        vm.toggleTranslate() // OFF

        coVerify { settings.setChapterTranslateDisabled("ch1", true) }
    }

}
