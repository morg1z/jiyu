package com.haise.jiyu.ui.resolver

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.Page
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.comick.ResolvedCandidate
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Čistý JVM test [rankCandidates] - viz jeho doc komentář. Nahlášený bug: appka vybrala
 * oblíbený zdroj se 4 kapitolami ze 163, protože "oblíbený" byl nejvyšší priorita bez
 * ohledu na úplnost.
 */
class SourceResolverViewModelTest {

    private class FakeSource(override val id: String, override val name: String) : MangaSource {
        override suspend fun search(query: String, page: Int, filter: MangaFilter): List<SManga> = emptyList()
        override suspend fun getPopular(page: Int, filter: MangaFilter): List<SManga> = emptyList()
        override suspend fun getMangaDetails(manga: SManga): SManga = manga
        override suspend fun getChapterList(manga: SManga): List<SChapter> = emptyList()
        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
    }

    private fun candidate(
        sourceId: String,
        matchedChapterCount: Int,
        hasRequestedChapter: Boolean = true,
        isFavorite: Boolean = false,
        minChapter: Float? = null,
        maxChapter: Float? = null,
        isDirectMirror: Boolean = false,
        isAggregator: Boolean = false,
    ): ResolvedCandidate {
        val source = FakeSource(sourceId, sourceId)
        val manga = SManga(sourceId = sourceId, url = "https://example/$sourceId", title = "Test", coverUrl = null)
        return ResolvedCandidate(
            source = source,
            manga = manga,
            matchedChapterCount = matchedChapterCount,
            hasRequestedChapter = hasRequestedChapter,
            isFavorite = isFavorite,
            minChapterNumber = minChapter,
            maxChapterNumber = maxChapter,
            isDirectMirror = isDirectMirror,
            isAggregator = isAggregator,
        )
    }

    private fun noPreferredGroup(candidate: ResolvedCandidate) = false

    private fun chapter(number: Float, group: String?) = com.haise.jiyu.data.db.entity.ChapterEntity(
        id = "c$number-$group", mangaId = "m", sourceId = "comick", url = "/c/$number", name = "Ch $number",
        chapterNumber = number, dateUpload = 0L, scanlationGroup = group,
    )

    private fun normalize(s: String) = s.lowercase().filter { it.isLetterOrDigit() }

    // ── rozsah kapitol ────────────────────────────────────────────────────────

    @Test
    fun `a source that only has the tail of the series does not cover the range`() {
        val range = ChapterRange(first = 1f, last = 150f)
        assertEquals(false, coversChapterRange(candidateFirst = 110f, candidateLast = 150f, range = range))
        assertEquals(false, coversChapterRange(candidateFirst = 1f, candidateLast = 3f, range = range))
        assertEquals(true, coversChapterRange(candidateFirst = 1f, candidateLast = 150f, range = range))
    }

    @Test
    fun `small differences at the ends are tolerated - the source can be a few chapters behind or start from 1 instead of 0`() {
        val range = ChapterRange(first = 0f, last = 150f)
        assertEquals(true, coversChapterRange(candidateFirst = 1f, candidateLast = 147f, range = range))
        assertEquals(false, coversChapterRange(candidateFirst = 1f, candidateLast = 140f, range = range))
    }

    @Test
    fun `an unknown range never disqualifies a source`() {
        assertEquals(true, coversChapterRange(null, null, ChapterRange(1f, 100f)))
        assertEquals(true, coversChapterRange(1f, 100f, null))
    }

    @Test
    fun `the range decides even for a favorite - a favorite with only the last 40 chapters loses to a source with all of them`() {
        val range = ChapterRange(1f, 150f)
        val partialFavorite = candidate("partial-favorite", matchedChapterCount = 40, isFavorite = true, minChapter = 111f, maxChapter = 150f)
        val complete = candidate("complete", matchedChapterCount = 148, minChapter = 1f, maxChapter = 150f)

        val ranked = rankCandidates(listOf(partialFavorite, complete), totalComicKChapters = 150, isPreferredGroup = ::noPreferredGroup, comicKRange = range)

        assertEquals("complete", ranked.first().source.id)
    }

    @Test
    fun `a source with a large count but only the start of the series does not win the group bonus`() {
        val range = ChapterRange(1f, 150f)
        val startOnly = candidate("start-only", matchedChapterCount = 140, minChapter = 1f, maxChapter = 140f)
        val full = candidate("full", matchedChapterCount = 149, minChapter = 1f, maxChapter = 150f)

        val ranked = rankCandidates(
            candidates = listOf(startOnly, full),
            totalComicKChapters = 150,
            isPreferredGroup = { it.source.id == "start-only" },
            comicKRange = range,
        )

        assertEquals("full", ranked.first().source.id)
    }

