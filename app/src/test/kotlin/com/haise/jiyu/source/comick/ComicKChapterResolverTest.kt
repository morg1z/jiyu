package com.haise.jiyu.source.comick

import com.haise.jiyu.settings.FakeDataStore
import com.haise.jiyu.settings.SettingsRepository
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.SourceManager
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Testy asertuji na hotovem seznamu - produkcni kod uz kandidaty streamuje jeden po
 * druhem (viz ComicKChapterResolver.findCandidatesFlow), tenhle helper je jen sesbira. */
private suspend fun ComicKChapterResolver.findCandidates(
    comicKMangaId: String,
    comicKMangaUrl: String,
    comicKTitle: String,
    comicKContentType: String,
    requestedChapterNumber: Float?,
): List<ResolvedCandidate> = findCandidatesFlow(
    comicKMangaId, comicKMangaUrl, comicKTitle, comicKContentType, requestedChapterNumber,
).toList()

private class FakeSource(
    override val id: String,
    override val name: String,
    override val contentType: String,
    private val searchResults: List<SManga> = emptyList(),
    private val chapters: List<SChapter> = emptyList(),
    private val failSearch: Boolean = false,
    override val isAdult: Boolean = false,
    override val language: String = "en",
    override val isBroken: Boolean = false,
    override val isAggregator: Boolean = false,
) : MangaSource {
    override suspend fun search(query: String, page: Int, filter: MangaFilter) =
        if (failSearch) throw RuntimeException("boom") else searchResults
    override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
    override suspend fun getMangaDetails(manga: SManga) = manga
    override suspend fun getChapterList(manga: SManga) = chapters
    override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
}

class ComicKChapterResolverTest {

    private lateinit var sourceManager: SourceManager
    private lateinit var settings: SettingsRepository
    private lateinit var comicKSource: ComicKSource
    private lateinit var resolver: ComicKChapterResolver

    @Before
    fun setUp() {
        sourceManager = mockk()
        settings = SettingsRepository(FakeDataStore())
        comicKSource = mockk()
        // Výchozí: žádné alternativní názvy ani content_rating - findCandidates spadne
        // zpátky na comicKTitle samotný a titul se bere jako ne-adult, což zachovává
        // chování testů psaných před zavedením alt. názvů/adult filtru.
        coEvery { comicKSource.getTitleInfo(any()) } returns ComicKTitleInfo(emptyList(), null)
        // Potlaceni interaktivni Cloudflare vyzvy uz neni zalezitost konstruktoru resolveru -
        // od SRC-2 je scope-bound pres InteractiveChallengePolicy (ThreadLocal korutiny).
        resolver = ComicKChapterResolver(sourceManager, settings, comicKSource)
    }

    @Test
    fun `only searches sources in the same content-type group as the ComicK title`() = runTest {
        val manhwaMatch = SManga(sourceId = "src-manhwa", url = "u1", title = "Solo Leveling", coverUrl = null)
        val manhwaSource = FakeSource("src-manhwa", "Manhwa Site", "MANHWA", searchResults = listOf(manhwaMatch), chapters = listOf(chapter(1f)))
        val novelSource = FakeSource("src-novel", "Novel Site", "NOVEL", searchResults = listOf(manhwaMatch.copy(sourceId = "src-novel")))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(manhwaSource, novelSource)

        val result = resolver.findCandidates("comick-id-1", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1, result.size)
        assertEquals("src-manhwa", result[0].source.id)
    }

    @Test
    fun `manga, manhwa and manhua sources are all treated as the same group`() = runTest {
        val match = SManga(sourceId = "src-manga", url = "u1", title = "Solo Leveling", coverUrl = null)
        val mangaSource = FakeSource("src-manga", "Manga Site", "MANGA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(mangaSource)

        // ComicK title is MANHWA, candidate source is generically tagged MANGA - must still match.
        val result = resolver.findCandidates("comick-id-2", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1, result.size)
    }

    @Test
    fun `only keeps candidates whose normalized title matches`() = runTest {
        val wrongMatch = SManga(sourceId = "src-a", url = "u1", title = "A Completely Different Title", coverUrl = null)
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(wrongMatch))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-3", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertTrue(result.isEmpty())
    }

