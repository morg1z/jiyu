package com.haise.jiyu.source.comix

/**
 * JavaScript injektovaný do stránek comix.to ve skrytém WebView ([ComixWebViewRunner]).
 * Stránka podepisuje a dešifruje API requesty vlastním modulem, který se skládá za
 * běhu z `env-*.js` bundlu a crypto materiálu rotujícího s každým deployi webu -
 * proto se materiál nehardkóduje, ale zachytává hookem na `window.atob`.
 *
 * Skripty jsou přesným portem ověřeného Kotatsu-Redo ComixParseru (BROWSE/PAGE
 * capture + CHAPTER script), akorát výsledek nevrací přes URL fragment, ale přes
 * `window.__jiyuComixPass(json)` / `__jiyuComixFail(msg)` - ty volají
 * `JiyuComixBridge` (addJavascriptInterface) a zároveň ukládají do
 * `window.__jiyuComixResult/__jiyuComixError` pro polling fallback.
 */
object ComixScripts {

    private const val POLL_TICKS = 300

    /** JSON literal pro vložení stringu do skriptu. */
    fun jsString(value: String?): String =
        value?.let { org.json.JSONObject.quote(it) } ?: "null"

    /**
     * Detekce blokovacích stavů stránky podle stabilních DOM markerů (ne
     * lokalizovaných titulků). Sdílené všemi capture skripty.
     */
    private const val CLOUDFLARE_DETECT_JS = """
        const isCloudflareChallenge = () => {
            try {
                return !!document.querySelector(
                    '#challenge-form, #challenge-running, #challenge-error-title, #challenge-error-text, ' +
                    '#cf-challenge-running, .cf-browser-verification, .cf-turnstile, ' +
                    'form[action*="__cf_chl"], input[name="cf-turnstile-response"], ' +
                    'script[src*="challenge-platform"], script[src*="turnstile"], ' +
                    '[src*="challenges.cloudflare.com"]'
                );
            } catch (e) { return false; }
        };
        const isWebViewLoadError = () => {
            try {
                const uri = String(document.documentURI || '');
                return uri.indexOf('chrome-error://') === 0 || !!document.querySelector(
                    '#main-frame-error, #error-information-popup-container, body.neterror'
                );
            } catch (e) { return false; }
        };
    """

    /**
     * Injektuje se jako úplně první <script> do HTML - běží před vlastními
     * skripty stránky, takže hook na atob() zachytí crypto inicializaci.
     * [contentFilter] nastaví localStorage `settings_v2`, aby server vracel
     * tituly daného ratingu (web drží filtr klient-side).
     */
    fun bootstrap(contentFilter: String?): String = """
        <script>
        (function () {
            if (window.__jiyuComixBoot) return;
            window.__jiyuComixBoot = true;
            try {
                var rating = ${jsString(contentFilter)};
                if (rating) {
                    var settings = { state: { contentFilter: rating }, version: 0 };
                    window.localStorage.setItem('settings_v2', JSON.stringify(settings));
                }
            } catch (e) {}
            var captures = [];
            var origAtob = window.atob ? window.atob.bind(window) : null;
            if (origAtob) {
                window.atob = function (v) {
                    var d = origAtob(v);
                    try {
                        var b = Array.from(d, function (c) { return c.charCodeAt(0) & 255; });
                        if (b.length === 256 || b.length === 24 || b.length === 32) captures.push(b);
                    } catch (e) {}
                    return d;
                };
            }
            window.__jiyuComixMaterial = function () {
                var sboxes = captures.filter(function (x) { return x.length === 256; }).slice(0, 3);
                var keys = captures.filter(function (x) { return x.length === 24 || x.length === 32; }).slice(0, 3);
                return (sboxes.length === 3 && keys.length === 3) ? { sboxes: sboxes, keys: keys } : null;
            };
            // Vysledek se uklada i do window.__jiyuComixResult/__jiyuComixError -
            // runner ho muze vycist evaluateJavascript pollingem, kdyby JS bridge
            // interface z jakehokoli duvodu nebyl dostupny.
            window.__jiyuComixPass = function (payload) {
                try {
                    var json = JSON.stringify({
                        payload: String(payload),
                        material: window.__jiyuComixMaterial(),
                    });
                    window.__jiyuComixResult = json;
                    try { window.JiyuComixBridge.pass(json); } catch (e) {}
                } catch (e) {
                    window.__jiyuComixFail('bridge: ' + e);
                }
            };
            window.__jiyuComixFail = function (err) {
                try {
                    var msg = String((err && err.message) || err);
                    window.__jiyuComixError = msg;
                    try { window.JiyuComixBridge.fail(msg); } catch (e) {}
                } catch (e) {}
            };
        })();
        </script>
    """.trimIndent()