    // ── skupiny prvních a posledních kapitol ─────────────────────────────────

    @Test
    fun `only the groups of the last two chapters are preferred, a group that only started the series is not`() {
        val chapters = listOf(
            chapter(1f, "Asura"), chapter(1f, "TeamShadowi"),
            chapter(2f, "Asura"), chapter(2f, "TeamShadowi"),
            chapter(3f, "Asura"),
            chapter(50f, "Someone Else"),
            chapter(122f, "Asura"),
            chapter(123f, "Asura"),
        )

        val signals = deriveGroupSignals(chapters, ::normalize, ::isGenericGroupToken)

        assertEquals(listOf("asura"), signals.activeTokens)
        assertEquals(listOf("asura", "teamshadowi"), signals.originTokens)
        assertEquals(listOf("asura"), signals.consistentTokens)
        assertEquals(listOf("asura"), signals.preferredTokens)
    }

    @Test
    fun `group present in first 3 chapters AND last or second-to-last chapter wins exclusively over a latecomer group`() {
        val chapters = listOf(
            chapter(1f, "OldTeam"),
            chapter(2f, "Asura Scans"),
            chapter(3f, "Asura Scans"),
            chapter(50f, "MidGroup"),
            chapter(199f, "Asura"),       // předposlední (fuzzy shoda s "Asura Scans" z kap. 2-3)
            chapter(200f, "LateNewGroup"), // jen poslední kapitola - nedělala začátek
        )

        val signals = deriveGroupSignals(chapters, ::normalize, ::isGenericGroupToken)

        assertEquals(listOf("asura", "asurascans"), signals.consistentTokens)
        assertEquals(listOf("asura", "asurascans"), signals.preferredTokens)
    }

    @Test
    fun `when no group spans both first 3 and last 2 chapters preferredTokens is empty so resolver goes straight to aggregators`() {
        val chapters = listOf(
            chapter(1f, "StarterGroup"),
            chapter(2f, "StarterGroup"),
            chapter(3f, "StarterGroup"),
            chapter(99f, "TakeoverGroup"),
            chapter(100f, "TakeoverGroup"),
        )

        val signals = deriveGroupSignals(chapters, ::normalize, ::isGenericGroupToken)

        assertEquals(emptyList<String>(), signals.consistentTokens)
        assertEquals(true, signals.hasConfirmedGroupSwitch)
        assertEquals(emptyList<String>(), signals.preferredTokens)
    }

    @Test
    fun `on a long series a takeover source starting at chapter 30 never passes coversChapterRange`() {
        // I u 1000kapitolové série je tolerance na začátku pevná (max ~2 kapitoly pro prolog 0->1),
        // nikdy procento délky (3 % z 1000 = 30 by pustilo zdroj, kterému chybí prvních 29 kapitol!).
        val range = ChapterRange(first = 1f, last = 1000f)
        assertEquals(false, coversChapterRange(candidateFirst = 30f, candidateLast = 1000f, range = range))
        assertEquals(false, coversChapterRange(candidateFirst = 10f, candidateLast = 1000f, range = range))
        assertEquals(true, coversChapterRange(candidateFirst = 1f, candidateLast = 980f, range = range))
        assertEquals(true, coversChapterRange(candidateFirst = 2f, candidateLast = 1000f, range = range))
    }

    @Test
    fun `complete aggregator outranks a non-aggregator non-favorite source but loses to favorite and mirror`() {
        val other = candidate("random-scan", matchedChapterCount = 150)
        val aggregator = candidate("comix", matchedChapterCount = 148, isAggregator = true)
        val favorite = candidate("fav", matchedChapterCount = 145, isFavorite = true)
        val mirror = candidate("comickart", matchedChapterCount = 145, isDirectMirror = true, isAggregator = true)

        assertEquals(
            "comix",
            rankCandidates(listOf(other, aggregator), 150, ::noPreferredGroup).first().source.id,
        )
        assertEquals(
            "fav",
            rankCandidates(listOf(aggregator, favorite), 150, ::noPreferredGroup).first().source.id,
        )
        assertEquals(
            "comickart",
            rankCandidates(listOf(aggregator, favorite, mirror), 150, ::noPreferredGroup).first().source.id,
        )
    }

