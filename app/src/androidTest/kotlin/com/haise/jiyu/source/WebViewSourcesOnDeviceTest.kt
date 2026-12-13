package com.haise.jiyu.source

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.haise.jiyu.source.comix.ComixSource
import com.haise.jiyu.source.comix.ComixWebViewRunner
import com.haise.jiyu.source.domscraper.WebViewDomScraper
import com.haise.jiyu.source.meowingtoons.MeowingToonsSource
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * On-device live verifikace WebView-závislých zdrojů - ty se do JVM live auditu
 * nedostanou (WebView neexistuje na desktop JVM). Běží proti SKUTEČNÝM webům přes
 * skutečný WebView na zařízení = end-to-end verifikace tiered scraping architektury
 * (docs/scraping/TIERED_EXTRACTION.md).
 *
 * Ověřuje se kompletní čtecí řetězec: listing -> detail -> kapitoly -> stránky.
 * Zdroje: Comix (WebView runner), Timeless Toons + Asmotoon (eskalace přes
 * WebViewDomScraper). Test je orientační verifikací, ne unit testem parseru -
 * selektory se časem mohou rozbít webovým driftem, což není chyba appky.
 */
@RunWith(AndroidJUnit4::class)
class WebViewSourcesOnDeviceTest {

    private lateinit var client: OkHttpClient
    private val report = StringBuilder()

    @Before
    fun setup() {
        // WebView se musí inicializovat v kontextu appky - instrumentace ho má
        InstrumentationRegistry.getInstrumentation().targetContext
        client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun probe(name: String, block: suspend () -> Pair<String, Boolean>) {
        runBlocking {
            val (detail, ok) = try {
                block()
            } catch (e: Exception) {
                Pair("EXCEPTION ${e.javaClass.simpleName}: ${e.message?.take(80)}", false)
            }
            android.util.Log.i("WebViewSources", "$name: $detail -> ${if (ok) "OK" else "FAIL"}")
            report.appendLine("$name: $detail -> ${if (ok) "OK" else "FAIL"}")
        }
    }

    @Test
    fun comixLiveChain() {
        val runner = ComixWebViewRunner(InstrumentationRegistry.getInstrumentation().targetContext)
        val src = ComixSource(client, runner)
        probe("Comix") {
            val popular = src.getPopular(1, MangaFilter())
            if (popular.isEmpty()) return@probe "listing prazdny" to false
            val first = popular.first()
            val details = src.getMangaDetails(first)
            val chapters = src.getChapterList(first)
            if (chapters.isEmpty()) return@probe "titul='${first.title.take(30)}' kapitoly PRAZDNE" to false
            // nejstarsi kapitolu (posledni v desc razeni) - nejnovejsi byvaji
            // locked/premium a reader pak vraci paywall misto stranek
            val pages = src.getPageList(chapters.last())
            "titul='${first.title.take(25)}' list=${popular.size} ch=${chapters.size} pg=${pages.size} detail='${details.title.take(20)}'" to
                (pages.isNotEmpty())
        }
        assertTrue(report.toString(), report.contains("OK"))
    }

    @Test
    fun meowingEscalationLiveChain() {
        val scraper = WebViewDomScraper(InstrumentationRegistry.getInstrumentation().targetContext)
        val src = MeowingToonsSource("timelesstoons", "Timeless Toons", "https://timelesstoons.net", client, scraper)
        probe("TimelessToons(esk)") {
            val popular = src.getPopular(1, MangaFilter())
            if (popular.isEmpty()) return@probe "listing prazdny i PO eskalaci" to false
            val first = popular.first()
            val chapters = src.getChapterList(first)
            if (chapters.isEmpty()) return@probe "titul='${first.title.take(30)}' kapitoly PRAZDNE" to false
            // nejstarsi kapitolu (posledni v desc razeni) - nejnovejsi byvaji
            // locked/premium a reader pak vraci paywall misto stranek
            val pages = src.getPageList(chapters.last())
            val details = src.getMangaDetails(first)
            "titul='${first.title.take(25)}' list=${popular.size} ch=${chapters.size} pg=${pages.size} st=${details.status}" to
                (pages.isNotEmpty())
        }
        assertTrue(report.toString(), report.contains("OK"))
    }

    @Test
    fun genztoonsLiveChain() {
        val scraper = WebViewDomScraper(InstrumentationRegistry.getInstrumentation().targetContext)
        val src = MeowingToonsSource("genztoons", "Genz Toons", "https://genztoons.net", client, scraper)
        probe("GenzToons(.net)") {
            val popular = src.getPopular(1, MangaFilter())
            if (popular.isEmpty()) return@probe "listing prazdny" to false
            val chapters = src.getChapterList(popular.first())
            if (chapters.isEmpty()) return@probe "ch=0" to false
            val pages = src.getPageList(chapters.last())
            "list=${popular.size} first='${popular.firstOrNull()?.title?.take(25)}' ch=${chapters.size} pg=${pages.size}" to
                (pages.isNotEmpty())
        }
        assertTrue(report.toString(), report.contains("OK"))
    }

    @Test
    fun nyanukafeLegacyLiveChain() {
        val scraper = WebViewDomScraper(InstrumentationRegistry.getInstrumentation().targetContext)
        val src = MeowingToonsSource("nyanukafe", "Nyanu Kafe", "https://nyanukafe.com", client, scraper)
        probe("NyanuKafe(legacy)") {
            val popular = src.getPopular(1, MangaFilter())
            if (popular.isEmpty()) return@probe "listing prazdny (legacy library)" to false
            val first = popular.first()
            val chapters = src.getChapterList(first)
            if (chapters.isEmpty()) return@probe "titul='${first.title.take(30)}' ch=0" to false
            // nejstarsi kapitolu - novejsi byvaji zamcene (paid)
            val pages = src.getPageList(chapters.last())
            val details = src.getMangaDetails(first)
            "titul='${first.title.take(25)}' list=${popular.size} ch=${chapters.size} pg=${pages.size} desc=${details.description?.take(15)}" to
                (pages.isNotEmpty())
        }
        assertTrue(report.toString(), report.contains("OK"))
    }

    @Test
    fun asmotoonLiveChain() {
        val scraper = WebViewDomScraper(InstrumentationRegistry.getInstrumentation().targetContext)
        val src = MeowingToonsSource("asmotoon", "Asmodeus Scans", "https://asmotoon.com", client, scraper)
        probe("Asmotoon(esk)") {
            val popular = src.getPopular(1, MangaFilter())
            if (popular.isEmpty()) return@probe "listing prazdny" to false
            val chapters = src.getChapterList(popular.first())
            val pages = if (chapters.isNotEmpty()) src.getPageList(chapters.first()) else emptyList()
            "list=${popular.size} first='${popular.firstOrNull()?.title?.take(25)}' ch=${chapters.size} pg=${pages.size}" to
                (pages.isNotEmpty())
        }
        assertTrue(report.toString(), report.contains("OK"))
    }
}