    /**
     * Zachytává výsledek `/api/v1/manga` (browse/search): hookuje `JSON.parse`
     * (chytá dešifrované objekty z response interceptoru stránky), `fetch` a
     * `XMLHttpRequest` (chytá plain odpovědi) a jako zálohu polluje
     * `script#initial-data`. Vrací kompaktní `{result:{items:[...]}}`.
     */
    fun browseCapture(): String = """
        <script>
        (async () => {
            const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
$CLOUDFLARE_DETECT_JS
            if (isWebViewLoadError()) { window.__jiyuComixFail('neterror'); return; }
            if (isCloudflareChallenge()) { window.__jiyuComixFail('CLOUDFLARE'); return; }
            const original = JSON.parse;
            let captured = null;
            const compactNamedItems = (values) => {
                if (!Array.isArray(values)) return undefined;
                return values.map((value) => {
                    if (!value || typeof value !== 'object') return null;
                    const item = {};
                    if (value.id != null) item.id = value.id;
                    if (value.title) item.title = value.title;
                    else if (value.name) item.name = value.name;
                    return item;
                }).filter((value) => value && (value.title || value.name));
            };
            const compactItem = (item) => {
                const result = {
                    hid: item.hid || item.hash_id || '',
                    title: item.title || ''
                };
                if (item.synopsis) result.synopsis = item.synopsis;
                if (item.status) result.status = item.status;
                if (item.type) result.type = item.type;
                if (item.year) result.year = item.year;
                if (item.latestChapter != null) result.latestChapter = item.latestChapter;
                if (item.rank != null) result.rank = item.rank;
                if (item.followsTotal != null) result.followsTotal = item.followsTotal;
                if (item.contentRating) result.contentRating = item.contentRating;
                if (item.ratedAvg != null) result.ratedAvg = item.ratedAvg;
                else if (item.rated_avg != null) result.rated_avg = item.rated_avg;
                if (item.poster && typeof item.poster === 'object') {
                    result.poster = {};
                    if (item.poster.large) result.poster.large = item.poster.large;
                    if (item.poster.medium) result.poster.medium = item.poster.medium;
                    if (item.poster.small) result.poster.small = item.poster.small;
                }
                const termKeys = ['genres', 'genre', 'tags', 'theme', 'demographics', 'demographic', 'formats'];
                for (const key of termKeys) {
                    const values = compactNamedItems(item[key]);
                    if (values && values.length) result[key] = values;
                }
                const authors = compactNamedItems(item.authors || item.author);
                if (authors && authors.length) result.authors = authors;
                const artists = compactNamedItems(item.artists || item.artist);
                if (artists && artists.length) result.artists = artists;
                return result;
            };
            const take = (obj) => {
                if (captured) return true;
                try {
                    const items = obj && obj.result && obj.result.items;
                    if (Array.isArray(items) && items.length > 0) {
                        captured = JSON.stringify({ result: { items: items.map(compactItem) } });
                        return true;
                    }
                } catch (e) {}
                return false;
            };
            JSON.parse = function () {
                const parsed = original.apply(this, arguments);
                take(parsed);
                return parsed;
            };
            if (typeof window.fetch === 'function') {
                const originalFetch = window.fetch;
                window.fetch = function () {
                    return originalFetch.apply(this, arguments).then((response) => {
                        try {
                            response.clone().text().then((text) => {
                                try { take(original(text)); } catch (e) {}
                            }).catch(() => {});
                        } catch (e) {}
                        return response;
                    });
                };
            }
            const originalSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.send = function () {
                this.addEventListener('load', function () {
                    try { take(original(this.responseText)); } catch (e) {}
                });
                return originalSend.apply(this, arguments);
            };
            for (let i = 0; i < $POLL_TICKS; i++) {
                if (captured) { window.__jiyuComixPass(captured); return; }
                if (isWebViewLoadError()) { window.__jiyuComixFail('neterror'); return; }
                if (isCloudflareChallenge()) { window.__jiyuComixFail('CLOUDFLARE'); return; }
                try {
                    const node = document.querySelector('script#initial-data');
                    if (node && node.textContent) {
                        const queries = original(node.textContent).queries;
                        if (queries) {
                            for (const k in queries) {
                                if (take(queries[k]) || take({ result: queries[k] })) break;
                            }
                        }
                    }
                } catch (e) {}
                await sleep(100);
            }
            window.__jiyuComixFail('no browse data captured');
        })();
        </script>
    """.trimIndent()

