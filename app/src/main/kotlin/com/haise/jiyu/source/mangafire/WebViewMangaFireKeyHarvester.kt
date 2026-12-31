package com.haise.jiyu.source.mangafire

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.util.WebViewHardening
import com.haise.jiyu.util.decodeJsResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Sklížečka rotujících MangaFire v2 klíčů.
 *
 * Web po redesignu už nemá veřejně stabilní key bundle: HMAC/AES klíče se mění s
 * rebuildem webu. Stejně jako upstream Tachiyomi proto jednou po HTTP 403
 * `key_retired` načteme homepage OkHttp klientem, z ní vezmeme konkrétní veřejný
 * `polyfill-*.js` a spustíme ho v izolovaném WebView. Před importem hookneme
 * `SubtleCrypto.importKey`, čímž získáme přesně ty klíče, které si web do
 * WebCrypto importuje sám; potom zavoláme exportovanou dvouargumentovou signer
 * funkci pro `/api/v2/me` a z jejího `vrf` přečteme aktuální prefix.
 *
 * Bezpečnostní hranice je záměrně úzká: nejde o obecné vykonávání vzdáleného JS.
 * Homepage musí být `https://mangafire.to/` a polyfill host smí být jen
 * `s.mfcdn.nl` (případně samotné `mangafire.to`). Inline harness nemá žádné
 * webové skripty kromě tohoto jednoho allowlistovaného modulu, ostatní
 * subresource requesty se blokují a hlavní navigace je zakázaná.
 */
