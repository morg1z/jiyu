package com.haise.jiyu.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import com.haise.jiyu.BuildConfig
import com.haise.jiyu.data.db.AppDatabase
import com.haise.jiyu.data.db.CategoryDao
import com.haise.jiyu.data.db.ChapterDao
import com.haise.jiyu.data.db.CustomSourceDao
import com.haise.jiyu.data.db.GlossaryDao
import com.haise.jiyu.data.db.GlossarySuggestionDao
import com.haise.jiyu.data.db.MangaDao
import com.haise.jiyu.data.db.MangaNoteDao
import com.haise.jiyu.data.db.MangaTagDao
import com.haise.jiyu.data.db.ReadHistoryDao
import com.haise.jiyu.data.db.SourceResolutionDao
import com.haise.jiyu.data.db.TranslatedNovelDao
import com.haise.jiyu.data.db.TranslatedPageDao
import com.haise.jiyu.util.SleepTimerManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import com.haise.jiyu.source.SourceHttp
import com.haise.jiyu.source.SourceRateLimitedException
import com.haise.jiyu.source.interceptor.CloudflareInterceptor
import com.haise.jiyu.source.interceptor.ComixImageInterceptor
import com.haise.jiyu.source.interceptor.DomainOverrideInterceptor
import com.haise.jiyu.source.interceptor.CacheLimitInterceptor
import com.haise.jiyu.source.interceptor.DomainOverrides
import com.haise.jiyu.source.interceptor.ImageCloudflareInterceptor
import com.haise.jiyu.source.interceptor.WebViewCookieInterceptor
import com.haise.jiyu.source.SourceSlowdown
import com.haise.jiyu.source.interceptor.ImageProxyConfig
import com.haise.jiyu.source.interceptor.ImageProxyInterceptor
import com.haise.jiyu.source.interceptor.NetworkProxyConfig
import com.haise.jiyu.source.interceptor.NoNetworkInterceptor
import com.haise.jiyu.source.interceptor.RateLimitInterceptor
import com.haise.jiyu.source.interceptor.SlowdownInterceptor
import com.haise.jiyu.source.interceptor.RetryInterceptor
import com.haise.jiyu.source.interceptor.SlowRequestLogInterceptor
import com.haise.jiyu.util.NetworkMonitor
import com.haise.jiyu.source.mangacloud.MangaCloudSession
import com.haise.jiyu.source.mangacloud.WebViewMangaCloudSession
import okhttp3.Cache
import okhttp3.CipherSuite
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.TlsVersion
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Qualifier
import javax.inject.Singleton
import io.github.jan.supabase.gotrue.auth

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class BaseHttpClient

/**
 * Klient jen pro stahování bajtů obrázků (Coil - covery i stránky kapitol), oddělený od
 * [provideOkHttpClient] použitého pro scraping HTML zdrojů. Na rozdíl od něj NEMÁ
 * RetryInterceptor (3× opakování celého řetězce včetně Cloudflare řešení dokázalo natáhnout
 * jeden nenačtený obrázek na přes minutu - appka na to působila "několikanásobně pomaleji"
 * než srovnatelné čtečky) ani vlastní ThrottleInterceptor (OkHttpův vestavěný Dispatcher už
 * defaultně limituje 5 souběžných požadavků na hostitele, takže dělal jen duplicitní práci).
 * HotlinkRefererInterceptor a CloudflareInterceptor zůstávají - obrázkové CDN je taky občas
 * vyžadují/mají za Cloudflare.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ImageHttpClient

/**
 * Klient pro volitelný "bring your own key" vlastní LLM endpoint (viz [com.haise.jiyu.translate.ByokTranslateClient],
 * item 14 v plánu) - uživatelem zadaná URL, klidně lokální síť/self-hosted server (Ollama,
 * LM Studio...), ne veřejné CDN za Cloudflare. Proto BEZ [CloudflareInterceptor]/vlastního
 * DNS (mohly by rozbít resolving lokální/privátní adresy) a BEZ [RetryInterceptor] (opakování
 * requestu na PLACENÉ uživatelovo API při network chybě by ho mohlo zbytečně vyúčtovat
 * dvakrát) - jen delší read timeout, protože lokální/pomalejší modely můžou generovat desítky
 * sekund.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class LlmHttpClient

/**
 * Klient pro překladový proxy (Supabase edge function translate-proxy - viz GroqTranslateClient a
 * GeminiTranslateClient). Sdílený výchozí klient se pro něj nehodil hned ve třech věcech (audit nálezy
 * JIYU-NET-2/NET-3): (1) jeho [RateLimitInterceptor] házel při 429 SourceRateLimitedException dřív, než
 * odpověď došla ke kódu klientů, takže jejich větev "kvóta vyčerpána" (markAllUnavailable +
 * RateLimitedException) byla mrtvá; (2) [RetryInterceptor] opakoval každý IOException 3× bez prodlevy
 * uvnitř klientských MAX_ATTEMPTS = 2, takže z jednoho překladu bylo až 6 POSTů a proxy dál generovala
 * pro každý opuštěný pokus a pálila sdílenou kvótu; (3) 30s read timeout je na odpověď LLM krátký.
 * Proto tady BEZ Retry/RateLimit/Throttle a s delším timeoutem; opakování řeší jen klient, jednou a s prodlevou.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class TranslateProxyHttpClient

/**
 * Čistý HTTPS klient vyhrazený pro OAuth/tracker API (MAL, Kitsu, AniList, MangaUpdates,
 * ComicK Library) a kontrolu/stahování aktualizací z GitHubu. Záměrně NEMÁ scrapovací
 * interceptory (`DomainOverrideInterceptor`, `WebViewCookieInterceptor`, `CloudflareInterceptor`,
 * `HotlinkRefererInterceptor` ani uživatelskou scraping proxy), aby nemohly unikat sdílené
 * WebView cookies, přesměrovávat API domény ani posílat OAuth tokeny přes cizí scraping proxy.
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApiHttpClient

/**
 * Zapnutí DNS-over-HTTPS (výchozí zapnuto) - čtou ho klienti na vlákně OkHttp, proto
 * jen `@Volatile` příznak jako u [com.haise.jiyu.source.interceptor.ImageProxyConfig].
 */
