package com.haise.jiyu.update

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class UpdateCheckerTest {

    @Test
    fun `a higher patch version is newer`() {
        assertTrue(isNewerVersion("1.2.68", "1.2.9"))
        assertFalse(isNewerVersion("1.2.9", "1.2.68"))
    }

    @Test
    fun `identical versions are not newer`() {
        assertFalse(isNewerVersion("1.2.68", "1.2.68"))
    }

    @Test
    fun `a higher minor or major version wins regardless of patch`() {
        assertTrue(isNewerVersion("1.3.0", "1.2.99"))
        assertTrue(isNewerVersion("2.0.0", "1.99.99"))
    }

    @Test
    fun `missing trailing segments are treated as zero`() {
        assertTrue(isNewerVersion("1.3", "1.2.9"))
        assertFalse(isNewerVersion("1.2", "1.2.0"))
    }

    @Test
    fun `sha256 is extracted from release notes regardless of case or dash`() {
        assertEquals(
            "a".repeat(64),
            extractSha256FromReleaseNotes("Changelog...\n\nsha256: ${"a".repeat(64)}\n"),
        )
        assertEquals(
            "b".repeat(64),
            extractSha256FromReleaseNotes("SHA-256:${"B".repeat(64)}"),
        )
    }

    @Test
    fun `sha256 is found even deep inside a long release body`() {
        val body = "x".repeat(600) + "\nsha256: ${"c".repeat(64)}\n" + "y".repeat(600)
        assertEquals("c".repeat(64), extractSha256FromReleaseNotes(body))
    }

    @Test
    fun `missing digest returns null instead of throwing`() {
        assertNull(extractSha256FromReleaseNotes("Just a regular changelog with no digest."))
    }

    @Test
    fun `a hex string shorter than 64 characters is not matched`() {
        assertNull(extractSha256FromReleaseNotes("sha256: ${"a".repeat(63)}"))
    }

    // SEC-8: browser_download_url z release JSONu se validuje - poskozená/proxy
    // response nesmí appku poslat stáhnout APK odkudkoli jinak než z github.com.
    @Test
    fun `apkUrl is accepted only for https github-com`() {
        assertTrue(isAllowedApkUrl("https://github.com/morg1z/jiyu/releases/download/v1.2.3/app.apk"))
        assertTrue(isAllowedApkUrl("https://objects.githubusercontent.com/x.apk".replace("objects.githubusercontent.com", "github.com")))
        // Poddomény github.com projdou (release assety zůstávají na github.com).
        assertTrue(isAllowedApkUrl("https://release-assets.github.com/x.apk"))
    }

    @Test
    fun `apkUrl rejects foreign hosts and non-https`() {
        assertFalse(isAllowedApkUrl("https://evil.example.com/app.apk"))
        assertFalse(isAllowedApkUrl("http://github.com/morg1z/jiyu/releases/download/v1/x.apk"))
        // Host-suffix pasti: "github.com.evil.com" nesmí projít endsWith bez tečky.
        assertFalse(isAllowedApkUrl("https://github.com.evil.com/x.apk"))
        // userinfo trick: github.com jen jako userinfo, ne host.
        assertFalse(isAllowedApkUrl("https://github.com@evil.com/x.apk"))
        // Neparsnutelné / prázdné.
        assertFalse(isAllowedApkUrl("not a url"))
        assertFalse(isAllowedApkUrl(""))
    }

    // UPD-L1: kontrola aktualizací musí rozlišit chybu sítě / HTTP / JSON od „máš nejnovější verzi“.
    @Test
    fun `checkForUpdateResult returns Available when remote tag is newer`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "tag_name": "v1.3.0",
                  "html_url": "https://github.com/morg1z/jiyu/releases/tag/v1.3.0",
                  "body": "Bug fixes\nsha256: ${"d".repeat(64)}",
                  "assets": [
                    {
                      "name": "jiyu-1.3.0.apk",
                      "browser_download_url": "https://github.com/morg1z/jiyu/releases/download/v1.3.0/jiyu-1.3.0.apk"
                    }
                  ]
                }
                """.trimIndent()
            )
        )
        server.start()
        try {
            val checker = UpdateChecker(OkHttpClient(), server.url("/releases/latest").toString())
            val res = checker.checkForUpdateResult("1.2.9")
            assertTrue(res is UpdateCheckResult.Available)
            val info = (res as UpdateCheckResult.Available).info
            assertEquals("1.3.0", info.version)
            assertEquals("d".repeat(64), info.sha256)
            assertEquals("https://github.com/morg1z/jiyu/releases/download/v1.3.0/jiyu-1.3.0.apk", info.apkUrl)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `checkForUpdateResult returns UpToDate when already on latest version`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"tag_name":"v1.2.9","html_url":"https://github.com/morg1z/jiyu/releases/tag/v1.2.9","body":"","assets":[]}"""
            )
        )
        server.start()
        try {
            val checker = UpdateChecker(OkHttpClient(), server.url("/releases/latest").toString())
            assertEquals(UpdateCheckResult.UpToDate, checker.checkForUpdateResult("1.2.9"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `checkForUpdateResult returns Error on HTTP 403 rate limit or 500 instead of UpToDate`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"message":"API rate limit exceeded"}"""))
        server.enqueue(MockResponse().setResponseCode(500).setBody("internal error"))
        server.start()
        try {
            val checker = UpdateChecker(OkHttpClient(), server.url("/releases/latest").toString())
            val r403 = checker.checkForUpdateResult("1.2.9")
            assertTrue(r403 is UpdateCheckResult.Error)
            assertTrue((r403 as UpdateCheckResult.Error).cause is IOException)

            val r500 = checker.checkForUpdateResult("1.2.9")
            assertTrue(r500 is UpdateCheckResult.Error)
            assertTrue((r500 as UpdateCheckResult.Error).cause is IOException)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `checkForUpdateResult returns Error on malformed JSON and unreachable server`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
        server.start()
        val url = server.url("/releases/latest").toString()
        val checker = UpdateChecker(OkHttpClient(), url)

        val badJson = checker.checkForUpdateResult("1.2.9")
        assertTrue(badJson is UpdateCheckResult.Error)

        server.shutdown()
        val networkErr = checker.checkForUpdateResult("1.2.9")
        assertTrue(networkErr is UpdateCheckResult.Error)
    }
}
