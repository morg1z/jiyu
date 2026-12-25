# Jiyū - kontext projektu

Osobní Android manga reader (Kotlin, Jetpack Compose, Hilt, Room). Vzniká jako
portfolio/vzdělávací projekt, ne pro komerční distribuci ani veřejné publikování.

## Pevná pravidla (nezpochybňovat, i kdyby to zrychlilo práci)

1. **Vše musí být zdarma.** Žádné placené API, žádné placené knihovny, žádné
   služby vyžadující platební kartu (ani na free tier).
2. **Podpora pro flexibilní webové zdroje (HTML Scraping).** Projekt plně podporuje
   vytváření parserů pomocí knihovny Jsoup pro parsování veřejných webových stránek.
3. **Generická architektura.** Zdroje, které nemají oficiální API, se implementují
   pomocí univerzálních šablon (např. generická šablona pro weby typu Madara,
   MangaStream atd.). Konkrétní CSS selektory a URL adresy mohou být dynamické nebo
   konfigurovatelné uživatelem.
4. **Appka nikdy neotevírá browser.** Všechno - čtení kapitol, procházení -
   jede přímo v appce přes `MangaSource` rozhraní.
5. **Offline stahování je klíčová funkce**, ne nice-to-have. Kapitoly se
   stahují na pozadí (WorkManager) a čtou se i bez internetu.
6. Cílová platforma: nativní Kotlin/Compose, minSdk 33 (AGSL `RuntimeShader`
   v `UpdateProgressOverlay` na nižších API neexistuje — dřívě zdokumentovaných 26
   je zastaralé). Žádný Flutter/RN switch.

## Architektura (už postavená, drž se tohoto vzoru)

- `source/` - `MangaSource` rozhraní (search, getPopular, getMangaDetails,
  getChapterList, getPageList). Nový zdroj = nová třída implementující tohle
  rozhraní, zaregistrovaná v `SourceManager`.
- `data/db/` - Room: `MangaEntity` (knihovna), `ChapterEntity` (kapitoly +
  stav stažení `DownloadStatus`).
- `data/repository/MangaRepository` - jediné místo, co kombinuje zdroje + DB.
- `download/` - `ChapterDownloadWorker` (WorkManager) + `DownloadQueue`.
- `ui/` - Compose obrazovky podle vzoru Screen + ViewModel (Hilt), po jedné
  složce na obrazovku: library, browse, detail, reader.
- `di/AppModule.kt` - Hilt poskytuje OkHttpClient and Room databázi.

## Aktuální stav

Hotovo (2026-07-06):
- Knihovna: kategorie, sort (název/aktualizace/nepřečtené), progress, offline
  badge, pokračovat ve čtení
- Browse: MangaDex, MANGA Plus, ComicK, generický Madara (uživatel přidá URL
  + volitelné CSS selector overridy v Nastavení) + nekonečný scroll
- Detail: status chip, datum kapitol, scanlation group, sdílení, bulk download
- Čtečka: HorizontalPager + webtoon, jas, tap zóny, velikost textu,
  dvoustránkový spread, AI překlad s volbou zdroj→cíl jazyka (13 jazyků)
- Download Manager, periodické aktualizace na pozadí + notifikace
- Záloha/obnovení (JSON), nastavení čtečky
- Unit testy (DAO, Room migrace, Madara parser), live test na emulátoru
- Room DB v49, app 2.0.7 (versionCode 137), WorkManager + HiltWorkerFactory správně inicializovány
- Roadmapa #1-47, #49, #50 hotová (AI shrnutí/doporučení přes Groq, QR sdílení,
  sleep timer, reading goals, hodnocení, panel mode, community listy, DB
  indexy, Coil cache, ProGuard/R8, UI testy)

Hotovo (2026-07-12):
- **#48 Firebase Crashlytics + Analytics** — `app/google-services.json` doplněn,
  `BuildConfig.FIREBASE_ENABLED == true`, plugin aktivní.
- Kompletní JVM unit test suite (156 testů, 45 tříd) pokrývající všech 30+
  zdrojů, sdílené parsovací enginy (Madara, ComicSiteSource), repository
  vrstvu a DB migrace.
- GitHub Actions CI (`.github/workflows/android-tests.yml`) spouští testy
  při každém push/PR. Repo: github.com/morg1z/jiyu (private).
- Kitsu + MangaUpdates tracker (vedle MAL) s obousměrnou synchronizací statusu/skóre.
- Export/import nastavení appky, export statistik (JSON/CSV), globální
  "označit knihovnu jako přečtenou", per-manga čas čtení, retry jednotlivé
  stránky v readeru, tap zóny, deep linky i při cold startu appky.

