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
   - `perf-results/perf_results.jsonl` — machine-readable (label, median_ms, all_ms, ts)
   - `perf-results/perf_logcat.txt` — best-effort logcat dump (LibraryPerf zapisuje jen do logcatu;
     ring buffer může být za dlouhého běhu přepsaný — jsonl je autoritativní kanál)
2. **Device ručně**: `adb logcat -s ScenarioPerf:I LibraryPerf:I` při běhu perf suite na telefonu
   (`adb shell am instrument` nebo přes Android Studio), případně
   `adb shell run-as com.haise.jiyu.debug sh -c 'cat /data/data/com.haise.jiyu.debug/files/perf_results.jsonl'`.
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

| metrika | emulator CI (ms) | device (ms) | poznámka |
|---|---|---|---|
| startup.db_open | _TBD z artifactu_ | — | |
| startup.library_feed_chain | _TBD_ | — | 1115 titulů / ~160k kapitol seeded měřítko |
| reader.chapter_list_mega | _TBD_ | — | mega-seriál 400–600 kapitol |
| reader.first_page_decode | _TBD_ | — | manhua_p3.jpg (real fixture) |
| reader.page_turn_strip_decode | _TBD_ | — | manhua_recall_strip.jpg worst case |
| ocr.page[manhua_p3.jpg] | _TBD_ | — | cold vs steady viz all= v logu |
| ocr.page[manhua_recall_p6duze.jpg] | _TBD_ | — | art-heavy stránka (rescue zóny) |

Existující LibraryPerf per-query čísla (JIYU-41/46) jsou v `perf_logcat.txt` artifactu —
migrace do jsonl kanálu je otevřený follow-up.

## Regresní pravidlo

Emulator je stabilní prostředí — zhoršení kterékoli metriky **>30 % proti předchozímu
masteru** bez zjevného důvodu v diffu je signál k review, ne noise. (Prah hodnotit po
prvních týdnech měření — zatím orientační.)
