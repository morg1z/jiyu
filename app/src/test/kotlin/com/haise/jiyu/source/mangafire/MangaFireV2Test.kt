package com.haise.jiyu.source.mangafire

import com.haise.jiyu.di.hotlinkRefererSuffixes
import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SChapter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class MangaFireV2Test {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // ─── VRF signing & canonical string vectors (ověřeno proti polyfill.js VM) ──

    @Test
    fun `sign produces exact golden vrf tokens matching polyfill JS VM`() {
        // 1798021200_000 ms = 2996702 * 600_000 ms -> base36 bucket "1s89q"
        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS })
        assertEquals("1s89q", signer.currentBucket())

        // 1) Bez query
        val titlesSigned = signer.sign("https://mangafire.to/api/v2/titles".toHttpUrl())
        assertEquals("kd0.1s89q.cAWtzAGGZCkiMvUk", titlesSigned.queryParameter("vrf"))
        assertEquals("vrf=kd0.1s89q.cAWtzAGGZCkiMvUk", titlesSigned.encodedQuery)

        // 2) Filter options
        val filterSigned = signer.sign("https://mangafire.to/api/v2/filter-options".toHttpUrl())
        assertEquals("kd0.1s89q.XZZVb2DGi2lHL6G_", filterSigned.queryParameter("vrf"))

        // 3) Query parametry zachovány v přesném pořadí (bez třídění a bez [] -> [0])
        val arrayQueryUrl = "https://mangafire.to/api/v2/titles?b=2&a=1&genres%5B%5D=10&genres%5B%5D=20".toHttpUrl()
        assertEquals(
            "1s89q\n/api/v2/titles?b=2&a=1&genres%5B%5D=10&genres%5B%5D=20",
            signer.canonicalString(arrayQueryUrl, "1s89q"),
        )
        val arraySigned = signer.sign(arrayQueryUrl)
        assertEquals("kd0.1s89q.b2r5eCrRbXJAKCv8", arraySigned.queryParameter("vrf"))
        assertEquals(
            "b=2&a=1&genres%5B%5D=10&genres%5B%5D=20&vrf=kd0.1s89q.b2r5eCrRbXJAKCv8",
            arraySigned.encodedQuery,
        )

        // 4) Percent-encoded cesta se pro HMAC dekóduje, na drátě zůstane kódovaná
        val encodedPathUrl = "https://mangafire.to/api/v2/titles/abc%20def".toHttpUrl()
        assertEquals("1s89q\n/api/v2/titles/abc def", signer.canonicalString(encodedPathUrl, "1s89q"))
        val encodedPathSigned = signer.sign(encodedPathUrl)
        assertEquals("kd0.1s89q.tTG6DZD7Ef2lWuR-", encodedPathSigned.queryParameter("vrf"))
        assertEquals("/api/v2/titles/abc%20def", encodedPathSigned.encodedPath)
    }

    @Test
    fun `decodePathPercentOnly preserves literal plus and handles UTF-8 and malformed escapes`() {
        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS })

        // '+' se NESMÍ přepsat na mezeru (rozdíl oproti java.net.URLDecoder)
        assertEquals("/api/v2/titles/a+b c+d", signer.decodePathPercentOnly("/api/v2/titles/a+b%20c+d"))
        // Vícebajtové UTF-8
        assertEquals("/api/v2/titles/ワン", signer.decodePathPercentOnly("/api/v2/titles/%E3%83%AF%E3%83%B3"))
        // Poškozená percent-sekvence -> bezpečný fallback na surový řetězec (jako JS decodeURIComponent)
        assertEquals("/api/v2/titles/%E0%A4%A", signer.decodePathPercentOnly("/api/v2/titles/%E0%A4%A"))
        assertEquals("/api/v2/titles/100%zz", signer.decodePathPercentOnly("/api/v2/titles/100%zz"))
        assertEquals("/api/v2/titles/trunc%", signer.decodePathPercentOnly("/api/v2/titles/trunc%"))
    }

    @Test
    fun `sign strips url fragment and leaves non-v2 urls untouched`() {
        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS })

        val withFrag = signer.sign("https://mangafire.to/api/v2/titles#section".toHttpUrl())
        assertNull(withFrag.fragment)
        assertEquals("kd0.1s89q.cAWtzAGGZCkiMvUk", withFrag.queryParameter("vrf"))

        val nonApi = "https://mangafire.to/title/dkw-one-piece".toHttpUrl()
        assertEquals(nonApi, signer.sign(nonApi))

        val v1Api = "https://mangafire.to/api/titles?page=1".toHttpUrl()
        assertEquals(v1Api, signer.sign(v1Api))
    }

    @Test
    fun `clock offset shifts bucket and updates from RFC 1123 Date header`() {
        val behindMs = FIXED_EPOCH_MS - 3600_000L // o hodinu pozadu -> bucket 1s89k
        val signer = MangaFireVrfSigner(nowMillis = { behindMs })
        assertEquals("1s89k", signer.currentBucket())

        // Server hlásí 2026-12-23 10:20:00 GMT == 1798021200s -> posun +3600s -> bucket 1s89q
        assertTrue(signer.updateClockOffsetFromDateHeader("Wed, 23 Dec 2026 10:20:00 GMT"))
        assertEquals(3600.0, signer.clockOffsetSeconds, 0.01)
        assertEquals("1s89q", signer.currentBucket())

        val signed = signer.sign("https://mangafire.to/api/v2/filter-options".toHttpUrl())
        assertEquals("kd0.1s89q.XZZVb2DGi2lHL6G_", signed.queryParameter("vrf"))

        assertFalse(signer.updateClockOffsetFromDateHeader("not-a-date"))
        assertFalse(signer.updateClockOffsetFromDateHeader(null))
    }

    // ─── AES-256-GCM + raw DEFLATE roundtrip ─────────────────────────────────

    @Test
    fun `decryptResponse roundtrips AES-256-GCM plus raw deflate JSON payload`() {
        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS })
        val expectedJson = """{"data":{"id":"dkw","title":"One Piece (ワンピース)","note":"Česká diakritika ěščřžýáíé"}}"""
        val encrypted = encryptV2Payload(expectedJson)

        val decoded = signer.decodeResponse(encrypted, "1")
        assertEquals(expectedJson, decoded)

        // Bez X-Enc hlavičky se vrací prosté UTF-8, prázdné tělo -> ""
        assertEquals(expectedJson, signer.decodeResponse(expectedJson.toByteArray(Charsets.UTF_8), null))
        assertEquals("", signer.decodeResponse(ByteArray(0), null))
    }

    @Test
    fun `decryptResponse rejects truncated or tampered ciphertext`() {
        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS })

        try {
            signer.decryptResponse(ByteArray(12))
            fail("Expected IOException for truncated body")
        } catch (_: IOException) {
            // očekáváno
        }

        val tampered = encryptV2Payload("""{"ok":true}""").also { it[it.lastIndex] = (it.last().toInt() xor 0xFF).toByte() }
        try {
            signer.decryptResponse(tampered)
            fail("Expected IOException for tampered GCM tag")
        } catch (_: IOException) {
            // očekáváno
        }
    }

    // ─── MockWebServer end-to-end testy MangaFireSource v2 ───────────────────

    @Test
    fun `encrypted v2 flow parses filter-options, listing, detail, paginated chapters and pages`() = runTest {
        val seenRequests = mutableListOf<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                seenRequests += request
                val url = request.requestUrl!!
                assertNotNull("Každý v2 GET musí nést vrf token", url.queryParameter("vrf"))
                assertTrue(url.queryParameter("vrf")!!.startsWith("kd0.1s89q."))

                return when (url.encodedPath) {
                    "/api/v2/filter-options" -> encryptedResponse(FILTER_OPTIONS_JSON)
                    "/api/v2/titles" -> encryptedResponse(TITLES_JSON)
                    "/api/v2/titles/dkw" -> encryptedResponse(TITLE_DETAIL_JSON)
                    "/api/v2/titles/dkw/chapters" -> when (url.queryParameter("page")) {
                        "1" -> encryptedResponse(CHAPTERS_PAGE_1_JSON)
                        "2" -> encryptedResponse(CHAPTERS_PAGE_2_JSON)
                        else -> MockResponse().setResponseCode(404)
                    }
                    "/api/v2/chapters/1k9orqn" -> encryptedResponse(CHAPTER_PAGES_JSON)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()

        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS })
        val source = MangaFireSource(redirectingClient(server), signer)

        // 1) Filter options (+ cache při druhém volání)
        val tags = source.getAvailableTags()
        assertEquals(2, tags.size)
        assertEquals("1", tags[0].id)
        assertEquals("Action", tags[0].label)
        assertEquals("78", tags[1].id)
        assertEquals(tags, source.getAvailableTags())
        assertEquals(1, seenRequests.count { it.requestUrl?.encodedPath == "/api/v2/filter-options" })

        // 2) Výchozí popular feed (sort=hot, content_ratings[]=safe&suggestive)
        val popular = source.getPopular(1)
        assertEquals(1, popular.size)
        val manga = popular[0]
        assertEquals("One Piece", manga.title)
        assertEquals("/title/dkw-one-piece", manga.url)
        assertEquals("https://s.mfcdn.nl/images/poster/op.webp", manga.coverUrl)
        assertEquals("Vychází", manga.status)
        assertEquals(1997, manga.year)
        assertEquals(2, manga.rank)
        assertEquals(9.68, manga.rating!!, 0.001)
        assertEquals(1202f, manga.lastChapter)

        val popReqUrl = seenRequests.last { it.requestUrl?.encodedPath == "/api/v2/titles" }.requestUrl!!
        assertEquals("hot", popReqUrl.queryParameter("sort"))
        assertEquals(listOf("safe", "suggestive"), popReqUrl.queryParameterValues("content_ratings[]"))

        // 3) Detail titulu (synopsis_html, genres[].name, authors[].name, artists[].name)
        val detail = source.getMangaDetails(manga)
        assertEquals("Gol D. Roger is the Pirate King.", detail.description)
        assertEquals(listOf("Action", "Adventure"), detail.genres)
        assertEquals("Oda Eiichirou", detail.author)
        assertEquals("Oda Eiichirou", detail.artist)
        assertEquals("Shounen", detail.demographic)
        assertEquals(70125, detail.followCount)
        assertEquals(9.7, detail.rating!!, 0.001)
        assertEquals(listOf("ワンピース"), detail.alternateTitles)

        // 4) Stránkovaný seznam kapitol (page 1 + page 2, string ID, created_at, type)
        val chapters = source.getChapterList(detail)
        assertEquals(2, chapters.size)
        assertEquals("1k9orqn", chapters[0].url)
        assertEquals(1202f, chapters[0].chapterNumber)
        assertEquals("I Want To Live", chapters[0].name)
        assertEquals("Official", chapters[0].scanlationGroup)
        assertEquals("117", chapters[0].volume)
        assertEquals("en", chapters[0].language)
        assertEquals(1797802216_000L, chapters[0].dateUpload)

        assertEquals("4nror0j", chapters[1].url)
        assertEquals(1201f, chapters[1].chapterNumber)
        assertEquals("Chapter 1201", chapters[1].name)
        assertEquals("Unofficial", chapters[1].scanlationGroup)

        val chapReqUrl = seenRequests.first { it.requestUrl?.encodedPath == "/api/v2/titles/dkw/chapters" }.requestUrl!!
        assertEquals("en", chapReqUrl.queryParameter("language"))
        assertEquals("desc", chapReqUrl.queryParameter("order"))
        assertEquals("200", chapReqUrl.queryParameter("limit"))
        assertEquals("1", chapReqUrl.queryParameter("with_total"))

        // 5) Stránky kapitoly (data.pages.items[])
        val pages = source.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals(0, pages[0].index)
        assertEquals("https://k99.mfcdn1.xyz/mf/hash1/h/p.jpg", pages[0].url)
        assertEquals(1, pages[1].index)
        assertEquals("https://k99.mfcdn1.xyz/mf/hash2/h/p.jpg", pages[1].imageUrl)
    }

    @Test
    fun `search and filtered getPopular send v2 order and filter query parameters`() = runTest {
        val captured = mutableListOf<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                captured += request
                return encryptedResponse(TITLES_JSON)
            }
        }
        server.start()

        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS })
        val source = MangaFireSource(redirectingClient(server), signer)

        val filter = MangaFilter(
            status = "ongoing",
            year = 2024,
            sortBy = "rating",
            genres = listOf("1", "78"),
            excludeGenres = listOf("7"),
            comicTypes = listOf("manga", "manhwa"),
            demographic = listOf("268918"),
            minChapters = 50,
            sortAscending = true,
        )
        source.search("one piece", page = 2, filter = filter)

        val url = captured.single().requestUrl!!
        assertEquals("/api/v2/titles", url.encodedPath)
        assertEquals("one piece", url.queryParameter("keyword"))
        assertEquals("asc", url.queryParameter("order[score]"))
        assertEquals("2", url.queryParameter("page"))
        assertEquals(listOf("safe", "suggestive"), url.queryParameterValues("content_ratings[]"))
        assertEquals(listOf("1", "78"), url.queryParameterValues("genres_in[]"))
        assertEquals(listOf("7"), url.queryParameterValues("genres_ex[]"))
        assertEquals(listOf("releasing"), url.queryParameterValues("statuses[]"))
        assertEquals(listOf("manga", "manhwa"), url.queryParameterValues("types[]"))
        assertEquals(listOf("268918"), url.queryParameterValues("demographics[]"))
        assertEquals("2024", url.queryParameter("year_from"))
        assertEquals("2024", url.queryParameter("year_to"))
        assertEquals("50", url.queryParameter("min_chap"))
        assertEquals(1, url.queryParameterValues("vrf").size)
    }

    @Test
    fun `token_expired resyncs clock from Date header and retries once with clean single vrf`() = runTest {
        val attempts = AtomicInteger(0)
        val seenUrls = mutableListOf<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                seenUrls += url.toString()
                return if (attempts.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(403)
                        .addHeader("Date", "Wed, 23 Dec 2026 10:20:00 GMT")
                        .addHeader("Content-Type", "application/json")
                        .setBody("""{"message":"Token expired.","code":"token_expired"}""")
                } else {
                    encryptedResponse(FILTER_OPTIONS_JSON)
                }
            }
        }
        server.start()

        // Klient má hodiny o hodinu pozadu (bucket 1s89k), server je v bucketu 1s89q
        val signer = MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS - 3600_000L })
        val source = MangaFireSource(redirectingClient(server), signer)

        val tags = source.getAvailableTags()
        assertEquals(2, tags.size)
        assertEquals(2, attempts.get())
        assertEquals(3600.0, signer.clockOffsetSeconds, 0.01)

        val firstUrl = seenUrls[0].toHttpUrl()
        val retryUrl = seenUrls[1].toHttpUrl()
        assertTrue(firstUrl.queryParameter("vrf")!!.startsWith("kd0.1s89k."))
        assertEquals(listOf("kd0.1s89q.XZZVb2DGi2lHL6G_"), retryUrl.queryParameterValues("vrf"))
    }

    @Test
    fun `token_expired stops after single retry and key_retired does not retry when refresh is unavailable`() = runTest {
        val attempts = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                attempts.incrementAndGet()
                return MockResponse()
                    .setResponseCode(403)
                    .addHeader("Date", "Wed, 23 Dec 2026 10:20:00 GMT")
                    .setBody("""{"message":"Token expired.","code":"token_expired"}""")
            }
        }
        server.start()

        val source = MangaFireSource(
            redirectingClient(server),
            MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS }),
        )
        try {
            source.getAvailableTags()
            fail("Expected IOException after retry exhaustion")
        } catch (_: IOException) {
            assertEquals(2, attempts.get())
        }

        // key_retired bez dostupné sklížečky -> žádný druhý HTTP pokus
        attempts.set(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                attempts.incrementAndGet()
                return MockResponse()
                    .setResponseCode(403)
                    .setBody("""{"message":"This page is out of date. Reload it.","code":"key_retired"}""")
            }
        }
        try {
            source.getAvailableTags()
            fail("Expected IOException for key_retired")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("key_retired"))
            assertEquals(1, attempts.get())
        }
    }

    @Test
    fun `key_retired harvests rotated keys once and retries with the new kid`() = runTest {
        val attempts = AtomicInteger(0)
        val harvests = AtomicInteger(0)
        val seenVrf = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                attempts.incrementAndGet()
                seenVrf += request.requestUrl!!.queryParameter("vrf").orEmpty()
                return if (attempts.get() == 1) {
                    MockResponse()
                        .setResponseCode(403)
                        .setBody("""{"message":"This page is out of date. Reload it.","code":"key_retired"}""")
                } else {
                    encryptedResponse(FILTER_OPTIONS_JSON, REFRESHED_KEY_BUNDLE)
                }
            }
        }
        server.start()

        val harvester = object : MangaFireKeyHarvester {
            override suspend fun harvest(): MangaFireKeyMaterial {
                harvests.incrementAndGet()
                return REFRESHED_KEY_MATERIAL
            }
        }
        val source = MangaFireSource(
            redirectingClient(server),
            MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS }),
            harvester,
        )

        val tags = source.getAvailableTags()

        assertEquals(2, tags.size)
        assertEquals(2, attempts.get())
        assertEquals(1, harvests.get())
        assertTrue("první pokus používá retired kid", seenVrf[0].startsWith("kd0."))
        assertTrue("retry používá čerstvě sklizený kid", seenVrf[1].startsWith("kr1."))
    }

    @Test
    fun `concurrent key_retired responses share a single key harvest`() = runTest {
        val oldKeyRequestsArrived = CountDownLatch(2)
        val releaseOldKeyResponses = CountDownLatch(1)
        val harvests = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val vrf = request.requestUrl!!.queryParameter("vrf").orEmpty()
                if (vrf.startsWith("kd0.")) {
                    oldKeyRequestsArrived.countDown()
                    if (oldKeyRequestsArrived.count == 0L) releaseOldKeyResponses.countDown()
                    releaseOldKeyResponses.await(2, TimeUnit.SECONDS)
                    return MockResponse()
                        .setResponseCode(403)
                        .setBody("""{"message":"This page is out of date. Reload it.","code":"key_retired"}""")
                }
                return encryptedResponse(TITLES_JSON, REFRESHED_KEY_BUNDLE)
            }
        }
        server.start()

        val harvester = object : MangaFireKeyHarvester {
            override suspend fun harvest(): MangaFireKeyMaterial {
                harvests.incrementAndGet()
                // Dostatečně dlouhé okno, aby druhý retired request narazil na mutex.
                delay(100)
                return REFRESHED_KEY_MATERIAL
            }
        }
        val source = MangaFireSource(
            redirectingClient(server),
            MangaFireVrfSigner(nowMillis = { FIXED_EPOCH_MS }),
            harvester,
        )

        val first = async(start = CoroutineStart.UNDISPATCHED) { source.getPopular(1) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { source.getPopular(1) }
        val results = awaitAll(first, second)

        assertEquals(listOf(1, 1), results.map { it.size })
        assertEquals(0L, oldKeyRequestsArrived.count)
        assertEquals("souběžné retired odpovědi nesmí sklízet klíče opakovaně", 1, harvests.get())
    }

    @Test
    fun `key material converts hex keys into a valid signer bundle`() {
        val signer = MangaFireVrfSigner(REFRESHED_KEY_MATERIAL.toKeyBundle(), nowMillis = { FIXED_EPOCH_MS })
        assertEquals("kr1", signer.kid)
        assertEquals(REFRESHED_KEY_BUNDLE, REFRESHED_KEY_MATERIAL.toKeyBundle())
    }

    @Test
    fun `mfcdn1 xyz suffix maps to mangafire referer in hotlinkRefererSuffixes`() {
        val host = "k99.mfcdn1.xyz"
        val referer = hotlinkRefererSuffixes.entries
            .find { (suffix, _) -> host == suffix || host.endsWith(".$suffix") }
            ?.value
        assertEquals("https://mangafire.to/", referer)
    }

    // ─── Pomocné šifrování pro roundtrip a MockWebServer ─────────────────────

    private fun encryptedResponse(
        json: String,
        keyBundle: String = MangaFireVrfSigner.DEFAULT_KEY_BUNDLE,
    ): MockResponse {
        val bytes = encryptV2Payload(json, keyBundle)
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/octet-stream")
            .addHeader("X-Enc", "1")
            .setBody(Buffer().write(bytes))
    }

    private fun encryptV2Payload(
        plainJson: String,
        keyBundle: String = MangaFireVrfSigner.DEFAULT_KEY_BUNDLE,
    ): ByteArray {
        val raw = Base64.getUrlDecoder().decode(keyBundle.substringAfter('.'))
        val aesKey = SecretKeySpec(raw.copyOfRange(32, 64), "AES")
        val iv = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val deflated = deflateRaw(plainJson.toByteArray(Charsets.UTF_8))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, aesKey, GCMParameterSpec(128, iv))
        val ciphertext = cipher.doFinal(deflated)
        return iv + ciphertext
    }

    private fun deflateRaw(input: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ true)
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream(input.size)
            val buf = ByteArray(4096)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private companion object {
        // 2026-12-23T10:20:00Z -> 1798021200s -> bucket 2996702 -> "1s89q"
        private const val FIXED_EPOCH_MS = 1798021200_000L

        private val REFRESHED_KEY_MATERIAL = MangaFireKeyMaterial(
            prefix = "kr1",
            signHex = "01".repeat(32),
            dataHex = "02".repeat(32),
        )
        private val REFRESHED_KEY_BUNDLE = REFRESHED_KEY_MATERIAL.toKeyBundle()

        private val FILTER_OPTIONS_JSON = """
            {
              "data": {
                "genres": [
                  {"id": 1, "name": "Action"},
                  {"id": 78, "name": "Adventure"}
                ]
              }
            }
        """.trimIndent()

        private val TITLES_JSON = """
            {
              "data": [
                {
                  "id": "dkw",
                  "slug": "one-piece",
                  "url": "/title/dkw-one-piece",
                  "title": "One Piece",
                  "type": "manga",
                  "status": "releasing",
                  "content_rating": "safe",
                  "poster": {
                    "small": "https://s.mfcdn.nl/images/poster/op@100.webp",
                    "medium": "https://s.mfcdn.nl/images/poster/op@300.webp",
                    "large": "https://s.mfcdn.nl/images/poster/op.webp"
                  },
                  "latest_chapter": 1202,
                  "chapter_updated_at": 1797638406,
                  "year": 1997,
                  "rank": 2,
                  "rated_avg": 9.68
                }
              ],
              "meta": {"page": 1, "limit": 30, "has_more": true}
            }
        """.trimIndent()

        private val TITLE_DETAIL_JSON = """
            {
              "data": {
                "id": "dkw",
                "title": "One Piece",
                "type": "manga",
                "status": "releasing",
                "poster": {"large": "https://s.mfcdn.nl/images/poster/op.webp"},
                "synopsis_html": "Gol D. Roger is the <b>Pirate King</b>.",
                "rating": {"average": 9.7, "count": 1522},
                "follows": 70125,
                "year": 1997,
                "rank": 2,
                "latest_chapter": 1202,
                "alt_titles": ["One Piece", "ワンピース"],
                "genres": [{"id": 1, "name": "Action"}, {"id": 78, "name": "Adventure"}],
                "demographics": [{"id": 268918, "name": "Shounen"}],
                "authors": [{"id": 281134, "name": "Oda Eiichirou"}],
                "artists": [{"id": 289138, "name": "Oda Eiichirou"}]
              }
            }
        """.trimIndent()

        private val CHAPTERS_PAGE_1_JSON = """
            {
              "data": [
                {
                  "id": "1k9orqn",
                  "number": 1202,
                  "name": "I Want To Live",
                  "volume": 117,
                  "language": "en",
                  "type": "official",
                  "created_at": 1797802216
                }
              ],
              "meta": {"page": 1, "limit": 200, "has_more": true, "total": 2, "last_page": 2, "language": "en"}
            }
        """.trimIndent()

        private val CHAPTERS_PAGE_2_JSON = """
            {
              "data": [
                {
                  "id": "4nror0j",
                  "number": 1201,
                  "name": null,
                  "volume": null,
                  "language": "en",
                  "type": "unofficial",
                  "created_at": 1797526800
                }
              ],
              "meta": {"page": 2, "limit": 200, "has_more": false, "total": 2, "last_page": 2, "language": "en"}
            }
        """.trimIndent()

        private val CHAPTER_PAGES_JSON = """
            {
              "data": {
                "id": "1k9orqn",
                "pages": {
                  "items": [
                    {"url": "https://k99.mfcdn1.xyz/mf/hash1/h/p.jpg", "width": 784, "height": 1145},
                    {"url": "https://k99.mfcdn1.xyz/mf/hash2/h/p.jpg", "width": 784, "height": 1145}
                  ]
                }
              }
            }
        """.trimIndent()
    }
}
