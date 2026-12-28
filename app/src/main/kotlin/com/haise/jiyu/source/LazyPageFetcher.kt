package com.haise.jiyu.source

import android.net.Uri
import coil.ImageLoader
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.request.Options
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.data.repository.MangaRepository
import com.haise.jiyu.util.LazyPageUrl
import com.haise.jiyu.util.rethrowIfControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Coil Fetcher pro lazy URL stránek (viz [LazyPageUrl]). Zdroje jako MangaHome
 * (chapterfun.ashx), FanFox nebo EHentai vracejí v `Page.url` virtuální adresu,
 * kterou do skutečné URL obrázku překládá až `MangaSource.getImageUrl` - bez
 * tohohle fetcheru se do Coilu dostal samotný virtuální string a stránka se
 * nikdy nenačetla (černá obrazovka, nahlášeno na zařízení u MangaHome).
 *
 * U zdrojů bez lazy resolveru je to jen drahá zkratka: defaultní `getImageUrl`
 * vrátí `page.url` beze změny, takže se stáhne stejná URL jako bez markeru.
 */
class LazyPageFetcher(
    private val uri: Uri,
    private val options: Options,
    private val httpClient: OkHttpClient,
    private val repository: MangaRepository,
    private val diskCache: PageDiskCache,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        withContext(Dispatchers.IO) { diskCache.read() }?.let { return it }
        val (sourceId, index) = LazyPageUrl.decodeFragment(uri.fragment)
            ?: throw java.io.IOException("Neplatný jiyu_lazy fragment: \"${uri.fragment}\"")
        val virtualUrl = uri.buildUpon().fragment(null).toString()
        val realUrl = try {
            repository.resolvePageImageUrl(sourceId, Page(index = index, url = virtualUrl))
        } catch (e: Exception) {
            e.rethrowIfControl()
            android.util.Log.e("LazyPageFetcher", "getImageUrl FAIL $sourceId $virtualUrl", e)
            throw java.io.IOException("getImageUrl selhalo pro $virtualUrl: ${e.message}", e)
        }
        // SEC-4: URL stranek do logu jen v debugu (R8 v release Log.i stripne,
        // guard je tu explicitne pro repro/testovaci buildy bez minify).
        if (BuildConfig.DEBUG) android.util.Log.i("LazyPageFetcher", "resolved $sourceId[$index] -> ${realUrl.take(120)}")
        if (realUrl.isBlank()) throw java.io.IOException("getImageUrl vrátilo prázdnou URL pro $virtualUrl")

        return withContext(Dispatchers.IO) {
            // options.headers nesou hlavičky z ImageRequest (hlavně Referer zdroje -
            // bez něj CDN s hotlink ochranou odpoví 403, viz buildPageImageRequest).
            // Referer ale patří zdroji Z MARKERU, ne kapitole, do které se stránka
            // ukazuje - u gap-fill donor stránek (jiný zdroj vložený do cizího seznamu)
            // by předaný referer patřil hostitelské kapitole a donor CDN by odpověděl 403.
            val markerReferer = try {
                repository.sourceHomepage(sourceId)
            } catch (e: Exception) {
                e.rethrowIfControl()
                null
            }
            val req = Request.Builder().url(realUrl).apply {
                for (name in options.headers.names()) {
                    if (markerReferer != null && name.equals("Referer", ignoreCase = true)) continue
                    for (value in options.headers.values(name)) header(name, value)
                }
                if (markerReferer != null) header("Referer", markerReferer)
            }.build()
            httpClient.newCall(req).execute().use { resp ->
                if (BuildConfig.DEBUG) android.util.Log.i("LazyPageFetcher", "fetch ${resp.code} ${realUrl.take(100)}")
                if (!resp.isSuccessful) throw java.io.IOException("Obrázek stránky ${resp.code}: $realUrl")
                val bytes = resp.body?.bytes() ?: throw java.io.IOException("empty body for $realUrl")
                diskCache.store(
                    bytes,
                    // jen type/subtype - charset sufix by mohl zmást výběr dekodéru
                    mimeType = resp.body?.contentType()?.let { "${it.type}/${it.subtype}" },
                    // EHentai po vyčerpání limitu místo stránky pošle platný obrázek 509.gif.
                    cacheable = !realUrl.substringAfterLast('/').startsWith("509"),
                )
            }
        }
    }

    class Factory(
        private val httpClient: OkHttpClient,
        private val repositoryProvider: () -> MangaRepository,
    ) : Fetcher.Factory<Uri> {
        constructor(httpClient: OkHttpClient, repository: MangaRepository) : this(httpClient, { repository })

        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val hit = LazyPageUrl.decodeFragment(data.fragment) != null
            if (hit && BuildConfig.DEBUG) android.util.Log.i("LazyPageFetcher", "create for ${data.toString().take(100)}")
            return if (hit) LazyPageFetcher(data, options, httpClient, repositoryProvider(), PageDiskCache(imageLoader, options, data.toString()))
            else null
        }
    }
}