@Singleton
class DnsOverHttpsConfig @Inject constructor() {
    @Volatile
    var enabled: Boolean = true
}

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Omezuje pocet soubezne rozjetych pozadavku na stejny host - bez toho umi
 * napr. Hitomi.La zdroj poslat 25 paralelnich pozadavku na stejnou domenu
 * najednou (getPopular natahuje 25 galleryblock karet soubezne), coz je
 * presne vzorec, ktery spousti IP-based rate limiting na strane serveru.
 * Semafor drzi permit po celou dobu chain.proceed() vcetne pripadneho
 * Cloudflare WebView reseni (ktere je tim padem taky prirozene serializovane
 * per-host), ale requesty na JINE domeny nijak neomezuje.
 */
private class ThrottleInterceptor(private val maxConcurrentPerHost: Int = 5) : Interceptor {
    // LruCache (ne ConcurrentHashMap) - appka za dobu behu mluvi s desitkami zdroju + jejich
    // CDN hostiteli, bez stropu by mapa rostla neomezene po celou dobu behu procesu (audit
    // nalez). Evikce zaznamu NEPOSKODI prave bezici pozadavek - ten uz drzi PRIMOU referenci
    // na svuj Semaphore objekt, .release() na ni funguje bez ohledu na to, jestli jeste je
    // v mape. Nejhorsi dusledek evikce je, ze se pro znovu-navstiveneho hostitele vytvori
    // novy semafor od nuly - prijatelny kompromis oproti neomezenemu rustu.
    private val semaphores = object : android.util.LruCache<String, Semaphore>(MAX_TRACKED_HOSTS) {}

    override fun intercept(chain: Interceptor.Chain): Response {
        val host = chain.request().url.host
        val semaphore = synchronized(semaphores) {
            semaphores.get(host) ?: Semaphore(maxConcurrentPerHost).also { semaphores.put(host, it) }
        }
        semaphore.acquire()
        try {
            return chain.proceed(chain.request())
        } finally {
            semaphore.release()
        }
    }

    private companion object {
        const val MAX_TRACKED_HOSTS = 64
    }
}

/**
 * Některé CDN vyžadují konkrétní Referer, jinak vrací 403 (hotlink protection) -
 * projevuje se jako "obrázek se nikdy nenačte" pro obálky/thumbnaily, protože
 * Coil sdílí tenhle stejný OkHttpClient. Referer se nastaví jen když ho
 * request ještě nemá (aby to nerozbilo zdroje, které si ho nastavují samy).
 */
// internal (ne private) - LiveSourceSmokeTest je potrebuje pro věrnou repliku
// HotlinkRefererInterceptor, jinak jsou 403 na hotlink-CDN falešné WARNy.
internal val hotlinkReferers = mapOf(
    "webtoon-phinf.pstatic.net" to "https://www.webtoons.com/",
    // image-comic.pstatic.net (Naver Webtoon KR CDN) vraci bez Refereru 403 - overeno
    // zive 2026-12-22 (C4). Stejny CDN operator jako webtoons.com vyse.
    "image-comic.pstatic.net" to "https://comic.naver.com/",
    "comicbookplus.com" to "https://comicbookplus.com/",
    "cdn.readdetectiveconan.com" to "https://mangapill.com/",
    // Audit 2026-07-27 (6d) - dohledane CDN domeny chybejici v mape:
    "cdn.manhwaz.com" to "https://manhwaz.com/",
    "data.tnlycdn.com" to "https://toonily.com/",
    "shadowabyss.com" to "https://kuramanga.com/",
    "cdn.manhuabuddy.com" to "https://manhuabuddy.com/",
    // weebcentral obrazky prochazely i bez Refereru pri testu, ale pridano
    // defenzivne - hotlink ochrana bezi na strane CDN a muze byt nekonzistentni.
    "hot.planeptune.us" to "https://weebcentral.com/",
    // fmcdn.mfcdn.net (FanFox/mangafox CDN) vraci bez Refereru 403 i na tokenizovane
    // signed URLs - overeno zive 2026-12-23: HTTP 403 bez, HTTP 200 s Referer
    // fanfox.net (dokonce i bez tokenu). Prubenem byl nalez z UI testu na telefonu:
    // FanFox obalky nenabehly ani po 30 s cekani.
    "fmcdn.mfcdn.net" to "https://fanfox.net/",
    // img.manhwa210.com (Cloudflare) vyzaduje Referer s koncovym lomitkem
    // (overeno zive 2026-12-23: bez Refereru i s "https://manhwa210.com" bez "/"
    // vraci 403, s "https://manhwa210.com/" vraci 200 image/jpeg).
    "img.manhwa210.com" to "https://manhwa210.com/",
    // ext:mangacrazy (mangacrazy.net) hotlinkuje stranky primo z cdn.mangadistrict.com -
    // nginx na cdn.mangadistrict.com za Referer mangacrazy.net vraci HTTP 429
    // (Retry-After: 3600), zatimco s Refererem https://mangadistrict.com/ vraci 200
    // image/jpeg i v davce (overeno zive 2026-12-23).
    "cdn.mangadistrict.com" to "https://mangadistrict.com/",
)