Hotovo (2026-12-23):
- **Verifikace tagů všech 177 zdrojů + multi-tag typy obsahu** (PR #105-107):
  audit deklarovaných contentType/language proti reálnému obsahu homepage
  odhalil 2 chyby - MangaRaw4u `vi`→`ja` (japonské raws, původní hodnota z
  html lang atributu šablony) a ShadowCeviri COMIC→MANGA (turecká scanlation,
  žádné western comics). Ostatní jazyky/typy ověřeny jako správné.
- **Multi-tag `contentType` pro smíšené zdroje** - formát pipe-separated
  "MANGA|NOVEL" (Tsundoku první konzument). Sémantika: primární (první) složka
  řídí chování (stamping na tituly přes `primaryContentType()`, behaviorální
  větve scraperu jako Madara novel-text extrakce), další složky jen discovery
  viditelnost (browse filtr, novel/comic feedy, cross-source sweepy přes
  `contentTypeIncludes()`). Pipe tag se NIKDY nestampuje na tituly - per-titul
  typ dotěží detail série z pole "Type". Helpery v `util/ContentTypeUtils.kt`.
- **Pozor při opravách tagů zdrojů**: `SourceMetadataAuditTest` fixuje ověřené
  jazyky/typy jako assertions - při změně tagu zdroje je nutné aktualizovat
  expectation ve stejném PR, jinak CI failne (zažito na PR #105).

Hotovo (2026-12-23, druhá vlna - sanace zdrojů po live auditu):
- **Live audit 262 zdrojů** (`LiveSourceInventoryAuditTest -Djiyu.live=true`,
  report v `app/build/reports/source-inventory-raw.json`): 133 OK / 67 WARN /
  40 FAIL / 22 CLOUDFLARE. WARN je z 36x jen "popular p2 prázdná" (weby bez
  stránkování - benign), ale skrývá i reálné pády (obrázek stránky 403/404).
- **KRITICKÁ METODIKA audit vs zařízení**: JVM audit NEMÁ Android cleartext
  blok (`cleartextTrafficPermitted=false`), takže `http://` cover/page URLs
  v auditu prochází (200), zatímco na telefonu nikdy neopustí zařízení. Rozpor
  "audit zdravý / telefon mrtvý" u FanFox/MangaTown/MangaHome/LonerTL vysvětlen
  právě tím - fix je `HttpsUpgradeInterceptor` jako první interceptor obou
  klientů (PR #110). Při čtení audit výsledků pro cover/page problémy vždy
  zkontrolovat schéma URL, které parser emituje.
- **Hotlink referer mapa** (`AppModule.hotlinkReferers/Suffixes`): fmcdn.mfcdn.net
  (FanFox) a mfcdn CDN rodina vrací 403 bez Refereru i na tokenizované signed
  URLs - token není ochrana, referer ano. Ověřeno live 403→200.
- **CF-flaky image hosty**: když CDN/host sedí za Cloudflare s občasnou výzvou
  (noicetranslations), covery flapují - image klient záměrně CF výzvy NEŘEŠÍ
  (fail-fast, viz komentář v AppModule). Není to referer problém.
- **Dead-hosting markování**: isBroken=true + brokenReason - zdroj zmizí z
  Procházet/hledání, ale knihovní tituly dál resolvují přes getById. Před
  označením vždy aspoň 2 nezávislé živé probey (audit timeout/SSL umí být
  transientní - miauscan/bookhamster se ukázaly živé).
- **MangaFire v2**: web přešel na SPA + `/api/v2` s HMAC-SHA256 `vrf` podpisem
  požadavků (10min base36 buckety, statické klíče v polyfill bundle) a
  AES-256-GCM+raw-DEFLATE šifrováním odpovědí (`X-Enc: 1`). Kompletní RE
  specifikace v `/tmp/mangafire-v2-analysis.md` (pozor /tmp je dočasné -
  při reimplementaci přenést klíčové části do KDoc zdroje).
- **CF solve architektura - finální podoba (device-verified 2026-12-23)**:
  Cloudflare rozlišuje režimy ochrany a cf_clearance replay přes OkHttp je u
  všech křehký, protože clearance je vázaná na TLS/HTTP fingerprint prohlížeče,
  který ji získal (OkHttp má cizí JA3 - retry dostane novou výzvu i s platnou
  clearance, ověřeno: dragontea solve 902ms ale retry 403 cf-mitigated=challenge).
  Proto interceptor po úspěšném silent solve ZACHYTÍ DOM přímo ze solver WebView
  (capture čeká, až se challenge dokument vymění za reálný obsah - cf_clearance
  se vydává dřív, než se obsah dosadí) a ten servíruje jako syntetickou OkHttp
  odpověď. Když capture chybí a retry selže, GET spadne do WebView-fetch rescue
  (WebViewHtmlFetcher: přímá navigace na cíl + contentType-aware extrakce -
  html→outerHTML, json/text→body.innerText). XHR fetch() z JS kontextu se jako
  primitivum NEOSVĚDČIL - CF ho umí od navigace odlišit a vyzvat ho i když
  stránky prochází (japscan: root nav ok, fetch() deep 403). Hosty se klasifikují
  per-host do Settings (browser_trusted = obsluhovat WebView tierem rovnou).
  Device-verdicts: ext:mangahub PERFECT harness score cold+warm (katalog, filtry,
  detail, 102 kapitol přes ajax endpoint, čtení); dragontea CF vrstva solved
  (solve_dom_served ~1s) - "catalog empty" je parser drift zdroje, ne CF;
  japscan servíruje interaktivní/stuck challenge variantu (45KB "Okamžik…" se
  nehne 20s) - rozlišit interaktivní výzvu vs degradovanou IP reputaci po
  hammeringu nelze, pozor při měření nehammerovat IP. Detekce výzvy musí být
  jazykově-nezávislá (window._cf_chl_opt), ne title-regex - telefon v češtině
  dostává "Okamžik…", které původní regex neznal. Titulková heuristika fetcheru
  musí být full-match (francouzské titulky obsahují "un instant" legitimně).
- **CF interaktivní třída + XHR header-fidelity (2026-12-23, druhá vlna)**:
  japscan challenge HTML obsahuje doslovně `cType: 'interactive'` - interaktivní
  varianta NEPROJDE sama nikdy (strukturální, ne IP reputace), potřebuje trusted
  user gesture na Turnstile checkboxu. Silent solver má proto auto-tap portovaný
  z overlay solveru (PR #142): první tap až po 8s (neinteraktivní projde za 1-4s,
  časný syntetický tap je bot-signal a zabíjí průchod), real MotionEvent na
  souřadnice iframe checkboxu (CF_FIND_TURNSTILE_IFRAME_JS sdílené v
  CloudflareSupport), max 3 pokusy. Otevřená device-otázka: zpracuje detached
  (offscreen-layout) WebView dispatchTouchEvent jako trusted input v Chromium?
  XHR/API header-fidelity: WAF na kencomics.com /api/* vrací CF 403 challenge
  bez sec-ch-ua/Sec-Fetch-* hlaviček, s nimi čisté JSON - stejný princip jako
  u withClearance replaye. Živé-weby triage poznatky: readhunters.xyz přešel
  na members-only (302 /logar/), mangago.me + mangaraw.best ŽIJÍ (jen parser
  drift - revival kandidáti), colorizedmangas.com audit-FAIL je false-positive
  (single-page katalog by design, ld+json markup intaktní), dragontea.ink má
  přejmenovaný Madara slug na "novel" (/novel/ archiv, novel-genre taxonomie -
  PR #141). Kencomics rewrite (PR #143): Next.js veřejné JSON API
  /api/v1/{manga,chapters} - offset paginace (page param ignoruje!), limit cap
  50, podepsané image URLs v content poli, is_locked prémiové kapitoly bez stránek.
- **UI titulky + per-page styly (2026-12-24)**: vsechny hlavni tab obrazovky
  sdili titulkovou metriku pres `ScreenTitleRow` (ui/theme/GlassControls.kt) -
  text zacina 12.dp pod stavovou listou, reference je Aktivita. NIKdy zpet
  nezavadet fixni 48dp boxy ani top paddingy 16/22.dp na hlavickach - titulky
  pri prepinani tabu vizualne skakaly (opakovane nahlaseno uzivatelem, drive
  "opravovano" odhadem vzdy jen per-obrazovku). Per-page vizualni styl:
  `StylePages` (library/mylist/updates/browse/catalog) + tužka v hlavicce +
  radky ve Vzhledu zapisuji do stejnych `glass_page_<page>` DataStore klicu;
  globalni prepinac stylu vsechny prepisy maze ("sjednotit vse"); rozliseni
  v MainActivity (`effectiveGlassStyle`). Rozlozeni zdroju v Prochazet je
  oddelene od vizualniho stylu pres `BrowseSourcesLayout` (auto/list/grid) -
  auto zachovava legacy svazek (skleneny=list, puvodni=mrizka), vnucene rezimy
  funguji v obou stylech; SourceCard interni layout (inline vs stacked) se ridi
  efektivnim rozlozenim, vizualni chrome zustava style-driven.
- **UI-driving metodika pro on-device verifikaci**: uiautomator dump +
  ElementTree parsing dává přesné souřadnice z textů (Compose nody nemají
  clickable=true, ale bounds stačí). Pozor na neviditelný SilentWebView overlay
  během CF pokusu - taps na error screen procházejí, ale uiautomator strom se
  mění. Adult zdroje jsou v Procházet skryté dokud se nezapne "Zobrazovat adult
  zdroje" v Nastavení/Zdroje mang (po verifikaci vrátit původní stav!).

## Styl práce

Vysvětluj kroky stručně česky, než něco uděláš. Kód piš čistě v Kotlinu podle
architektury projektu.

**PRs piš VŽDY anglicky** (title, body, komentáře, review — uživatel opakovaně
připomínal; konverzace samotná je česky, ale cokoli jde na GitHub je anglicky).

**PRs malé a inkrementální** (pravidlo uživatele 2026-12-21) — jedna oprava/feature
= jeden PR proti masteru, merguje se postupně. Žádné velké kumulované PRs. Proxy
deploy postup: supabase MCP `deploy_edge_function` (files name `translate-proxy/index.ts`,
entrypoint `translate-proxy/index.ts` — NE holé `index.ts`!), pak verifikace přes
`get_edge_function` byte-for-byte sha256 proti lokálnímu souboru. supabase CLI není
na stroji přihlášené — MCP je jediná cesta.

Náročné úkoly (překlady, OCR/LaMa evaluace a podobné heavy lifting) deleguj
v T3 Code na provider `antigravity`, model `gemini-4-neon` (Gemini 4 Neon)
s `thought_level: "xhigh"` (extra effort).
## Překladová pipeline — stav po opravách (2026-12-19)

- **Supabase proxy žije** (v69 nasazená a ověřená byte-for-byte 2026-12-21, klíče: gemini/groq/openrouter — cerebras a
  mistral lanes vyřazeny 2026-12-21, oba upstreamy trvale mrtvé: cerebras free tier
  zrušen 7/2026, mistral free API 402). LLM chain: gemini→openrouter_ultra→groq→openrouter
  →byok→gemini_nocheck→**ovh_direct**→ovh(proxy)→keyless GT→ML Kit.
  **ovh_direct** (2026-12-21; stav aktualizován 2026-12-25): keyless OVHcloud volaný
  PŘÍMO ze zařízení (rotace gpt-oss-120b/DeepSeek-V4.1-Flash/Meta-Llama-3.3-70B/
  Mistral-Small-3.2-24B, sticky pořadí od naposledy úspěšného), prompt je věrný port
  proxy promptu v OvhDirectPrompt.kt (držet zrcadlený s proxy!). **POZOR (změřeno
  2026-12-25):** ačkoli dokumentace OVH dál uvádí 2 req/min/IP/model, reálný endpoint
  vrací 429 s hlavičkou `x-ratelimit-limit-year: 1` (1 požadavek za rok na IP), takže
  keyless `ovh_direct` v praxi nefunguje a nepřihlášený uživatel dostává jen základní
  překlad (keyless Google Translate / ML Kit — viz PR #214). Proxy ovh lane zůstává
  jako záloha přes jinou egress IP. OpenRouter roster v proxy: glm-5.3:free (čínský-native, nejlepší free
  fit pro CJK→češtinu) →nemotron-3-ultra-550b→gemma-4-31b→gemma-4-26b — rotace uvnitř
  jednoho lane volání; denní strop 50 req/den je sdílený napříč :free modely, takže rotace
  objem nezvětší, ale řeší kvalitu a per-model dostupnost. Pozor: groq qwen3.8-27b je
  multimodální (ověřeno v Groq docs 2026-12-21) — groq vision lane je legitimní.
  Vision OCR eskalace (v62): keyless OVH Qwen2.5-VL-72B + rotace 4 vision modelů
  →proxy gemini-flash-lite/groq/openrouter — čte bloky, kde ML Kit halucinuje
  (malé CJK glyfy <19px, drama sazba). ProviderHealth.ALL_PROVIDERS = jen proxy-dependent
  lanes (gemini/groq/openrouter/ovh) — ovh_direct tam schválně není (proxy nepotřebuje).
- **RapidOCR on-device rescue (PP-OCRv6 rec small, 21MB ONNX)**: druhý názor nad
  ML Kit recognizerem pro malé CJK řádky (<24px, horizontální, jen Chinese cesty —
  unified slovník nemá hangul a japanese čte manga-ocr). Měřicí základ: 15px JPEG
  q75 čte 23/23 přesně, zatímco ML Kit halucinuje. Model se stahuje on-demand
  z ModelScope (pinovaný sha256) při startu překladu z čínštiny/Auto — čtenáři
  jiných jazyků nic neplatí daty. Běží PŘED merge chainou, takže opravený text
  proteče celou pipelinou a vision eskalace se pro něj už neaktivuje (úspora kvót).
  Test seam: `rapidOcrDownloadEnabled` (vypnuto v kapitolových JVM testech).
  **v68/F3 scope rozšíření**: výškový cap je uniformity-aware — 27px uniformní
  pozadí / 60px nonuniform art pozadí a inverted-provenance řádky (white-on-dark
  halucinuje ML Kit i při 35-50px glyfech, produkce yaoshenji ch.2); inverted
  řádky se cropují v opravené polaritě (PP-OCR je trénovaný dark-on-light).
  Provenance `fromInvertedPass` se propaguje přes merge chainu a řídí i vision
  eskalaci (inverted CJK do 55px pitch + kana v nejaponském textu = přímý důkaz
  halucinace). Dedup inverze: degenerate normální čtení (`(t.`) už čistého
  invertovaného kandidáta nepotlačí. On-device probe: ArtTextRescueOnDeviceTest.
  DEVICE-OVĚŘENO 2026-12-20 (Galaxy S, yaoshenji ch.1+2 real flow): rescue
  střílela napříč 14 stranami (2/9 až 12/25 řádků, celkem ~40% malých CJK řádků
  ML Kit četl špatně), výstup koherentní čínština se správnými jmény (聂离),
  překlad do češtiny plynný včetně idiomu 坐井观天; zero crashes přes 2 kapitoly.
  Regression testy: RapidOcrOnDeviceTest (concurrency hammer, před fixem zabíjel
  proces), RapidOcrRescueOnDeviceTest (real p11 fixture end-to-end). Známá mez:
  první kapitola po instalaci rescue NEMÁ - OCR (14s) doběhne dřív než download
  modelu (17s), teprve další kapitoly jedou s rescue od začátku.
  POZOR nativní crash (opraveno 2026-12-20): inference MUSÍ být serializovaná
  (`inferenceLock`) a session BEZ XNNPACK — dynamická šířka vstupu (každý řádek
  jiná) + souběžné běhy z paralelních OCR workerů + xnnpack způsobovaly SIGSEGV
  buffer overflow v libonnxruntime, který shodil celou appku (reprodukováno na
  telefonu, MTE zařízení). NeuralInpaint xnnpack používá bez problémů, ale má
  fixní shape. Šířka vstupu je capovaná na 1600px kvůli paměti výstupu
  (seq × 18710 floats roste lineárně se šířkou).
- **Render-validace (JIYU-96, v1 = observabilita)**: automatická kontrola výstupu
  renderu ve třech signálech. (1) zbytkový inkoust: high-frequency analýza after-záplaty
  proti lokálnímu rozmaži (robustní i na pergamenovém gradientu — odchylka od jediné
  dominantní barvy by tam falsovala), počítáno v capture writeru na pozadí, výsledky
  v meta.json (inkHfBefore/After, residualInkRatio) + logcat RenderValidation pro
  podezřelé (rr≥0,35). Interpetovatelné jen u bgUniform — saturující textura sama
  generuje vysoké frekvence. (2) překryvy boxů: geometrická detekce v capture
  (overlapPairs v meta.json). (3) přetečení: TRUNCATED/DROPPED-ALL logcat při zkrácení
  textu fitterem v TranslationLayer. Vision LLM judge zatím ZÁMĚRNĚ není napojený —
  CV metrika potřebuje kalibraci z reálných capture dat (telefon), jinak hrozí, že
  judge validuje špatně kalibrované suspekty; navazující krok po ověření na zařízení.
- **Adaptivní obrys + proporcionální padding sazby (2E2/2E3, audit yaoshenji ch.2)**:
  na rušivém art podkladu záplaty nese čitelnost výhradně obrys (bílá výplň splývá s
  jasným kouřem/plameny, černá ve stínu) — šířka obrysu se škáluje s luminančním
  spreadem (p90-p10) středu záplaty: 0,12 uniformní → 0,20 busy art (prahy 0,15/0,5,
  viz strokeWidthFactorForSpread v BubbleRenderStyle). Faktor musí být stejný pro
  měření i render (rezerva se odečítá od šířky) — je proto v remember klíčích sazby.
  Horizontální padding boxu je proporcionální k šířce (5 %, floor 2dp, cap 6dp) —
  fixní 6dp v úzkém vertikálním CJK sloupci (~36dp) sežralo třetinu šířky a sazba
  se natřískala; úzké boxy teď mají až o třetinu víc použitelné šířky. Line-height
  redukce zvážena a zamítnuta: české versálky s diakritikou sahají 0,93em + descender
  -0,20em = ink-ink rozestup 1,13em, tighter leading by riskoval kolize za zisk jen 4-8 %.
- **Polygonová brána masky (audit taxuedongman str.10 b1)**: když je známý obrys
  bubliny, maska se ořezává na polygon dilatovaný o 4px před fill kaskádou — inkoust
  mimo bublinu není glyph nikdy. Bez brány ink-flood ze šumových seedů zaplavoval
  tmavé pozadí v úrovni řádků (bimodální region: medián bílý interiér → tmavé pozadí
  celé "na pólu") a Voronoi ho přemaloval bílými donory na pruhy přes kresbu (23%
  pozadí mimo polygon). Zároveň se do patch loopu zapojil OCR-time shape jako
  insidePolygon fallback (dřív jen recovery shape → polygon chyběl skoro všude).
  Reproduktor + regrese: PolygonUniformityProbeTest (capture crop /tmp/mh/newest_b01.rgb).
  Render-time memory-only cache — PIPELINE_VERSION bump netřeba.
- **Čitelnostní floor autofitu (audit yaoshenji ch.2)**: podlaha velikosti písma
  je kotvená polovinou odhadnuté velikosti originálního písma (readabilityMinFontSp
  v BubbleTextFit), ne jen absolutními 2sp — dlouhé CJK expozice se místo
  mikroskopického nečitelného zmenšení zkrátí čitelně s výpustkou (flip na originál
  zůstává). Bez odhadu nativní velikosti zůstává absolutní podlaha. Render-time
  změna — PIPELINE_VERSION bump nepotřebuje.
- **Surfacing stavu stránek v readeru (2026-12-21)**: outcome OCR/MT se propaguje do
  per-chapter StateFlow map v ReaderViewModelu a vykresluje jako malé chipy nad stránkou -
  `translateFailedPages` (oranžový retry chip, outcomes bitmap_failed/engine_error/oom/
  timeout/stall) a `translateNoTextPages` (muted info chip, outcome no_text - flaky false
  negative na barevném artu). Pravidla: (a) chipy se ukazují AŽ nad načteným obrázkem
  (stejný gate jako překladový overlay) - nad mrtvou/černou stránkou je translation chip
  zavádějící šum, protože retry bez bitmapy nemůže uspět a správný signál je image error
  UI (validace C1b dead pages); (b) `autoRetranslateOnImageReady` - dead-page self-healing:
  jakmile se obrázek failed stránky načte, překlad se zkusí sám, ale session-once guard
  (max 1 auto pokus/stránka/session - jinak by trvale nepřeložitelná stránka pálila
  provider kvótu při každém odscrollování); manuální retry chipem guard nemá; (c) úspěšný
  (re)překlad zhasíná oba flagy v putTranslatedPage; (d) prázdné výsledky se NIKDY
  necachují, takže no_text/failed stránky se při každém otevření kapitoly zkouší znovu
  zdarma. Wiring: ReaderScreen→ReaderContent→{MangaReader|MangaPageCurlReader|WebtoonReader}
  →MangaGroupContent/WebtoonPage (tiled webtoon chipy nemá - konzistentní absence).
- **CJK interjekce jako sfx (v77, A1.8 režim „skip vše" - rozhodnutí uživatele)**:
  validace v68 nekonzistence - 哈哈 (reduplikace, chycená starším repeat pravidlem)
  zůstala čínsky, ale 哇 se přeložilo na „WOW". Nová větev `isCjkInterjection` v
  BubbleClassifier chytá čisté vokalizace BEZ dialogové homonymie: smíchové glyfové
  sekvence (i neperiodické うふふ/あはは a dlouhé >6 znaků), čínské křikové glyfy
  哇啊呀呃唉哎哦噢 (1-3 čisté znaky), uzavřený JP/KO lexikon křiků (あっ, うわっ, きゃっ,
  앗, 헉). V defaultním režimu KEEP_ORIGINAL se pak nikdy neposílají do překladu.
  Konstrukční FP brána: obsahové repliky (うん/そうか/这是哪儿) neobsahují glyfy
  interjekčních množin, takže je pravidlo matchnout nemůže - CJK větev sfx klasifikace
  zůstává jinak zakázanou zónou (yaoshenji FP: 这是哪儿 je věta). POZOR na zdokumentovaný
  pre-existující residuál: periodická reduplikace obsahových replik (ええ = „ano"!)
  chytá starší repeat pravidlo - A1.8 ho záměrně nezesiluje ani neřeší. Klasifikace
  se cachuje → PIPELINE_VERSION 77.

- **CJK myriad numerik expansion v MT vstupu (v76, A2.2 validace v68 U3)**: digit+万/億/千/百
  se před MT voláním deterministicky přepíše na arabské číslo („3804万円"→„38040000円") -
  přepis téhož čísla, ne překlad; GT myriad jednotky systematicky halucinuje/špatně
  přepočítává, holé číslo přenese věrně. Řetězce se sčítají („3万5千"=35000, NE slepení);
  shorthand „12万5" (holá koncová číslice) se neexpanduje - naivita by slepila „1200005".
  Kanji číslice (三百万) mimo scope. Kotva na arabskou číslici chrání slovní použití
  (万能/千葉). Jen MT vstup - LLM lanes myriad rozumí nativně, cache/display netknuté
  (pipeline bump invaliduje staré zahalucinované výstupy).
- **Digit-dominance exemption dlaždicové watermark detekce (v75, A2.2 validace v68 U3/C2)**:
  produkční FP na Chainsaw Man EN ch.1 str.5 (stránka počítání dluhu) - částky s OCR
  záměnou 0→O se po digit→letter normalizaci zkolabovaly do podposloupností s dírami
  a dlaždicová detekce je označila jako vodoznak: číselné bubliny (slova nesoucí!
  „...GETS ME 6000O YEN A MONTH.") se nikdy nepřeložily. Fix: číslicemi dominované
  bloky (digits > letters) nejsou kandidáti na vodoznak - dlaždicovaný vodoznak je
  vždy textový název/doména. Holá čísla („1,200,00o") zůstávají noise záměrně -
  nemají co překládat, GT by je vrátil echem (marodě kvóty). Zdokumentovaná mez:
  sfx-přiznak v cache vznikl page-level mechanizmem - per-block reprodukce HO NEREPLIKUJE
  (investigační slepá ulička - dlaždicová detekce potřebuje celou stránku).
- **Front-matter skip comicsu - credits/copyright/titulky (v74, A1.7 validace v68)**:
  `CreditsPageGuard` řeší překládání redakčního obsahu vydavatele, který má zůstat
  netranslated - audit Chainsaw Man EN ch.1 (weebcentral): fragmenty ratings boxu
  („RATE cOm"→„sazba com", „rages 16 and up. and is"→„zuří 16 a více") a autorovo
  jméno („Tatsuki"→„Totsuki") protekly překladem. Dva mechanismy:
  (a) `isCreditsLikePage` - stránková detekce klíčovými slovy skenovanými napříč
  VŠEMI bloky včetně sfx (hlavní kolofon už je isOversizedTextDump-preserved blob
  a jeho text je nejsilnější evidence: „All rights reserved", „Printed in the U.S.A.",
  „Translation/… Lettering/… Story & Art"). Pravidla: 1+ colophon fráze, nebo shluk
  2+ redakčních rolí (lomítková forma „editor/" - holé „editor" by FP střílelo na
  redakční story dialog), nebo role+imprint, nebo shluk 2+ publisher imprintů.
  Validace: detekce str.1 bio + str.2 copyright, nula FP napříč 263 cache stránkami
  všech formátů. (b) `isDisplayLettering` - per-block preserve obřího display
  letteringu titulků (nlh ≥ 6 % stránky: „CHAINSAWMAN" 16 %, „HAINSAMMAN" 9,2 %);
  story křiky max nlh 0,049 („POCHITA!") zůstávají překládány - mez je čistá.
  Stylizované display písmo je pro OCR principiálně nečitelný šum („CHAINGANAD")
  a maska přes něj ničí art; asymetrie nákladů rozhoduje pro preserve.
  **Zdokumentovaný residuál**: titulní stránky bez klíčových slov (mixed-scale
  merged blok „CHAINGANAD\n1\nDOG AND CHAINSAW\nTatsuki Fujimoto" - nlh 0,0425
  je pod prahem a oddělit by uměl jen heterogenní merge-split, follow-up kandidát)
  a contents stránky (překlad obsahu je fakticky správný, klíčové slovo „contents"
  by FP střílelo v běžné próze). Diagnostika: `credits_skip` tag v translation.jsonl.
- **Sanitace českého MT výstupu - rezidua a repetice (v73, A1.6b validace v68)**:
  `CzechOutputSanitizer` řeší dva mechanismy. (a) CJK/kana/hangul rezidua v českém
  výstupu („TOTO JE SMLOUVA だは") se stripnou - obsah věty je lepší než nic; strip
  jen když zbytek nese ≥2 písmena, jinak je to echo pro upstream detekci. (b) Adjacent
  exact repetice MT degenerace („ZAMĚSTNANCE ZAMĚSTNANCE", „vychutnával…vychutnával")
  kolabují na jednu instanci - jen tokeny ≥6 písmen (whitespace/výpustka separátor)
  a ngramy ≥2 slov přes whitespace; krátké interjekce („no no", „ha ha") netknuté.
  Regex lookbehind `(?<!\\p{L})` brání mid-word capture. Aplikuje se před diakritickou
  restaurací v obou hookech (primární lint chain i retry výstupy, czech-core-gated).
  **Otevřená investigace - lint escape (ISEHNAM COWDA, C5 str.44)**: zkomolenina prošla
  slovníkovým lintem přestože 2/6 tokenů (isehnam/cowda) jsou mimo slovník a práh je
  `flagged*3 >= checked` = splněn. Pravděpodobný mechanismus: jmenový filtr (edit distance
  ≤2 vůči originálu) escapeuje OCR šum, který protéká vstupem i výstupem - echo šumu
  je od originálu vzdálené 0, takže projde jako „jméno". Sekundární díra: „why" je
  v czechCore (korpusový šum z titulků), čímž je anglický filtr pro něj neutralizován.
  Strukturální fix zatím nenasazen - rozlišit legit jméno od echo šumu bez kontextu
  nelze (Sakura→Sakura je distance-0 a JE legitimní); forenzní hook pro device data
  existuje: `lintFlaggedTokens` v translation.jsonl.
- **Automatický OCR retry no_text stran s jinými parametry (A1.2c, validace v68 M7)**:
  barevné color-spread stránky mangy dávaly flaky no_text (jeden běh nic, druhý bubbles=3/5).
  Zdroje nestability: detekční slepota (stylizovaný lettering na pestrém podkladu pod
  YOLO prahem) + timeout race (modely deterministické, stránkový budget ne). Retry gate
  v OcrNoTextRetry: jen no_text BAREVNÝCH stran (saturační mřížka 16x16, B/W art-only
  stránky jsou legitimní obsah - retry by platil CPU naprázdno) a timeout s prázdným
  partial bez ohledu na barvu (nedokončená práce ≠ absence textu; teplé modely druhý
  průchod zrychlí). Parametry retry: YOLO conf 0.25→0.12 + upscale 1.5x pod pixelovým
  stropem 12MP (souřadnice relativní = upscale transparentní). První průchod beze změny
  → cache konzistentní, PIPELINE bump NENÍ potřeba (no_text se nikdy necachovalo, retry
  jen doplňuje nové záznamy). POZOR api design: yoloConfThreshold v recognize() stojí
  záměrně PŘED onPartial - trailing lambda se váže na poslední parametr, mock stuby
  v testech potřebují 5 any(). isColorfulPage/retryBitmap jsou totalní funkce (horká
  cesta dávky - výjimka by přes runOrderedWorkerPool zabila sibling workery).
- **Restaurace celovětní ztráty diakritiky (v72, validace v68 comics str.46)**: GT občas
  vrátí překlad systematicky bez české diakritiky („PRACE" za „PRÁCE", „ZAMESTNANCE" za
  „ZAMĚSTNANCE") a slovníkový lint je slepý - frekvenční slovník z OpenSubtitles obsahuje
  internetovou češtinu bez diakritiky, takže stripnuté tvary jsou v něm samy „platná slova"
  a žádný token se neflaguje. `CzechDiacriticsRestorer`: gate (≥15 písmen, nulová diakritika,
  ≥2 unikátně restaurovatelné tokeny - silná bariéra false-positive, cizí/anglický ASCII
  text branou neprojde) + reverse index stripped→unikátní tvar nad cs_core (top 50k,
  čistá hlava - ocásek common slovníku má korpusový šum, který by se sám stal cílem;
  kandidáti s nečeskými akcenty ù/à/è se filtrují). Ambiguální klíče (jeste/porad/muzu)
  se zásadně NERESTAUUJÍ - čitelný stripped tvar je přísně lepší než hádanka měnící význam.
  Aplikuje se před lintem i typo korekcemi (restaurované tvary lint neflaguje - úspora
  repair kvóty) a na retry výstupy přes nový parametr `czechCore` fillUntranslatedBlocks
  (neprázdný jen pro český cíl). Idempotentní. POZOR na cache reverse indexu: klíčovaná
  identitou slovníku, ne globálně - jinak první zavolání navždy určí index pro všechny.
  Meze: míchaný/poloviční strip branou neprojde (evidence je systematický strip celého
  výstupu); kolize validní ASCII slovo × strip-obraz („plane"~„plané") se uvnitř gated
  textu restauuje na diakritický tvar - přijatý tradeoff jako „lowec".
- **Perzistence translateMode per kapitola (A1.4, 2026-12-21)**: reopen čtečky obnoví
  překlad automaticky - dřív se resetoval na OFF a překlad "mizel" i přes plnou cache.
  Pravidla: pozitivní záměr se neukládá vůbec (existence cache překladu v aktuálním
  jazykovém páru + PIPELINE_VERSION je sama důkazem, že uživatel překlad zapnul); persistuje
  se jen explicitní OPT-OUT (DataStore klíč `chapter_translate_disabled_<id>`, zapisuje
  vypnutí přepínače, maže zapnutí/"Přeložit vše"). Obnova = ON + startChapterTranslation -
  zkasírované stránky z cache-hitů (nulová API cena), zbytky se dopočítají (kontinuita).
  Gate na cache v aktuální verzi/páru je nutný: bez něj by reopen po pipeline bumpu nebo
  přepnutí jazyka tiše retransloval za kvótu, o kterou nikdo nežádal. Známá mez: obnova
  je jen v loadChapter - webtoon segmenty při nekonečném scrollu se neobnovují (follow-up).
  DAO dotaz: TranslatedPageDao.countForChapterLanguage (substr match, ne LIKE - chapterId
  obsahuje %/_ z URL).
- Tempo: změřeno z produkčního logcatu v68 (CSM ch.1, 54 str., keyless zařízení):
  OCR ~47s/54 str. (už paralelní worker pool), MT 8 dávek × ~9,6s = 77s a DOMINUJE
  wall-clock — „GT 0,4–1s/batch" platí jen pro happy-path joined batching; produkčně
  se GT tier sériově řetězí chunky (BATCH_MAX_ITEMS=8) a per-item fallback storm
  při mismatchi oddělovače (25 bublin ~8s/dávku). Dávky musí být sériové kvůli
  recentLines kontextu; chunky uvnitř dávky jsou nezávislé.
  **GT paralelizace (2026-12-21)**: chunky v rámci dávky + per-item fallbacky jedou
  souběžně, sdílený semafor 3 requesty — wall time dávky z sumy chunků klesne na
  nejpomalejší chunk bez nárůstu celkového počtu requestů (fair-use invariantní).
  Bez PIPELINE_VERSION bumpu — výstupy identické, jen rychlejší.
- **Glosářové návrhy z čtení (A1.1b, DB v58)**: lane-independent extrakce opakovaných
  neslovníkových latin tokenů z OCR zdrojového textu (GlossarySuggestionExtractor) — doplňuje
  LLM new_terms auto-učení, které se keyless/GT čtenářů netýká. Kandidáti se akumulují v
  tabulce glossary_suggestion napříč kapitolami a surfacují jako chips ve Slovníku (reader
  bottom sheet + detail) — klepnutí předvyplní pojem, uživatel doplní překlad, zamítnutí je
  trvalé. NE automatika: glosář je závazný, bez odsouhlasení do něj nic nevstupuje. Hook:
  tee na onPageReady v translateChapter (cache-hity i čerstvé stránky), per-session dedupe.
  Známé meze v1: jen unigramy (dvouslovná jména typu LIGHT BEARER ne), latin-only (CJK
  detekce jmen je jiný problém), jména-slovníková-slova (Power) nejdou detekovat, návrhy
  nejsou v backupu (regenerovatelné). Nemění překladové výstupy — PIPELINE_VERSION beze změny.
- PIPELINE_VERSION=68 — bumpnutí invaliduje cache překladů, nutné při změně
  mergedText/překladových výstupů/OCR. Changelog je u konstanty v TranslateRepository.
  POZOR: layout/render geometrie (TranslationLayout, fitter) se počítá render-time,
  změny tam bump nepotřebují.
- **normalizeMtInput**: GT potřebuje slovníkové tvary — protáhlá písmena kolabují
  ("PAAATHETIC"→"PATHETIC"), pomlčkové dělení se spojuje s důkazem z
  `assets/en_wordlist_full.txt` (76k tvarů; 20k frekvenční slovník nestačí).
  Stripuje i okrajové pipe/lomítko artefakty z OCR tahů obrysu ('|烈焰妖狐') —
  používá se v GT i ML Kit tieru (v58).
- **Cenzurované tokeny v MT lanes (v70)**: hvězdičková cenzura je tištěná v originále
  (appka ji věrně zachovává, žádné odcenzurování), ale token rozloží GT překlad celé
  věty — validace v68: "THAT SLIMY SON OF A B****"→"TEN ŠTÍHLÝ SYN" (zbytek zahozen).
  `CensorTokens` extrahuje tokeny (letter+asterisk běhy s 2+ hvězdičkami; markdown
  emphasis "**bold**" odfiltrovaný, čisté "****" placeholderované) a MT lanes je slévají
  do glosářové mapy jako identity záznamy — projdou placeholder infrastrukturou
  ([MtGlossaryPlaceholders]) bez vlastního restore kódu: věta přežije intaktní a
  hvězdičková forma se po překladu vrátí. Lint tokeny ignoruje (1 písmeno < práh 3).
- Versálkový vstup se lowercasuje před GT (slang/idiomy), český lint zahazuje
  podezřelé výstupy (1/3+ tokenů mimo slovník) — u krátkých textů citlivé.
- **Korekční slovník recurring typo-patternů (v71)**: GT halucinuje stabilní nečeské
  tvary napříč stranami (validace v68: DŘÍŽET/DŘÍŘEN→DRŽET, LOWEC/LOWCŮ→LOVEC).
  Lint je proti nim slepý — zkomolenina se zředí pod třtinový práh. `CzechTypoCorrections`
  koreguje přesné tvary před lintem i na retry výstupech; bezpečné bez kontextu,
  protože se mění jen nečeský tvar na český. Záměrně NEkontextuální lowec→lovec:
  hunter-manhwa je CJK obsah, kde by HUNTER-podmínka nikdy nevstřelila. ASCII-folded
  tvary bez diakritiky („PRACE") sem nepatří — to je mechanismus celovětní ztráty
  diakritiky (separátní úkol).
- mergeNearbyLines: split proplatených výškových clusterů (drama stránky),
  stat-box/emphasis zůstávají; mergeArtCaptionBlocks má bang-veto a gap 0,7 řádku.
- CJK matice (v51–v56): GT fallback pro novely, zh-TW kód, verbatim echo detekce,
  bgUniform SFX pravidlo jen pro latinku (CJK krátké repliky jinak nepreložené),
  auto-detekce recognizeru s kana-gate (čínská manhua dřív padla do japonštiny).
- Maska husté CJK sazby: uniformity-gate rollbacku vybuchu masky (TextPatch) —
  bez ní tahy kanji prostupovaly záplatou.
- Známé meze: roztroušená drama sazba má neopravitelný OCR šum (ONENMELMING,
  AINTOHH2) — vyžadovalo by vision LLM; text-na-kresbě se občas maskuje neúplně.
- **Strip-katastrofa z absorpcí sourozenců OPRAVENA (2026-12-21, render-time, bez
  PIPELINE_VERSION bumpu — zkasírované kapitoly se opraví samy při překreslení)**:
  audit yaoshenji ch.2 str.6 — záplata vymazala celý levý pruh stránky včetně kresby
  a překlad se sázel doprostřed něj. Root cause NEbyl uniklý flood-fill ani leak-guard:
  nepřeložený watermark fragment `|浸画` na spodním okraji stránky se absorboval do
  devítiřádkové bubliny vlevo nahoře přes zkratkovitou cestu `centerInsideShapeRow`,
  která hledala NEJBLIŽŠÍ řádek tvaru bez ohledu na svislou vzdálenost (0,7 stránky!)
  a obešla tak gap kontrolu overlap cesty. Union nafoukl text rect i tvar KONZISTENTNĚ,
  čímž oslepl leak-guard (shape/text poměry po nafouknutí ~1). Fix dvojvrstvý:
  (a) střed fragmentu musí ležet uvnitř výškového rozsahu tvaru — "samá bublina"
  znamená uvnitř obrysu, ne někde pod/nad ním; (b) sanity clamp — fragment mimo tvar
  nesmí cíl přesáhnout o víc než vlastní výšku + 1,5 řádku cíle (aritmetický důsledek
  gap kontroly; překročení = chyba výběrové cesty → absorpci zahodit, bezpečný failure
  mode). Reprodukce přesných produkčních geometrií: SiblingAbsorptionLeakProbeTest
  (výška render boxu 0,988 přesně jako v produkci). Poučení: guard porovnávající tvar
  s textem je slepý vůči mechanismům, které nafukují obojí konzistentně — invarianty
  absorpcí musí platit u zdroje.
- **Sfx misklasifikace dlouhého CJK obsahu OPRAVENA (v64)**: pravidlo "CJK interpunkce
  uvnitř latinského bloku" střelilo na jediný latin znak z OCR šumu (几→"F") — celá
  7řádková expozice příběhu byla SFX a nikdy se nepřeložila. Fix: dominance latinky
  + strukturální brána 25+ písmen nikdy není sfx (count-based — vertikální watermarky
  čtené po znacích mají málo písmen na mnoho řádků a šumem zůstávají).
- **Rohové watermarky agregátorů OPRAVENY cross-page detekcí (v65)**: watermark typu
  最新免费漫画/www.baozimh.com je vypálený do rohu každé stránky a OCR ho čte pokaždé
  jinak zkomolený (長画台/|浸画/漫画) — single-block heuristika ho nechytila (velké
  glyfy, ne mikrotext; doména přežije jen občas) a dlaždicová detekce taky ne (jeden
  výskyt za stránku). Str.4 se přeložil jako "DLOUHÝ KRESLÍCÍ STŮL", str.10 "KOMIKSY".
  `detectCrossPageCornerWatermarks` (nový soubor CrossPageWatermarkDetector.kt) běží
  v chapter pipeline před výpočtem translatable: kandidáti = bez obrysu + dolní pásmo
  (centerY>0,84) + přilepené na vodorovný okraj (x0<0,05 nebo x1>0,95); union-find hrana
  mezi stránkami při podílu sdílených znaků ≥0,5 kratšího; shluk na 3+ stranách →
  DECORATIVE_NOISE (nepatchuje se, prosvítá). Poučení z analýzy: pozice sama nestačí
  (obsah se u kraje ocitne), text sám nestačí (OCR zkomoleniny) — teprve kombinace
  napříč stránkami je bezpečná. Známá mez: interaktivní single-page cesta cross-page
  kontext nemá — tam watermark přežije (chapter path/prefetch je pokrytý).
- **Lint češtiny vs. CJK vlastní jména OPRAVENO (v66)**: jmenový escape edit-distance
  ≤2 je pro CJK originály strukturálně mrtvý (zdrojové tokeny jsou CJK znaky) — lint
  zabíjel korektní překlady s transliterovanými jmény. Audit yaoshenji ch.2 str.9:
  "Jaké hory Tianze, sněhové pole Tianbei?" skončilo untranslated (2/6 = práh přesně).
  Únik: u CJK originálu (cjkRatio≥0,5) se title-case token neflaguje — čeština vlastní
  jména ortograficky pozná. Pořadí filtrů je load-bearing: EN filtr běží PŘED únikem,
  takže b1 varianta "Blood Moon Swamp" (model se přepnul do angličtiny) umírá dál;
  all-caps zkomoleniny (ZATÍŽETE) a lowercase (nemysl) únik nesplní. Známá mez: křičící
  bubliny sázené ALL-CAPS únik nepokryje (jména v nich nejsou title-case) — tam nese
  zátěž třtinový práh.
- **RapidOCR rescue kruhová závislost OPRAVENA (v67)**: gate na cjkRatio VÝSTUPU znamenal,
  že totální halucinace (ML Kit přečetl 杜泽…… jako `(t.`) rescue nikdy nezkusil - čím
  hůř ML Kit selhal, tím méně pravděpodobné rescue. Audit yaoshenji ch.2 str.7 - bublina
  pak jako DECORATIVE_NOISE zůstala nepřeložená. Fix: letter-density diskriminace -
  slovní latin (BOOM/OK) bez rescue zůstává, interpunkční garbage se rescuuje; PP-OCRv6
  unified slovník čte latin a confidence 0.85 chrání před korupcí. Práh výšky 24→27px
  (produkční řádek 24,9px unikal). End-to-end ověřeno: rescued 杜泽…… klasifikátor
  bere jako obsah (sfxKind=NONE), `(t.` je DECORATIVE_NOISE. Device regrese:
  RapidOcrRescueGarbageOnDeviceTest s fixture manhua_recall_p6duze.jpg.

## Zdokumentované mechanismy zbývajících defektů (analýza 2026-12-19)

- **Stíny znaků v husté CJK sazbě — uniformní bubliny OPRAVENO (v61)**:
  root cause nebyl fill/donory, ale komponentní filtr suppressTextureNoise.
  Per-stage probe na produkčním native cropu (yaoshenji str.3 b01): markTextPixels
  chytí 96% inkoustu, ale komponentní filtr (minArea až 64px + thin-long 2x8)
  zahodí disjunktní tenké tahy CJK — syntetika 0/336 přežije — a poškozená maska
  je zapečetěná v konzervativní větvi rollbacku. Fix: na prokazatelně uniformním
  podkladu se komponentní filtr přeskáče (textura tam z principu není). Uniformita
  se měří near-median podílem PLUS prostorovou koherencí (papír 76-88% vs
  checkerboard/rastr ~0-3% — bez koherence by near-median testem prošla i binární
  textura a filtr by se přeskočil i u ní). Device-verifikováno: pokrytí inkoustu
  maskou 74%→99%, after čisté bez duchů.
- **Stíny znaků v husté CJK sazbě NA TEXTUŘE (art stripy) — stále otevřené**:
  pergamen/narration stripy (yaoshenji str.8 capture: pokrytí jen 41-48%). Jiný
  mechanizmus než bubliny: markTextPixels na textuře slije tahy+texturu do JEDINÉ
  obří komponenty (area 11540 z 142 komponent celkem, p50 area=1 speck) — po
  polarity split zůstanou fragmenty, které komponentní filtr zase zahodí.
  Strip měří skutečně nonuniform (near 10-21%, koherence 20-34%), takže skip
  nepomůže — potřebný je scale-aware diskriminator uvnitř filtru (thin-long
  relativní k glyph scale, ne fixní 8px; glyph scale z regionH/8 je pro
  víceřádkové regiony špatně). Měřicí infrastruktura: DenseCjkMaskProbeTest
  (probeArtStripComponents), native crops /tmp/mh/p8b5.rgb p8b7.rgb.
  Příbuzný případ **pergamenové bubliny** (yaoshenji str.8 b3, krémový gradient):
  near-median jen 32% (práh 40) ale koherence 62% — interiér je hladký, jen ne
  těsný u mediánu (histogram: inkoust 24%, zbytek široký krémový gradient).
  Masakr filtru tu bije nejvíc horní řádky (26-53% pokrytí vs 84-95% ve
  středu). **Vyvrácená hypotéza**: coherence jako primární diskriminator
  NEFUNGUJE — změřeno napříč croapy: pergamen b3 coherence 61% vs scanlation
  credits (tmavé art pozadí) 62% — téměř identické, žádná separace; b02 52%.
  Credits pod uniformitu spadnout nesmí (katastrofický overmasking artu).
  Stejně tak near-median nerozliší pergamen (31%) od credits (16%) dostatečně.
  Jednoduché statistické diskriminátory jsou vyčerpány — další iterace potřebuje
  buď shape-aware logiku (b3 je detekovaná bublina s polygonem — overmasking
  uvnitř polygonu je bezpečný, interiér se stejně filluje), nebo analýzu
  prostorové pravidelnosti inkoustu (text = řady/sloupce, art = nepravidelný).
  Změřená tabulka v /tmp — reprodukovat z crops /tmp/mh/*.rgb.
  Alternativa: minArea filtru je strukturálně slepá vůči fragmentům po polarity
  split (tahy existují jako kousky menší než glyphScale² — změřeno: plochy
  tahů 12-30px vs minArea 25-64).
  **Druhý mechanismus pergamenového případu (b3) — clipping, ne filtr**: pásmová
  analýza masky ukazuje horní ~10% výšky maskované 0.5% (téměř NULOVĚ, ne
  řídce) — první řádek textu leží mimo restrictToTextRegion obdélník. Zónové
  pokrytí inkoustu: horní řada 26-53%, střed 79-92%, spodek 53-95%. Padding je
  height/4 capovaný na 12px, takže klip znamená, že OCR box top je hluboko
  uvnitř záplaty (expanze/layout?) nebo OCR box poddimenzuje první řádek
  (velké kaligrafické glyfy vs OCR box dopočtený z menších řádků). Overlay
  důkaz: /tmp/b3_coverage_overlay.png (červená = inkoust mimo masku — celé
  glyfy horních řádků). Příští iterace musí nejdřív zjistit, proč je textový
  region menší než skutečný otisk textu — filtr tu situaci nezhoršuje, maska
  tam vůbec nevznikne. Meta záznam b3: shapeRecovered=false,
  rejectReason=no_dominant_color, OCR text zkorumpovaný (chybějící znaky).
  Harness MaskHarnessTest nemá pro iteraci dostatečnou věrnost (donory z okrajů
  cropu dominují) — iterovat je třeba přes produkční capture crops.
- **OCR šum v CJK překladech**: ML Kit plete podobné znaky (烈焰→烈炮='KANONE',
  捕捉→'VON TOM GEFANGENEN'). Žádná levná oprava — slovníkový lint jednoslovné
  chyby nechytí. Reálnou opravou je jen lepší recognizer/vision LLM.
  Změřeno OcrRecallProbeTest 2026-12-19 na yaoshenji str. 10: 2x upscale
  před OCR **nepomáhá** — malé glyfy (~15px) jsou zkorumpované už ve zdrojovém
  JPEG, recognizer vrací halucinované znaky v každém měřítku; velké glyfy
  (20px+) čte skoro bezchybně. Detection recall samotný je dobrý — ztráty
  vznikaly až ve filtrech, ne v ML Kit detekci.
- **A2.1 forenzika: manga-ocr v produkci NEBĚŽÍ (observabilita 2026-12-21)**:
  validační cache (snap9, mangaraw4u CSM ch.1) ukazuje systematickou duplikaci
  boundary znaků ('ややっぱ…一番一番儲かるな' — duplikace na začátku I uprostřed
  věty). To je otisk ML-Kit line-merge cesty (per-line fragmenty slévané s
  překryvy), ne manga-ocr celobublinového čtení — obě cesty stripou mezery,
  takže mezery nediskriminují, ale duplikace ano. Doplňkové důkazy: 0× tag
  MangaOcrPipeline v 114MB logcatu (slabé — úspěch se nelogoval) a tempo
  ~1s/strana nemožné s manga-ocr (cap 8s/bublina). Recall hole potvrzený
  v datech: 1-5 bloků/strana vs reálná hustota, str.30 má 1 blok (validované
  chybějící reakce うーん/そんで). Hlavní podezřelý: DeviceResourcePolicy
  gate (availMem < 350MB) vyhodnocený PER-PAGE pod tlakem dávkového OCR —
  souběžné bitmapy srážejí availMem a japonské stránky padají do line-merge
  cesty. Observabilita (logcat tag OcrPath, jen DEBUG): vstupy gate
  (availMB/lowMem/decision) per stránka + per-box outcomes japonské cesty
  (mangaOk/mlkitFallback/vision/unread). Device validace: jedna dávková
  kapitola japonštiny s čtením logcatu OcrPath rozhodne, jestli gate zamítá
  (pak fix = hodnotit jednou za kapitolu / paměťové účetnictví modelů), nebo
  selhává něco jiného. Strukturální nálepka bez ohledu na gate: vertikální
  krátké bubliny mimo YOLO boxy nemají v japonské cestě ŽÁDNÉ pokrytí —
  line-merge fallback existuje jen v else větvi. Kandidátní fix: slévat
  nepokryté ML-Kit řádky i do výstupu japonské větve (recall), opatrně na
  false positives art textu.
- **A2.4 latin OCR noise gating - observabilita (2026-12-21)**: `LatinOcrNoise.score`
  měří slovníkovou konzistenci latin tokenů OCR výstupu (en_wordlist_full, lookup
  konvence zrcadlí VisionOcrEscalation: lowercase + kolaps protažení + digit-noise
  vždy podezřelý). Čistě měření - žádný autofix ani flagování bloků (spec 2.4):
  logcat tag OcrNoise v DEBUG buildech, per-page agregát (latinBlocks/noisy/
  worstMissRatio) + per-block detail pro bloky s missRatio>=0,5. Záměrné meze:
  jména vlastní počítá jako miss (nerozlišíš bez kontextu - metrika NIKDY nesmí
  být hard gate) a záměny produkující skutečné slovo (ABOUT→ABUT) slovník
  nechytí. Až repair lane bude mít klíče, metrika se zvedne do confidence
  penalty - výstup je proto datová třída, ne logovací string.
- **texture_field filtr (v60)**: původní práh coverage 60% zabíjel hustou CJK
  sazbu — produkční logy OcrBlockFilter: reálné texty 54-85% coverage, ze
  4 zamítnutí vůbec žádné true-positive. Sondou změřeno, že saturující textura
  (crosshatch) jde na 95-100% jedinou komponentou, zatímco text má vždy
  prosvity — práh 92 leží mezi režimy. Při ladění filtru pozor: rescue cesta
  přes YOLO existuje jen pro bubliny, art captiony a useknuté bubliny na okraji
  slice YOLO nepotvrdí, takže na ně měl filtr slepou skvrnu.
- **Art-text inflace (OPRAVENO v commitu layout fix)**: layoutHeuristic vertikální
  expanze k sousedovi zahazovala bgUniform diskriminaci — text-na-kresbě se
  roztáhl přes celý panel a záplata ho zničila. Teď nonuniform=malá rezerva vždy.

## Testovací workflow na telefonu

- Debug balíček `com.haise.jiyu.debug` — release `com.haise.jiyu` je bez logů!
- Překlad: reader → tap střed → ikona 文A v docku → switch vpravo na řádku
  "Přeložit kapitolu" (x≈1280, y≈2340). Dock auto-hide — tapovat v jednom řetězci.
- Diagnostika: `/storage/emulated/0/Android/data/com.haise.jiyu.debug/files/translation-diagnostics/translation.jsonl`
  — page/render rows s páry original→translated per bublina. Per-bublina forenzika
  (runtime-only, do cache se záměrně neserializuje): `src` (lane překladu: gemini/openrouter/groq/mistral/
  ovh/byok/google_web/mlkit), `untransReason` (unusable/lint/review_bad/safety_gate),
  `lintTokens` (tokeny co rozhodly český lint — false positive poznáš bez reprodukce),
  `repair` (počet repair retry), `shapeBox`+`shapeRows` (geometrie tvaru — page row =
  OCR-time pre-drop, render row = post-drop; jejich porovnání prozradí verdict
  dropDegenerateShape bez reprodukce na device).
- Logy: `adb logcat -s TranslateRepository:D GoogleWebTranslate:D` — heartbeat
  batchů, GT tier entered/result, per-lane timing `lane <name>: hit|miss|rate-limited|
  error <ms>ms` (postižení obou chainů i repair lanes; bez toho se 2min "ticho"
  bez session nedalo rozklíčovat).
- adb pull kazí mtime — capture soubory řadit podle timestampu v názvu.
- Test kapitola: Chainsaw Man ch.5 "The Way to Feel Breasts" (20 str., různorodé).
- **connectedAndroidTest ODINSTALUJE appku včetně dat** (zažito 2026-12-24 — ztráta
  daily-driver debug buildu na telefonu): po doběhnutí instrumented testů Gradle
  odinstaluje application i test APK. Před spuštěním testů na telefonu, který user
  reálně používá, buď zálohovat (Zálohovat a obnovit → JSON do /sdcard/Documents),
  nebo hned po testech `./gradlew installDebug` + případný restore. Alternativa:
  testovat na emulátoru.
- **CF interaktivní pipeline po opravě (2026-12-24, device-verified)**: u
  `cType: 'interactive'` Turnstile výzvy `onPageFinished` často NIKDY nenastane
  (challenge stránka drží nedokončené subresourcy), proto poll smyčky ve VŠECH
  solverech (silent, dialog auto-tap, viditelný dialog) běží časově od loadUrl,
  ne z pageFinished. Auto-tap kotva = první spatření turnstile iframu v DOM.
  Viditelný fallback dialog se ukáže až po nezdařeném auto-tapu a dokončuje se
  dvěma signály: cf_clearance cookie, nebo stabilní stav stránky "ok" (reálný
  obsah — japscan servíruje výzvu jen probabilisticky, přímá WebView navigace
  často projde). Bridge timeout je 90s (user-paced manuální fáze; 25s z éry
  auto-only řešení utlumovalo dialog ~7s po zobrazení). Zbylá limitace: stuck
  45KB "Okamžik…" varianta (degradovaná IP reputace po hammeringu) nejde vyřešit
  ani manuálně — checkbox se nerenderuje responsivně; workaround je jiná síť/čas.
