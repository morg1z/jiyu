package com.haise.jiyu.util

import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.test.core.app.ApplicationProvider
import com.haise.jiyu.source.SourceRateLimitedException
import org.json.JSONException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale

/**
 * Ověřuje, že všechny výjimky mapované přes [Throwable.toFriendlyMessage] používají
 * lokalizované zdroje z `strings.xml` (cs/en/es/fr) místo napevno českých textů (audit UI-09).
 */
@RunWith(RobolectricTestRunner::class)
class ErrorMessagesLocalizationTest {

    @After
    fun tearDown() {
        FriendlyErrorResolver.resetForTest()
        clearAppLocales(ApplicationProvider.getApplicationContext())
    }

    private fun setAppLocale(context: Context, tag: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java)?.applicationLocales =
                LocaleList.forLanguageTags(tag)
        } else {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
        }
    }

    private fun clearAppLocales(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(LocaleManager::class.java)?.applicationLocales =
                LocaleList.getEmptyLocaleList()
        }
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
    }

    private fun contextFor(languageTag: String): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val config = Configuration(base.resources.configuration)
        config.setLocale(Locale.forLanguageTag(languageTag))
        return base.createConfigurationContext(config)
    }

    private val allResourceExceptions: List<Throwable> = listOf(
        SourceRateLimitedException(30_000L),
        SourceRateLimitedException(0L),
        NoNetworkException(),
        UnknownHostException("bad.host"),
        SocketTimeoutException("timeout"),
        CloudflareBlockedException("site.test", "https://site.test"),
        CloudflareProtectedException("site.test", "https://site.test"),
        ChapterPreviewOnlyException("https://site.test/ch1"),
        AuthRequiredException("src", "https://site.test"),
        InteractiveActionRequiredException("src", "https://site.test"),
        SourceMovedException("src", "moved.example"),
        JSONException("bad json"),
        IOException("HTTP 403"),
        IOException("HTTP 404"),
        IOException("HTTP 503"),
        IOException("HTTP 418"),
        IOException("connection reset"),
        IllegalStateException(),
    )

    @Test
    fun `every mapped exception resolves to localized non-Czech text in en, es, and fr`() {
        val csCtx = contextFor("cs")
        val enCtx = contextFor("en")
        val esCtx = contextFor("es")
        val frCtx = contextFor("fr")

        for (ex in allResourceExceptions) {
            val cs = ex.toFriendlyMessage(csCtx)
            val en = ex.toFriendlyMessage(enCtx)
            val es = ex.toFriendlyMessage(esCtx)
            val fr = ex.toFriendlyMessage(frCtx)

            assertTrue("Empty CS message for $ex", cs.isNotBlank())
            assertTrue("Empty EN message for $ex", en.isNotBlank())
            assertTrue("Empty ES message for $ex", es.isNotBlank())
            assertTrue("Empty FR message for $ex", fr.isNotBlank())
            assertNotEquals("EN fell back to CS for $ex", cs, en)
            assertNotEquals("ES fell back to CS for $ex", cs, es)
            assertNotEquals("FR fell back to CS for $ex", cs, fr)
        }
    }

    @Test
    fun `explicit context overload formats placeholders in every supported language`() {
        val enCtx = contextFor("en")
        assertEquals("No internet connection", NoNetworkException().toFriendlyMessage(enCtx))
        assertEquals("Sin conexión a internet", NoNetworkException().toFriendlyMessage(contextFor("es")))
        assertEquals("Aucune connexion Internet", NoNetworkException().toFriendlyMessage(contextFor("fr")))
        assertEquals("Too many requests - try again in 30s", SourceRateLimitedException(30_000L).toFriendlyMessage(enCtx))
        assertEquals("Site moved to moved.example", SourceMovedException("src", "moved.example").toFriendlyMessage(enCtx))
        assertEquals("Page does not exist on the site (HTTP 404)", IOException("HTTP 404").toFriendlyMessage(enCtx))
        assertEquals("Source server error (HTTP 503)", IOException("HTTP 503").toFriendlyMessage(enCtx))
        assertEquals("Unexpected error (IllegalStateException)", IllegalStateException().toFriendlyMessage(enCtx))
    }

    @Test
    fun `no-arg toFriendlyMessage honors runtime application locale switches across en, fr, es, and cs`() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        FriendlyErrorResolver.init(app)

        setAppLocale(app, "en")
        assertEquals("No internet connection", NoNetworkException().toFriendlyMessage())
        assertEquals("Site moved to moved.example", SourceMovedException("src", "moved.example").toFriendlyMessage())

        setAppLocale(app, "fr")
        assertEquals("Aucune connexion Internet", NoNetworkException().toFriendlyMessage())

        setAppLocale(app, "es")
        assertEquals("Sin conexión a internet", NoNetworkException().toFriendlyMessage())

        setAppLocale(app, "cs")
        assertEquals("Bez připojení k internetu", NoNetworkException().toFriendlyMessage())
    }
}