// Hitomi.La serví thumbnaily (tn.*) i plné stránky (w1.*/w2.*/…) na
// libovolně pojmenovaných subdoménách gold-usergeneratedcontent.net -
// match je proto podle přípony domény, ne přesného hostu.
internal val hotlinkRefererSuffixes = mapOf(
    // zjcdn.mangafox.me serviruje tokenizovane stranky kapitol FanFox readeru
    // (chapterfun.ashx -> packovany JS) - bez Refereru fanfox.net vraci 403
    // text/html i na platne tokenizovane URL, s nim 200 image/jpeg (overeno zive
    // 2026-12-23; nalez z on-device verifikace - chapter images padaly
    // CloudflareBlockedException). Suffix match pokryva apex i shard subdomeny.
    "mangafox.me" to "https://fanfox.net/",
    "gold-usergeneratedcontent.net" to "https://hitomi.la/",
    // MangaTown obrazky bezi na ruznych CDN subdomenach mangahere sit (zjcdn.mangahere.org,
    // fmcdn.mangahere.com, ...) - suffix match pokryje obe TLD varianty.
    "mangahere.org" to "https://www.mangatown.com/",
    "mangahere.com" to "https://www.mangatown.com/",
    // Comizy (drive MangaBuddy) servi obrazky na x{N}.cmzcdn.org a nove (2026-12)
    // na {ax..ex}.cmzcdna.site / cmzcdnb.site (403 bez Refereru, 200 s Refererem
    // https://comizy.io/) - suffix match pokryje vsechny varianty.
    "cmzcdn.org" to "https://comizy.io/",
    "cmzcdna.site" to "https://comizy.io/",
    "cmzcdnb.site" to "https://comizy.io/",
    // MangaDoom servi obrazky na nahodne pojmenovanych subdomenach redirectto.cc
    // (napr. 9giiu0g54k8c.redirectto.cc) - suffix match pokryje vsechny varianty.
    "redirectto.cc" to "https://manga-doom.com/",
    // LikeManga -> Mgread.io: obrazky kapitol na mg.mgread.io (a starsi like.mgread.io)
    // vraci HTTP 403 bez Refereru (overeno zive 2026-12-15).
    "mgread.io" to "https://mgread.io/",
    // comix CDN (static.comix.li apod.) - pokryje hlavni domenu i subdomeny.
    // Domena se 2026-12 premistila z .to na .li (comix.to presmerovava na /user/domain-move).
    "comix.li" to "https://comix.li/",
    // weebcentral obrazky bezi na subdomenach planeptune.us / lowee.us - suffix
    // match pokryje hot.planeptune.us, scans-hot.planeptune.us, official.lowee.us apod.
    "planeptune.us" to "https://weebcentral.com/",
    "lowee.us" to "https://weebcentral.com/",
    // AsuraScans CDN (cdn.asurascans.com) - vyzaduje browser UA + Referer na asurascans.com.
    "asurascans.com" to "https://asurascans.com/",
    // ComicKArt CDN (cdn1/cdn2/n1.comicknew.pictures) - obalky i stranky kapitol
    // vraci 403 bez Refereru na comick.art (overeno zive 2026-09-27: bez nej 403,
    // s nim 200). Suffix match pokryje vsechny cislovane subdomeny.
    "comicknew.pictures" to "https://comick.art/",
    // MangaFire v2 stranky kapitol bezi na subdomenach mfcdn1-3.xyz (napr. k99.mfcdn1.xyz,
    // m3z.mfcdn2.xyz, o48.mfcdn3.xyz) a bez Refereru na mangafire.to vraci HTTP 403
    // (overeno zive 2026-12-23 na vsech trech shardech: bez ref 403, s ref 404 na
    // neexistujici ceste - tj. referer gate projde; mfcdn4+ zatim DNS neexistuji).
    "mfcdn1.xyz" to "https://mangafire.to/",
    "mfcdn2.xyz" to "https://mangafire.to/",
    "mfcdn3.xyz" to "https://mangafire.to/",
    // Komikindo.live -> komikindo.blog: obrazky na linksaya.com / img8.linksaya.com
    // vraci 403 bez Refereru i se starym komikindo.live, 200 s komikindo.blog
    // (overeno zive 2026-12-23). Suffix match pokryje apex i cislovane subdomeny.
    "linksaya.com" to "https://komikindo.blog/",
)

// MangaK servi obrazky na rx.{nahodne-slovo}.org a nove (2026-12) i na
// tx.{nahodne-slovo}.org (napr. tx.tvzkg.org - overeno zive: 403 bez Refereru,
// 200 s Refererem https://mangak.io/). CELA druha uroven domeny (ne jen
// subdomena) se meni chapter od chapteru, spolecny je jen prefix "rx." / "tx.".
internal val hotlinkRefererPrefixes = mapOf(
    "rx." to "https://mangak.io/",
    "tx." to "https://mangak.io/",
)

