package com.haise.jiyu.source.community

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import com.haise.jiyu.source.zeistmanga.ZeistMangaSource
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class CommunitySourcesTest {

    private val sources = CommunitySources.build(OkHttpClient())

    @Test
    fun `catalog is not empty and ids are unique with the ext prefix`() {
        assertTrue(sources.isNotEmpty())
        assertEquals("duplicitní id", sources.size, sources.map { it.id }.toSet().size)
        assertTrue(sources.all { it.id.startsWith("ext:") })
    }

    @Test
    fun `every site has a distinct host, a name and a language code`() {
        val hosts = sources.map { URI(it.homepageUrl!!).host.removePrefix("www.") }
        assertEquals("dva zdroje na stejné doméně", hosts.size, hosts.toSet().size)
        assertTrue(sources.all { it.name.isNotBlank() })
        assertTrue(sources.all { Regex("[a-z]{2,3}").matches(it.language) })
    }

    @Test
    fun `catalog sources stay out of global search and broken ones carry a reason`() {
        assertTrue(sources.none { it.includeInGlobalSearch })
        // isBroken je legitimni stav pro overene mrtve weby (audit 2026-12:
        // NXDOMAIN i pres DoH) - invariant je, ze broken zdroj ma vzdy davod
        // a ze broken je jen mensina katalogu (jina by sel oznacit engine).
        assertTrue(sources.filter { it.isBroken }.all { !it.brokenReason.isNullOrBlank() })
        assertTrue(sources.count { it.isBroken } < sources.size / 2)
    }

    @Test
    fun `adult flag and content type are carried over`() {
        assertTrue("v katalogu mají být i 18+ zdroje", sources.any { it.isAdult })
        assertTrue(sources.any { !it.isAdult })
        // Multi-tag aware (feat 2026-12): mixed zdroje jako Tsundoku nesou pipe tag
        // ("MANGA|NOVEL") - invariant je, ze KAZDA slozka je znamy typ a primarni
        // (prvni) slozka neni NOVEL (novel-primarni zdroje patri do NovelCommunitySources).
        assertTrue(sources.all { src ->
            val tokens = src.contentType.split('|').map { it.trim() }
            tokens.all { it in setOf("MANGA", "MANHWA", "MANHUA", "COMIC", "NOVEL") } && tokens.first() != "NOVEL"
        })
    }

    @Test
    fun `sources offer tag filter and title sorting`() {
        // Tag filtr se deklaruje jen u webů, které taxonomii skutečně vystavují
        // (audit 2026-10: řada webů má /search/ = 404, tagy se tam neparsují).
        assertTrue(sources.any { it.supportsTagFilter })
        // Blogger feed (ZeistManga) umí řadit jen podle data vydání; weby bez
        // funkčního řazení mají supportsSortOrder = false a sort nabídku neslibují.
        assertTrue(
            sources.filter { it !is ZeistMangaSource && it.supportsSortOrder }
                .all { "title" in it.availableSorts },
        )
        assertTrue(sources.filterIsInstance<ZeistMangaSource>().all { it.availableSorts == setOf("latest") })
    }

    @Test
    fun `komikindo_live targets komikindo blog and normalizes legacy live urls`() {
        val src = sources.first { it.id == "ext:komikindo_live" } as com.haise.jiyu.source.mangathemesia.MangaThemesiaSource
        assertEquals("https://komikindo.blog", src.homepageUrl)
        assertEquals(
            "https://komikindo.blog/manga/secret-class/",
            src.normalizeUrl("https://komikindo.live/manga/secret-class/"),
        )
    }
}
