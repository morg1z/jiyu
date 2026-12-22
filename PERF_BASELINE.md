# PERF_BASELINE — měření výkonu jiyu (B0)

Bez baseline není „rychlejší než Miyomi" ověřitelné — tenhle dokument definuje **co měříme,
jak se měří, a jaká čísla jsou poslední známá baseline**. Infrastruktura: `ScenarioPerfTest`
+ `LibraryPerfTest` (androidTest, balík `com.haise.jiyu.perf`).

## Metodika

- **median-of-3** (LibraryPerf 5×) — první cold průchod se loguje zvlášť, median je steady-state.
- **Dvě roviny čísel, nikdy je nemíchat:**
  - *emulator CI* (x86_64, api34, pixel_6 profile) — orientační absolutně, ale **deterministický
    regresní signál**: stejné HW na každém běhu, takže zhoršení = změna kódu.
  - *device* (Galaxy S, reálná síť+HW) — absolutní čísla pro Miyomi srovnání.
- **Síťové segmenty jsou z baseline vyloučené** (ne determinismus v CI): u každého scénáře
  je zdokumentováno, která část latence se měří a která ne. Offline segmenty (DB, decode,
  OCR) jsou reprodukovatelné a u většiny scénářů tvoří dominantní nebo alespoň poloviční
  podíl user-perceived latence.

## Kde čísla žijí

1. **CI artifact** `instrumented-test-results` každého běhu android-tests.yml:
   - `perf-results/perf_logcat.txt` — logcat dump perf tagů (jediný a dostatečný kanál;
     buffer navýšený na 4M na začátku CI scriptu, takže celý 20min běh přežije — ověřeno
     end-to-end běhy 51028146775+51033328952). Souborový jsonl transport byl vyřazen:
     na API 34 emulatoru scoped storage schová `/sdcard/Android/data` i shellu a run-as
     pull produkoval 0 bajtů — strukturálně mrtvé, logcat nese 100 % dat.
2. **Device ručně**: `adb logcat -s ScenarioPerf:I LibraryPerf:I` při běhu perf suite na telefonu
   (`adb shell am instrument` nebo přes Android Studio) — na telefonu logcat vystačí,
   protože dump čteš průběžně, ne až po smrti emulátoru.
3. **Tabulka níže** — poslední ověřená baseline, aktualizuje se při významných perf PRs.

## Scénáře a rozklady latence

### startup → library použitelná (tap→listing)
| segment | měřený? | poznámka |
|---|---|---|
| Hilt/Application init | ne | závislý na cold start procesu, měří se zvlášť device-only |
| `startup.db_open` — Room open+validate | ano | mega-DB schema validation |
| `startup.library_feed_chain` — observeLibrary + badge + feed | ano | data path library obrazovky |
| render Compose | ne | frames měřit device-only (UiAutomator/JankStats — budoucí rozšíření) |

### tap→first-page v readeru
| segment | měřený? | poznámka |
|---|---|---|
| `reader.chapter_list_mega` — seznam kapitol mega-seriálu | ano | detail→reader data path |
| page-list fetch | **ne — síť** | B1 prefetch (PR #95) ho schovává pod detail browse |
| image fetch první stránky | **ne — síť** | dílčí měření: Coil cache hit je ~0, miss = síť |
| `reader.first_page_decode` — JPEG decode stránky | ano | poslední offline segment před prvním pixelem |
| `reader.page_turn_strip_decode` — decode long stripu | ano | worst-case page-turn (webtoon strip formát) |

### překlad kapitoly E2E
| segment | měřený? | poznámka |
|---|---|---|
| `ocr.page[*]` — OcrEngine.recognize na fixture | ano | dominantní on-device cost; produkce 0,7–0,9 s/str |
| MT batch chain | **ne — síť** | B4 dokumentace: GT batch 0,4–1 s, LLM lanes řádově delší |
| vision eskalace | **ne — síť** | sporadická, LLM vision |

## Baseline čísla

> Čísla se plní z CI artifactů — emulator build/pixel_6/api34. Device sloupec z telefonních měření.

První měření: CI run 51023505479 (2026-12-22, emulator x86_64/api34/pixel_6, seed
1115 titulů / 289 530 kapitol / db 124MB):

| metrika | emulator CI (ms) | device (ms) | poznámka |
|---|---|---|---|
| startup.db_open | **3** (cold 14) | — | schema validation je zanedbatelná i u mega-DB |
| startup.library_feed_chain | **220** (cold 666) | — | 1115 titulů / ~290k kapitol seeded měřítko; cold/warm gap 3× = JIT+SQLite cache |
| reader.chapter_list_mega | **35** | — | mega-seriál 400–600 kapitol — vůbec není bottleneck |
| reader.first_page_decode | **11** | — | manhua_p3.jpg — decode je zanedbatelný, tap→first-page dominuje SÍŤ (page-list+image fetch) → potvrzuje směřování B1 prefetch |
| reader.page_turn_strip_decode | **12** | — | worst-case long strip — page-turn offline cost nula, latence čtení je čistě síť/prefetch |
| ocr.page[manhua_p3.jpg] | **4374** (cold 5654) | produkce ~700–900 | emulator x86 ML Kit je ~5× pomalejší než device — použitelné JEN jako regresní signál |
| ocr.page[manhua_recall_p6duze.jpg] | **4779** (cold 4709) | — | art-heavy stránka; cold≈steady protože model už byl warm z p3 |

Hlavní závěry prvního měření (framework pro reading čísel):
1. **OCR dominuje offline překladovou latenci naprosto** (4,4s/str vs 220ms celá library
   chain) — každá optimalizace OCR pipeline má větší user dopad než cokoliv v DB/decode.
2. DB/decode vrstvy jsou v seeded měřítku všechny pod 220ms — čtenářsky vnímaná latence
   readeru/browse je strukturálně síťová, proto B1 prefetching je správná investice.
3. Device čísla se doplní při prvním telefonním měření (protokol výše).

Existující LibraryPerf per-query čísla (JIYU-41/46) jsou ve stejném `perf_logcat.txt`
artifactu — jediný kanál pro všechna perf měření.

## Regresní pravidlo

Emulator je stabilní prostředí — zhoršení kterékoli metriky **>30 % proti předchozímu
masteru** bez zjevného důvodu v diffu je signál k review, ne noise. (Prah hodnotit po
prvních týdnech měření — zatím orientační.)