    @Test
    fun `a source whose search throws is skipped, not propagated`() = runTest {
        val failing = FakeSource("src-fail", "Broken Site", "MANHWA", failSearch = true)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(failing)

        val result = resolver.findCandidates("comick-id-4", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertTrue(result.isEmpty())
    }

    @Test
    fun `hasRequestedChapter is true when a candidate's chapter list contains a matching chapter number`() = runTest {
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f), chapter(5f), chapter(5.5f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-5", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = 5f)

        assertEquals(1, result.size)
        assertTrue(result[0].hasRequestedChapter)
        // floor(5f) a floor(5.5f) jsou obe 5 - matchedChapterCount pocita cele kapitoly (viz
        // test "floors fractional chapter numbers" nize), takze tady je to 2, ne 3.
        assertEquals(2, result[0].matchedChapterCount)
    }

    @Test
    fun `matchedChapterCount counts distinct chapter numbers, not one row per scanlation group`() = runTest {
        // ComicK (a i jiné zdroje) uklada kazdy preklad kapitoly zvlast - stejne cislo
        // kapitoly muze mit vic radku, kdyz ji prelozilo vic skupin. Pomer v UI ma
        // ukazovat "kolik ruznych kapitol zdroj ma", ne "kolik radku ma v databazi".
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val duplicated = listOf(chapter(1f), chapter(1f), chapter(2f), chapter(2f), chapter(2f), chapter(3f))
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(match), chapters = duplicated)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-5b", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(3, result[0].matchedChapterCount)
    }

