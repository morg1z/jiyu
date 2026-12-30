package com.haise.jiyu.source.novel

import com.haise.jiyu.settings.FakeDataStore
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import com.haise.jiyu.source.comick.ResolvedCandidate
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private suspend fun NovelResolver.findCandidates(
    title: String,
    requestedChapterNumber: Float? = null,
): List<ResolvedCandidate> = findCandidatesFlow(title, requestedChapterNumber).toList()

private class FakeNovelSource(
    override val id: String,
    override val name: String,
    override val contentType: String = "NOVEL",
    private val searchResults: List<SManga> = emptyList(),
    private val chapters: List<SChapter> = emptyList(),
    private val failSearch: Boolean = false,
    override val isAdult: Boolean = false,
    override val isBroken: Boolean = false,
    override val language: String = "en",
    private val onSearch: (suspend () -> Unit)? = null,
) : MangaSource {
    var searchCalls = 0
        private set

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
        searchCalls++
        onSearch?.invoke()
        if (failSearch) throw RuntimeException("boom")
        return searchResults
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
    override suspend fun getMangaDetails(manga: SManga) = manga
    override suspend fun getChapterList(manga: SManga) = chapters
    override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
}

private fun novelChapter(number: Float): SChapter =
    SChapter(sourceId = "s", mangaUrl = "m", url = "c$number", name = "Ch. $number", chapterNumber = number, dateUpload = 0L)

class NovelResolverTest {

    private lateinit var sourceManager: SourceManager
    private lateinit var settings: SettingsRepository
    private lateinit var resolver: NovelResolver

    @Before
    fun setUp() {
        sourceManager = mockk()
        settings = SettingsRepository(FakeDataStore())
        resolver = NovelResolver(sourceManager, settings)
    }

