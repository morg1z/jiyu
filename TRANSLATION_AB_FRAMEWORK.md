# A/B měření: GT vs LLM translation lanes — framework (backlog F)

**Otázka:** Stojí LLM lanes (gemini/openrouter/groq/ovh…) za své kvóty, klíče a
komplexitu — anebo by keyless GT baseline (google_web → mlkit) stačil? A derivátně:
které lanes skutečně přispívají (marginální hodnota lane), vs. které jen hoří kvótou
v chainu, který by stejně dopadl na GT.

**Proč to nejde odpovědět ze zadky:** žádné reálné srovnání nikdy neproběhlo — chain
je LLM-first, takže GT output se v produkci skoro nikdy nevyrobí, a kde ano (všechny
LLM mrtvé), je to selektivně zaujatý vzorek (nejhorší dny providerů). Potřebujeme
kontrolované měření na stejném obsahu.

## Design na vysoké úrovni

Dva army na **stejném korpusu stránek**:

| arm | definice | implementace |
|---|---|---|
| **A: GT-only** | svět bez LLM — chain zredukovaný na google_web → mlkit, bez self-review, bez LLM repair | `TranslationLaneOverride` seam (viz níže) |
| **B: produkce** | chain jak je — LLM lanes + GT terminály | výchozí stav |

Klíčové invarianty, bez kterých měření nic neznamená:

1. **Stejný korpus** — frozen sada kapitol (viz níže), ne „co zrovna čtu".
2. **Cache izolace armů** — GT arm má v cache klíči salt `::gt`, takže se výsledky
   nezamíchají a oba army můžou v cache koexistovat pro offline srovnání.
3. **Stejný OCR vstup** — OCR pipeline je sdílená a deterministická (ML Kit/detekce
   jsou deterministic given same bitmap); residualní neshoda je dokumentovaná mez,
   ne kontaminace — viz „Meze" níže.
4. **Vision OCR eskalace běží v OBOU armech** — měří se MT lanes, ne OCR. Je to
   záměrný scope cut: vision eskalace je vzácná a sdílená; její kvóta se případně
   měří separátně (otevřený follow-up, neblokuje hlavní otázku).

## Seam v kódu (implementováno, PR v rámci F)

`TranslationLaneOverride` — aktivace bez rebuildu:

```bash
# arm A (GT-only) zapnout:
adb shell run-as com.haise.jiyu.debug touch /data/data/com.haise.jiyu.debug/files/gt_only_override
# arm B (produkce) = soubor neexistuje:
adb shell run-as com.haise.jiyu.debug rm /data/data/com.haise.jiyu.debug/files/gt_only_override
```

Příznak se čte při startu překladu stránky/dávky/novely (stačí přepnout mezi army,
ne per-stránku). Gate body: `timedLane` (pokryvá primární chainu i repair lanes oběma
cestami), `applySelfReview`, cache-key salt. Produkce netknutá: `gtOnly=false` =
bitově stejné cache klíče i chování jako dřív.

## Korpus (frozen, per jazyk)

Minimálně 3 kapitoly per jazyk, záměrně mix obtížnosti:

| jazyk | zdroj/titul | proč v korpusu |
|---|---|---|
| čínština | yaoshenji ch.1–3 | validační evergreen — malé glyfy, art pozadí, inverted text, dense dialog |
| japonština | mangaraw4u CSM ch.1–2 | vertikální sazba, sfx-heavy, drama scény |
| korejština | 1–2 naver tituly (vybrat při validaci) | hangul cesta, server-rendered čisté stránky |

Korpus se freeze-nutne výběrem a **už se nemění** — jinak nejde porovnat napříč
validačními koly. Mezi arm A a B u jednoho kola se stránky nesmí re-downloadnout
z jiného scanlatačního zdroje (stejná kapitola = stejné bitmapy).

## Protokol jednoho kola (telefon + adb)

1. Flash debug build se seamem, připojit `adb logcat -s TranslateRepository:D` do souboru.
2. **Arm A:** `touch` override souboru (viz výše) → projít korpus batch překladem
   (stačí otevřít kapitoly a nechat doběhnout; capture je v debug zapnutý).
3. **Vyndat captures z telefonu** do `arm_gt/`: capture dir se mezi armem A a B
   MUSÍ vytáhnout a schovat — capture per-page adresáře by jinak arm B přepsal.
4. **Arm B:** `rm` override souboru → projít tentýž korpus → vytáhnout captures do `arm_llm/`.
5. Logcat z obou armů schovat — je to cost-side evidence (timedLane hit/miss/ms).
6. Offline: `python3 tools/ab_compare.py arm_gt/ arm_llm/ --out ab_report/` —
   vyrobí metriky + blinded sampling HTML pro lidskou vrstvu.