/**
 * OkHttpovo vychozi ConnectionSpec.MODERN_TLS pouziva uzsi a jinak
 * seřazenou sadu cipher suites, nez jakou v TLS ClientHello nabizi realny
 * Chrome na Androidu - anti-bot systemy (Cloudflare aj.) tohle pouzivaji
 * jako jeden ze signalu ("vypada to jako knihovna, ne prohlizec").
 * Tahle sada kopiruje poradi cipher suites, ktere Chrome pro Android
 * skutecne nabizi. POZOR: nejde o plnohodnotny JA3/TLS fingerprint spoofing -
 * presne poradi TLS extensions a GREASE hodnoty OkHttp/Conscrypt neumoznuje
 * ovlivnit (na to by bylo potreba vlastni TLS stack, napr. Cronet/BoringSSL),
 * a moderni Chrome (110+) navic poradi extensions sam nahodne mixuje prave
 * proto, aby JA3 fingerprinting znejistil. Tohle je tedy jen "co nejlepsi
 * priblizeni" pres verejne OkHttp API, ne exaktni klon.
 */
private val chromeLikeConnectionSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
    .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
    .cipherSuites(
        CipherSuite.TLS_AES_128_GCM_SHA256,
        CipherSuite.TLS_AES_256_GCM_SHA384,
        CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
        CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA,
        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA,
        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA,
        CipherSuite.TLS_RSA_WITH_AES_128_GCM_SHA256,
        CipherSuite.TLS_RSA_WITH_AES_256_GCM_SHA384,
        CipherSuite.TLS_RSA_WITH_AES_128_CBC_SHA,
        CipherSuite.TLS_RSA_WITH_AES_256_CBC_SHA,
    )
    .build()

/**
 * Přilepí WebView-cookie jen na reader-cdn.globalcomix.com (JEDINÝ obrázkový host, co ji potřebuje):
 * `/v1/readV3` vrátí Set-Cookie `gc_reader_auth` (JWT, path-scoped `/r/{releaseKey}/`), kterou
 * hlavní klient uloží do CookieManageru přes WebViewCookieInterceptor. Obecný WebViewCookieInterceptor
 * sem nepatří - dotaz na CookieManager u každého ze stovek obrázků je drahý (viz komentář výše).
 */
private class GlobalComixCdnCookieInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != "reader-cdn.globalcomix.com" || request.header("Cookie") != null) {
            return chain.proceed(request)
        }
        val cookie = try {
            com.haise.jiyu.source.interceptor.AndroidSharedCookieStore.cookiesFor(request.url.toString())
        } catch (_: Throwable) { null }
        return chain.proceed(
            if (cookie.isNullOrBlank()) request
            else request.newBuilder().header("Cookie", cookie).build()
        )
    }
}

internal class HotlinkRefererInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val builder = request.newBuilder()
        var modified = false

        // Coil / ImageHttpClient posila obrazkove pozadavky bez explicitniho User-Agent
        // (OkHttp pak doplni "okhttp/4.x"), coz Cloudflare/WAF obrazkove CDN (napr.
        // cdn.asurascans.com) odmitaji HTTP 403 (overeno zive: okhttp UA = 403, Chrome UA = 200).
        // Nastavujeme jen kdyz request vlastni User-Agent nema.
        if (request.header("User-Agent") == null) {
            // api/uploads.mangadex.org posilaji browser UA na edge challenge (302 -> HTML,
            // overeno zive 2026-12-16), takze pro ne plati opacne pravidlo nez pro obrazkova
            // CDN scanlatem: nebrowser UA klienta, ktery MangaDex primo vyzaduje.
            val host = request.url.host
            val userAgent = if (host == "mangadex.org" || host.endsWith(".mangadex.org")) {
                SourceHttp.USER_AGENT_APP
            } else {
                SourceHttp.USER_AGENT_DESKTOP
            }
            builder.header("User-Agent", userAgent)
            modified = true
        }

        val host = request.url.host
        val referer = hotlinkReferers[host]
            ?: hotlinkRefererSuffixes.entries.find { (suffix, _) -> host == suffix || host.endsWith(".$suffix") }?.value
            ?: hotlinkRefererPrefixes.entries.find { (prefix, _) -> host.startsWith(prefix) }?.value
        if (referer != null) {
            val existing = request.header("Referer")
            // ReaderViewModel posila homepageUrl zdroje (bez koncoveho lomitka nebo z jine
            // domeny, kdyz web hotlinkuje cizi CDN - napr. "https://manhwa210.com" bez "/"
            // na img.manhwa210.com -> 403). Presnejsi same-origin Referer (napr. URL kapitoly
            // na stejnem webu) zustava zachovan, jinak se doplni/opravi z hotlink mapy.
            if (existing == null || !existing.startsWith(referer, ignoreCase = true)) {
                builder.header("Referer", referer)
                modified = true
            }
        }

        return chain.proceed(if (modified) builder.build() else request)
    }
}

