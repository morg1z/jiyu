package com.haise.jiyu.source.interceptor

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * User-Agent, kterým se solver (WebView) i následné OkHttp požadavky s `cf_clearance` hlásí Cloudflaru.
 *
 * Měření na reálném zařízení (CfSolverMatrixProbe, 2026-12-23) ukázalo, že surové WebView UA
 * (`... Android 17; SM-... Build/...; wv) ... Version/4.0 Chrome/159.0.8154.107 ...`) je samo o sobě
 * bot-detekční signál: token `wv`, `Version/4.0` a plný build fingerprint nesedí s tím, co posílá
 * skutečný Chrome. Ten samý telefon posílá v reálném Chromu REDUCED UA - zmrazené
 * `Android 10; K` a verze jen `Chrome/{major}.0.0.0`. Proti dragontea.ink výzva se surovým
 * WebView UA NIKDY neprošla (FAIL ve všech buňkách matice), zatímco s reduced Chrome UA prošla
 * neinteraktivně za ~3,2 s. `cf_clearance` patří konkrétnímu User-Agentu, proto stejný řetězec
 * musí jít i s následnými požadavky OkHttp (viz `withClearance`).
 *
 * Reduced UA se odvodí z enginového UA zařízení - vezme se z něj major verze Chromium, takže
 * kopíruje přesně to, co by poslal skutečný Chrome stejné verze na tomhle telefonu. Když se
 * UA enginu zjistit nedá, použije se [CloudflareInterceptor.CHROME_UA] (a nezapamatuje se).
 */
object CloudflareUserAgent {
    @Volatile
    private var cached: String? = null

    private val chromeMajorRegex = Regex("""Chrome/(\d+)""")
    private val leadingMajorRegex = Regex("""^(\d+)\.""")

