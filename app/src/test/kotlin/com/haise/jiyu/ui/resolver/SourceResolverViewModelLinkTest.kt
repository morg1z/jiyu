package com.haise.jiyu.ui.resolver

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.haise.jiyu.data.db.entity.ChapterEntity
import com.haise.jiyu.data.db.entity.MangaEntity
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comick.ComicKChapterResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Regresni test na hlaseny bug "nedokazu se dostat za kapitolu 61":
 * resolver linkoval i NEJBLIZSI kapitolu, kdyz cilova na zdroji chybela
 * (kap.62 -> kap.61 pres setChapterFallbackTarget) - a ten link pak fast-path A
 * otviral navzdy pri kazdem dalsim pokusu, i kdyz zdroj skutecnou kapitolu
 * pozdeji pridal. Fast path A link validuje proti cislum kapitol a otraveny
 * smaze; selectCandidate vybira jen PRESNOU shodu (zadny minByOrNull/nearest).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SourceResolverViewModelLinkTest {

    private val dispatcher = UnconfinedTestDispatcher()

    private lateinit var resolver: ComicKChapterResolver
    private lateinit var repository: MangaRepository
    private lateinit var sourceManager: SourceManager
    private lateinit var settings: SettingsRepository
    private lateinit var context: Context

    private class FakeSource(override val id: String, override val name: String) : MangaSource {
        override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = emptyList()
        override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = emptyList()
        override suspend fun getMangaDetails(manga: SManga): SManga = manga
        override suspend fun getChapterList(manga: SManga): List<SChapter> = emptyList()
        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
    }

    private fun comickChapter(number: Float, fallback: String? = null) = ChapterEntity(
        id = "c$number", mangaId = "cm", sourceId = "comick", url = "/c/$number",
        name = "Ch $number", chapterNumber = number, dateUpload = 0L,
        language = "en", fallbackChapterId = fallback,
    )

    private fun resolvedChapter(number: Float, sourceId: String = "asura") = ChapterEntity(
        id = "r${number.toInt()}-$sourceId", mangaId = "m-$sourceId", sourceId = sourceId, url = "/r/$number",
        name = "Ch $number", chapterNumber = number, dateUpload = 0L, language = "en",
    )

    private val comickManga = MangaEntity(
        id = "cm", sourceId = "comick", url = "/cm", title = "Test",
        coverUrl = null, description = null, status = null,
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        resolver = mockk()
        repository = mockk(relaxed = true)
        sourceManager = mockk(relaxed = true)
        settings = mockk(relaxed = true)
        context = mockk(relaxed = true)

        coEvery { repository.getManga("cm") } returns comickManga
        coEvery { repository.getAllChapters("cm") } returns listOf(
            comickChapter(60f), comickChapter(61f), comickChapter(62f),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns emptyList()
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel(chapterId: String) = SourceResolverViewModel(
        savedStateHandle = SavedStateHandle(mapOf("chapterId" to chapterId)),
        resolver = resolver,
        repository = repository,
        sourceManager = sourceManager,
        settings = settings,
        appContext = context,
    )

    @Test
    fun `poisoned fallback link to a different chapter is cleared and never opened`() {
        val c62 = comickChapter(62f, fallback = "r61-asura")
        coEvery { repository.getChapter("c62") } returns c62
        coEvery { repository.getChapter("r61-asura") } returns resolvedChapter(61f)
        every {
            resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any())
        } returns flowOf()

        val vm = viewModel("c62")

        // Otraveny link se smaze a nikdy se neotevre kap.61 - sweep pokracuje normalne.
        coVerify { repository.setChapterFallbackTarget("c62", null) }
        assertNull(vm.openedChapterId.value)
    }

    @Test
    fun `valid fallback link opens the resolved chapter without a sweep`() {
        val c62 = comickChapter(62f, fallback = "r62-asura")
        coEvery { repository.getChapter("c62") } returns c62
        coEvery { repository.getChapter("r62-asura") } returns resolvedChapter(62f)

        val vm = viewModel("c62")

        assertEquals("r62-asura", vm.openedChapterId.value)
        // Platny link = nula site - sweep se nespusti.
        io.mockk.verify(exactly = 0) {
            resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any())
        }
    }

    @Test
    fun `when no candidate has the requested chapter nothing wrong opens and no link is written`() {
        val c62 = comickChapter(62f)
        coEvery { repository.getChapter("c62") } returns c62
        // Kandidat bez pozadovane kapitoly (ma jen do 61) - driv by se otevrel
        // "nejblizsi" = kap.61 a trvale nalinkoval.
        val thin = com.haise.jiyu.source.comick.ResolvedCandidate(
            source = FakeSource("asura", "Asura"),
            manga = SManga(sourceId = "asura", url = "/m", title = "Test", coverUrl = null),
            matchedChapterCount = 61,
            hasRequestedChapter = false,
            isFavorite = false,
            nearestChapterDistance = 1f,
            minChapterNumber = 1f,
            maxChapterNumber = 61f,
        )
        every {
            resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any())
        } returns flowOf(thin)
        coEvery { repository.openPreview(thin.manga) } returns "m-asura"
        coEvery { repository.getAllChapters("m-asura") } returns listOf(
            resolvedChapter(60f), resolvedChapter(61f),
        )

        val vm = viewModel("c62")

        assertNull(vm.openedChapterId.value)
        assertNotNull(vm.error.value)
        // Zadny poison link - pristi pokus resolvuje znovu (zdroj mezitim muze kap.62 pridat).
        coVerify(exactly = 0) { repository.setChapterFallbackTarget("c62", any()) }
    }

    @Test
    fun `candidate with prefetchedChapters uses seedPreview instead of re-fetching via openPreview`() {
        val c62 = comickChapter(62f)
        coEvery { repository.getChapter("c62") } returns c62
        val prefetched = listOf(
            SChapter("asura", "/m", "/r/60", "Ch 60", 60f, 0L, language = "en"),
            SChapter("asura", "/m", "/r/61", "Ch 61", 61f, 0L, language = "en"),
            SChapter("asura", "/m", "/r/62", "Ch 62", 62f, 0L, language = "en"),
        )
        val candidate = com.haise.jiyu.source.comick.ResolvedCandidate(
            source = FakeSource("asura", "Asura"),
            manga = SManga(sourceId = "asura", url = "/m", title = "Test", coverUrl = null),
            matchedChapterCount = 3,
            hasRequestedChapter = true,
            isFavorite = false,
            minChapterNumber = 60f,
            maxChapterNumber = 62f,
            prefetchedChapters = prefetched,
        )
        every {
            resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any())
        } returns flowOf(candidate)
        coEvery { repository.seedPreview(candidate.manga, prefetched) } returns "m-asura"
        coEvery { repository.getAllChapters("m-asura") } returns listOf(
            resolvedChapter(60f), resolvedChapter(61f), resolvedChapter(62f),
        )
        coEvery { repository.getChapterPages(any(), any(), any()) } returns List(12) { Page(it, "https://img/$it.jpg") }

        val vm = viewModel("c62")

        assertEquals("r62-asura", vm.openedChapterId.value)
        coVerify(exactly = 1) { repository.seedPreview(candidate.manga, prefetched) }
        coVerify(exactly = 0) { repository.openPreview(any()) }
    }

    @Test
    fun `fresh remembered source opens via registerPreview with zero network chapter refresh`() {
        val c62 = comickChapter(62f)
        val rememberedComick = comickManga.copy(resolvedMangaId = "m-asura")
        val resolvedEntity = MangaEntity(
            id = "m-asura", sourceId = "asura", url = "/m", title = "Test",
            coverUrl = null, description = null, status = null,
        )
        coEvery { repository.getChapter("c62") } returns c62
        coEvery { repository.getManga("cm") } returns rememberedComick
        coEvery { repository.getManga("m-asura") } returns resolvedEntity
        coEvery { sourceManager.getById("asura") } returns FakeSource("asura", "Asura")
        every { settings.favoriteSourceIds } returns flowOf(emptySet())
        coEvery { repository.getSourceResolution("cm") } returns com.haise.jiyu.data.db.entity.SourceResolutionEntity(
            comickMangaId = "cm",
            resolvedMangaId = "m-asura",
            candidatesJson = "[]",
            comicKLastChapter = 62f,
            resolvedLastChapter = 62f,
            resolvedAt = System.currentTimeMillis(),
        )
        coEvery { repository.registerPreview(any()) } returns "m-asura"
        coEvery { repository.getAllChapters("m-asura") } returns listOf(
            resolvedChapter(60f), resolvedChapter(61f), resolvedChapter(62f),
        )
        coEvery { repository.getChapterPages(any(), any(), any()) } returns List(12) { Page(it, "https://img/$it.jpg") }

        val vm = viewModel("c62")

        assertEquals("r62-asura", vm.openedChapterId.value)
        coVerify(exactly = 1) { repository.registerPreview(any()) }
        coVerify(exactly = 0) { repository.openPreview(any()) }
        coVerify(exactly = 0) { repository.refreshChapters(any(), any()) }
        io.mockk.verify(exactly = 0) { resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `complete aggregator triggers instant early-exit without waiting for slow remaining sources`() {
        val c62 = comickChapter(62f)
        coEvery { repository.getChapter("c62") } returns c62
        val prefetched = listOf(
            SChapter("comix", "/m", "/r/60", "Ch 60", 60f, 0L, language = "en"),
            SChapter("comix", "/m", "/r/61", "Ch 61", 61f, 0L, language = "en"),
            SChapter("comix", "/m", "/r/62", "Ch 62", 62f, 0L, language = "en"),
        )
        val comixCandidate = com.haise.jiyu.source.comick.ResolvedCandidate(
            source = FakeSource("comix", "Comix"),
            manga = SManga(sourceId = "comix", url = "/m", title = "Test", coverUrl = null),
            matchedChapterCount = 3,
            hasRequestedChapter = true,
            isFavorite = false,
            minChapterNumber = 60f,
            maxChapterNumber = 62f,
            isAggregator = true,
            prefetchedChapters = prefetched,
        )
        var sweepCancelled = false
        every {
            resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any())
        } returns kotlinx.coroutines.flow.flow {
            emit(comixCandidate)
            try {
                kotlinx.coroutines.awaitCancellation()
            } finally {
                sweepCancelled = true
            }
        }
        coEvery { repository.seedPreview(comixCandidate.manga, prefetched) } returns "m-comix"
        coEvery { repository.getAllChapters("m-comix") } returns listOf(
            resolvedChapter(60f, "comix"), resolvedChapter(61f, "comix"), resolvedChapter(62f, "comix"),
        )
        coEvery { repository.getChapterPages(any(), any(), any()) } returns List(12) { Page(it, "https://img/$it.jpg") }

        val vm = viewModel("c62")

        assertEquals("r62-comix", vm.openedChapterId.value)
        org.junit.Assert.assertTrue("complete aggregator must cancel the rest of the sweep immediately", sweepCancelled)
    }

    @Test
    fun `consistent group from first 3 and last 2 chapters is passed exclusively to resolver without one-off chapter noise`() {
        val c15 = ChapterEntity(
            id = "c15", mangaId = "cm", sourceId = "comick", url = "/c/15",
            name = "Ch 15", chapterNumber = 15f, dateUpload = 0L,
            language = "en", scanlationGroup = "OneOffTeam",
        )
        val allChapters = listOf(
            comickChapter(1f).copy(scanlationGroup = "Asura"),
            comickChapter(2f).copy(scanlationGroup = "Asura"),
            comickChapter(3f).copy(scanlationGroup = "Asura"),
            c15,
            comickChapter(99f).copy(scanlationGroup = "Asura"),
            comickChapter(100f).copy(scanlationGroup = "LateTeam"),
        )
        coEvery { repository.getChapter("c15") } returns c15
        coEvery { repository.getAllChapters("cm") } returns allChapters
        var capturedPriorityTokens: List<String>? = null
        every {
            resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any())
        } answers {
            capturedPriorityTokens = arg(5)
            flowOf()
        }

        viewModel("c15")

        assertEquals(listOf("asura"), capturedPriorityTokens)
    }

    @Test
    fun `when series switched groups mid-run priorityGroupTokens is empty so resolver goes straight to aggregators`() {
        val c35 = ChapterEntity(
            id = "c35", mangaId = "cm", sourceId = "comick", url = "/c/35",
            name = "Ch 35", chapterNumber = 35f, dateUpload = 0L,
            language = "en", scanlationGroup = "TakeoverGroup",
        )
        val allChapters = listOf(
            comickChapter(1f).copy(scanlationGroup = "StarterGroup"),
            comickChapter(2f).copy(scanlationGroup = "StarterGroup"),
            comickChapter(3f).copy(scanlationGroup = "StarterGroup"),
            c35,
            comickChapter(99f).copy(scanlationGroup = "TakeoverGroup"),
            comickChapter(100f).copy(scanlationGroup = "TakeoverGroup"),
        )
        coEvery { repository.getChapter("c35") } returns c35
        coEvery { repository.getAllChapters("cm") } returns allChapters
        var capturedPriorityTokens: List<String>? = null
        every {
            resolver.findCandidatesFlow(any(), any(), any(), any(), any(), any())
        } answers {
            capturedPriorityTokens = arg(5)
            flowOf()
        }

        viewModel("c35")

        assertEquals(emptyList<String>(), capturedPriorityTokens)
    }
}