    @Test
    fun `without groups on the last chapters the original groups are used as a fallback`() {
        val chapters = listOf(chapter(1f, "Asura"), chapter(2f, "Asura"), chapter(99f, null), chapter(100f, null))

        val signals = deriveGroupSignals(chapters, ::normalize, ::isGenericGroupToken)

        assertEquals(emptyList<String>(), signals.activeTokens)
        assertEquals(listOf("asura"), signals.preferredTokens)
    }

    @Test
    fun `generic words and very short names are never a group token`() {
        val chapters = listOf(chapter(1f, "Scans"), chapter(2f, "AB"), chapter(3f, "Comics, Reaper Scans"))

        val signals = deriveGroupSignals(chapters, ::normalize, ::isGenericGroupToken)

        assertEquals(listOf("reaperscans"), signals.activeTokens)
    }

    @Test
    fun `a complete non-favorite source outranks a badly incomplete favorite source`() {
        val incompleteFavorite = candidate("weak-favorite", matchedChapterCount = 4, isFavorite = true)
        val completeOther = candidate("complete-source", matchedChapterCount = 163, isFavorite = false)

        val ranked = rankCandidates(
            candidates = listOf(incompleteFavorite, completeOther),
            totalComicKChapters = 163,
            isPreferredGroup = ::noPreferredGroup,
        )

        assertEquals("complete-source", ranked.first().source.id)
    }

    @Test
    fun `a complete favorite source still wins over a complete non-favorite source`() {
        val completeFavorite = candidate("favorite", matchedChapterCount = 160, isFavorite = true)
        val completeOther = candidate("other", matchedChapterCount = 163, isFavorite = false)

        val ranked = rankCandidates(
            candidates = listOf(completeOther, completeFavorite),
            totalComicKChapters = 163,
            isPreferredGroup = ::noPreferredGroup,
        )

        assertEquals("favorite - oblibenost porad rozhoduje, kdyz je zdroj dost kompletni", "favorite", ranked.first().source.id)
    }

    @Test
    fun `when nothing is complete enough the most complete candidate still wins`() {
        // Zadny kandidat neni "dost kompletni" (prah 90 % ze 163) - oba oblibeny bonusy
        // vyjdou false, razeni tak spadne na matchedChapterCount a porad vybere lepsi z dvou spatnych.
        val favoriteButThin = candidate("favorite-thin", matchedChapterCount = 4, isFavorite = true)
        val slightlyMore = candidate("more-but-still-thin", matchedChapterCount = 10, isFavorite = false)

        val ranked = rankCandidates(
            candidates = listOf(favoriteButThin, slightlyMore),
            totalComicKChapters = 163,
            isPreferredGroup = ::noPreferredGroup,
        )

        assertEquals("more-but-still-thin", ranked.first().source.id)
    }

    @Test
    fun `preferred group follows the same completeness gate as favorite`() {
        val incompleteGroupMatch = candidate("group-match-thin", matchedChapterCount = 4)
        val completeOther = candidate("complete", matchedChapterCount = 163)

        val ranked = rankCandidates(
            candidates = listOf(incompleteGroupMatch, completeOther),
            totalComicKChapters = 163,
            isPreferredGroup = { it.source.id == "group-match-thin" },
        )

        assertEquals("complete", ranked.first().source.id)
    }

    // ── comick.art mirror (fáze 0, sdílený slug) ─────────────────────────────

    @Test
    fun `a complete group-matched source outranks a complete direct mirror`() {
        // Uzivatelsky pozadavek: kdyz titul preklada skupina, jejiz zdroj mame
        // nainstalovany (Asura...), cte se primo u ni - comick.art je az fallback.
        val groupMatch = candidate("group-source", matchedChapterCount = 160)
        val mirror = candidate("comickart", matchedChapterCount = 160, isDirectMirror = true)

        val ranked = rankCandidates(
            candidates = listOf(mirror, groupMatch),
            totalComicKChapters = 163,
            isPreferredGroup = { it.source.id == "group-source" },
        )

        assertEquals("group-source", ranked.first().source.id)
    }

