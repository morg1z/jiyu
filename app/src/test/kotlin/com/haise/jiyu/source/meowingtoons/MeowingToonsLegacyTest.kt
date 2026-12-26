package com.haise.jiyu.source.meowingtoons

import com.haise.jiyu.source.MangaFilter
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Legacy generace meowing sablony (nyanukafe.com) - `/library/` katalog,
 * `/series/{hash}/` detail s chapter linky primo v HTML. Fixtures jsou orezane
 * rezy z live HTML (2026-12-13), strukturu zachovavaji.
 */
class MeowingToonsLegacyTest {

    private fun clientWith(vararg routes: Pair<String, String>): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                val body = routes.firstOrNull { url.startsWith(it.first) }?.second
                    ?: return@addInterceptor Response.Builder()
                        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(404)
                        .message("nf").body("".toResponseBody(null)).build()
                Response.Builder()
                    .request(chain.request()).protocol(Protocol.HTTP_1_1).code(200)
                    .message("ok").body(body.toResponseBody(null)).build()
            }
            .build()
    }

    private fun source(client: OkHttpClient) =
        MeowingToonsSource("nyanukafe", "Nyanu Kafe", "https://nyanukafe.com", client, null, supportsSort = true)

    // --- fixtures (orezane rezy live HTML, struktura zachovana) ---

    private val legacyLibrary = """
        <html><body>
        <a href="/series/647bb433b83/" alt="Who Killed the Hero?" title="Who Killed the Hero?"
            class="relative overflow-hidden w-full h-full">
            <div style="background-image:url('https://wsrv.nl/?url=cdn.meowing.org/uploads/abc.avif&w=250')">x</div>
        </a>
        <a href="/series/63f559b92c0/" alt="Second Title" title="Second Title"
            class="relative overflow-hidden w-full h-full">
            <div style="background-image:url('https://wsrv.nl/?url=cdn.meowing.org/uploads/def.avif&w=250')">x</div>
        </a>
        </body></html>
    """.trimIndent()

    private val legacyDetail = """
        <html><body>
        <h1>Who Killed the Hero?</h1>
        <div id="expand_content"><p style="white-space: pre-line">Popis serie zde.</p></div>
        <a href="/series/?genre=drama" title="Drama" class="flex">Drama</a>
        <a href="/series/?genre=fantasy" title="Fantasy" class="flex">Fantasy</a>
        <a class="group" href="/chapter/647bb433b83-6624b1b7a3c/" alt="Chapter 5 - Fragment 1" title="Chapter 5 - Fragment 1">x</a>
        <a class="group" href="/chapter/647bb433b83-661ec98fb17/" alt="Chapter 4 - Fragment 2" title="Chapter 4 - Fragment 2">x</a>
        <a class="group" href="/chapter/647bb433b83-661ec98fb16/" alt="Chapter 4 - Fragment 1" title="Chapter 4 - Fragment 1">x</a>
        </body></html>
    """.trimIndent()

    private val legacyChapterPage = """
        <html><body>
        <img uid="661ec2aae75" class="page">
        <img uid="6624b3b5306" class="page">
        </body></html>
    """.trimIndent()

    private fun routes() = listOf(
        "https://nyanukafe.com/recently-updated" to "<html><body>csr shell bez karet</body></html>",
        "https://nyanukafe.com/library/" to legacyLibrary,
        "https://nyanukafe.com/series/647bb433b83/" to legacyDetail,
        "https://nyanukafe.com/chapter/647bb433b83-6624b1b7a3c/" to legacyChapterPage,
    )

    @Test
    fun `legacy listing parsuje series karty z library`() = runBlocking {
        val src = source(clientWith(*routes().toTypedArray()))
        val items = src.getPopular(1, MangaFilter())
        assertEquals(2, items.size)
        assertEquals("Who Killed the Hero?", items[0].title)
        assertTrue(items[0].url.endsWith("/series/647bb433b83/"))
        assertTrue("cover z background-image: ${items[0].coverUrl}",
            items[0].coverUrl?.contains("cdn.meowing.org") == true)
    }

    @Test
    fun `legacy listing nema strankovani - page 2 je prazdna`() = runBlocking {
        val src = source(clientWith(*routes().toTypedArray()))
        assertTrue(src.getPopular(2, MangaFilter()).isEmpty())
    }

    @Test
    fun `legacy search filtruje katalog klientsky`() = runBlocking {
        val src = source(clientWith(*routes().toTypedArray()))
        val items = src.search("hero", 1, MangaFilter())
        assertEquals(1, items.size)
        assertEquals("Who Killed the Hero?", items[0].title)
    }

    @Test
    fun `legacy detail parsuje description a genres`() = runBlocking {
        val src = source(clientWith(*routes().toTypedArray()))
        val items = src.getPopular(1, MangaFilter())
        val detail = src.getMangaDetails(items[0])
        assertEquals("Popis serie zde.", detail.description)
        assertTrue("genres: ${detail.genres}", detail.genres.containsAll(listOf("Drama", "Fantasy")))
    }

    @Test
    fun `legacy kapitoly parsuji linky primo z detailu - desc razeni`() = runBlocking {
        val src = source(clientWith(*routes().toTypedArray()))
        val items = src.getPopular(1, MangaFilter())
        val chapters = src.getChapterList(items[0])
        assertEquals(3, chapters.size)
        assertEquals(5f, chapters[0].chapterNumber)
        assertTrue(chapters[0].url.contains("/chapter/647bb433b83-6624b1b7a3c"))
        // desc razeni - nejnovejsi prvni
        assertTrue(chapters[0].chapterNumber >= chapters[1].chapterNumber)
    }

    @Test
    fun `legacy stranky se skladaji z uid na meowing cdn`() = runBlocking {
        val src = source(clientWith(*routes().toTypedArray()))
        val items = src.getPopular(1, MangaFilter())
        val chapters = src.getChapterList(items[0])
        val pages = src.getPageList(chapters[0])
        assertEquals(2, pages.size)
        assertEquals("https://cdn.meowing.org/uploads/661ec2aae75", pages[0].imageUrl)
    }
}
