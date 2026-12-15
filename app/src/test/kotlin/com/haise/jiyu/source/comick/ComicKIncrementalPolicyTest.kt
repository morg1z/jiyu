package com.haise.jiyu.source.comick

import com.haise.jiyu.source.ChapterFeedWatermark
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.comick.ComicKIncrementalPolicy.DecisionReason
import com.haise.jiyu.source.comick.ComicKIncrementalPolicy.IncrementalPageDecision
import com.haise.jiyu.source.comick.ComicKIncrementalPolicy.IncrementalSessionState
import com.haise.jiyu.source.comick.ComicKIncrementalPolicy.InitialFetchPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit testy pro všechny heuristiky v [ComicKIncrementalPolicy] (JIYU-109/116):
 *  - počáteční volba incremental vs. full scan (safety net, clock skew, force, prázdná DB),
 *  - detekce otočeného řazení, poklesu hlavy, in-place přečíslování (+ anti-thrash otisk),
 *  - backfill insert (hlava, hranice stránky i hluboký archiv přes `total`),
 *  - zrušená/smazaná kapitola, desetinné a bezčíselné kapitoly,
 *  - deduplikace posunutých URL přes hranici stránky a fallback bez `total`.
 */
class ComicKIncrementalPolicyTest {

    private val t0 = 1_700_000_000_000L
    private val oneDayMs = 24L * 60 * 60 * 1000L
    private val sevenDaysMs = ComicKIncrementalPolicy.FULL_SCAN_INTERVAL_MS

    private fun ch(hid: String, number: Float, lang: String? = "en"): SChapter = SChapter(
        sourceId = "comick",
        mangaUrl = "https://api.comick.dev/comic/test-series",
        url = "https://api.comick.dev/chapter/$hid",
        name = "Ch.$number",
        chapterNumber = number,
        dateUpload = t0,
        language = lang,
    )

    private fun knownMap(vararg chapters: SChapter): Map<String, Float> =
        chapters.associate { it.url to it.chapterNumber }

    // ── decideInitialPlan ───────────────────────────────────────────────────

