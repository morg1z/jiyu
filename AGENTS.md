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

## Styl práce

Vysvětluj kroky stručně česky, než něco uděláš. Kód piš čistě v Kotlinu podle
architektury projektu.

Náročné úkoly (překlady, OCR/LaMa evaluace a podobné heavy lifting) deleguj
v T3 Code na provider `antigravity`, model `gemini-4-neon` (Gemini 4 Neon)
s `thought_level: "xhigh"` (extra effort).
## Překladová pipeline — stav po opravách (2026-12-19)

- **Supabase proxy je mrtvá** (projekt smazaný, NXDOMAIN) — celá LLM chain
  (gemini/openrouter/groq/mistral) je nedostupná. Překlady obsluhuje **keyless
  Google Translate web tier** (`GoogleWebTranslateClient`), poslední záchrana ML Kit.
- Tempo: celá 20stránková kapitola ~30 s (OCR 14 s + překlad 15 s, GT 0,4–1 s/batch).
- PIPELINE_VERSION=58 — bumpnutí invaliduje cache překladů, nutné při změně
  mergedText/překladových výstupů/OCR. Changelog je u konstanty v TranslateRepository.
  POZOR: layout/render geometrie (TranslationLayout, fitter) se počítá render-time,
  změny tam bump nepotřebují.
- **normalizeMtInput**: GT potřebuje slovníkové tvary — protáhlá písmena kolabují
  ("PAAATHETIC"→"PATHETIC"), pomlčkové dělení se spojuje s důkazem z
  `assets/en_wordlist_full.txt` (76k tvarů; 20k frekvenční slovník nestačí).
  Stripuje i okrajové pipe/lomítko artefakty z OCR tahů obrysu ('|烈焰妖狐') —
  používá se v GT i ML Kit tieru (v58).
- Versálkový vstup se lowercasuje před GT (slang/idiomy), český lint zahazuje
  podezřelé výstupy (1/3+ tokenů mimo slovník) — u krátkých textů citlivé.
- mergeNearbyLines: split proplatených výškových clusterů (drama stránky),
  stat-box/emphasis zůstávají; mergeArtCaptionBlocks má bang-veto a gap 0,7 řádku.
- CJK matice (v51–v56): GT fallback pro novely, zh-TW kód, verbatim echo detekce,
  bgUniform SFX pravidlo jen pro latinku (CJK krátké repliky jinak nepreložené),
  auto-detekce recognizeru s kana-gate (čínská manhua dřív padla do japonštiny).
- Maska husté CJK sazby: uniformity-gate rollbacku vybuchu masky (TextPatch) —
  bez ní tahy kanji prostupovaly záplatou.
- Známé meze: roztroušená drama sazba má neopravitelný OCR šum (ONENMELMING,
  AINTOHH2) — vyžadovalo by vision LLM; text-na-kresbě se občas maskuje neúplně.

## Zdokumentované mechanismy zbývajících defektů (analýza 2026-12-19)

- **Stíny znaků v husté CJK sazbě na textuře** (top long-tail): produkční capture
  dokazuje, že uniformní bubliny se mažou čistě, ale text na textuře (pergamen,
  kresba) zůstává jako čitelný duch. Mechanismus: maska kryje tahy (harness měří
  0% nepokrytých tmavých pixelů), ale (a) suppressTextureNoise rollback se na
  hustých sloupcích kanji nad texturou stále aktivuje — uniformity gate kryje jen
  uniformní interiéry, textura gate chybí — a (b) antialiasingové haldy kolem tahů
  kontaminují fill donory, takže inpaint rekonstruuje šedou stopu ve tvaru znaků.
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

## Testovací workflow na telefonu (adb ADB_DEVICE)

- Debug balíček `com.haise.jiyu.debug` — release `com.haise.jiyu` je bez logů!
- Překlad: reader → tap střed → ikona 文A v docku → switch vpravo na řádku
  "Přeložit kapitolu" (x≈1280, y≈2340). Dock auto-hide — tapovat v jednom řetězci.
- Diagnostika: `/storage/emulated/0/Android/data/com.haise.jiyu.debug/files/translation-diagnostics/translation.jsonl`
  — page/render rows s páry original→translated per bublina.
- Logy: `adb logcat -s TranslateRepository:D GoogleWebTranslate:D` — heartbeat
  batchů, GT tier entered/result.
- adb pull kazí mtime — capture soubory řadit podle timestampu v názvu.
- Test kapitola: Chainsaw Man ch.5 "The Way to Feel Breasts" (20 str., různorodé).
