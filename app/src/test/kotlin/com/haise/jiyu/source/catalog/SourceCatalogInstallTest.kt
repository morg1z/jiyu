package com.haise.jiyu.source.catalog

import com.haise.jiyu.data.db.entity.CustomSourceEntity
import com.haise.jiyu.source.MangaSource
import com.haise.jiyu.source.madara.MadaraSource
import com.haise.jiyu.util.CustomSourceUrlValidator
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * SRC-08 + SRC-14: ověřuje zachování jazyka/NSFW metadat z katalogu, host-based detekci
 * duplicit proti vestavěným zdrojům, odstranění mrtvých položek z `source_catalog.json`
 * a hlášení chyb při poškozeném katalogu.
 */
class SourceCatalogInstallTest {

    private fun readBundledCatalogJson(): String {
        val candidates = listOf(
            File("src/main/assets/source_catalog.json"),
            File("app/src/main/assets/source_catalog.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("source_catalog.json not found from cwd=${File(".").absolutePath}")
        return file.readText()
    }

    private fun fakeBuiltIn(id: String, homepageUrl: String, isAdult: Boolean = false, isBroken: Boolean = false): MangaSource =
        mockk(relaxed = true) {
            every { this@mockk.id } returns id
            every { this@mockk.homepageUrl } returns homepageUrl
            every { this@mockk.isAdult } returns isAdult
            every { this@mockk.isBroken } returns isBroken
        }

    @Test
    fun `bundled source_catalog parses cleanly and excludes confirmed dead entries`() {
        val result = SourceCatalogManager.loadFromProvider { readBundledCatalogJson() }
        assertTrue("Bundled catalog must parse cleanly", result.isSuccess)
        val entries = result.getOrThrow()
        assertTrue("Catalog must not be empty", entries.isNotEmpty())

        val ids = entries.map { it.id }.toSet()
        val deadIds = listOf("flamescans", "reaperscans", "lscans", "nightscans", "disasterscans")
        for (dead in deadIds) {
            assertFalse("Confirmed-dead catalog entry '$dead' should be pruned", dead in ids)
        }
        val hosts = entries.mapNotNull { canonicalCatalogHost(it.baseUrl) }.toSet()
        assertFalse("lscomic.com should be pruned", "lscomic.com" in hosts)
    }

    @Test
    fun `SourceCatalogManager surfaces malformed catalog errors instead of swallowing silently`() {
        val result = SourceCatalogManager.loadFromProvider { "{ not valid json array" }
        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull())
    }

    @Test
    fun `isCatalogEntryInstalled matches built-ins by canonical host for mismatched ids`() {
        val catalog = CatalogSource.listFromJson(readBundledCatalogJson())
        val builtIns = listOf(
            fakeBuiltIn(id = "mangaplus", homepageUrl = "https://mangaplus.shueisha.co.jp"),
            fakeBuiltIn(id = "ext:lhtranslation", homepageUrl = "https://lhtranslation.net", isBroken = true),
            fakeBuiltIn(id = "ext:manhwa68", homepageUrl = "https://manhwa68.com", isAdult = true),
            fakeBuiltIn(id = "dynasty", homepageUrl = "https://dynasty-scans.com"),
            fakeBuiltIn(id = "mangago", homepageUrl = "https://mangago.me"),
        )

        val expectedDuplicates = listOf("mangaplus_official", "lhtranslation", "manhwa68", "dynastyscans", "mangago")
        for (catalogId in expectedDuplicates) {
            val entry = catalog.first { it.id == catalogId }
            assertTrue(
                "Catalog entry '$catalogId' (${entry.baseUrl}) must be recognized as already built-in",
                isCatalogEntryInstalled(entry, builtIns, emptyList()),
            )
        }

        // Nevestavěný zdroj zůstává neinstalovaný, dokud ho uživatel nepřidá jako custom source.
        val unbuilt = catalog.first { it.id == "lectormanga" }
        assertFalse(isCatalogEntryInstalled(unbuilt, builtIns, emptyList()))
        val installedCustom = CustomSourceEntity(
            name = unbuilt.name,
            baseUrl = "https://www.lectormanga.com/",
            language = unbuilt.language,
            nsfw = unbuilt.nsfw,
        )
        assertTrue(isCatalogEntryInstalled(unbuilt, builtIns, listOf(installedCustom)))
    }

    @Test
    fun `CustomSourceEntity language and nsfw flags propagate to constructed MadaraSource`() {
        val custom = CustomSourceEntity(
            id = "custom-es-18",
            name = "Fuente Adulta",
            baseUrl = "https://example.org",
            language = "es",
            nsfw = true,
        )
        val source = MadaraSource(
            id = "madara:${custom.id}",
            name = custom.name,
            baseUrl = custom.baseUrl,
            client = OkHttpClient(),
            contentTypeOverride = custom.contentType,
            isAdultOverride = custom.nsfw,
            languageOverride = custom.language.ifBlank { "en" },
        )

        assertEquals("es", source.language)
        assertTrue(source.isAdult)
    }

    @Test
    fun `CustomSourceUrlValidator rejects private loopback and metadata addresses`() {
        assertTrue(CustomSourceUrlValidator.isAllowed("https://mangadex.org"))
        assertFalse(CustomSourceUrlValidator.isAllowed("http://127.0.0.1:8080"))
        assertFalse(CustomSourceUrlValidator.isAllowed("http://localhost/manga"))
        assertFalse(CustomSourceUrlValidator.isAllowed("http://192.168.1.50"))
        assertFalse(CustomSourceUrlValidator.isAllowed("http://169.254.169.254/latest/meta-data/"))
        assertFalse(CustomSourceUrlValidator.isAllowed("file:///etc/passwd"))
        assertFalse(CustomSourceUrlValidator.isAllowed("http://2130706433/"))
    }
}
