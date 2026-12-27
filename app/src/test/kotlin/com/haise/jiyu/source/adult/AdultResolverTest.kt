package com.haise.jiyu.source.adult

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

private suspend fun AdultResolver.findCandidates(
    title: String,
    requestedChapterNumber: Float? = null,
    originSourceId: String? = null,
    originUrl: String? = null,
    originCoverUrl: String? = null,
): List<ResolvedCandidate> = findCandidatesFlow(
    adultTitle = title,
    requestedChapterNumber = requestedChapterNumber,
    originSourceId = originSourceId,
    originUrl = originUrl,
    originCoverUrl = originCoverUrl,
).toList()

private class FakeAdultSource(
    override val id: String,
    override val name: String,
    override val contentType: String = "MANHWA",
    private val searchResults: List<SManga> = emptyList(),
    private val chapters: List<SChapter> = emptyList(),
    private val failSearch: Boolean = false,
    override val isAdult: Boolean = true,
    override val isBroken: Boolean = false,
    override val language: String = "en",
    private val onSearch: (suspend () -> Unit)? = null,
) : MangaSource {
    var searchCalls = 0
        private set
    var chapterCalls = 0
        private set

    override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
        searchCalls++
        onSearch?.invoke()
        if (failSearch) throw RuntimeException("boom")
        return searchResults
    }

    override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
    override suspend fun getMangaDetails(manga: SManga) = manga
    override suspend fun getChapterList(manga: SManga): List<SChapter> {
        chapterCalls++
        return chapters
    }
    override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
}

private fun adultChapter(number: Float): SChapter =
    SChapter(sourceId = "s", mangaUrl = "m", url = "c$number", name = "Ch. $number", chapterNumber = number, dateUpload = 0L)

class AdultResolverTest {

    private lateinit var sourceManager: SourceManager
    private lateinit var settings: SettingsRepository
    private lateinit var resolver: AdultResolver

    @Before
    fun setUp() {
        sourceManager = mockk()
        settings = SettingsRepository(FakeDataStore())
        resolver = AdultResolver(sourceManager, settings)
    }

    @Test
    fun `searches only active English 18+ sources and carries prefetched chapters`() = runTest {
        val match = SManga(sourceId = "toongod", url = "/secret-class", title = "Secret Class", coverUrl = null)
        val valid = FakeAdultSource(
            "toongod", "ToonGod", language = "en-US",
            searchResults = listOf(match),
            chapters = listOf(adultChapter(1f), adultChapter(2f)),
        )
        val sfw = FakeAdultSource("sfw-src", "SFW", isAdult = false, searchResults = listOf(match.copy(sourceId = "sfw-src")))
        val broken = FakeAdultSource("broken-adult", "Broken", isBroken = true, searchResults = listOf(match.copy(sourceId = "broken-adult")))
        val nonEn = FakeAdultSource("id-adult", "ID", language = "id", searchResults = listOf(match.copy(sourceId = "id-adult")))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(sfw, broken, nonEn, valid)

        val result = resolver.findCandidates("Secret Class")

        assertEquals(listOf("toongod"), result.map { it.source.id })
        assertEquals(2, result[0].prefetchedChapters?.size)
        assertEquals(0, sfw.searchCalls)
        assertEquals(0, broken.searchCalls)
        assertEquals(0, nonEn.searchCalls)
    }

    @Test
    fun `direct origin probe opens bracketed doujinshi without fragile search roundtrip`() = runTest {
        val nhentai = FakeAdultSource(
            "nhentai", "nhentai", contentType = "MANGA",
            searchResults = emptyList(), // search fails to re-match bracketed doujinshi title
            chapters = listOf(adultChapter(1f)),
        )
        val secondary = FakeAdultSource("ext:mangacrazy", "MangaCrazy", searchResults = emptyList())
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(nhentai, secondary)

        val result = resolver.findCandidates(
            title = "[Author] Sample Doujinshi [English]",
            originSourceId = "nhentai",
            originUrl = "/g/123456/",
            originCoverUrl = "https://t.nhentai.net/galleries/1/cover.jpg",
        )

        assertEquals(1, result.size)
        assertEquals("nhentai", result[0].source.id)
        assertEquals("/g/123456/", result[0].manga.url)
        assertEquals("https://t.nhentai.net/galleries/1/cover.jpg", result[0].manga.coverUrl)
        assertEquals(0, nhentai.searchCalls)
        assertEquals(1, nhentai.chapterCalls)
        // Primary hub matched with chapters -> secondary blog tier skipped.
        assertEquals(0, secondary.searchCalls)
    }