/**
 * Povýší `http://` požadavky na `https://` dřív, než opustí interceptor řetězec.
 *
 * Proč: `network_security_config.xml` zakazuje cleartext (`cleartextTrafficPermitted=false`),
 * takže jakýkoli holý HTTP požadavek platforma zablokuje ještě před odesláním - na zařízení
 * selže vždy, zatímco v JVM testech projde a vypadá zdravě (přesně tento rozpor ukázal
 * audit 2026-12-23: FanFox/MangaTown/MangaHome covers "200" v JVM, na telefonu nic).
 * Scanlation weby v HTML stále servírují cover/page URLs jako `http://` (mfcdn family aj.).
 *
 * Upgrade je bezpečný i globálně: čistě-HTTP server je dnes tak jako tak 100% rozbitý,
 * takže povýšení může selhání jen zmenšit (špatný cert/redirect zpět na http skončí stejným
 * failurem jako zablokovaný cleartext). CDN hosty, kvůli kterým to vzniklo, HTTPS podporují
 * (ověřeno živě: fmcdn.mfcdn.net, fmcdn.mangahere.com - 200/image).
 */
internal class HttpsUpgradeInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.isHttps) return chain.proceed(request)
        return chain.proceed(
            request.newBuilder().url(request.url.newBuilder().scheme("https").build()).build()
        )
    }
}

/**
 * `internal` (ne `private`) a mimo třídu, aby to šlo přímo zavolat z čistého JVM testu
 * (stejný vzor jako `isCloudflareBlocked` v `CloudflareInterceptor.kt`). Parsuje `Retry-After`
 * hlavičku - buď počet sekund (RFC 7231), nebo HTTP-date formát. `null`, když ani jedno
 * neodpovídá.
 */
internal fun parseRetryAfterMs(header: String): Long? {
    // coerceAtLeast(0) - poskozena/minula HTTP-date hlavicka (nebo zaporne cislo sekund) by
    // jinak vratila zaporny cas. Dnesnimu jedinemu volajicimu (Throwable.toFriendlyMessage,
    // ktery uz zapor/nulu bere stejne) na tom nezalezi, ale je to levna pojistka proti
    // budoucimu volajicimu, co by tenhle predpoklad necekane porusil.
    // coerceAtMost pred *1000 - obrovsky Retry-After (napr. "9999999999999") by pretekl
    // Long na zaporne cislo a coerceAtLeast(0) z nej udelal 0 ms ("necekej vubec").
    header.toLongOrNull()?.let { return (it.coerceAtMost(Long.MAX_VALUE / 1000) * 1000).coerceAtLeast(0) }
    return try {
        (ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0)
    } catch (_: Exception) {
        null
    }
}

/**
 * DNS-over-HTTPS přes Cloudflare - pomáhá na sítích, kde ISP/router DNS pro manga zdroje
 * blokuje nebo zpomaluje (běžné u některých poskytovatelů/zemí). Bootstrap IP adresy jsou
 * nutné, aby appka vůbec našla `cloudflare-dns.com` bez kruhové závislosti na DNS, které se
 * má teprve použít - stejné adresy, jaké má Cloudflare veřejně zdokumentované jako svůj
 * resolver (1.1.1.1/1.0.0.1). Při jakémkoli selhání DoH dotazu (`IOException` - nejen
 * `UnknownHostException`, ale i timeout/TLS chyba při komunikaci s cloudflare-dns.com samotným,
 * viz audit nalez) appka spadne zpátky na systémové DNS - DoH se tím nikdy nemůže appku
 * "zaseknout", jen v nejhorším případě nepomůže.
 */
private object CloudflareDoh : Dns {
    // Krátké timeouty: kdyby byl 1.1.1.1 na síti zablokovaný, výchozí 10s connect timeout by
    // zdržel první request; DoH pak spadne na systémové DNS (viz lookup).
    private val bootstrapClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    private val delegate: Dns by lazy {
        DnsOverHttps.Builder().client(bootstrapClient)
            .url("https://cloudflare-dns.com/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                listOfNotNull(
                    tryGetByIp("1.1.1.1"),
                    tryGetByIp("1.0.0.1"),
                    tryGetByIp("2606:4700:4700::1111"),
                    tryGetByIp("2606:4700:4700::1001"),
                ),
            )
            .build()
    }

    // Odpovědi se drží v paměti pár minut: každý nový hostitel (web, CDN obálek, CDN stránek) jinak stál jeden dotaz
    // na cloudflare-dns.com (desítky až stovky ms) i tehdy, když už ho appka před chvílí překládala.
    // LRU misto ConcurrentHashMap+clear() - naplneni drive vymazalo CELU cache na nulu
    // (vsechny hosty se pretre prekladal); tady vypadava jen nejdle nepouzita (audit).
    private val cache = com.haise.jiyu.util.boundedLruMap<String, Pair<List<InetAddress>, Long>>(MAX_CACHED_HOSTS)

    // Když DoH selže (typicky zablokované 1.1.1.1 na síti), každý další dotaz by čekal až 5 s na timeout, než se
    // spadne na systémové DNS. Po selhání se DoH na chvíli vypne a rovnou se použije systémové DNS.
    @Volatile private var dohDisabledUntilMs = 0L

    override fun lookup(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        cache[hostname]?.let { (addresses, expiresAt) -> if (expiresAt > now) return addresses }
        val addresses = if (now < dohDisabledUntilMs) {
            Dns.SYSTEM.lookup(hostname)
        } else {
            try {
                delegate.lookup(hostname)
            } catch (_: IOException) {
                dohDisabledUntilMs = now + DOH_BACKOFF_MS
                Dns.SYSTEM.lookup(hostname)
            }
        }
        cache[hostname] = addresses to now + DNS_CACHE_TTL_MS
        return addresses
    }

    private const val DNS_CACHE_TTL_MS = 5L * 60 * 1000
    private const val DOH_BACKOFF_MS = 60_000L
    private const val MAX_CACHED_HOSTS = 512

    private fun tryGetByIp(ip: String): InetAddress? = try {
        InetAddress.getByName(ip)
    } catch (_: UnknownHostException) {
        null
    }
}