    @Test
    fun `a group source missing the requested chapter falls back to the mirror`() {
        // Fallback "kdyz tam chybi kapitola" - skupinovy zdroj je kompletni, ale
        // cilovou kapitolu nema -> mirror, co ji ma, ho poradi.
        val groupMatch = candidate("group-source", matchedChapterCount = 160, hasRequestedChapter = false)
        val mirror = candidate("comickart", matchedChapterCount = 160, isDirectMirror = true)

        val ranked = rankCandidates(
            candidates = listOf(groupMatch, mirror),
            totalComicKChapters = 163,
            isPreferredGroup = { it.source.id == "group-source" },
        )

        assertEquals("comickart", ranked.first().source.id)
    }

    @Test
    fun `an incomplete group source loses to a complete mirror`() {
        // Fallback "kdyz skupina nema kapitoly" - neuplny skupinovy zdroj neziskava
        // tier-1 bonus a propadne pod kompletni mirror.
        val thinGroup = candidate("group-thin", matchedChapterCount = 40, minChapter = 110f, maxChapter = 150f)
        val mirror = candidate("comickart", matchedChapterCount = 148, isDirectMirror = true, minChapter = 1f, maxChapter = 150f)

        val ranked = rankCandidates(
            candidates = listOf(thinGroup, mirror),
            totalComicKChapters = 150,
            isPreferredGroup = { it.source.id == "group-thin" },
            comicKRange = ChapterRange(1f, 150f),
        )

        assertEquals("comickart", ranked.first().source.id)
    }

    @Test
    fun `a complete direct mirror outranks even a complete favorite`() {
        // Uzivatelsky pozadavek: comick.art je vychozi zdroj pro KAZDY titul,
        // kdyz ho mirror ma kompletni - porazi i oblibeny zdroj.
        val mirror = candidate("comickart", matchedChapterCount = 160, isDirectMirror = true)
        val favorite = candidate("favorite", matchedChapterCount = 160, isFavorite = true)

        val ranked = rankCandidates(
            candidates = listOf(mirror, favorite),
            totalComicKChapters = 163,
            isPreferredGroup = ::noPreferredGroup,
        )

        assertEquals("comickart", ranked.first().source.id)
    }

    // ── rememberedSourceUsable (zapamatovany zdroj, fast-path B) ─────────────

    @Test
    fun `remembered source is usable when it has the requested chapter and covers the ComicK range`() {
        assertEquals(
            true,
            rememberedSourceUsable(
                sourceChapterNumbers = (1..150).map { it.toFloat() },
                requestedChapter = 12f,
                comicKRange = ChapterRange(1f, 150f),
            ),
        )
    }

    @Test
    fun `remembered source missing the requested chapter is not usable`() {
        assertEquals(
            false,
            rememberedSourceUsable(
                sourceChapterNumbers = (1..150).map { it.toFloat() },
                requestedChapter = 200f,
                comicKRange = ChapterRange(1f, 200f),
            ),
        )
    }

    @Test
    fun `remembered source that stopped releasing is not usable even though it has the requested chapter`() {
        // Zdroj ma pozadovanou kap. 12, ale ComicK uz je na 200 a zdroj skoncil na 150
        // - fast-path ho preskoci a plny sweep najde aktualnejsi zdroj.
        assertEquals(
            false,
            rememberedSourceUsable(
                sourceChapterNumbers = (1..150).map { it.toFloat() },
                requestedChapter = 12f,
                comicKRange = ChapterRange(1f, 200f),
            ),
        )
    }

    @Test
    fun `remembered source a few chapters behind is still usable - same tolerance as coversChapterRange`() {
        // Rozdil par kapitol na konci se toleruje (zdroje vydavaji nove pozdeji).
        assertEquals(
            true,
            rememberedSourceUsable(
                sourceChapterNumbers = (1..148).map { it.toFloat() },
                requestedChapter = 148f,
                comicKRange = ChapterRange(1f, 150f),
            ),
        )
    }

    @Test
    fun `an empty remembered chapter list is never usable`() {
        assertEquals(
            false,
            rememberedSourceUsable(emptyList(), 12f, ChapterRange(1f, 150f)),
        )
    }

    @Test
    fun `an incomplete mirror gets no bonus and loses to a complete source`() {
        val mirror = candidate("comickart", matchedChapterCount = 40, isDirectMirror = true, minChapter = 110f, maxChapter = 150f)
        val complete = candidate("complete", matchedChapterCount = 148, minChapter = 1f, maxChapter = 150f)

        val ranked = rankCandidates(
            candidates = listOf(mirror, complete),
            totalComicKChapters = 150,
            isPreferredGroup = ::noPreferredGroup,
            comicKRange = ChapterRange(1f, 150f),
        )

        assertEquals("complete", ranked.first().source.id)
    }
}
