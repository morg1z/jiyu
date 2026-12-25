package com.haise.jiyu.source

import com.haise.jiyu.source.LiveSourceHarness.checkPageOrderMonotonicity
import com.haise.jiyu.source.LiveSourceHarness.checkSearchRelevance
import com.haise.jiyu.source.LiveSourceHarness.strippedLikeProduction
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections

/**
 * Kontraktní regresní test (SRC-16): ověřuje, že všechny zdroje registrované v [SourceManager]
 * pracují totožně s plnými objekty i se zjednodušenými vstupy, jaké jim ve skutečnosti posílá
 * `MangaRepository` (`getChapterPages` předává `SChapter` s `name=""`, `chapterNumber=0f`,
 * `dateUpload=0L`; refresh knihovny předává `SManga` bez detailních polí).
 *
 * Zabraňuje tichému návratu regresí třídy SRC-01 (TeamShadowi), kde zdrojové unit testy
 * procházely jen proto, že test krmil `getPageList` výstupem z `getChapterList`.
 */
class SourceProductionInputContractTest {

    private data class RecordedCall(
        val method: String,
        val url: String,
        val body: String,
    ) : Comparable<RecordedCall> {
        override fun compareTo(other: RecordedCall): Int =
            compareValuesBy(this, other, RecordedCall::method, RecordedCall::url, RecordedCall::body)
    }

    /**
     * `fetchPagesBatched` spouští stránky 1..4 paralelně a chyba na stránce 1 zruší rozběhnuté
     * sourozence; podle plánovače tak některý běh stihne zalogovat stránky 1..3 a jiný 1..4.
     * První (seřazený) požadavek (`page=1`) se musí shodovat bajtově a množina URL šablon bez
     * čísla spekulativní stránky musí být shodná.
     */
    private fun callsMatch(a: List<RecordedCall>, b: List<RecordedCall>): Boolean {
        if (a == b) return true
        if (a.firstOrNull() != b.firstOrNull()) return false
        return a.normalizeParallelPages() == b.normalizeParallelPages()
    }

    private fun List<RecordedCall>.normalizeParallelPages(): Set<RecordedCall> =
        map { call ->
            call.copy(
                url = call.url
                    .replace(Regex("""([?&]page=)\d+"""), "$1<N>")
                    .replace(Regex("""(/page/)\d+"""), "$1<N>"),
            )
        }.toSet()

    private val recordedCalls = Collections.synchronizedList(mutableListOf<RecordedCall>())