    @Test
    fun `matchedChapterCount floors fractional chapter numbers so split-raw sources aren't counted above 100 percent`() = runTest {
        // Overeno zive na MangaPark API pro Solo Leveling: 242 radku s cisly 0, 0.1, 1, 1.1,
        // 2, 2.1 ... (kazdy preklad rozdeleny na vic casti), zatimco ComicK ma pro stejny
        // titul jen 209 unikatnich cisel. Bez floor() by pomer v UI ukazoval "242/209 kapitol".
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val splitRaws = listOf(chapter(1f), chapter(1.1f), chapter(2f), chapter(2.1f), chapter(2.2f), chapter(3f))
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(match), chapters = splitRaws)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-5c", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(3, result[0].matchedChapterCount)
    }

    @Test
    fun `hasRequestedChapter is false when no candidate chapter is close enough`() = runTest {
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f), chapter(2f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-6", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = 99f)

        assertEquals(1, result.size)
        assertTrue(!result[0].hasRequestedChapter)
    }

    @Test
    fun `requestedChapterNumber null means hasRequestedChapter is always true`() = runTest {
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-7", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertTrue(result[0].hasRequestedChapter)
    }

    @Test
    fun `favorite sources are marked as favorite`() = runTest {
        // Razeni "oblibene prvni" je od zavedeni streamovani (viz findCandidatesFlow)
        // starost SourceResolverViewModelu, ne resolveru - ten uz kandidaty vraci v
        // poradi, v jakem prisly, ne serazene. Tenhle test proto overuje jen samotne
        // oznaceni isFavorite, ne pozici ve vysledku.
        settings.toggleFavoriteSource("src-b")
        val matchA = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val matchB = SManga(sourceId = "src-b", url = "u2", title = "Solo Leveling", coverUrl = null)
        val sourceA = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(matchA), chapters = listOf(chapter(1f)))
        val sourceB = FakeSource("src-b", "Site B", "MANHWA", searchResults = listOf(matchB), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(sourceA, sourceB)

        val result = resolver.findCandidates("comick-id-8", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertTrue(result.first { it.source.id == "src-b" }.isFavorite)
        assertTrue(!result.first { it.source.id == "src-a" }.isFavorite)
    }

    @Test
    fun `a second call for the same comicKMangaId does not re-search or re-fetch chapters`() = runTest {
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        var searchCalls = 0
        val source = object : MangaSource {
            override val id = "src-a"
            override val name = "Site A"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchCalls++
                return listOf(match)
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        resolver.findCandidates("comick-id-9", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = 1f)
        resolver.findCandidates("comick-id-9", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = 2f)

        assertEquals(1, searchCalls)
    }

    @Test
    fun `searches and matches using the ComicK default alt title when it differs from the stored title`() = runTest {
        // Presne situace, ktera zpusobovala "zadny zdroj to nema" i kdyz zdroj existoval:
        // ComicK titul je ulozeny pod "I am the only the one who levels up", ale zdroj
        // (napr. Asura) ho eviduje pod "Solo Leveling" - to je zrovna alt. nazev s
        // is_default=true, ktery getTitleInfo().alternateTitles vraci jako prvni.
        coEvery { comicKSource.getTitleInfo("u1") } returns ComicKTitleInfo(listOf("Solo Leveling", "I Alone Level-Up"), null)
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        var searchedWith: String? = null
        val source = object : MangaSource {
            override val id = "src-a"
            override val name = "Site A"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchedWith = query
                return listOf(match)
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates(
            "comick-id-10", "u1", "I am the only the one who levels up", "MANHWA", requestedChapterNumber = null,
        )

        assertEquals("Solo Leveling", searchedWith)
        assertEquals(1, result.size)
        assertEquals("src-a", result[0].source.id)
    }

    @Test
    fun `falls back to comicKTitle when fetching alternate titles fails`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } throws RuntimeException("network down")
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-11", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1, result.size)
    }

    @Test
    fun `when fetching title info fails, adult sources are still searched (unknown rating treated as possibly adult)`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } throws RuntimeException("network down")
        val match = SManga(sourceId = "src-adult", url = "u1", title = "Solo Leveling", coverUrl = null)
        val adultSource = FakeSource("src-adult", "Adult Site", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)), isAdult = true)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(adultSource)

        val result = resolver.findCandidates("comick-id-14", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1, result.size)
        assertEquals("src-adult", result[0].source.id)
    }

    @Test
    fun `a non-adult ComicK title never searches isAdult sources, even when the source would match`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } returns ComicKTitleInfo(emptyList(), "safe")
        val match = SManga(sourceId = "src-adult", url = "u1", title = "Solo Leveling", coverUrl = null)
        val adultSource = FakeSource("src-adult", "Adult Site", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)), isAdult = true)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(adultSource)

        val result = resolver.findCandidates("comick-id-12", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertTrue(result.isEmpty())
    }

    @Test
    fun `an adult ComicK title (erotica or pornographic) searches isAdult sources too`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } returns ComicKTitleInfo(emptyList(), "erotica")
        val match = SManga(sourceId = "src-adult", url = "u1", title = "Solo Leveling", coverUrl = null)
        val adultSource = FakeSource("src-adult", "Adult Site", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)), isAdult = true)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(adultSource)

        val result = resolver.findCandidates("comick-id-13", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1, result.size)
        assertEquals("src-adult", result[0].source.id)
    }

    @Test
    fun `a suggestive-rated ComicK title is still treated as non-adult`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } returns ComicKTitleInfo(emptyList(), "suggestive")
        val match = SManga(sourceId = "src-adult", url = "u1", title = "Solo Leveling", coverUrl = null)
        val adultSource = FakeSource("src-adult", "Adult Site", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)), isAdult = true)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(adultSource)

        val result = resolver.findCandidates("comick-id-14", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertTrue(result.isEmpty())
    }

    @Test
    fun `a pornographic ComicK title searches only adult sources plus the comickart mirror`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } returns ComicKTitleInfo(emptyList(), "pornographic")
        val matchA = SManga(sourceId = "src-normal", url = "u1", title = "Solo Leveling", coverUrl = null)
        val matchB = SManga(sourceId = "src-adult", url = "u2", title = "Solo Leveling", coverUrl = null)
        val normalSource = FakeSource("src-normal", "Normal Site", "MANHWA", searchResults = listOf(matchA), chapters = listOf(chapter(1f)))
        val adultSource = FakeSource("src-adult", "Adult Site", "MANHWA", searchResults = listOf(matchB), chapters = listOf(chapter(1f)), isAdult = true)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(normalSource, adultSource)

        val result = resolver.findCandidates("comick-id-15", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        // Potvrzeny 18+ titul se prohledava VYHRADNE v adult zdrojich (+ comick.art
        // mirror jako soucast 18+ sady) - ne-adult zdroj se nesmi objevit mezi
        // kandidaty, i kdyby nazev sedel.
        assertEquals(listOf("src-adult"), result.map { it.source.id })
    }

    @Test
    fun `an adult ComicK title includes the comickart source even though it is not marked isAdult`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } returns ComicKTitleInfo(emptyList(), "erotica")
        val match = SManga(sourceId = "comickart", url = "u1", title = "Solo Leveling", coverUrl = null)
        val mirrorSource = FakeSource("comickart", "ComicK Art", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(mirrorSource)

        val result = resolver.findCandidates("comick-id-16", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(listOf("comickart"), result.map { it.source.id })
    }

    @Test
    fun `when fetching title info fails, non-adult sources are still searched too (unknown rating searches everything)`() = runTest {
        coEvery { comicKSource.getTitleInfo("u1") } throws RuntimeException("network down")
        val match = SManga(sourceId = "src-normal", url = "u1", title = "Solo Leveling", coverUrl = null)
        val normalSource = FakeSource("src-normal", "Normal Site", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(normalSource)

        val result = resolver.findCandidates("comick-id-17", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(listOf("src-normal"), result.map { it.source.id })
    }

    @Test
    fun `sources in other languages than English are not searched`() = runTest {
        val match = SManga(sourceId = "x", url = "u1", title = "Solo Leveling", coverUrl = null)
        val english = FakeSource("src-en", "English Site", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        val portuguese = FakeSource("src-pt", "Site PT", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)), language = "pt")
        val russian = FakeSource("src-ru", "Site RU", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)), language = "ru")
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(english, portuguese, russian)

        val result = resolver.findCandidates("comick-id-lang", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(listOf("src-en"), result.map { it.source.id })
    }

    @Test
    fun `a regional English variant such as en-US counts as English`() = runTest {
        val match = SManga(sourceId = "x", url = "u1", title = "Solo Leveling", coverUrl = null)
        val us = FakeSource("src-us", "US Site", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)), language = "en-US")
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(us)

        val result = resolver.findCandidates("comick-id-lang2", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1, result.size)
    }

    @Test
    fun `sources of the groups that translate the title now are searched before all the others`() = runTest {
        val match = SManga(sourceId = "x", url = "u1", title = "Solo Leveling", coverUrl = null)
        val other = FakeSource("src-other", "Some Hub", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        val asura = FakeSource("src-asura", "Asura Scans", "MANHWA", searchResults = listOf(match), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(other, asura)

        val result = resolver.findCandidatesFlow(
            "comick-id-prio", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null,
            priorityGroupTokens = listOf("asura"),
        ).toList()

        assertEquals(listOf("src-asura", "src-other"), result.map { it.source.id })
    }

    @Test
    fun `the candidate carries the range of chapters the source has`() = runTest {
        val match = SManga(sourceId = "x", url = "u1", title = "Solo Leveling", coverUrl = null)
        val source = FakeSource(
            "src-range", "Range Site", "MANHWA", searchResults = listOf(match),
            chapters = listOf(chapter(3f), chapter(1f), chapter(40.5f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-range", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1f, result.single().minChapterNumber)
        assertEquals(40.5f, result.single().maxChapterNumber)
    }

    // ── fáze 0: comick.art mirror (sdílený slug probe) ───────────────────────

    @Test
    fun `comickart mirror is probed directly by slug and emits an isDirectMirror candidate even without a title match`() = runTest {
        // Mirror se nehledá přes search() - slug z ComicK manga.url se zkusi primo
        // (searchResults schvalne prazdne: kandidat MUSI prijit ze slug probe).
        val mirror = FakeSource(
            "comickart", "ComicK Art", "MANGA",
            searchResults = emptyList(),
            chapters = listOf(chapter(1f), chapter(2f), chapter(150f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(mirror)

        val result = resolver.findCandidates(
            "comick-id-mirror", "https://api.comick.dev/comic/00-solo-leveling",
            "Solo Leveling", "MANHWA", requestedChapterNumber = 150f,
        )

        assertEquals(1, result.size)
        assertEquals("comickart", result[0].source.id)
        assertTrue(result[0].isDirectMirror)
        assertTrue(result[0].hasRequestedChapter)
        assertEquals("https://comick.art/comic/00-solo-leveling", result[0].manga.url)
    }

    @Test
    fun `a mirror probe with no chapters yields no candidate`() = runTest {
        val mirror = FakeSource(
            "comickart", "ComicK Art", "MANGA",
            searchResults = emptyList(), chapters = emptyList(),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(mirror)

        val result = resolver.findCandidates(
            "comick-id-mirror-empty", "https://api.comick.dev/comic/missing-title",
            "Missing Title", "MANHWA", requestedChapterNumber = null,
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun `a mirror probe failure still lets the normal title-search sweep find the source`() = runTest {
        // Mirror nema titul pod ComicK slugem (probe dostane prazdne kapitoly),
        // ale pod jinym slugem ho mit muze - sweep ho pak najde normalne pres nazev.
        val match = SManga(sourceId = "comickart", url = "https://comick.art/comic/other-slug", title = "Solo Leveling", coverUrl = null)
        val mirror = object : MangaSource {
            override val id = "comickart"
            override val name = "ComicK Art"
            override val contentType = "MANGA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter) = listOf(match)
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            // Probe ptá se na slug "00-solo-leveling" (z ComicK url) → prázdné;
            // sweep match "other-slug" → kapitoly má.
            override suspend fun getChapterList(manga: SManga) =
                if (manga.url.endsWith("00-solo-leveling")) emptyList() else listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(mirror)

        val result = resolver.findCandidates(
            "comick-id-mirror-fallback", "https://api.comick.dev/comic/00-solo-leveling",
            "Solo Leveling", "MANHWA", requestedChapterNumber = null,
        )

        assertEquals(1, result.size)
        assertEquals("comickart", result[0].source.id)
        assertTrue(!result[0].isDirectMirror) // nalezeno title-searchelem, ne slug probem
    }

    @Test
    fun `the mirror source is never emitted twice when both probe and sweep match`() = runTest {
        val match = SManga(sourceId = "comickart", url = "https://comick.art/comic/00-solo-leveling", title = "Solo Leveling", coverUrl = null)
        val mirror = FakeSource(
            "comickart", "ComicK Art", "MANGA",
            searchResults = listOf(match),
            chapters = listOf(chapter(1f), chapter(2f)),
        )
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(mirror)

        val result = resolver.findCandidates(
            "comick-id-mirror-dedupe", "https://api.comick.dev/comic/00-solo-leveling",
            "Solo Leveling", "MANHWA", requestedChapterNumber = null,
        )

        assertEquals(1, result.size)
        assertEquals("comickart", result[0].source.id)
    }

    @Test
    fun `the search falls back to later alternate titles when the first query finds nothing`() = runTest {
        // SRC-3: zdroj eviduje titul pod druhym altem - drive se hledal jen prvni
        // alt nazev a titul se prohlasil za nenalezeny, i kdyz zdroj ho mel.
        coEvery { comicKSource.getTitleInfo("u1") } returns ComicKTitleInfo(listOf("Obscure Name", "Solo Leveling"), null)
        val queries = mutableListOf<String>()
        val source = object : MangaSource {
            override val id = "src-a"
            override val name = "Site A"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                queries += query
                return if (query == "Solo Leveling") {
                    listOf(SManga(id, "u1", "Solo Leveling", null))
                } else emptyList()
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates(
            "comick-id-alt-fallback", "u1", "I am the only the one who levels up", "MANHWA", requestedChapterNumber = null,
        )

        assertEquals(1, result.size)
        assertEquals("src-a", result[0].source.id)
        assertEquals(listOf("Obscure Name", "Solo Leveling"), queries)
    }

    @Test
    fun `an empty result is re-searched after the negative cache TTL expires`() = runTest {
        // SRC-4: negativni cache ("zadny zdroj to nema") ma TTL - transientni vypadek
        // nesmi titul navzdy oznacit za nenalezeny.
        var now = 1_000_000L
        resolver.nowMs = { now }
        var searchCalls = 0
        val countingSource = object : MangaSource {
            override val id = "src-a"
            override val name = "Site A"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchCalls++
                return emptyList()
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = emptyList<SChapter>()
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(countingSource)

        resolver.findCandidates("comick-id-neg", "u1", "Nothing Anywhere", "MANHWA", requestedChapterNumber = null)
        assertEquals(1, searchCalls)

        // V ramci TTL se dotaz servuje z cache - bez noveho sweepu.
        resolver.findCandidates("comick-id-neg", "u1", "Nothing Anywhere", "MANHWA", requestedChapterNumber = null)
        assertEquals(1, searchCalls)

        // Po TTL se sweep spusti znovu - titul dostane novou sanci.
        // (NEGATIVE_CACHE_TTL_MS = 10 min, je v private companion - proto literal.)
        now += 10 * 60 * 1000L + 1
        resolver.findCandidates("comick-id-neg", "u1", "Nothing Anywhere", "MANHWA", requestedChapterNumber = null)
        assertTrue(searchCalls > 1)
    }

    @Test
    fun `a positive result stays cached even past the negative TTL`() = runTest {
        var now = 1_000_000L
        resolver.nowMs = { now }
        var searchCalls = 0
        val countingSource = object : MangaSource {
            override val id = "src-a"
            override val name = "Site A"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchCalls++
                return listOf(SManga(id, "u1", "Solo Leveling", null))
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(countingSource)

        resolver.findCandidates("comick-id-pos", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)
        now += 10 * 60 * 1000L + 1
        resolver.findCandidates("comick-id-pos", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)

        assertEquals(1, searchCalls)
    }

    @Test
    fun `a partial result from a cancelled sweep expires after its TTL and re-sweeps`() = runTest {
        // JIYU-14: early-exit cancel cachuje dilci seznam kandidatu. Ten nesmi platit
        // session-long - pozdeji prohledane zdroje by se nikdy nezviditelnily a titul by
        // trvale zustal u podrazeneho zdroje. Po PARTIAL_TTL se sweep spusti znovu.
        var now = 1_000_000L
        resolver.nowMs = { now }
        val gateB = kotlinx.coroutines.CompletableDeferred<Unit>()
        var searchCallsA = 0
        var searchCallsB = 0
        val fastSource = object : MangaSource {
            override val id = "src-fast"
            override val name = "Fast"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchCallsA++
                return listOf(SManga(id, "u1", "Solo Leveling", null))
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        val slowSource = object : MangaSource {
            override val id = "src-slow"
            override val name = "Slow"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchCallsB++
                gateB.await() // nikdy nedokonceno - simulace sweepu, ktery cancel prekusi
                return emptyList()
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = emptyList<SChapter>()
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(fastSource, slowSource)
        // Collect v samostatne korutine - po prvnim kandidatovi zrusit (early-exit simulace).
        val collected = java.util.concurrent.CopyOnWriteArrayList<ResolvedCandidate>()
        val job = launch {
            resolver.findCandidatesFlow("comick-id-partial", "u1", "Solo Leveling", "MANHWA", null)
                .collect { collected.add(it) }
        }
        // Pockej na prvniho kandidata (fast source), pak cancel - sweep slow source umre.
        kotlinx.coroutines.withTimeout(5_000) {
            while (collected.isEmpty()) kotlinx.coroutines.delay(10)
        }
        job.cancel(); job.join()
        val firstCount = searchCallsA
        assertTrue("fast source musi probehnout aspon jednou", firstCount >= 1)
        // Nyni je v cache PARTIAL zaznam - v ramci TTL se servuje bez noveho sweepu.
        val cached = resolver.findCandidates("comick-id-partial", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)
        assertTrue(cached.isNotEmpty())
        assertEquals(firstCount, searchCallsA)
        // Po PARTIAL_TTL (30 min) se sweep spusti znovu - titul dostane sanci na lepsi zdroj.
        now += 30 * 60 * 1000L + 1
        gateB.complete(Unit) // slow source tentokrat dobehl - sweep se dokonci
        resolver.findCandidates("comick-id-partial", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)
        assertTrue("po TTL se musi resweepnout", searchCallsA > firstCount)
    }

    @Test
    fun `a complete result does not expire past the partial TTL`() = runTest {
        // Kompletni sweep znamena, ze nic lepsiho se dodatecne neziska - session-long cache
        // je spravne a nesmi se resweepovat ani po PARTIAL_TTL.
        var now = 1_000_000L
        resolver.nowMs = { now }
        var searchCalls = 0
        val countingSource = object : MangaSource {
            override val id = "src-a"
            override val name = "Site A"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchCalls++
                return listOf(SManga(id, "u1", "Solo Leveling", null))
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(countingSource)
        resolver.findCandidates("comick-id-complete", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)
        assertEquals(1, searchCalls)
        now += 30 * 60 * 1000L + 1 // za PARTIAL_TTL
        resolver.findCandidates("comick-id-complete", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)
        assertEquals(1, searchCalls)
    }

    @Test
    fun `concurrent resolves of the same title share one in-flight sweep`() = runTest {
        // JIYU-14: dva soubezne sweepy tehoz titulu plnily sit duplicitne. Striped lock
        // serializuje - druhy caller po uvolneni zamku najde cache a sweep neopakuje.
        var searchCalls = 0
        val enterGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slowSource = object : MangaSource {
            override val id = "src-a"
            override val name = "Site A"
            override val contentType = "MANHWA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                searchCalls++
                enterGate.complete(Unit)
                releaseGate.await()
                return listOf(SManga(id, "u1", "Solo Leveling", null))
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(slowSource)
        val first = async {
            resolver.findCandidates("comick-id-inflight", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)
        }
        enterGate.await() // prvni sweep je rozebehly a drzi lock
        val second = async {
            resolver.findCandidates("comick-id-inflight", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = null)
        }
        kotlinx.coroutines.delay(50) // druhy caller se stihne zablokovat na zamku
        releaseGate.complete(Unit)
        val r1 = first.await()
        val r2 = second.await()
        assertTrue(r1.isNotEmpty())
        assertEquals(r1.map { it.source.id }, r2.map { it.source.id })
        assertEquals("sweep smel probehnout jen jednou - druhy caller mel cekat na cache", 1, searchCalls)
    }

    @Test
    fun `broken sources are skipped during sweep and mirror probe`() = runTest {
        val match = SManga(sourceId = "x", url = "u1", title = "Solo Leveling", coverUrl = null)
        var brokenCalls = 0
        val brokenSource = object : MangaSource {
            override val id = "src-broken"
            override val name = "Dead Site"
            override val contentType = "MANHWA"
            override val isBroken = true
            override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> {
                brokenCalls++
                return listOf(match)
            }
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga) = listOf(chapter(1f))
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        val healthy = FakeSource("src-ok", "Healthy Site", "MANHWA", searchResults = listOf(match.copy(sourceId = "src-ok")), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(brokenSource, healthy)

        val result = resolver.findCandidates("comick-id-broken", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = 1f)

        assertEquals(0, brokenCalls)
        assertEquals(listOf("src-ok"), result.map { it.source.id })
    }

    @Test
    fun `emitted candidates carry prefetchedChapters and getCachedChapters returns them`() = runTest {
        val match = SManga(sourceId = "src-a", url = "u1", title = "Solo Leveling", coverUrl = null)
        val chList = listOf(chapter(1f), chapter(2f))
        val source = FakeSource("src-a", "Site A", "MANHWA", searchResults = listOf(match), chapters = chList)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(source)

        val result = resolver.findCandidates("comick-id-prefetch", "u1", "Solo Leveling", "MANHWA", requestedChapterNumber = 2f)

        assertEquals(chList, result.single().prefetchedChapters)
        assertEquals(chList, resolver.getCachedChapters("comick-id-prefetch", "src-a"))
    }

    @Test
    fun `priority group source emits without waiting for a slow comickart mirror probe`() = runTest {
        val mirrorGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val mirror = object : MangaSource {
            override val id = "comickart"
            override val name = "ComicK Art"
            override val contentType = "MANGA"
            override suspend fun search(query: String, page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getPopular(page: Int, filter: MangaFilter) = emptyList<SManga>()
            override suspend fun getMangaDetails(manga: SManga) = manga
            override suspend fun getChapterList(manga: SManga): List<SChapter> {
                mirrorGate.await()
                return listOf(chapter(1f))
            }
            override suspend fun getPageList(chapter: SChapter) = emptyList<com.haise.jiyu.source.Page>()
        }
        val asuraMatch = SManga("asura", "u-asura", "Solo Leveling", null)
        val asura = FakeSource("asura", "Asura Scans", "MANHWA", searchResults = listOf(asuraMatch), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(mirror, asura)

        val emitted = mutableListOf<String>()
        val job = launch {
            resolver.findCandidatesFlow(
                "comick-id-concurrent-prio",
                "https://api.comick.dev/comic/solo-leveling",
                "Solo Leveling",
                "MANHWA",
                requestedChapterNumber = 1f,
                priorityGroupTokens = listOf("asura"),
            ).collect {
                emitted += it.source.id
                if (it.source.id == "asura") throw kotlinx.coroutines.CancellationException("early-exit")
            }
        }
        job.join()

        assertEquals(listOf("asura"), emitted)
        assertTrue("mirror probe should still be incomplete when Asura early-exited", !mirrorGate.isCompleted)
    }

    @Test
    fun `when group source is not installed aggregators like comix and weebcentral are searched before single-group scanlators`() = runTest {
        val match = SManga(sourceId = "x", url = "u1", title = "Solo Leveling", coverUrl = null)
        val unrelatedScanlator = FakeSource("src-scan", "Random Scanlator", "MANHWA", searchResults = listOf(match.copy(sourceId = "src-scan")), chapters = listOf(chapter(1f)))
        val comix = FakeSource("comix", "Comix", "MANGA", searchResults = listOf(match.copy(sourceId = "comix")), chapters = listOf(chapter(1f)), isAggregator = true)
        val weebcentral = FakeSource("weebcentral", "Weeb Central", "MANGA", searchResults = listOf(match.copy(sourceId = "weebcentral")), chapters = listOf(chapter(1f)), isAggregator = true)
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(unrelatedScanlator, weebcentral, comix)

        val result = resolver.findCandidatesFlow(
            "comick-id-agg-order",
            "https://api.comick.dev/comic/solo-leveling",
            "Solo Leveling",
            "MANHWA",
            requestedChapterNumber = 1f,
            priorityGroupTokens = listOf("unknowngroup"),
        ).toList()

        assertEquals(3, result.size)
        // Agregátory (comix, weebcentral) doběhnou ve fázi 2b PŘED fází 3 (unrelatedScanlator).
        assertEquals("src-scan", result.last().source.id)
        assertTrue(result.first { it.source.id == "comix" }.isAggregator)
        assertTrue(result.first { it.source.id == "weebcentral" }.isAggregator)
        assertTrue(!result.first { it.source.id == "src-scan" }.isAggregator)
    }

    @Test
    fun `favorites run before non-favorite aggregators which run before other scanlators`() = runTest {
        settings.toggleFavoriteSource("src-fav")
        val match = SManga(sourceId = "x", url = "u1", title = "Solo Leveling", coverUrl = null)
        val other = FakeSource("src-other", "Other Scan", "MANHWA", searchResults = listOf(match.copy(sourceId = "src-other")), chapters = listOf(chapter(1f)))
        val agg = FakeSource("weebcentral", "Weeb Central", "MANGA", searchResults = listOf(match.copy(sourceId = "weebcentral")), chapters = listOf(chapter(1f)), isAggregator = true)
        val fav = FakeSource("src-fav", "My Favorite", "MANHWA", searchResults = listOf(match.copy(sourceId = "src-fav")), chapters = listOf(chapter(1f)))
        coEvery { sourceManager.getAllForCrossSourceSearch() } returns listOf(other, agg, fav)

        val result = resolver.findCandidatesFlow(
            "comick-id-tier-order",
            "https://api.comick.dev/comic/solo-leveling",
            "Solo Leveling",
            "MANHWA",
            requestedChapterNumber = 1f,
            priorityGroupTokens = listOf("notinstalled"),
        ).toList()

        assertEquals(listOf("src-fav", "weebcentral", "src-other"), result.map { it.source.id })
    }

    private fun chapter(number: Float) = SChapter(
        sourceId = "x", mangaUrl = "u", url = "c/$number", name = "Ch.$number",
        chapterNumber = number, dateUpload = 0L,
    )
}
