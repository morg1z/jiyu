package com.haise.jiyu.source.comic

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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private suspend fun ComicResolver.findCandidates(
    title: String,
    requestedChapterNumber: Float? = null,
): List<ResolvedCandidate> = findCandidatesFlow(title, requestedChapterNumber).toList()

private class FakeComicSource(
    override val id: String,
    override val name: String,
    override val contentType: String = "COMIC",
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

private fun comicIssue(number: Float): SChapter =
    SChapter(sourceId = "s", mangaUrl = "m", url = "i$number", name = "Issue #$number", chapterNumber = number, dateUpload = 0L)

class ComicResolverTest {

    private lateinit var sourceManager: SourceManager
    private lateinit var settings: SettingsRepository
    private lateinit var resolver: ComicResolver

    @Before
    fun setUp() {
        sourceManager = mockk()
        settings = SettingsRepository(FakeDataStore())
        resolver = ComicResolver(sourceManager, settings)
    }

    @Test
    fun `searches only active non-adult English COMIC sources and carries prefetched issues`() = runTest {
        val match = SManga(sourceId = "batcave", url = "u1", title = "Invincible", coverUrl = null)
        val valid = FakeComicSource(
            "batcave", "BatCave", language = "en-US",
            searchResults = listOf(match),
            chapters = listOf(comicIssue(1f), comicIssue(2f)),
        )
        val broken = FakeComicSource("broken-comic", "Broken", isBroken = true, searchResults = listOf(match.copy(sourceId = "broken-comic")))
        val spanish = FakeComicSource("es-comic", "ES", language = "es", searchResults = listOf(match.copy(sourceId = "es-comic")))
        val adult = FakeComicSource("adult-comic", "Adult", isAdult = true, searchResults = listOf(match.copy(sourceId = "adult-comic")))
        val manga = FakeComicSource("manga-a", "Manga", contentType = "MANGA", searchResults = listOf(match.copy(sourceId = "manga-a")))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(broken, spanish, adult, manga, valid)

        val result = resolver.findCandidates("Invincible")

        assertEquals(listOf("batcave"), result.map { it.source.id })
        assertEquals(2, result[0].prefetchedChapters?.size)
        assertEquals(0, broken.searchCalls)
        assertEquals(0, spanish.searchCalls)
        assertEquals(0, adult.searchCalls)
        assertEquals(0, manga.searchCalls)
    }

    @Test
    fun `primary comic hub with issues skips secondary tier`() = runTest {
        val hub = FakeComicSource(
            "readfreecomicsonline", "ReadFreeComicsOnline",
            searchResults = listOf(SManga(sourceId = "readfreecomicsonline", url = "u1", title = "Batman", coverUrl = null)),
            chapters = listOf(comicIssue(1f), comicIssue(2f)),
        )
        val secondary = FakeComicSource(
            "other-comic", "Other Comic",
            searchResults = listOf(SManga(sourceId = "other-comic", url = "u2", title = "Batman", coverUrl = null)),
            chapters = listOf(comicIssue(1f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(secondary, hub)

        val result = resolver.findCandidates("Batman")

        assertEquals(listOf("readfreecomicsonline"), result.map { it.source.id })
        assertEquals(1, hub.searchCalls)
        assertEquals(0, secondary.searchCalls)
    }

    @Test
    fun `falls back to secondary comic sources when primary hubs have no match`() = runTest {
        val hub = FakeComicSource("batcave", "BatCave", searchResults = emptyList())
        val secondary = FakeComicSource(
            "other-comic", "Other Comic",
            searchResults = listOf(SManga(sourceId = "other-comic", url = "u2", title = "Indie Zine", coverUrl = null)),
            chapters = listOf(comicIssue(1f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub, secondary)

        val result = resolver.findCandidates("Indie Zine")

        assertEquals(1, hub.searchCalls)
        assertEquals(1, secondary.searchCalls)
        assertEquals(listOf("other-comic"), result.map { it.source.id })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `concurrent comic lookups deduplicate into a single sweep`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val hub = FakeComicSource(
            "batcave", "BatCave",
            searchResults = listOf(SManga(sourceId = "batcave", url = "u1", title = "Spider-Man", coverUrl = null)),
            chapters = listOf(comicIssue(1f)),
            onSearch = {
                entered.complete(Unit)
                gate.await()
            },
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub)

        val first = async { resolver.findCandidates("Spider-Man") }
        entered.await()
        val second = async { resolver.findCandidates("Spider-Man") }
        runCurrent()
        gate.complete(Unit)

        assertEquals(1, first.await().size)
        assertEquals(1, second.await().size)
        assertEquals(1, hub.searchCalls)
    }

    @Test
    fun `empty comic lookup expires after negative TTL`() = runTest {
        var now = 2_000_000L
        resolver.nowMs = { now }
        val hub = FakeComicSource("batcave", "BatCave")
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub)

        assertTrue(resolver.findCandidates("Missing Comic").isEmpty())
        assertEquals(1, hub.searchCalls)

        resolver.findCandidates("Missing Comic")
        assertEquals(1, hub.searchCalls)

        now += 10 * 60 * 1000L + 1
        resolver.findCandidates("Missing Comic")
        assertEquals(2, hub.searchCalls)
    }

    @Test
    fun `probes origin source directly without searching it`() = runTest {
        val origin = FakeComicSource(
            "batcave", "BatCave",
            chapters = listOf(comicIssue(1f), comicIssue(2f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(origin)

        val candidates = resolver.findCandidatesFlow(
            comicTitle = "Invincible (Comic)",
            originSourceId = "batcave",
            originUrl = "/invincible",
            originCoverUrl = "https://img/inv.jpg",
        ).toList()

        assertEquals(1, candidates.size)
        assertEquals("batcave", candidates[0].source.id)
        assertEquals(0, origin.searchCalls)
        assertEquals(2, candidates[0].matchedChapterCount)
    }
}