    private val recordingClient: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val bodyStr = req.body?.let { b ->
                val buf = Buffer()
                b.writeTo(buf)
                buf.readUtf8()
            }.orEmpty()
            recordedCalls += RecordedCall(req.method, req.url.toString(), bodyStr)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody())
                .build()
        })
        .build()

    private val chapterUrlOverrides = mapOf(
        "batcave" to "123/456/testhash",
        "naver" to "/webtoon/detail?titleId=12345&no=1",
        "readfreecomicsonline" to "/test-comic/",
        "hachirumi" to "/read/manga/test-slug/1/",
        "dankemoe" to "test-slug|ch1|group1",
        "ezmanga" to "/series/test-slug/chapter-1",
        "yaoimangaonline" to "test-slug|1",
        "hentaipaw" to "/articles/12345",
        "asmhentai" to "100|12345|3",
    )

    private val mangaUrlOverrides = mapOf(
        "comicbookplus" to "/?cid=12345",
        "naver" to "/webtoon/list?titleId=12345",
        "novelbuddy" to "/novel/test-slug::12345",
        "skythewood" to "https://example.test/feeds/posts/default/-/Test?alt=json",
        "readfreecomicsonline" to "/test-comic/",
    )

    @Test
    fun `every registered source getPageList issues identical HTTP calls for full and production-stripped SChapter`() = runBlocking {
        val sources = LiveSourceHarness.buildAllRegisteredSources(recordingClient).map { it.source }
        val mismatches = mutableListOf<String>()

        for (source in sources) {
            val chapterUrl = chapterUrlOverrides[source.id]
                ?: "https://example.test/manga/12345-test-title/chapter-42/"
            val fullChapter = SChapter(
                sourceId = source.id,
                mangaUrl = "https://example.test/manga/12345-test-title/",
                url = chapterUrl,
                name = "Chapter 42: Rich Title",
                chapterNumber = 42f,
                dateUpload = 1_700_000_000_000L,
                scanlationGroup = "TestGroup",
                volume = "5",
                groups = listOf(SGroup("TestGroup")),
            )
            val strippedChapter = fullChapter.strippedLikeProduction()

            // Jednorázový warmup (např. MangaPlus register / GlobalComix session token).
            runCatching { source.getPageList(strippedChapter) }

            recordedCalls.clear()
            val fullResult = runCatching { source.getPageList(fullChapter) }
            val fullCalls = recordedCalls.sorted()

            recordedCalls.clear()
            val strippedResult = runCatching { source.getPageList(strippedChapter) }
            val strippedCalls = recordedCalls.sorted()

            if (!callsMatch(fullCalls, strippedCalls)) {
                mismatches += "${source.id}: HTTP calls diverged (full=$fullCalls vs stripped=$strippedCalls)"
            } else if (fullResult.isSuccess != strippedResult.isSuccess ||
                (fullResult.isSuccess && fullResult.getOrNull() != strippedResult.getOrNull())
            ) {
                mismatches += "${source.id}: return value diverged (full=$fullResult vs stripped=$strippedResult)"
            }
        }

        assertTrue(
            "Sources depend on SChapter metadata stripped by MangaRepository.getChapterPages:\n${mismatches.joinToString("\n")}",
            mismatches.isEmpty(),
        )
    }

    @Test
    fun `every registered source getChapterList and getMangaDetails issue identical HTTP calls for full and production-stripped SManga`() = runBlocking {
        val sources = LiveSourceHarness.buildAllRegisteredSources(recordingClient).map { it.source }
        val mismatches = mutableListOf<String>()

        for (source in sources) {
            val mangaUrl = mangaUrlOverrides[source.id]
                ?: "https://example.test/manga/12345-test-title/"
            val fullManga = SManga(
                sourceId = source.id,
                url = mangaUrl,
                title = "Test Manga Title",
                coverUrl = null,
                description = "Full synopsis from catalog",
                status = "Ongoing",
                author = "Author Name",
                artist = "Artist Name",
                genres = listOf("Action", "Fantasy"),
                year = 2024,
                contentType = source.contentType,
                demographic = "Shounen",
                alternateTitles = listOf("Alt Title"),
                countryOfOrigin = "jp",
                lastChapter = 42f,
            )
            val strippedManga = fullManga.strippedLikeProduction()

            // Jednorázový warmup pro lazy registrace / tokeny zdroje.
            runCatching { source.getChapterList(strippedManga) }

            recordedCalls.clear()
            runCatching { source.getChapterList(fullManga) }
            val fullChapterCalls = recordedCalls.sorted()

            recordedCalls.clear()
            runCatching { source.getChapterList(strippedManga) }
            val strippedChapterCalls = recordedCalls.sorted()

            if (!callsMatch(fullChapterCalls, strippedChapterCalls)) {
                mismatches += "${source.id}.getChapterList: HTTP calls diverged (full=$fullChapterCalls vs stripped=$strippedChapterCalls)"
            }

            recordedCalls.clear()
            runCatching { source.getMangaDetails(fullManga) }
            val fullDetailCalls = recordedCalls.sorted()

            recordedCalls.clear()
            runCatching { source.getMangaDetails(strippedManga) }
            val strippedDetailCalls = recordedCalls.sorted()

            if (!callsMatch(fullDetailCalls, strippedDetailCalls)) {
                mismatches += "${source.id}.getMangaDetails: HTTP calls diverged (full=$fullDetailCalls vs stripped=$strippedDetailCalls)"
            }
        }

        assertTrue(
            "Sources depend on SManga metadata not guaranteed by repository refresh:\n${mismatches.joinToString("\n")}",
            mismatches.isEmpty(),
        )
    }

    @Test
    fun `no MangaSource getPageList reads SChapter fields stripped in production`() {
        val sourceRoot = locateSourceDir()
        val forbiddenFieldRegex = Regex("""\b([a-zA-Z_][a-zA-Z0-9_]*)\.(name|chapterNumber|dateUpload|scanlationGroup|volume|groups)\b""")
        val methodSigRegex = Regex("""override\s+suspend\s+fun\s+getPageList\s*\(\s*([a-zA-Z_][a-zA-Z0-9_]*)\s*:\s*SChapter\s*\)[^{]*\{""")
        val violations = mutableListOf<String>()
        var checkedMethods = 0

        sourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val stripped = stripKotlinComments(file.readText())
                for (match in methodSigRegex.findAll(stripped)) {
                    checkedMethods++
                    val paramName = match.groupValues[1]
                    val body = extractBraceBlock(stripped, match.range.last) ?: continue
                    for (fieldHit in forbiddenFieldRegex.findAll(body)) {
                        if (fieldHit.groupValues[1] == paramName) {
                            val rel = file.relativeTo(sourceRoot).path
                            violations += "$rel: getPageList reads $paramName.${fieldHit.groupValues[2]}"
                        }
                    }
                }
            }

        assertTrue("Expected >= 100 getPageList implementations scanned, found $checkedMethods", checkedMethods >= 100)
        assertTrue(
            "MangaRepository.getChapterPages strips SChapter metadata (name=\"\", chapterNumber=0f, dateUpload=0L). " +
                "These getPageList methods must derive identifiers from chapter.url / chapter.mangaUrl instead:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `LiveSourceHarness page ordering and search relevance helpers detect regressions`() {
        // Monotonní číselné stránky procházejí bez varování.
        assertNull(
            checkPageOrderMonotonicity(
                (1..12).map { "https://cdn.example/ch1/${"%02d".format(it)}.webp" },
            ),
        )
        // Lexikograficky seřazené stránky (1, 10, 11, 2) musí být odhaleny.
        val orderIssue = checkPageOrderMonotonicity(
            listOf("1", "10", "11", "2", "3").map { "https://cdn.example/ch1/page_$it.jpg" },
        )
        assertNotNull(orderIssue)
        assertTrue("Unexpected message: $orderIssue", orderIssue!!.contains("pořadí"))

        // Duplicitní URL stránek musí být odhaleny.
        val dupIssue = checkPageOrderMonotonicity(
            listOf("https://cdn.example/a.jpg", "https://cdn.example/b.jpg", "https://cdn.example/a.jpg"),
        )
        assertNotNull(dupIssue)
        assertTrue("Unexpected message: $dupIssue", dupIssue!!.contains("duplicitní"))

        // Náhodné hash názvy souborů nesmí hlásit falešnou chybu pořadí.
        assertNull(
            checkPageOrderMonotonicity(
                listOf(
                    "https://cdn.example/img/f9a82b1c.jpg",
                    "https://cdn.example/img/01d3e4a9.jpg",
                    "https://cdn.example/img/b7c42001.jpg",
                    "https://cdn.example/img/44ef9812.jpg",
                ),
            ),
        )

        // Hledání, které jen zopakuje populární katalog bez shody v názvu, musí být zachyceno.
        val popular = (1..5).map { i ->
            SManga("s", "/manga/$i", "Popular Title $i", null)
        }
        val popularUrls = popular.map { it.url }.toSet()
        assertNotNull(checkSearchRelevance(popular, "sololeveling", popularUrls))

        // Relevantní hledání s výskytem tokenu projde.
        val relevant = listOf(SManga("s", "/manga/1", "Solo Leveling", null))
        assertNull(checkSearchRelevance(relevant, "Solo Leveling", popularUrls))
    }

    private fun locateSourceDir(): File {
        val candidates = listOf(
            File("src/main/kotlin/com/haise/jiyu/source"),
            File("app/src/main/kotlin/com/haise/jiyu/source"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate source dir from ${File(".").absolutePath}")
    }

    private fun stripKotlinComments(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        var inString = false
        var inRawString = false
        while (i < src.length) {
            val ch = src[i]
            if (inRawString) {
                if (src.startsWith("\"\"\"", i)) {
                    inRawString = false
                    out.append("\"\"\"")
                    i += 3
                } else {
                    out.append(ch)
                    i++
                }
            } else if (inString) {
                out.append(ch)
                if (ch == '\\' && i + 1 < src.length) {
                    out.append(src[i + 1])
                    i += 2
                } else {
                    if (ch == '"') inString = false
                    i++
                }
            } else {
                when {
                    src.startsWith("//", i) -> {
                        while (i < src.length && src[i] != '\n') i++
                    }
                    src.startsWith("/*", i) -> {
                        val end = src.indexOf("*/", i + 2)
                        i = if (end == -1) src.length else end + 2
                    }
                    src.startsWith("\"\"\"", i) -> {
                        inRawString = true
                        out.append("\"\"\"")
                        i += 3
                    }
                    ch == '"' -> {
                        inString = true
                        out.append(ch)
                        i++
                    }
                    else -> {
                        out.append(ch)
                        i++
                    }
                }
            }
        }
        return out.toString()
    }

    private fun extractBraceBlock(src: String, openBraceIdx: Int): String? {
        var depth = 0
        for (i in openBraceIdx until src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(openBraceIdx, i + 1)
                }
            }
        }
        return null
    }
}