    /**
     * Odvodí reduced Chrome UA přímo z `versionName` balíčku WebView provideru
     * (např. `"159.0.8154.107"` -> `"Chrome/159.0.0.0"`). Čte jen metadata z PackageManageru
     * (<0.5 ms), takže na rozdíl od `WebSettings.getDefaultUserAgent` nenačítá Chromium APK.
     */
    internal fun reducedChromeUaFromPackageVersion(versionName: String?): String? {
        val major = versionName?.trim()?.let { leadingMajorRegex.find(it)?.groupValues?.get(1) }
            ?: return null
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    /**
     * Z libovolného Chromium UA (WebView i desktop) odvodí reduced tvar, který posílá skutečný
     * Chrome na Androidu: `Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko)
     * Chrome/{major}.0.0.0 Mobile Safari/537.36`. Bez Chrome tokenu vrátí vstup beze změny.
     */
    internal fun reduceToChromeAndroidUa(engineUa: String): String {
        val major = chromeMajorRegex.find(engineUa)?.groupValues?.get(1) ?: return engineUa
        return "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/$major.0.0.0 Mobile Safari/537.36"
    }

    fun value(
        context: Context,
        engineUserAgent: (Context) -> String? = { ctx ->
            runCatching { WebView.getCurrentWebViewPackage()?.versionName?.let(::reducedChromeUaFromPackageVersion) }.getOrNull()
                ?: runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrNull()
        },
    ): String {
        cached?.let { return it }
        val engine = engineUserAgent(context)?.trim()?.takeIf { it.isNotEmpty() && it.contains("Android") }
            ?: return CloudflareInterceptor.CHROME_UA
        val ua = reduceToChromeAndroidUa(engine)
        cached = ua
        return ua
    }

    internal fun resetForTest() {
        cached = null
    }
}

/**
 * Pasivní dotaz na stav stránky výzvy (jen čte DOM): `ok` = skutečná stránka, `wait` = výzva ještě běží nebo se
 * stránka načítá, `error` = tvrdá blokace. Tvrdí se z titulku (víc jazyků), viditelných prvků výzvy a neprázdného těla.
 * Změna cookie `cf_clearance` sama o sobě NENÍ důkaz, že je hotovo - může se změnit, zatímco mezistránka ještě běží.
 */

/**
 * Najde Turnstile iframe v challenge stránce a vrátí souřadnice checkboxu v CSS
 * pixelech WebView viewportu (JSON `{"x":..,"y":..}`), nebo null. Sdílené overlay
 * solverem (CloudflareChallengeDialog) i silent solverem (CloudflareInterceptor) -
 * druhé kopie by se rozjely a auto-tap je bezpečnostně citlivý mechanismus.
 */
internal const val CF_FIND_TURNSTILE_IFRAME_JS = """
(function() {
    var sel = [
        'iframe[src*="challenges.cloudflare.com"]',
        '.cf-turnstile iframe',
        'div[class*="turnstile"] iframe',
        'iframe[title*="challenge" i]',
        'iframe[title*="widget containing" i]'
    ];
    var f = null;
    for (var i = 0; i < sel.length; i++) {
        f = document.querySelector(sel[i]);
        if (f) break;
    }
    if (!f) return null;
    var r = f.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) return null;
    return { x: r.left + Math.min(30, r.width * 0.18), y: r.top + r.height / 2 };
})();
"""

internal const val CF_PAGE_STATE_JS = """
(function() {
    try {
        // Jazykove NEZAVISLE signaly prvni - titulek vyzvy se lokalizuje podle
        // zarizeni (cesky telefon dostane "Okamzik...", ktery zadny titulkovy
        // regex nikdy nepokryje uplne) a moderni managed challenge ma jine DOM
        // markery nez stara. On-device regrese 2026-12: cesky titulek + nove
        // challenge DOM = stranka se hlasila 'ok' a solver prijal nedoresenou
        // vyzvu po dvou pollech (~1s). window._cf_chl_opt nastavuje challenge
        // platforma vzdy, bez ohledu na jazyk nebo verzi markup.
        if (typeof window._cf_chl_opt !== 'undefined') return 'wait';
        var title = (document.title || '').trim().toLowerCase();
        if (/^(attention required!?(\s*\|\s*cloudflare)?|access denied)$/.test(title)) return 'error';
        if (/^(just a moment|un instant|einen moment|un momento|um momento|один момент|bir dakika|chwileczk[^\s.…]*|okamžik|okamzik)[.…\s]*$/.test(title)) return 'wait';
        if (document.readyState === 'loading') return 'wait';
        if (document.querySelector('script[src*="challenges.cloudflare.com"], iframe[src*="challenges.cloudflare.com"]')) return 'wait';
        var markers = document.querySelectorAll(
            '#challenge-running, #challenge-stage, #cf-challenge-running, .cf-browser-verification, #cf-please-wait, #turnstile-wrapper'
        );
        for (var i = 0; i < markers.length; i++) {
            var r = markers[i].getBoundingClientRect();
            if (r.width > 0 && r.height > 0) return 'wait';
        }
        var body = document.body;
        if (!body) return 'wait';
        if (body.children.length === 0 && (body.textContent || '').trim() === '') return 'wait';
        return 'ok';
    } catch (e) { return 'wait'; }
})();
"""

/**
 * Rozhoduje, kdy je ověření opravdu hotové. Cookie `cf_clearance` je nutná podmínka; hotovo je až když stránka
 * [requiredStable]× po sobě odpoví `ok`. Když stránka `ok` nikdy neřekne (netypická stránka, třeba čistý JSON),
 * uznává se výsledek po [maxCookieOnlyPolls] průzkumech jen podle cookie, aby se uživatel nezasekl.
 */
class SolveTracker(
    private val requiredStable: Int = 2,
    private val maxCookieOnlyPolls: Int = 12,
) {
    private var stable = 0
    private var cookieOnly = 0

    /**
     * [pageState] = výsledek [CF_PAGE_STATE_JS] (`null` = nezjištěno). Vrací `true`, když je hotovo.
     *
     * Stav `wait` (stránka AKTIVNĚ hlásí běžící výzvu - titulek "Just a moment", viditelné
     * challenge markery) NIKDY nepřispívá do cookie-only force-acceptance: u standardní CF
     * managed challenge zůstává prohlížeč celou dobu na cílové URL a `__cf_bm` cookie je
     * přítomná od první vteřiny, takže `hasClearance` (se settled-on-target zkratkou pro
     * custom gaty typu BatCave) je pravdivé okamžitě - bez výjimky pro `wait` by tracker
     * po ~12 pollech "přijal" cookies bez cf_clearance ještě před tím, než výzva vůbec
     * doběhla (on-device měření 2026-12: harness fail za ~4s místo skutečného průchodu
     * za 3-15s). Cookie-only escape hatch slouží jen pro stránky, kde stav NELZE zjistit
     * (`null`) - ne pro stránky, co aktivně říkají "ještě čekej".
     */
    fun onPoll(hasClearance: Boolean, pageState: String?): Boolean {
        if (!hasClearance) {
            stable = 0
            cookieOnly = 0
            return false
        }
        if (pageState == "ok") {
            stable++
            if (stable >= requiredStable) return true
        } else {
            stable = 0
        }
        if (pageState != "wait") {
            cookieOnly++
        }
        return cookieOnly >= maxCookieOnlyPolls
    }
}

/** Úložiště cookies, které umí Cloudflare cookies vyčistit - rozhraním kvůli testům bez Androidu. */
interface CookieEditor {
    fun cookieHeader(url: String): String?
    fun set(url: String, cookie: String)
    fun flush()
}

object AndroidCookieEditor : CookieEditor {
    private fun manager(): CookieManager? = try { CookieManager.getInstance() } catch (_: Throwable) { null }
    override fun cookieHeader(url: String): String? = try { manager()?.getCookie(url) } catch (_: Throwable) { null }
    override fun set(url: String, cookie: String) { try { manager()?.setCookie(url, cookie) } catch (_: Throwable) { } }
    override fun flush() { try { manager()?.flush() } catch (_: Throwable) { } }
}

/**
 * Před novým pokusem o řešení se smažou staré Cloudflare cookies hostitele. Odmítnutá `cf_clearance` by jinak zůstala
 * ve sdíleném úložišti (a `WebViewCookieInterceptor` by ji dál posílal), takže by řešení hned "uspělo" na základě cookie,
 * kterou web už nechce.
 */
object CloudflareCookies {
    private val CLOUDFLARE_COOKIE = Regex("""^(cf_clearance|__cf_bm|_cfuvid|__cflb|cf_chl_.*|cf_ob_info|cf_use_ob)$""")

    fun isCloudflareCookie(name: String) = CLOUDFLARE_COOKIE.matches(name)

    fun clear(url: String, editor: CookieEditor = AndroidCookieEditor) {
        val host = url.toHttpUrlOrNull()?.host ?: return
        val names = editor.cookieHeader(url).orEmpty().split(';')
            .map { it.substringBefore('=').trim() }
            .filter { it.isNotEmpty() && isCloudflareCookie(it) }
            .distinct()
        if (names.isEmpty()) return
        val domains = hostAndParents(host)
        for (name in names) {
            editor.set(url, "$name=; Max-Age=0; Path=/")
            for (domain in domains) {
                editor.set(url, "$name=; Max-Age=0; Path=/; Domain=$domain")
                editor.set(url, "$name=; Max-Age=0; Path=/; Domain=.$domain")
            }
        }
        editor.flush()
    }

    /** `a.b.site.com` -> `a.b.site.com`, `b.site.com`, `site.com` (aspoň dvě části). */
    internal fun hostAndParents(host: String): List<String> {
        val labels = host.split('.')
        return (0..labels.size - 2).map { labels.drop(it).joinToString(".") }
    }
}