    @Test
    fun `decideInitialPlan forces full scan when forceFullScan is true`() {
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs)
        assertEquals(
            InitialFetchPlan.FULL_SCAN_FORCED,
            ComicKIncrementalPolicy.decideInitialPlan(100, wm, t0, forceFullScan = true),
        )
    }

    @Test
    fun `decideInitialPlan runs full scan when local DB has no chapters`() {
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs)
        assertEquals(
            InitialFetchPlan.FULL_SCAN_NO_LOCAL_CHAPTERS,
            ComicKIncrementalPolicy.decideInitialPlan(0, wm, t0),
        )
    }

    @Test
    fun `decideInitialPlan runs full scan when watermark is absent or never scanned`() {
        assertEquals(
            InitialFetchPlan.FULL_SCAN_NEVER_SCANNED,
            ComicKIncrementalPolicy.decideInitialPlan(50, null, t0),
        )
        assertEquals(
            InitialFetchPlan.FULL_SCAN_NEVER_SCANNED,
            ComicKIncrementalPolicy.decideInitialPlan(50, ChapterFeedWatermark(lastFullScanAt = 0L), t0),
        )
    }

    @Test
    fun `decideInitialPlan runs full scan on backward clock skew`() {
        val futureWm = ChapterFeedWatermark(lastFullScanAt = t0 + 60_000L)
        assertEquals(
            InitialFetchPlan.FULL_SCAN_CLOCK_SKEW,
            ComicKIncrementalPolicy.decideInitialPlan(50, futureWm, t0),
        )
    }

    @Test
    fun `decideInitialPlan respects 7-day periodic safety-net boundary`() {
        val almostDue = ChapterFeedWatermark(lastFullScanAt = t0 - sevenDaysMs + 1L)
        assertEquals(
            InitialFetchPlan.INCREMENTAL,
            ComicKIncrementalPolicy.decideInitialPlan(100, almostDue, t0),
        )
        val exactDue = ChapterFeedWatermark(lastFullScanAt = t0 - sevenDaysMs)
        assertEquals(
            InitialFetchPlan.FULL_SCAN_SAFETY_NET_DUE,
            ComicKIncrementalPolicy.decideInitialPlan(100, exactDue, t0),
        )
    }

    // ── Order / head / renumber / fingerprint helpers ───────────────────────

    @Test
    fun `isOrderSuspiciouslyAscending accepts descending decimal and multi-language pages`() {
        val descending = listOf(
            ch("a", 20.5f, "en"),
            ch("b", 20.5f, "es"),
            ch("c", 20.2f, "en"),
            ch("d", 20.1f, "en"),
            ch("e", 20f, "en"),
            ch("f", 19.5f, "en"),
        )
        assertFalse(ComicKIncrementalPolicy.isOrderSuspiciouslyAscending(descending))
    }

    @Test
    fun `isOrderSuspiciouslyAscending ignores unnumbered 0f specials at head or tail`() {
        val withSpecials = listOf(
            ch("sp1", 0f),
            ch("c3", 30f),
            ch("c2", 29.5f),
            ch("c1", 29f),
            ch("sp2", 0f),
        )
        assertFalse(ComicKIncrementalPolicy.isOrderSuspiciouslyAscending(withSpecials))
        assertFalse(ComicKIncrementalPolicy.isOrderSuspiciouslyAscending(listOf(ch("sp1", 0f), ch("sp2", 0f))))
    }

    @Test
    fun `isOrderSuspiciouslyAscending flags ascending API pages`() {
        val ascending = (1..20).map { n -> ch("h$n", n.toFloat()) }
        assertTrue(ComicKIncrementalPolicy.isOrderSuspiciouslyAscending(ascending))

        val ascendingMultiLang = listOf(
            ch("1a", 1f, "en"), ch("1b", 1f, "fr"),
            ch("2a", 2f, "en"), ch("2b", 2f, "fr"),
            ch("3a", 3f, "en"),
        )
        assertTrue(ComicKIncrementalPolicy.isOrderSuspiciouslyAscending(ascendingMultiLang))
    }

    @Test
    fun `hasHeadDropped detects drops including decimal chapters and vanished numbered head`() {
        assertFalse(ComicKIncrementalPolicy.hasHeadDropped(200f, 200f))
        assertFalse(ComicKIncrementalPolicy.hasHeadDropped(200.1f, 200f))
        assertTrue(ComicKIncrementalPolicy.hasHeadDropped(199.9f, 200f))
        assertTrue(ComicKIncrementalPolicy.hasHeadDropped(10.1f, 10.2f))
        assertTrue(ComicKIncrementalPolicy.hasHeadDropped(null, 200f))
        assertFalse(ComicKIncrementalPolicy.hasHeadDropped(null, null))
        assertFalse(ComicKIncrementalPolicy.hasHeadDropped(null, 0f))
    }

    @Test
    fun `hasRenumberedChapter distinguishes decimal renumbering from exact match`() {
        val known = mapOf(
            "https://api.comick.dev/chapter/h1" to 10.1f,
            "https://api.comick.dev/chapter/h2" to 10.5f,
        )
        assertFalse(ComicKIncrementalPolicy.hasRenumberedChapter(listOf(ch("h1", 10.1f), ch("h2", 10.5f)), known))
        assertTrue(ComicKIncrementalPolicy.hasRenumberedChapter(listOf(ch("h1", 10.2f), ch("h2", 10.5f)), known))
    }

    @Test
    fun `computePage1Fingerprint is deterministic and detects decimal renumber or order change`() {
        assertNull(ComicKIncrementalPolicy.computePage1Fingerprint(emptyList()))
        val p1 = listOf(ch("a", 10.1f), ch("b", -0.0f))
        val p1Same = listOf(ch("a", 10.1f), ch("b", 0.0f))
        val p1Renumbered = listOf(ch("a", 10.2f), ch("b", 0.0f))

        val fp1 = ComicKIncrementalPolicy.computePage1Fingerprint(p1)
        assertEquals(fp1, ComicKIncrementalPolicy.computePage1Fingerprint(p1Same))
        assertNotEquals(fp1, ComicKIncrementalPolicy.computePage1Fingerprint(p1Renumbered))
    }

    // ── IncrementalSessionState page evaluation ─────────────────────────────

    @Test
    fun `steady-state page with all known chapters and matching total triggers early exit`() {
        val page1 = (200 downTo 141).map { n -> ch("c$n", n.toFloat()) }
        val known = knownMap(*page1.toTypedArray()) + (140 downTo 1).associate {
            "https://api.comick.dev/chapter/c$it" to it.toFloat()
        }
        val wm = ChapterFeedWatermark(
            lastFullScanAt = t0 - oneDayMs,
            lastRemoteTotal = 200,
            lastRemoteTopChapter = 200f,
            lastRemotePage1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
        )
        val session = IncrementalSessionState(
            knownChaptersByUrl = known,
            watermark = wm,
            observedRemoteTotal = 200,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 200f,
        )
        val eval = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.EARLY_EXIT, eval.decision)
        assertEquals(DecisionReason.MATCHED_WATERMARK, eval.reason)
        assertEquals(0, session.discoveredNewUrlCount)
    }

    @Test
    fun `new decimal chapters at head with matching total early-exit after page 1`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val newHead = listOf(ch("c201", 201f), ch("c200_5", 200.5f), ch("c200_1", 200.1f))
        val page1 = newHead + knownList.take(57)
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 203,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 201f,
        )
        val eval = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.EARLY_EXIT, eval.decision)
        assertEquals(DecisionReason.MATCHED_WATERMARK, eval.reason)
        assertEquals(3, session.discoveredNewUrlCount)
    }

    @Test
    fun `deep backfill insert detected via remote total mismatch escalates immediately`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val page1 = knownList.take(60)
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        // Server má o 1 kapitolu víc (backfill Ch. 50 na stránce 3), ale stránka 1 je celá známá.
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 201,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 200f,
        )
        val eval = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval.decision)
        assertEquals(DecisionReason.REMOTE_TOTAL_EXCEEDS_DISCOVERED, eval.reason)
    }

    @Test
    fun `simultaneous head upload and deep backfill still escalates via total mismatch`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val page1 = listOf(ch("c201", 201f)) + knownList.take(59)
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        // +1 nová na hlavě (201), +1 backfill hluboko v archivu -> total = 202, ale na str. 1 nalezena jen 1.
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 202,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 201f,
        )
        val eval = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval.decision)
        assertEquals(DecisionReason.REMOTE_TOTAL_EXCEEDS_DISCOVERED, eval.reason)
    }

    @Test
    fun `boundary backfill near end of page 1 requires overlap page 2 before early exit`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        // Nová kapitola 145.5 leží až na indexu 55 -> jen 4 známé za ní (< MIN_KNOWN_TRAILING_STREAK=10).
        val page1 = knownList.take(55) + listOf(ch("c145_5", 145.5f)) + knownList.subList(55, 59)
        val page2 = knownList.subList(59, 119)
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 201,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 200f,
        )
        val eval1 = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.CONTINUE_INCREMENTAL, eval1.decision)
        assertEquals(DecisionReason.INSUFFICIENT_KNOWN_STREAK, eval1.reason)

        val eval2 = session.evaluatePage(2, page2)
        assertEquals(IncrementalPageDecision.EARLY_EXIT, eval2.decision)
        assertEquals(DecisionReason.MATCHED_WATERMARK, eval2.reason)
    }

    @Test
    fun `multi-page head burst continues cleanly to page 2 and early-exits once reconciled`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val new70 = (270 downTo 201).map { n -> ch("c$n", n.toFloat()) }
        val page1 = new70.take(60)
        val page2 = new70.drop(60) + knownList.take(50)
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 270,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 270f,
        )
        val eval1 = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.CONTINUE_INCREMENTAL, eval1.decision)
        assertEquals(DecisionReason.HEAD_BURST_CONTINUES, eval1.reason)

        val eval2 = session.evaluatePage(2, page2)
        assertEquals(IncrementalPageDecision.EARLY_EXIT, eval2.decision)
        assertEquals(DecisionReason.MATCHED_WATERMARK, eval2.reason)
        assertEquals(70, session.discoveredNewUrlCount)
    }

    @Test
    fun `duplicate new url shifted across page boundary does not overcount discovered chapters`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val new60 = (260 downTo 201).map { n -> ch("c$n", n.toFloat()) }
        // Posun během stránkování: c201 se objeví na konci str. 1 i na začátku str. 2;
        // celkem je na serveru 261 (ještě 1 backfill hluboko v archivu!).
        val page1 = new60
        val page2 = listOf(ch("c201", 201f)) + knownList.take(59)
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 261,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 260f,
        )
        assertEquals(IncrementalPageDecision.CONTINUE_INCREMENTAL, session.evaluatePage(1, page1).decision)
        val eval2 = session.evaluatePage(2, page2)
        // Kdyby se duplicitní c201 spočítala dvakrát (61), mylně by sedělo 200+61==261!
        assertEquals(60, session.discoveredNewUrlCount)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval2.decision)
        assertEquals(DecisionReason.REMOTE_TOTAL_EXCEEDS_DISCOVERED, eval2.reason)
    }

    @Test
    fun `cancelled chapter decreasing remote total escalates to full scan`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val page1 = knownList.take(60)
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 199,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 200f,
        )
        val eval = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval.decision)
        assertEquals(DecisionReason.REMOTE_TOTAL_DECREASED, eval.reason)
    }

    @Test
    fun `cancelled head chapter escalates via HEAD_CHAPTER_DROPPED even without remote total`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val page1 = knownList.drop(1).take(60) // Ch. 200 zmizela -> vrchol je 199
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = null, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = null,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 199f,
        )
        val eval = session.evaluatePage(1, page1)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval.decision)
        assertEquals(DecisionReason.HEAD_CHAPTER_DROPPED, eval.reason)
    }

    @Test
    fun `in-place renumbering escalates once and does not thrash once page1 fingerprint is recorded`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        // c198 byla na serveru in-place přečíslována z 198 na 198.5 (stejné HID/URL).
        val page1Renumbered = knownList.take(60).map { item ->
            if (item.chapterNumber == 198f) item.copy(chapterNumber = 198.5f) else item
        }
        val oldFp = ComicKIncrementalPolicy.computePage1Fingerprint(knownList.take(60))
        val newFp = ComicKIncrementalPolicy.computePage1Fingerprint(page1Renumbered)

        // 1. detekce: otisk se změnil -> eskalovat do full scanu.
        val firstSession = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = ChapterFeedWatermark(
                lastFullScanAt = t0 - oneDayMs,
                lastRemoteTotal = 200,
                lastRemoteTopChapter = 200f,
                lastRemotePage1Fingerprint = oldFp,
            ),
            observedRemoteTotal = 200,
            page1Fingerprint = newFp,
            page1TopChapter = 200f,
        )
        val firstEval = firstSession.evaluatePage(1, page1Renumbered)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, firstEval.decision)
        assertEquals(DecisionReason.RENUMBERING_DETECTED, firstEval.reason)

        // 2. běh po full scanu (DB řádek se destruktivně nemazal, ale watermark má nový otisk):
        // žádný nekonečný full-scan thrashing.
        val secondSession = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = ChapterFeedWatermark(
                lastFullScanAt = t0 - 1000L,
                lastRemoteTotal = 200,
                lastRemoteTopChapter = 200f,
                lastRemotePage1Fingerprint = newFp,
            ),
            observedRemoteTotal = 200,
            page1Fingerprint = newFp,
            page1TopChapter = 200f,
        )
        val secondEval = secondSession.evaluatePage(1, page1Renumbered)
        assertEquals(IncrementalPageDecision.EARLY_EXIT, secondEval.decision)
        assertEquals(DecisionReason.MATCHED_WATERMARK, secondEval.reason)
    }

    @Test
    fun `ascending page order triggers escalation instead of false early exit`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val ascendingPage1 = (1..60).map { n -> ch("c$n", n.toFloat()) }
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = 200, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = 200,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(ascendingPage1),
            page1TopChapter = 60f,
        )
        val eval = session.evaluatePage(1, ascendingPage1)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval.decision)
        assertEquals(DecisionReason.ORDER_ASCENDING, eval.reason)
    }

    @Test
    fun `cross-page ascending jump escalates to full scan`() {
        val knownList = (200 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        // Stránka 1 má jen nové kapitoly 200 (všechny stejné číslo), stránka 2 nečekaně vyskočí na 205.
        val page1 = (1..60).map { i -> ch("n200_$i", 200f) }
        val page2 = (1..60).map { i -> ch("n205_$i", 205f) }
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = null, lastRemoteTopChapter = 200f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = null,
            page1Fingerprint = ComicKIncrementalPolicy.computePage1Fingerprint(page1),
            page1TopChapter = 200f,
        )
        assertEquals(IncrementalPageDecision.CONTINUE_INCREMENTAL, session.evaluatePage(1, page1).decision)
        val eval2 = session.evaluatePage(2, page2)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval2.decision)
        assertEquals(DecisionReason.ORDER_ASCENDING, eval2.reason)
    }

    @Test
    fun `exceeding maxIncrementalPages escalates to parallel full scan`() {
        val knownList = (50 downTo 1).map { n -> ch("c$n", n.toFloat()) }
        val wm = ChapterFeedWatermark(lastFullScanAt = t0 - oneDayMs, lastRemoteTotal = null, lastRemoteTopChapter = 50f)
        val session = IncrementalSessionState(
            knownChaptersByUrl = knownMap(*knownList.toTypedArray()),
            watermark = wm,
            observedRemoteTotal = null,
            page1Fingerprint = "fp",
            page1TopChapter = 400f,
            maxIncrementalPages = 2,
        )
        val p1 = (400 downTo 341).map { n -> ch("new$n", n.toFloat()) }
        val p2 = (340 downTo 281).map { n -> ch("new$n", n.toFloat()) }
        assertEquals(IncrementalPageDecision.CONTINUE_INCREMENTAL, session.evaluatePage(1, p1).decision)
        val eval2 = session.evaluatePage(2, p2)
        assertEquals(IncrementalPageDecision.ESCALATE_FULL_SCAN, eval2.decision)
        assertEquals(DecisionReason.MAX_INCREMENTAL_PAGES_EXCEEDED, eval2.reason)
    }
}