    /**
     * Stejná technika pro reader stránku - zachytává payload poznatelný podle
     * `result.pages` (`{baseUrl, items:[{url,s}]}`).
     */
    /**
     * PREPSANO 2026-12-13: API readeru je sifrovane a desifruje se ve workeru -
     * response hooky v main threadu plaintext nevidí (overeno sondou: pres JSON.parse
     * projde jen initial-data, zadna API data). Reader ale nakonec renderuje stranky
     * jako plain `<img src="https://pq4.{rotujici-cdn}/hi/{token}">` do DOM - DOM
     * scraping proto obchazi crypto kompletne. Stranky se lazy-loaduji/virtualizuji,
     * takze se sbiraji PRUBEZNE behem pomaleho scrollu (virtualizace starsi img
     * z DOM maze). Payload zachovava kontrakt `{result:{pages:{baseUrl:"",items:[{url}]}}}`
     * pro `parsePages`.
     */
    val PAGES_CAPTURE: String = """
        <script>
        (async () => {
            const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
$CLOUDFLARE_DETECT_JS
            if (isWebViewLoadError()) { window.__jiyuComixFail('neterror'); return; }
            if (isCloudflareChallenge()) { window.__jiyuComixFail('CLOUDFLARE'); return; }
            // cdn readeru: {rotujici-prefix}.{domena}.site/hi/{token} - prefix se meni (pq4/1xx/...)
            const PAGE_IMG = /^https:\/\/[^/]+\.site\/hi\/[A-Za-z0-9_-]+/;
            const collected = new Map();
            const scan = () => {
                try {
                    document.querySelectorAll('img').forEach((im) => {
                        const src = im.src || im.currentSrc || '';
                        if (PAGE_IMG.test(src) && !collected.has(src)) {
                            collected.set(src, { url: src });
                        }
                    });
                } catch (e) {}
            };
            // pomaly scroll dolu - reader lazy-loaduje a virtualizuje; na konci zpet
            // nahoru pro pripad, ze by virtualizace odstranila zacatek
            const viewport = window.innerHeight || 800;
            let pos = 0;
            let stableRounds = 0;
            let lastSize = 0;
            let settleTicks = 0;
            let lastMountCount = -1;
            for (let i = 0; i < $POLL_TICKS; i++) {
                if (isWebViewLoadError()) { window.__jiyuComixFail('neterror'); return; }
                if (isCloudflareChallenge()) { window.__jiyuComixFail('CLOUDFLARE'); return; }
                scan();
                const docH = Math.max(
                    document.body ? document.body.scrollHeight : 0,
                    document.documentElement ? document.documentElement.scrollHeight : 0
                );
                if (pos < docH) {
                    // Posun az kdyz mountovani v aktualnim viewportu dobehnne - stranky
                    // se desifruji v davkach a kdybychom poskocili driv, nez stihnou
                    // namountovat, virtualizace je uz nikdy nevykresli a chybely by
                    // v capture. Cekame 2 ticky bez rustu, pak teprve skaceme dal.
                    if (collected.size !== lastMountCount) {
                        lastMountCount = collected.size;
                        settleTicks = 0;
                        await sleep(110);
                        continue;
                    }
                    settleTicks++;
                    if (settleTicks < 2) { await sleep(110); continue; }
                    settleTicks = 0;
                    // krok mensi nez viewport - prekryv zaruci, ze zadna stranka
                    // nezustane mimo viditelnou oblast (mountuje se jen v viewportu)
                    pos += Math.floor(viewport * 0.6);
                    // behavior:'instant' je KRYTICKE - stranka ma v CSS scroll-behavior:smooth
                    // a smooth scroll animace se v headless WebView prerusi/neprovedou,
                    // takze pozicovani scrollTo(0, pos) ani scrollTop assignment nic
                    // nescrolluje (overeno sondou 2026-12-13). instant jump funguje.
                    window.scrollTo({ top: pos, behavior: 'instant' });
                } else if (collected.size === 0) {
                    // jeste nic - drzet se dole a cekat na lazy render (nebo scrollnout
                    // znovu od zacatku, kdyby se dokument mezitim natahl)
                    pos = 0;
                    window.scrollTo({ top: 0, behavior: 'instant' });
                } else {
                    // jsme na konci - pokud se nic pridava, jsme hotovi; ale ne drive
                    // nez po ~100 ticich (SPA boot + worker decrypt trva sekundy) a
                    // dokud vubec neco nemame, stabilitu nepocitat vubec
                    if (collected.size === lastSize) {
                        if (collected.size > 0 && i > 100) stableRounds++;
                        if (stableRounds > 15) break;
                    } else {
                        stableRounds = 0;
                        lastSize = collected.size;
                        // zkusime jeste projet zpet nahoru a znovu dolu pro virtualizovane
                        pos = Math.max(0, docH - viewport * 2);
                        window.scrollTo({ top: pos, behavior: 'instant' });
                    }
                }
                await sleep(110);
            }
            scan();
            if (collected.size === 0) { window.__jiyuComixFail('no page images in DOM'); return; }
            const items = Array.from(collected.values());
            window.__jiyuComixPass(JSON.stringify({ result: { pages: { baseUrl: '', items: items } } }));
        })();
        </script>
    """.trimIndent()