    @Test
    fun `primary adult hub with chapters skips secondary tier while still comparing primary hubs`() = runTest {
        val origin = FakeAdultSource(
            "manga18fx", "Manga18fx",
            chapters = listOf(adultChapter(1f), adultChapter(2f)),
        )
        val biggerHub = FakeAdultSource(
            "toongod", "ToonGod",
            searchResults = listOf(SManga(sourceId = "toongod", url = "/s", title = "Secret Class", coverUrl = null)),
            chapters = listOf(adultChapter(1f), adultChapter(2f), adultChapter(3f), adultChapter(4f)),
        )
        val secondary = FakeAdultSource(
            "ext:mangacrazy", "MangaCrazy",
            searchResults = listOf(SManga(sourceId = "ext:mangacrazy", url = "/s", title = "Secret Class", coverUrl = null)),
            chapters = listOf(adultChapter(1f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(secondary, origin, biggerHub)

        val result = resolver.findCandidates(
            title = "Secret Class",
            originSourceId = "manga18fx",
            originUrl = "/manga/secret-class",
        )

        assertEquals(setOf("manga18fx", "toongod"), result.map { it.source.id }.toSet())
        assertEquals(0, origin.searchCalls)
        assertEquals(1, biggerHub.searchCalls)
        assertEquals(0, secondary.searchCalls)
    }

    @Test
    fun `falls back to secondary tier when primary hubs miss or lack requested chapter`() = runTest {
        val hub = FakeAdultSource(
            "toongod", "ToonGod",
            searchResults = listOf(SManga(sourceId = "toongod", url = "/u1", title = "Niche Series", coverUrl = null)),
            chapters = listOf(adultChapter(1f)),
        )
        val secondary = FakeAdultSource(
            "ext:mangacrazy", "MangaCrazy",
            searchResults = listOf(SManga(sourceId = "ext:mangacrazy", url = "/u2", title = "Niche Series", coverUrl = null)),
            chapters = listOf(adultChapter(1f), adultChapter(50f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub, secondary)

        val initial = resolver.findCandidates("Niche Series")
        assertEquals(listOf("toongod"), initial.map { it.source.id })
        assertEquals(0, secondary.searchCalls)

        val targeted = resolver.findCandidates("Niche Series", requestedChapterNumber = 50f)
        assertEquals(1, secondary.searchCalls)
        assertTrue(targeted.any { it.source.id == "ext:mangacrazy" && it.hasRequestedChapter })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `concurrent lookups deduplicate into a single sweep`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val hub = FakeAdultSource(
            "toongod", "ToonGod",
            searchResults = listOf(SManga(sourceId = "toongod", url = "/u1", title = "Queen Bee", coverUrl = null)),
            chapters = listOf(adultChapter(1f)),
            onSearch = {
                entered.complete(Unit)
                gate.await()
            },
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub)

        val first = async { resolver.findCandidates("Queen Bee") }
        entered.await()
        val second = async { resolver.findCandidates("Queen Bee") }
        runCurrent()
        gate.complete(Unit)

        assertEquals(1, first.await().size)
        assertEquals(1, second.await().size)
        assertEquals(1, hub.searchCalls)
    }

    @Test
    fun `cancelled sweep caches partial candidates until partial TTL expires`() = runTest {
        var now = 1_000_000L
        resolver.nowMs = { now }
        settings.toggleFavoriteSource("fav-adult")
        var blockHubFirstCall = true
        val fav = FakeAdultSource(
            "fav-adult", "Fav Adult",
            searchResults = listOf(SManga(sourceId = "fav-adult", url = "/u1", title = "Stepmother Friends", coverUrl = null)),
            chapters = listOf(adultChapter(1f)),
        )
        val hub = FakeAdultSource(
            "toongod", "ToonGod",
            searchResults = listOf(SManga(sourceId = "toongod", url = "/u2", title = "Stepmother Friends", coverUrl = null)),
            chapters = listOf(adultChapter(1f), adultChapter(2f)),
            onSearch = {
                if (blockHubFirstCall) {
                    blockHubFirstCall = false
                    CompletableDeferred<Unit>().await()
                }
            },
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub, fav)

        val firstMatch = resolver.findCandidatesFlow("Stepmother Friends").first()
        assertEquals("fav-adult", firstMatch.source.id)
        assertEquals(1, fav.searchCalls)

        val cached = resolver.findCandidates("Stepmother Friends")
        assertEquals(listOf("fav-adult"), cached.map { it.source.id })
        assertEquals(1, fav.searchCalls)

        blockHubFirstCall = false
        now += 30 * 60 * 1000L + 1
        val refreshed = resolver.findCandidates("Stepmother Friends")
        assertEquals(2, fav.searchCalls)
        assertEquals(setOf("fav-adult", "toongod"), refreshed.map { it.source.id }.toSet())
    }

    @Test
    fun `empty adult lookup expires after negative TTL`() = runTest {
        var now = 2_000_000L
        resolver.nowMs = { now }
        val hub = FakeAdultSource("toongod", "ToonGod")
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(hub)

        assertTrue(resolver.findCandidates("Missing Title").isEmpty())
        assertEquals(1, hub.searchCalls)

        resolver.findCandidates("Missing Title")
        assertEquals(1, hub.searchCalls)

        now += 10 * 60 * 1000L + 1
        resolver.findCandidates("Missing Title")
        assertEquals(2, hub.searchCalls)
    }
}