/**
 * DNS resolvent přepínatelný za běhu (viz [DnsOverHttpsConfig] a přepínač v Nastavení zdrojů):
 * zapnuto = Cloudflare DoH, vypnuto = systémové DNS (hodí se tam, kde je 1.1.1.1 sama
 * zablokovaná, nebo při diagnóze, jestli problém je v DNS). Rozhodnutí se vyhodnocuje při
 * KAŽDÉM dotazu, takže přepínač platí okamžitě i pro už postavené klienty.
 */
private class ToggleableDns(private val config: DnsOverHttpsConfig) : Dns {
    override fun lookup(hostname: String): List<InetAddress> =
        if (config.enabled) CloudflareDoh.lookup(hostname) else Dns.SYSTEM.lookup(hostname)
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    @BaseHttpClient
    fun provideBaseHttpClient(
        dohConfig: DnsOverHttpsConfig,
    ): OkHttpClient = OkHttpClient.Builder()
        .connectionPool(okhttp3.ConnectionPool(32, 5, TimeUnit.MINUTES))
        .dns(ToggleableDns(dohConfig))
        .connectionSpecs(listOf(chromeLikeConnectionSpec, ConnectionSpec.COMPATIBLE_TLS))
        .build()

    @Provides
    @Singleton
    fun provideOkHttpClient(
        @ApplicationContext context: Context,
        @BaseHttpClient baseHttpClient: OkHttpClient,
        cloudflare: CloudflareInterceptor,
        domainOverrides: DomainOverrides,
        networkMonitor: NetworkMonitor,
        slowdown: SourceSlowdown,
        proxyConfig: NetworkProxyConfig,
    ): OkHttpClient = baseHttpClient.newBuilder()
        .proxySelector(proxyConfig.selector)
        .proxyAuthenticator(proxyConfig.authenticator)
        // HTTP cache zdrojů: podmíněné dotazy (ETag/Last-Modified -> 304) šetří přenos na slabém signálu a JSON API
        // zdrojů se cachuje. Zastaralý obsah hlídá CacheLimitInterceptor (max 10 min / vždy ověřit). Obrázky mají
        // vlastní cache v Coilu, proto ji @ImageHttpClient nemá.
        .cache(Cache(context.cacheDir.resolve("http_cache"), 50L * 1024 * 1024))
        .addNetworkInterceptor(CacheLimitInterceptor())
        // Connect timeout 15 s (dřív 30): mrtvé spojení se pozná dřív a RetryInterceptor stihne jeden druhý pokus.
        // Read timeout zůstává 30 s - pomalá mobilní síť může data posílat pomalu, ale průběžně.
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // callTimeout: host posilajici data "po kapkach" pod hranici readTimeoutu by bez
        // celkoveho stropu drzel ThrottleInterceptor permit i dispatcher vlakno donekonecna
        // (audit - 5 pomalych odpovedi = mrtvy host pro celou appku). 150 s protoze uvnitr
        // retezce muze bezet Cloudflare solve (silent ~18 s + interaktivni dialog az ~90 s)
        // + samotne cteni 30 s.
        .callTimeout(150, TimeUnit.SECONDS)
        .addInterceptor(HttpsUpgradeInterceptor())
        .addInterceptor(DomainOverrideInterceptor(domainOverrides))
        .addInterceptor(NoNetworkInterceptor { networkMonitor.isOnline })
        .apply { if (BuildConfig.DEBUG) addInterceptor(SlowRequestLogInterceptor()) }
        .addInterceptor(SlowdownInterceptor(slowdown))
        .addInterceptor(WebViewCookieInterceptor())
        // Cloudflare PŘED Throttle/Retry: řešení výzvy (tiché až 18 s + dialog až 90 s) pak nedrží povolení hostitele
        // a RetryInterceptor ho neopakuje - opakují se jen skutečné síťové pokusy uvnitř.
        .addInterceptor(cloudflare)
        // Retry VNE Throttle (driv naopak): permit se drzel pres celou backoff prodlevu
        // mezi pokusy, takze flapujici host vyplnil vsech 5 per-host slotu cekajicimi
        // vlakny a skutecne requesty na nej se vezly (audit #22). Permit se ted drzi
        // jen po dobu jednoho pokusu.
        .addInterceptor(RetryInterceptor())
        .addInterceptor(ThrottleInterceptor(maxConcurrentPerHost = 5))
        .addInterceptor(RateLimitInterceptor(slowdown))
        .addInterceptor(HotlinkRefererInterceptor())
        .build()