    /**
     * Stáhne celý seznam kapitol: vytáhne `env-*.js` bundle referencovaný hlavním
     * modulem stránky, importuje ho a volá jeho `mangaApi.chapters()` - requesty
     * si podepisuje a dešifruje kód webu sám. Stránky po 100 se dotahují
     * paralelně (6 najednou) podle `meta.lastPage`.
     *
     * Výsledek je kompaktní - sdílený URL prefix a seznam skupin jdou jen jednou,
     * kapitoly na ně odkazují indexem:
     *   prefix  sdílený začátek všech chapter URL
     *   groups  [{ id?, name?, o }]  - o = 1 pro oficiální release
     *   items   [{ i: id, n: number, u: url suffix, g: group index,
     *              v: volume?, t: name?, c: epoch seconds?, d: relative date? }]
     */
    /**
     * PREPSANO 2026-12-13: puvodni implementace importovala `env-*.js` bundle a volala
     * vlastni `mangaApi.chapters()` - web ale bundly restrukturoval a env modul zanikl
     * (overeno zive: main bundle zadne env soubory neodkazuje). Nova verze pouziva
     * stejnou pasivni techniku jako browse capture: hookne `JSON.parse`/`fetch`/`XHR`
     * a zachyti dešifrovane kapitoly, ktere si SPA samo dotahne pri renderu detailu
     * (podepisovani zustava na webu, my se ho vubec nedotykame). Behem pollingu
     * scrolluje, aby pripadny lazy mount chapter sekce triggerl.
     *
     * Payload: `{items:[...]}` s plnymi chapter objekty (id, number, url, group,
     * createdAt...) - parsuje je primo `chapterToSChapter`. Pozn.: SPA nacte max.
     * stranku, kterou samo potrebuje (limit 100) - serie se 100+ kapitolami mimo
     * prvni stranku zatim nezachyti; vetsina katalogu se vejde.
     */
    fun chapterCapture(hid: String): String = """
        <script>
        (async () => {
$CLOUDFLARE_DETECT_JS
            const MANGA_HID = ${jsString(hid)};
            const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
            if (isWebViewLoadError()) { window.__jiyuComixFail('neterror'); return; }
            if (isCloudflareChallenge()) { window.__jiyuComixFail('CLOUDFLARE'); return; }
            const original = JSON.parse;
            const chapterRows = new Map();
            const looksLikeChapterItems = (obj) => {
                try {
                    const items = obj && (obj.items || (obj.result && obj.result.items));
                    if (!Array.isArray(items) || items.length === 0) return false;
                    // chapter item: numericke number a (id nebo url); doporuceni/detail
                    // tituly number nemaji, takze je to celkem discriminujici tvar
                    const first = items[0];
                    const num = first && first.number;
                    return typeof first === 'object' && first !== null &&
                        (typeof num === 'number' || (typeof num === 'string' && num !== '' && !isNaN(+num))) &&
                        (first.id != null || first.url != null);
                } catch (e) { return false; }
            };
            const keepFields = (c) => {
                const out = {};
                if (c.id != null) out.id = c.id;
                if (typeof c.number === 'number') out.number = c.number;
                else if (typeof c.number === 'string' && c.number !== '' && !isNaN(+c.number)) out.number = +c.number;
                if (c.url) out.url = c.url;
                if (c.name) out.name = c.name;
                if (c.volume != null) out.volume = String(c.volume);
                if (c.createdAt != null) out.createdAt = c.createdAt;
                if (c.createdAtFormatted) out.createdAtFormatted = c.createdAtFormatted;
                if (c.isOfficial) out.isOfficial = true;
                if (c.group && typeof c.group === 'object') {
                    out.group = {};
                    if (c.group.id != null) out.group.id = c.group.id;
                    if (c.group.name) out.group.name = c.group.name;
                }
                return out;
            };
            const take = (obj) => {
                try {
                    if (!looksLikeChapterItems(obj)) return;
                    const items = obj.items || (obj.result && obj.result.items);
                    for (const c of items) {
                        if (!c || (typeof c.number !== 'number' && typeof c.number !== 'string')) continue;
                        const key = (c.id != null ? 'i' + c.id : 'x') + '|' + (+c.number) +
                            '|' + (c.group && c.group.id != null ? c.group.id : 'x');
                        if (!chapterRows.has(key)) chapterRows.set(key, keepFields(c));
                    }
                } catch (e) {}
            };
            JSON.parse = function () {
                const parsed = original.apply(this, arguments);
                take(parsed);
                return parsed;
            };
            if (typeof window.fetch === 'function') {
                const originalFetch = window.fetch;
                window.fetch = function () {
                    return originalFetch.apply(this, arguments).then((response) => {
                        try {
                            response.clone().text().then((text) => {
                                try { take(original(text)); } catch (e) {}
                            }).catch(() => {});
                        } catch (e) {}
                        return response;
                    });
                };
            }
            const originalSend = XMLHttpRequest.prototype.send;
            XMLHttpRequest.prototype.send = function () {
                this.addEventListener('load', function () {
                    try {
                        if (this.responseType === 'json' && this.response) {
                            take(this.response);
                        } else {
                            take(original(this.responseText));
                        }
                    } catch (e) {}
                });
                return originalSend.apply(this, arguments);
            };
            // DOM scraping fallback: kapitoly se v UI renderuji jako odkazy
            // /title/{hid}/{id}-chapter-{n} - robustni vuci sifrovani API, protoze
            // cteme az vysledny DOM (SPA si desifruje sama). Scroll postupne
            // odhaluje lazy obsah.
            const scrapeDomChapters = () => {
                try {
                    const links = document.querySelectorAll('a[href*="-chapter-"]');
                    for (const a of links) {
                        const href = a.getAttribute('href') || '';
                        const m = href.match(/\/(\d+)-chapter-([0-9.]+)/);
                        if (!m) continue;
                        const key = 'dom|' + m[1] + '|' + m[2];
                        if (chapterRows.has(key)) continue;
                        chapterRows.set(key, {
                            id: parseInt(m[1], 10),
                            number: parseFloat(m[2]),
                            url: href,
                            name: (a.textContent || '').trim().slice(0, 120) || undefined,
                        });
                    }
                } catch (e) {}
            };
            // scroll trigger pro lazy mount chapter listu (opatrne, bez nekonecne smycky)
            let scrollStep = 0;
            let lastCount = 0;
            let stableTicks = 0;
            for (let i = 0; i < $POLL_TICKS; i++) {
                if (isWebViewLoadError()) { window.__jiyuComixFail('neterror'); return; }
                if (isCloudflareChallenge()) { window.__jiyuComixFail('CLOUDFLARE'); return; }
                try {
                    if (scrollStep < 30 && (i % 5) === 0) {
                        scrollStep++;
                        window.scrollTo({ top: scrollStep * 700, behavior: 'instant' });
                        // po projeti zpet nahoru - nektere virtualizace se renderuji prubezne
                        if (scrollStep === 30) window.scrollTo({ top: 0, behavior: 'instant' });
                    }
                    scrapeDomChapters();
                } catch (e) {}
                // stabilizace: po 30 ticich bez nove polozky a aspon nejakych datech koncime
                if (chapterRows.size === lastCount) stableTicks++; else { stableTicks = 0; lastCount = chapterRows.size; }
                if (chapterRows.size > 0 && stableTicks > 30 && i > 60) break;
                await sleep(100);
            }
            scrapeDomChapters();
            if (chapterRows.size === 0) { window.__jiyuComixFail('no chapters captured'); return; }
            const items = Array.from(chapterRows.values());
            window.__jiyuComixPass(JSON.stringify({ items: items }));
        })();
        </script>
    """.trimIndent()
}