7. Lidská vrstva: projít sampling HTML, ohodnotit — výsledek zapsat do reportu kola.

Po celou dobu měření musí být zařízení na stejné síti a lanes nesmí být systematicky
mrtvé jen v jednom armu (kontrolovat v logcatu — když je v armu B všechno rate-limited,
kolo je nevalidní a měří se znovu jiný den; tohle je inherentní variance, ne bug frameworku).

## Metriky — tři vrstvy

### 1. Automatické signály (comparator, zero human cost)

Per-bubble, matched páry přes stejný originál (capture meta.json nese original+translated):

- **untranslated residual rate** — podíl bublin, co zůstaly nepřeložené/originál po celé
  chaině. GT arm typicky horší; kvantifikace „kolik textu LLM zachrání".
- **degenerate output rate** — proxy signály rozbitého výstupu: missing-diacritics ratio
  u českého textu, ALLCAPS poměr, opakovací smyčky, echo (výstup == vstup).
  (Proxy, ne plný kotlin lint — dokumentovaná zjednodušení v comparatoru.)
- **numeric fidelity** — čísla extrahovaná z originálu přítomná v překladu (myriad
  expansion pokrývá MT vstup obou armů, takže měří přenos, ne expansion samotný).
- **length ratio distribuce** — přeplnění boxu hrozí u dlouhého českého výstupu;
  systematický rozdíl délkového profilu armů je render-relevant signál.

### 2. Cost side (logcat timedLane, zero human cost)

Z logcat řádků `lane X: hit/miss/error/rate-limited Nms` per arm:

- **marginal value lane** = podíl chain invokací, kde lane X byl první hit (tj. reálně
  vyrobil výstup) — vs. kolik ms a kvóty spotřeboval jako miss před ním.
- **total latency cost LLM vrstvy** = součet ms non-GT lanes v armu B (cena, kterou
  čtenář platí čekáním navrch kvality).
- quota cost per lane z provider dashboardů (manuálně, per kolo — orientační).

### 3. Lidská pairwise vrstva (rozhodující pro kvalitu)

Automatika neumí poznat „překlad je gramaticky česky, ale vyznění je špatně". Proto:

- Comparator vyrobí **blinded sampling HTML**: stratifikovaný vzorek ~40 bublin per
  jazyk (mix dialog/narration/dlouhé expozice), per bubble originál + oba arm výstupy
  v **náhodném pořadí** (A/B neví, který je který) + crop obrázky before/after.
- Hodnotitel (uživatel) per bubble: `B lepší / shoda / A lepší` + volitelná taxonomie
  chyby (mistranslation / hallucination / omission / awkward-czech / name-inconsistency).
- Blinded je podstatné — jinak zaujatost „LLM musí být lepší" zkreslí výsledek.

## Rozhodovací kritéria (předem zafixovaná, proti moving goalposts)

Měření odpovídá na otázku „co s LLM lanes" — rozhodnutí padá po kole(s):

- **LLM lanes zůstávají jak jsou**, pokud: v pairwise vrstvě vyhraje LLM arm ≥60 %
  neshourových bublin, NEBO untranslated residual v GT armu je >2× LLM armu.
- **Kandidát na zjednodušení chainy** (vyřazení lanes, ne celé LLM vrstvy), pokud:
  pairwise je ±shoda (výhra <55 % na straně LLM) a zároveň marginal-value analýza
  ukáže lanes, co nikdy nejsou první hit — ty se vyřadí bez ohledu na kvalitu
  (mrtvá kvóta).
- **Žádné rozhodnutí z jednoho kola**, pokud byl arm B degradován rate-limitingem
  (viz protokol bod 7) — opakovat.

Explicitní non-goal: neměříme absolutní kvalitu překladu (na to neexistuje reference),
ale **relativní rozdíl armů** — což je přesně otázka, kterou rozhodnutí potřebuje.

## Meze a známé kontaminace (dokumentované, ne skryté)

1. OCR vstup není bitově sdílený — každý arm běží OCR zvlášť; pipeline je deterministická,
   ale detekční jitter může vyrobit ±bubble. Comparator matchuje na originál text,
   unmatched bubliny zobrazuje zvlášť a do metrik je nezahrnuje.
2. Vision OCR eskalace běží v obou armech (scope cut, viz výše).
3. Cache na čtení mezi army se sdílené nečte (salt), ale **OCR/model cache, glosář,
   name registry jsou sdílené** — žádané, jsou součástí produkce pro oba světy.
4. Korelace lane→stránka v logcatu je při paralelní dávce fuzzy — marginal-value
   analýza je proto per-invokace statistika, ne per-bubble atribuce.
