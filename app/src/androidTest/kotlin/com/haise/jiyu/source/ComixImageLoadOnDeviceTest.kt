package com.haise.jiyu.source

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.haise.jiyu.di.ImageHttpClient
import com.haise.jiyu.source.comix.ComixSource
import com.haise.jiyu.source.comix.ComixWebViewRunner
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Rozhodující end-to-end verifikace Comix čtecího řetězce: nejen že capture vrátí
 * URL stránek (to už ověřuje WebViewSourcesOnDeviceTest), ale že je produkční
 * image pipeline skutečně STAHNE a DEKODUJE. Riziko, které tahle verze testu řeší:
 * rotující CDN domény (pq4.*.site / 1xx.*.site / ...) vracely při přímém curl fetchi
 * Cloudflare 403 "Attention Required" - pokud by stejně dopadly i requesty appky,
 * čtení by v readeru končilo chybou obrázku navzdory funkčnímu capture.
 *
 * Fetch jede přes produkční @ImageHttpClient (chrome-like TLS, HotlinkReferer,
 * ComixImageInterceptor pro x-enc-* dešifrování, ImageCloudflareInterceptor) =
 * stejná cesta, jakou obrázky skutečně stahuje reader přes Coil.
 */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class ComixImageLoadOnDeviceTest {

    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ImageClientEntryPoint {
        @ImageHttpClient fun imageClient(): OkHttpClient
    }

    @Test
    fun comixPagesAreFetchableAndDecodable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val imageClient = EntryPointAccessors.fromApplication(context, ImageClientEntryPoint::class.java).imageClient()
        // plain klient pro listing/kapitoly - stejne jako ve WebViewSourcesOnDeviceTest
        val plain = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val runner = ComixWebViewRunner(context)
        val src = ComixSource(plain, runner)

        val report = runBlocking {
            val popular = src.getPopular(1, MangaFilter())
            if (popular.isEmpty()) return@runBlocking "listing prazdny" to false
            val chapters = src.getChapterList(popular.first())
            if (chapters.isEmpty()) return@runBlocking "kapitoly prazdne" to false
            // nejstarsi kapitola - nejnovejsi byvaji locked/premium
            val pages = src.getPageList(chapters.last())
            if (pages.isEmpty()) return@runBlocking "stranky prazdne" to false

            val results = pages.take(3).map { page ->
                val url = page.imageUrl ?: page.url
                try {
                    imageClient.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                        val bytes = resp.body?.bytes() ?: ByteArray(0)
                        val ct = resp.header("Content-Type") ?: "?"
                        if (!resp.isSuccessful) {
                            "HTTP ${resp.code} ct=$ct len=${bytes.size}"
                        } else {
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) "OK ${bmp.width}x${bmp.height} len=${bytes.size} ct=$ct"
                            else "NEDEKODUJE len=${bytes.size} ct=$ct magic=${bytes.take(8).joinToString("") { "%02x".format(it) }}"
                        }
                    }
                } catch (e: Exception) {
                    "EXC ${e.javaClass.simpleName}: ${e.message?.take(60)}"
                }
            }
            val okCount = results.count { it.startsWith("OK") }
            "pg=${pages.size} fetched=${results.joinToString(" | ")}" to (okCount >= 1)
        }
        android.util.Log.i("ComixImageLoad", "${report.first} -> ${if (report.second) "OK" else "FAIL"}")
        assertTrue(report.first, report.second)
    }
}