    @Test
    fun `searches only NOVEL sources`() = runTest {
        val match = SManga(sourceId = "novel-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val novelSource = FakeNovelSource("novel-a", "Novel A", searchResults = listOf(match), chapters = listOf(novelChapter(1f)))
        val mangaSource = FakeNovelSource(
            "manga-a", "Manga A", contentType = "MANGA",
            searchResults = listOf(match.copy(sourceId = "manga-a")),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(novelSource, mangaSource)

        val result = resolver.findCandidates("Solo Leveling")

        assertEquals(1, result.size)
        assertEquals("novel-a", result[0].source.id)
        assertEquals(0, mangaSource.searchCalls)
    }

    @Test
    fun `non-English novel sources are excluded`() = runTest {
        // Agregovany Novela rezim je jen pro EN zdroje - ru/ar/tr/id/es kopie uzivatel
        // stejne necete a sweep pres ne jen zdrzuje rozliseni titulu.
        val match = SManga(sourceId = "novel-ru", url = "u1", title = "Solo Leveling", coverUrl = null)
        val ruSource = FakeNovelSource("novel-ru", "Ranobes", language = "ru",
            searchResults = listOf(match), chapters = listOf(novelChapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(ruSource)

        assertTrue(resolver.findCandidates("Solo Leveling").isEmpty())
        assertEquals(0, ruSource.searchCalls)
    }

    @Test
    fun `adult novel sources are excluded`() = runTest {
        val adultSource = FakeNovelSource("novel-adult", "Adult", isAdult = true,
            searchResults = listOf(SManga(sourceId = "novel-adult", url = "u1", title = "Solo Leveling", coverUrl = null)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(adultSource)

        assertTrue(resolver.findCandidates("Solo Leveling").isEmpty())
        assertEquals(0, adultSource.searchCalls)
    }

    @Test
    fun `only keeps candidates whose normalized title matches`() = runTest {
        val wrong = SManga(sourceId = "novel-a", url = "u1", title = "Different Novel", coverUrl = null)
        val source = FakeNovelSource("novel-a", "A", searchResults = listOf(wrong))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        assertTrue(resolver.findCandidates("Solo Leveling").isEmpty())
    }

    @Test
    fun `a source whose search throws is skipped`() = runTest {
        val bad = FakeNovelSource("bad", "Bad", failSearch = true)
        val good = FakeNovelSource("good", "Good",
            searchResults = listOf(SManga(sourceId = "good", url = "u1", title = "Solo Leveling", coverUrl = null)),
            chapters = listOf(novelChapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(bad, good)

        val result = resolver.findCandidates("Solo Leveling")

        assertEquals(1, result.size)
        assertEquals("good", result[0].source.id)
    }

    @Test
    fun `matchedChapterCount floors split chapters`() = runTest {
        val source = FakeNovelSource("a", "A",
            searchResults = listOf(SManga(sourceId = "a", url = "u1", title = "Solo Leveling", coverUrl = null)),
            chapters = listOf(novelChapter(1f), novelChapter(1.1f), novelChapter(1.2f), novelChapter(2f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("Solo Leveling")

        assertEquals(2, result[0].matchedChapterCount)
    }

    @Test
    fun `hasRequestedChapter reflects requested number`() = runTest {
        val source = FakeNovelSource("a", "A",
            searchResults = listOf(SManga(sourceId = "a", url = "u1", title = "Solo Leveling", coverUrl = null)),
            chapters = listOf(novelChapter(1f), novelChapter(5f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        assertTrue(resolver.findCandidates("Solo Leveling", requestedChapterNumber = 5f)[0].hasRequestedChapter)
        // Novy resolver objekt - cache z minuleho dotazu by jinak vratila drivejsi flag.
        val fresh = NovelResolver(sourceManager, settings)
        assertTrue(!fresh.findCandidates("Solo Leveling", requestedChapterNumber = 7f)[0].hasRequestedChapter)
    }

    @Test
    fun `second lookup for the same title is served from cache`() = runTest {
        val source = FakeNovelSource("a", "A",
            searchResults = listOf(SManga(sourceId = "a", url = "u1", title = "Solo Leveling", coverUrl = null)),
            chapters = listOf(novelChapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        resolver.findCandidates("Solo Leveling")
        val callsAfterFirst = source.searchCalls
        val cached = resolver.findCandidates("Solo Leveling")

        assertEquals(callsAfterFirst, source.searchCalls)
        assertEquals(1, cached.size)
    }

    @Test
    fun `duplicate emission per source is suppressed`() = runTest {
        // Stejny zdroj se do vysledku dostane jen jednou i kdyby flow emitoval dvakrat.
        val source = FakeNovelSource("a", "A",
            searchResults = listOf(SManga(sourceId = "a", url = "u1", title = "Solo Leveling", coverUrl = null)),
            chapters = listOf(novelChapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("Solo Leveling")

        assertEquals(1, result.count { it.source.id == "a" })
    }

    @Test
    fun `an empty result is re-searched after the negative cache TTL expires`() = runTest {
        // SRC-4: "zadny zdroj to nema" nesmi zustat vazene na cely beh procesu -
        // po TTL se sweep zkusi znovu (transientni vypadek muze pominout).
        var now = 1_000_000L
        resolver.nowMs = { now }
        val source = FakeNovelSource("a", "A") // search vraci prazdno
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        resolver.findCandidates("Missing Novel")
        assertEquals(1, source.searchCalls)

        // V ramci TTL se negativni vysledek servuje z cache.
        resolver.findCandidates("Missing Novel")
        assertEquals(1, source.searchCalls)

        // Po TTL se hleda znovu.
        now += 10 * 60 * 1000L + 1
        resolver.findCandidates("Missing Novel")
        assertEquals(2, source.searchCalls)
    }

    @Test
    fun `broken novel sources are skipped and regional English sources are included`() = runTest {
        val broken = FakeNovelSource(
            "broken-novel", "Broken", isBroken = true,
            searchResults = listOf(SManga(sourceId = "broken-novel", url = "u1", title = "Shadow Slave", coverUrl = null)),
            chapters = listOf(novelChapter(1f)),
        )
        val enUs = FakeNovelSource(
            "en-us-novel", "EN US", language = "en-US",
            searchResults = listOf(SManga(sourceId = "en-us-novel", url = "u2", title = "Shadow Slave", coverUrl = null)),
            chapters = listOf(novelChapter(1f), novelChapter(2f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(broken, enUs)

        val result = resolver.findCandidates("Shadow Slave")

        assertEquals(0, broken.searchCalls)
        assertEquals(1, result.size)
        assertEquals("en-us-novel", result[0].source.id)
        assertEquals(2, result[0].prefetchedChapters?.size)
    }

    @Test
    fun `primary novel hub with chapters skips community blog tier`() = runTest {
        val hub = FakeNovelSource(
            "novelfire", "NovelFire",
            searchResults = listOf(SManga(sourceId = "novelfire", url = "u1", title = "Shadow Slave", coverUrl = null)),
            chapters = listOf(novelChapter(1f), novelChapter(2f)),
        )
        val community = FakeNovelSource(
            "ext:citrusaurora", "Citrus Aurora",
            searchResults = listOf(SManga(sourceId = "ext:citrusaurora", url = "u2", title = "Shadow Slave", coverUrl = null)),
            chapters = listOf(novelChapter(1f), novelChapter(2f), novelChapter(3f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(community, hub)

        val result = resolver.findCandidates("Shadow Slave")

        assertEquals(listOf("novelfire"), result.map { it.source.id })
        assertEquals(1, hub.searchCalls)
        assertEquals(0, community.searchCalls)
    }

    @Test
    fun `falls back to community blog tier when primary hubs miss or lack requested chapter`() = runTest {
        val hub = FakeNovelSource(
            "novelfire", "NovelFire",
            searchResults = listOf(SManga(sourceId = "novelfire", url = "u1", title = "Indie Novel", coverUrl = null)),
            chapters = listOf(novelChapter(1f)),
        )
        val community = FakeNovelSource(
            "ext:citrusaurora", "Citrus Aurora",
            searchResults = listOf(SManga(sourceId = "ext:citrusaurora", url = "u2", title = "Indie Novel", coverUrl = null)),
            chapters = listOf(novelChapter(1f), novelChapter(50f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub, community)

        // Bez pozadovaneho cisla staci hub (faze 3 se preskoci).
        val initial = resolver.findCandidates("Indie Novel")
        assertEquals(listOf("novelfire"), initial.map { it.source.id })
        assertEquals(0, community.searchCalls)

        // S pozadavkem na ch. 50 se castecna cache obejde a dobehne i komunitni faze.
        val targeted = resolver.findCandidates("Indie Novel", requestedChapterNumber = 50f)
        assertEquals(1, community.searchCalls)
        assertTrue(targeted.any { it.source.id == "ext:citrusaurora" && it.hasRequestedChapter })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `concurrent lookups for the same title deduplicate into a single sweep`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val source = FakeNovelSource(
            "novelfire", "NovelFire",
            searchResults = listOf(SManga(sourceId = "novelfire", url = "u1", title = "Lord of Mysteries", coverUrl = null)),
            chapters = listOf(novelChapter(1f)),
            onSearch = {
                entered.complete(Unit)
                gate.await()
            },
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val first = async { resolver.findCandidates("Lord of Mysteries") }
        entered.await()
        val second = async { resolver.findCandidates("Lord of Mysteries") }
        runCurrent()
        gate.complete(Unit)

        assertEquals(1, first.await().size)
        assertEquals(1, second.await().size)
        assertEquals(1, source.searchCalls)
    }

    @Test
    fun `cancelled sweep caches partial candidates until partial TTL expires`() = runTest {
        var now = 1_000_000L
        resolver.nowMs = { now }
        settings.toggleFavoriteSource("fav-novel")
        var blockHubFirstCall = true
        val fav = FakeNovelSource(
            "fav-novel", "Fav Novel",
            searchResults = listOf(SManga(sourceId = "fav-novel", url = "u1", title = "Reverend Insanity", coverUrl = null)),
            chapters = listOf(novelChapter(1f)),
        )
        val hub = FakeNovelSource(
            "novelfire", "NovelFire",
            searchResults = listOf(SManga(sourceId = "novelfire", url = "u2", title = "Reverend Insanity", coverUrl = null)),
            chapters = listOf(novelChapter(1f), novelChapter(2f)),
            onSearch = {
                if (blockHubFirstCall) {
                    blockHubFirstCall = false
                    CompletableDeferred<Unit>().await()
                }
            },
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub, fav)

        // Early-exit pres first() zrusi sweep jakmile oblibeny zdroj emituje - hub jeste nedobehl.
        val firstMatch = resolver.findCandidatesFlow("Reverend Insanity").first()
        assertEquals("fav-novel", firstMatch.source.id)
        assertEquals(1, fav.searchCalls)

        // V ramci 30min partial TTL se opakovane otevreni obslouzi z cache bez dalsiho sweepu.
        val cached = resolver.findCandidates("Reverend Insanity")
        assertEquals(listOf("fav-novel"), cached.map { it.source.id })
        assertEquals(1, fav.searchCalls)

        // Po vyprseni 30min TTL se spusti cerstvy sweep (a hub uz dobehne).
        blockHubFirstCall = false
        now += 30 * 60 * 1000L + 1
        val refreshed = resolver.findCandidates("Reverend Insanity")
        assertEquals(2, fav.searchCalls)
        assertEquals(setOf("fav-novel", "novelfire"), refreshed.map { it.source.id }.toSet())
    }

    @Test
    fun `matches title despite trailing Web Novel suffix`() = runTest {
        val cleanResult = SManga(
            sourceId = "novelfire",
            url = "/sword-god",
            title = "Reincarnation Of The Strongest Sword God",
            coverUrl = null,
        )
        val hub = FakeNovelSource(
            "novelfire", "NovelFire",
            searchResults = listOf(cleanResult),
            chapters = listOf(novelChapter(1f), novelChapter(2f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub)

        val candidates = resolver.findCandidates("Reincarnation Of The Strongest Sword God (Web Novel)")
        assertEquals(1, candidates.size)
        assertEquals("novelfire", candidates[0].source.id)
        assertEquals(2, candidates[0].matchedChapterCount)
    }

    @Test
    fun `probes origin source directly without searching it`() = runTest {
        val origin = FakeNovelSource(
            "novelfull", "NovelFull",
            chapters = listOf(novelChapter(1f), novelChapter(2f), novelChapter(3f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(origin)

        val candidates = resolver.findCandidatesFlow(
            novelTitle = "Reincarnation Of The Strongest Sword God (Web Novel)",
            originSourceId = "novelfull",
            originUrl = "/origin-slug",
            originCoverUrl = "https://img/cover.jpg",
        ).toList()

        assertEquals(1, candidates.size)
        assertEquals("novelfull", candidates[0].source.id)
        assertEquals(0, origin.searchCalls)
        assertEquals(3, candidates[0].matchedChapterCount)
    }
}