    @Provides
    @Singleton
    @ImageHttpClient
    fun provideImageHttpClient(
        @BaseHttpClient baseHttpClient: OkHttpClient,
        cloudflare: CloudflareInterceptor,
        domainOverrides: DomainOverrides,
        networkMonitor: NetworkMonitor,
        slowdown: SourceSlowdown,
        imageProxyConfig: ImageProxyConfig,
        proxyConfig: NetworkProxyConfig,
    ): OkHttpClient = baseHttpClient.newBuilder()
        .proxySelector(proxyConfig.selector)
        .proxyAuthenticator(proxyConfig.authenticator)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // callTimeout ohranicuje CELKOVY cas requestu (connect+write+read dohromady), na
        // rozdil od readTimeout vyse (ktery hlida jen mezeru MEZI jednotlivymi byte cteni).
        // Spojeni, ktere "kape" data kousek pod hranici readTimeoutu, by jinak mohlo bezet
        // podstatne dele nez 30s a bez konce - presne pripad pomale/kolisave mobilni site.
        // Zamerne BEZ navratu RetryInterceptoru (viz komentar tridy vyse) - jde jen o strop
        // jednoho pokusu, ne o opakovani.
        // 120 s (dřív 45): stránky webtoonu bývají 3-5 MB a čtečka jich tahá několik souběžně - na pomalejším
        // mobilním připojení se sdílená rychlost rozdělí a jeden obrázek pak trvá přes 45 s, takže
        // se stránka "nenačetla", i když spojení běželo. Zaseknuté spojení pořád hlídá readTimeout (30 s
        // bez dat), tenhle strop je jen pojistka proti pomalému, ale živému stahování.
        .callTimeout(120, TimeUnit.SECONDS)
        .addInterceptor(HttpsUpgradeInterceptor())
        .addInterceptor(DomainOverrideInterceptor(domainOverrides))
        .addInterceptor(NoNetworkInterceptor { networkMonitor.isOnline })
        .apply { if (BuildConfig.DEBUG) addInterceptor(SlowRequestLogInterceptor()) }
        .addInterceptor(SlowdownInterceptor(slowdown))
        // Volitelný úsporný režim obrázků (výchozí vypnuto) - před cookies/Cloudflare, aby požadavek na proxy
        // nenesl cookies zdroje a při selhání šel původní požadavek celým řetězcem jako dřív.
        .addInterceptor(ImageProxyInterceptor(imageProxyConfig))
        // Bez WebViewCookieInterceptor: obrázky (desítky obálek a log najednou) nepotřebují session cookies a dotaz
        // na CookieManager je při stovkách požadavků zbytečně drahý. Hotlink ochrany řeší Referer.
        // Výjimka: reader-cdn.globalcomix.com - stránky GlobalComix vyžadují JWT cookie gc_reader_auth,
        // kterou /v1/readV3 uložil do CookieManageru scoped na /r/{key}/ (viz GlobalComixSource).
        .addInterceptor(GlobalComixCdnCookieInterceptor())
        .addInterceptor(RateLimitInterceptor(slowdown))
        .addInterceptor(HotlinkRefererInterceptor())
        // comix.to stranky kapitol: desifrovani x-enc-* XORu a 5x5 dlaždic podle response
        // hlavicek (vlastni hlavicky zadne jine CDN nenosi, takze ostatni obrazky prochazi beze zmeny).
        .addInterceptor(ComixImageInterceptor())
        // Obrázky Cloudflare výzvy NEŘEŠÍ (žádný WebView/dialog/zámek hostitele) - jen použijí už získanou clearance
        // a jinak rychle selžou; jinak by čekající obrázek držel vlákno a slot hostitele a zdržel obálky i loga.
        .addInterceptor(ImageCloudflareInterceptor(cloudflare))
        // Víc souběžných požadavků na jednoho hostitele (výchozí 5): obálky, loga a stránky kapitoly často sdílejí
        // jedno CDN a při pár pomalých stránkách by jinak ostatní obrázky čekaly ve frontě.
        .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 10 })
        .build()

    /**
     * Proxy vyzaduje JWT PRIHLASENEHO uzivatele (viz translate-proxy
     * `isAuthenticatedUserJwt` - anon klic odmitne 401). Prepsi "Bearer anon"
     * z Requestu za access token aktivni session; bez session zustava anon a
     * proxy odpovi auth_required (klient dopadne jako provider-down chyba).
     */
    internal class TranslateAuthInterceptor(
        private val accessTokenProvider: () -> String?,
        private val proxyHost: String?,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            // Fail-fast plati jen pro volani na proxy hosta. Stejny klient obsluhuje i
            // keyless Google-Web gtx endpoint (viz GoogleWebTranslateClient) - ten bez
            // session fungovat MA, je to posledni zachrana odhlaseneho uzivatele.
            if (request.url.host != proxyHost) return chain.proceed(request)
            val token = accessTokenProvider()
                // Bez session je vysledek proxy voleb predem jisty: translate-proxy
                // isAuthenticatedUserJwt pozaduje role=authenticated, anon klic dostane
                // 401 auth_required. Posilat to pres sit znamenalo per-lane per-batch
                // roundtrips (u vision laní i s uploadem mega base64 pred zamítnutím) -
                // audit: batch bez session "visel" ~2 minuty. Synteticka 401 ma identicky
                // dopad na chainu (lane miss bez retry - 4xx neni 5xx), ale je zdarma.
                // Session se cte cerstve pri kazdem requestu - sign-in/out se projevi
                // okamzite, zadny circuit state neni treba resetovat.
                ?: return Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body(
                        """{"translations":[],"error":"auth_required"}"""
                            .toResponseBody("application/json".toMediaType()),
                    )
                    .build()
            return chain.proceed(
                request.newBuilder().header("Authorization", "Bearer $token").build(),
            )
        }
    }

    /**
     * Host supabase projektu pro diskriminaci fail-fast auth v [TranslateAuthInterceptor].
     * Malformed/placeholder URL -> null -> zadne volani se za proxy nepovazuje, fail-fast
     * se nikdy nespusti a chovani degraduje na puvodni (real roundtrips), ne na crash.
     */
    private fun proxyHost(): String? = runCatching {
        BuildConfig.SUPABASE_URL.toHttpUrl().host.takeIf {
            it.isNotBlank() && !BuildConfig.SUPABASE_URL.contains("placeholder")
        }
    }.getOrNull()

    @Provides
    @Singleton
    @ApiHttpClient
    fun provideApiHttpClient(
        @BaseHttpClient baseHttpClient: OkHttpClient,
        networkMonitor: NetworkMonitor,
    ): OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .addInterceptor(HttpsUpgradeInterceptor())
        .addInterceptor(NoNetworkInterceptor { networkMonitor.isOnline })
        .build()

    @Provides
    @Singleton
    @TranslateProxyHttpClient
    fun provideTranslateProxyHttpClient(
        @BaseHttpClient baseHttpClient: OkHttpClient,
        networkMonitor: NetworkMonitor,
        supabase: io.github.jan.supabase.SupabaseClient,
    ): OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .callTimeout(150, TimeUnit.SECONDS)
        // Offline = selhat hned, ne až po 30s connect timeoutu - překlad bez sítě stejně
        // nemá šanci a čekání jen zdržuje fallback na další provider.
        .addInterceptor(NoNetworkInterceptor { networkMonitor.isOnline })
        .addInterceptor(TranslateAuthInterceptor({ supabase.auth.currentSessionOrNull()?.accessToken }, proxyHost()))
        .build()

    @Provides
    @Singleton
    @LlmHttpClient
    fun provideLlmHttpClient(
        @BaseHttpClient baseHttpClient: OkHttpClient,
    ): OkHttpClient = baseHttpClient.newBuilder()
        // Zachovat systémové DNS — lokální LAN BYOK server nesmí jít přes Cloudflare DoH,
        // zatímco ConnectionPool a Dispatcher sdílí s @BaseHttpClient.
        .dns(Dns.SYSTEM)
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        // Celkový strop jednoho volání: readTimeout hlídá jen ticho MEZI bajty - lokální
        // model streamující "po kapkách" by bez něj visel neomezeně. NoNetworkInterceptor
        // sem záměrně nepatří - BYOK endpoint bývá na LAN, kde "bez internetu" neznamená
        // nedostupný server.
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "jiyu.db")
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            // Nejnizsi registrovana migrace je 3->4 - instalace, ktera by (teoreticky, appka
            // od te doby vydala uz 120+ verzi) porad sedela na DB verzi 1 nebo 2, by jinak
            // spadla na "migrace nenalezena" pri kazdem startu, misto aby normalne nabehla.
            // Radsi cista prestavba DB (ztrata jen lokalni cache u extremne stare instalace)
            // nez tvrdy pad - viz audit nalez "chybejici migrace 1->2/2->3".
            .fallbackToDestructiveMigrationFrom(1, 2)
            .build()

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.settingsDataStore

    @Provides
    @Singleton
    fun provideComixPageRunner(impl: com.haise.jiyu.source.comix.ComixWebViewRunner):
        com.haise.jiyu.source.comix.ComixPageRunner = impl

    @Provides
    @Singleton
    fun provideMangaFireKeyHarvester(impl: com.haise.jiyu.source.mangafire.WebViewMangaFireKeyHarvester):
        com.haise.jiyu.source.mangafire.MangaFireKeyHarvester = impl

    @Provides fun provideMangaDao(db: AppDatabase): MangaDao = db.mangaDao()
    @Provides fun provideChapterDao(db: AppDatabase): ChapterDao = db.chapterDao()
    @Provides fun provideTranslatedPageDao(db: AppDatabase): TranslatedPageDao = db.translatedPageDao()
    @Provides fun provideTranslatedNovelDao(db: AppDatabase): TranslatedNovelDao = db.translatedNovelDao()
    @Provides fun provideGlossaryDao(db: AppDatabase): GlossaryDao = db.glossaryDao()
    @Provides fun provideGlossarySuggestionDao(db: AppDatabase): GlossarySuggestionDao = db.glossarySuggestionDao()
    @Provides fun provideManualTranslationDao(db: AppDatabase): com.haise.jiyu.data.db.ManualTranslationDao = db.manualTranslationDao()
    @Provides fun provideCategoryDao(db: AppDatabase): CategoryDao = db.categoryDao()
    @Provides fun provideCustomSourceDao(db: AppDatabase): CustomSourceDao = db.customSourceDao()
    @Provides fun provideReadHistoryDao(db: AppDatabase): ReadHistoryDao = db.readHistoryDao()
    @Provides fun provideSourceResolutionDao(db: AppDatabase): SourceResolutionDao = db.sourceResolutionDao()
    @Provides fun provideMangaNoteDao(db: AppDatabase): MangaNoteDao = db.mangaNoteDao()
    @Provides fun provideMangaTagDao(db: AppDatabase): MangaTagDao = db.mangaTagDao()
    @Provides fun providePageBookmarkDao(db: AppDatabase): com.haise.jiyu.data.db.PageBookmarkDao = db.pageBookmarkDao()

    @Provides
    @Singleton
    fun provideSleepTimerManager(): SleepTimerManager = SleepTimerManager()

    @Provides
    @Singleton
    fun provideMangaCloudSession(
        @ApplicationContext context: Context,
        dataStore: DataStore<Preferences>,
    ): MangaCloudSession = WebViewMangaCloudSession(context, dataStore)
}
