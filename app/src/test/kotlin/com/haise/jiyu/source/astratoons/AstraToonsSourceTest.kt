package com.haise.jiyu.source.astratoons

import com.haise.jiyu.source.MangaFilter
import com.haise.jiyu.source.SManga
import com.haise.jiyu.source.redirectingClient
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AstraToonsSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var source: AstraToonsSource

    private val todosHtml = """
        <html><body>
        <form>
          <label><input type="checkbox" name="genero" value="acao" />Ação</label>
          <label><input type="checkbox" name="genero" value="aventura" />Aventura</label>
        </form>
        <article class="group min-w-0">
          <a href="/deus-da-guerra/" title="Deus da Guerra">
            <img src="https://arquivos.astratoons.com/miniaturas/e1/cover.webp" alt="Capa de Deus da Guerra" />
          </a>
        </article>
        </body></html>
    """.trimIndent()

    private val detailHtml = """
        <html><head><meta name="description" content="Sinopse da obra." /></head><body>
        <h1>Deus da Guerra</h1>
        <a href="/manga/todos/?genero=acao">Ação</a>
        <a href="/manga/deus-da-guerra/capitulo/1/">Começar a ler</a>
        <a href="/manga/deus-da-guerra/capitulo/101/">Cap. 101</a>
        <a href="/manga/deus-da-guerra/capitulo/100/">Cap. 100</a>
        </body></html>
    """.trimIndent()

    private val readerHtml = """
        <html><body>
        <section data-capitulo data-numero="100">
          <div data-paginas>
            <img src="/manga/cdn/token-page-1/" alt="Página 1" />
            <img src="/manga/cdn/token-page-2/" alt="Página 2" />
          </div>
        </section>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/manga/todos/") -> MockResponse().setBody(todosHtml)
                    path == "/deus-da-guerra/" -> MockResponse().setBody(detailHtml)
                    path == "/manga/deus-da-guerra/capitulo/100/" -> MockResponse().setBody(readerHtml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        source = AstraToonsSource(redirectingClient(server))
    }

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `getPopular, search and getAvailableTags parse redesigned SSR todos catalog`() = runTest {
        val tags = source.getAvailableTags()
        assertEquals(listOf("acao", "aventura"), tags.map { it.id })
        assertEquals(listOf("Ação", "Aventura"), tags.map { it.label })

        val list = source.getPopular(1, MangaFilter(genres = listOf("acao")))
        assertEquals(1, list.size)
        assertEquals("Deus da Guerra", list[0].title)
        assertEquals("https://astratoons.com/deus-da-guerra/", list[0].url)

        val searched = source.search("deus", 1)
        assertEquals(1, searched.size)
    }

    @Test
    fun `normalizes legacy comics URL and parses details, chapters and cdn pages`() = runTest {
        val legacyManga = SManga("astratoons", "https://astratoons.com/comics/deus-da-guerra/", "Old", null)
        val detail = source.getMangaDetails(legacyManga)
        assertEquals("Deus da Guerra", detail.title)
        assertEquals("Sinopse da obra.", detail.description)
        assertEquals(listOf("Ação"), detail.genres)

        val chapters = source.getChapterList(legacyManga)
        assertEquals(3, chapters.size)
        assertEquals(101f, chapters[0].chapterNumber)
        assertEquals(100f, chapters[1].chapterNumber)
        assertEquals(1f, chapters[2].chapterNumber)

        val pages = source.getPageList(chapters[1])
        assertEquals(2, pages.size)
        assertEquals("https://astratoons.com/manga/cdn/token-page-1/", pages[0].url)
        assertEquals("https://astratoons.com/manga/cdn/token-page-2/", pages[1].url)
        assertTrue(pages.all { it.imageUrl?.startsWith("https://astratoons.com/manga/cdn/") == true })
    }
}