@Singleton
class WebViewMangaFireKeyHarvester @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val client: OkHttpClient,
) : MangaFireKeyHarvester {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mutex = Mutex()

    override suspend fun harvest(): MangaFireKeyMaterial = mutex.withLock {
        val home = withContext(Dispatchers.IO) { fetchHomepage() }
        val scriptUrl = extractPolyfillUrl(home)
        harvestInWebView(scriptUrl)
    }

    private fun fetchHomepage(): String {
        val request = Request.Builder()
            .url(HOME_URL)
            .header("User-Agent", SourceHttp.USER_AGENT_DESKTOP)
            .header("Accept", "text/html,application/xhtml+xml")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} při načítání MangaFire homepage pro rotující klíče")
            }
            return response.body?.string()
                ?: throw IOException("Prázdná MangaFire homepage pro rotující klíče")
        }
    }

    internal fun extractPolyfillUrl(homeHtml: String): String {
        val raw = POLYFILL_REGEX.find(homeHtml)?.value
            ?: throw IOException("MangaFire homepage neobsahuje polyfill-*.js modul")
        val url = raw.toHttpUrlOrNull()
            ?: throw IOException("Neplatná MangaFire polyfill URL")
        val host = url.host.lowercase()
        if (url.scheme != "https" || host !in ALLOWED_SCRIPT_HOSTS || url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw IOException("MangaFire polyfill je na neočekávaném hostiteli: $host")
        }
        return url.toString()
    }

    private suspend fun harvestInWebView(scriptUrl: String): MangaFireKeyMaterial =
        withTimeoutOrNull(HARVEST_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<MangaFireKeyMaterial> { cont ->
                    val webView = try {
                        WebView(context)
                    } catch (_: Throwable) {
                        cont.resumeWith(Result.failure(IOException("WebView pro MangaFire klíče není dostupné")))
                        return@suspendCancellableCoroutine
                    }
                    WebViewHardening.layoutOffscreen(webView)

                    fun finish(material: MangaFireKeyMaterial?, error: String?) {
                        if (cont.isActive) {
                            if (material != null) {
                                cont.resume(material)
                            } else {
                                cont.resumeWith(
                                    Result.failure(
                                        IOException(error ?: "Sklizení MangaFire klíčů selhalo"),
                                    ),
                                )
                            }
                        }
                        // JavascriptInterface běží mimo main - destroy patří výhradně na main.
                        mainHandler.post { webView.destroy() }
                    }

                    val bridge = object : KeysBridge {
                        @JavascriptInterface
                        override fun pass(json: String) {
                            val material = runCatching { parseMaterial(json) }.getOrElse {
                                return finish(null, "Neplatný formát MangaFire klíčů")
                            }
                            finish(material, null)
                        }

                        @JavascriptInterface
                        override fun fail(message: String) = finish(null, message)
                    }

                    setup(webView, bridge)
                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                            // Harness se nikam nenaviguje; modul jen podepisuje syntetickou URL.
                            return true
                        }

                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val uri = request.url ?: return blockedResponse()
                            val host = uri.host?.lowercase()
                            val allowed = uri.scheme == "https" && host != null && host in ALLOWED_SCRIPT_HOSTS
                            return if (allowed) null else blockedResponse()
                        }
                    }
                    cont.invokeOnCancellation { mainHandler.post { webView.destroy() } }

                    webView.loadDataWithBaseURL(
                        HOME_URL,
                        keysPage(scriptUrl),
                        "text/html",
                        "UTF-8",
                        null,
                    )

                    // Záloha pro případ, že by JavascriptInterface v modulu nebyl dostupný:
                    // výsledek/chyba se ukládá i na window a krátce se polluje.
                    mainHandler.post(object : Runnable {
                        override fun run() {
                            if (!cont.isActive) return
                            webView.evaluateJavascript(
                                "(function(){var r=window.__jiyuMangaFireKeyResult,e=window.__jiyuMangaFireKeyError;" +
                                    "if(r)return r;if(e)return JSON.stringify({__error:e});return null;})()",
                            ) { raw ->
                                decodeJsResult(raw)?.let { text ->
                                    if (text.startsWith("{\"__error\"")) {
                                        finish(null, JSONObject(text).optString("__error"))
                                    } else {
                                        val material = runCatching { parseMaterial(text) }.getOrNull()
                                        if (material != null) finish(material, null)
                                    }
                                    return@evaluateJavascript
                                }
                                if (cont.isActive) mainHandler.postDelayed(this, POLL_MS)
                            }
                        }
                    })
                }
            }
        } ?: throw IOException("Sklizení MangaFire klíčů vypršelo po ${HARVEST_TIMEOUT_MS} ms")

    @SuppressLint("SetJavaScriptEnabled")
    private fun setup(webView: WebView, bridge: KeysBridge) {
        WebViewHardening.applyDefaults(webView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.blockNetworkImage = true
        WebViewHardening.blockThirdPartyCookies(webView)
        webView.addJavascriptInterface(bridge, BRIDGE_NAME)
    }

    private fun parseMaterial(json: String): MangaFireKeyMaterial {
        val root = JSONObject(json)
        val material = MangaFireKeyMaterial(
            prefix = root.optString("prefix"),
            signHex = root.optString("sign"),
            dataHex = root.optString("data"),
        )
        // Validace prefixu a délky/hex tvaru obou klíčů.
        material.toKeyBundle()
        return material
    }

    private interface KeysBridge {
        @JavascriptInterface
        fun pass(json: String)

        @JavascriptInterface
        fun fail(message: String)
    }

    internal fun keysPage(scriptUrl: String): String {
        val quotedScriptUrl = JSONObject.quote(scriptUrl)
        return """
            <!doctype html><html><head><meta charset="utf-8">
            <script type="module">
            const keys = {};
            const originalImportKey = SubtleCrypto.prototype.importKey;
            function keyBytes(key) {
                if (key instanceof ArrayBuffer) return new Uint8Array(key);
                if (ArrayBuffer.isView(key)) return new Uint8Array(key.buffer, key.byteOffset, key.byteLength);
                return new Uint8Array(key);
            }
            function toHex(key) {
                return Array.from(keyBytes(key), (byte) => byte.toString(16).padStart(2, '0')).join('');
            }
            function reportError(error) {
                const message = String((error && (error.stack || error.message)) || error || 'unknown');
                window.__jiyuMangaFireKeyError = message;
                try { $BRIDGE_NAME.fail(message); } catch (_) {}
            }
            SubtleCrypto.prototype.importKey = function(format, key, algorithm) {
                const name = (algorithm && algorithm.name) || algorithm;
                keys[name] = toHex(key);
                return originalImportKey.apply(this, arguments);
            };
            try {
                const site = await import($quotedScriptUrl);
                const sign = Object.values(site).find((value) => typeof value === 'function' && value.length === 2);
                if (!sign) throw new Error('signer export not found');
                const signed = await sign({ url: location.origin + '/api/v2/me' }, (config) => config.url);
                const signedUrl = typeof signed === 'string' ? signed : (signed && signed.url);
                const vrf = new URL(signedUrl, location.origin).searchParams.get('vrf');
                if (!vrf) throw new Error('vrf not produced');
                const prefix = vrf.split('.')[0];
                function isHex64(value) {
                    return typeof value === 'string' && value.length === 64 && !/[^0-9a-f]/i.test(value);
                }
                if (!isHex64(keys['HMAC']) || !isHex64(keys['AES-GCM'])) {
                    throw new Error('crypto keys not captured');
                }
                const result = JSON.stringify({ prefix: prefix, sign: keys['HMAC'], data: keys['AES-GCM'] });
                window.__jiyuMangaFireKeyResult = result;
                try { $BRIDGE_NAME.pass(result); } catch (_) {}
            } catch (error) {
                reportError(error);
            }
            </script></head><body></body></html>
        """.trimIndent()
    }

    private companion object {
        private const val HOME_URL = "https://mangafire.to/"
        private const val BRIDGE_NAME = "JiyuMangaFireKeysBridge"
        private const val HARVEST_TIMEOUT_MS = 25_000L
        private const val POLL_MS = 350L
        private val ALLOWED_SCRIPT_HOSTS = setOf("s.mfcdn.nl", "mangafire.to")
        private val POLYFILL_REGEX = Regex("""https:[^"']+/polyfill-[^"']+\.js""")

        private fun blockedResponse() = WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0)),
        )
    }
}
