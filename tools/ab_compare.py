#!/usr/bin/env python3
"""A/B comparator pro GT vs LLM translation lanes (backlog F).

Ingestuje dva exporty visual-capture adresaru (arm_gt/ a arm_llm/ z telefonu,
viz TRANSLATION_AB_FRAMEWORK.md) a vyrobi:
  1. automaticke metriky (untranslated residual, degenerate proxy signaly,
     numeric fidelity, length ratio) - do stdout + metrics.json
  2. blinded sampling HTML pro lidskou pairwise vrstvu - per bubble original
     + oba arm vystupy v nahodnem poradi (seed fixovany per beh argumentem)

Pouziti: python3 tools/ab_compare.py arm_gt/ arm_llm/ --out ab_report/ [--sample-per-lang 40] [--seed 42]

Struktura capture exportu: adresare per stranka, v kazdem meta.json s polem bubbles
(index/original/translated/kind). Match paru: normalizovany original text.
"""
import json
import random
import re
import sys
import html as html_mod
from pathlib import Path

CZECH_DIACRITICS = set("áčďéěíňóřšťúůýžÁČĎÉĚÍŇÓŘŠŤÚŮÝŽ")


def norm_text(t: str) -> str:
    return re.sub(r"\s+", " ", (t or "")).strip()


def load_captures(root: Path) -> list[dict]:
    """Vsechny bubliny ze vsech meta.json pod rootem, anotovane strankou."""
    out = []
    for meta_path in sorted(root.rglob("meta.json")):
        try:
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
        except Exception:
            continue
        bubbles = meta.get("bubbles") or []
        for b in bubbles:
            orig = norm_text(b.get("original", ""))
            trans = norm_text(b.get("translated", ""))
            if not orig:
                continue
            out.append({
                "page": str(meta_path.parent.relative_to(root)),
                "index": b.get("index"),
                "kind": b.get("kind", "normal"),
                "original": orig,
                "translated": trans,
                "capture_dir": str(meta_path.parent),
            })
    return out


def is_untranslated(original: str, translated: str) -> bool:
    if not translated:
        return True
    if "[UNTRANSLATED]" in translated:
        return True
    return norm_text(translated).lower() == norm_text(original).lower()


def missing_diacritics_ratio(text: str) -> float:
    """Proxy degenerate signal: cesky text s nulovou diakritikou je podezrely
    (lint strip problemu). Vraci podil pismen bez diakritiky z ocekavatelne
    ceske sady - hruba heuristika, ne lint (dokumentovano ve frameworku)."""
    letters = [c for c in text if c.isalpha()]
    if len(letters) < 8:
        return 0.0
    return 1.0 - (sum(1 for c in letters if c in CZECH_DIACRITICS) / len(letters))


def is_allcaps_heavy(text: str) -> bool:
    letters = [c for c in text if c.isalpha()]
    if len(letters) < 6:
        return False
    return sum(1 for c in letters if c.isupper()) / len(letters) > 0.8


def has_repeat_loop(text: str) -> bool:
    words = text.lower().split()
    for n in (2, 3):
        for i in range(len(words) - 2 * n):
            if words[i:i + n] == words[i + n:i + 2 * n] and any(w.strip(".,!?") for w in words[i:i + n]):
                return True
    return False


def numeric_fidelity(original: str, translated: str) -> tuple[int, int]:
    """(pocet cisel z originalu, z nich pritomnych v prekladu)."""
    nums = re.findall(r"\d+", original)
    if not nums:
        return (0, 0)
    hits = sum(1 for n in nums if n in translated)
    return (len(nums), hits)


def degenerate_score(text: str) -> list[str]:
    flags = []
    if not text:
        return ["empty"]
    if missing_diacritics_ratio(text) > 0.97 and len(text) > 15:
        flags.append("no-diacritics")
    if is_allcaps_heavy(text):
        flags.append("allcaps")
    if has_repeat_loop(text):
        flags.append("repeat-loop")
    return flags


def arm_metrics(bubbles: list[dict]) -> dict:
    total = len(bubbles)
    if total == 0:
        return {"total": 0}
    untrans = sum(1 for b in bubbles if is_untranslated(b["original"], b["translated"]))
    degen = sum(1 for b in bubbles if degenerate_score(b["translated"]) and not is_untranslated(b["original"], b["translated"]))
    num_total = num_hit = 0
    ratios = []
    for b in bubbles:
        t, h = numeric_fidelity(b["original"], b["translated"])
        num_total += t
        num_hit += h
        if b["translated"] and not is_untranslated(b["original"], b["translated"]):
            ratios.append(len(b["translated"]) / max(1, len(b["original"])))
    ratios.sort()
    return {
        "total": total,
        "untranslated_rate": round(untrans / total, 4),
        "degenerate_rate": round(degen / total, 4),
        "numeric_fidelity": round(num_hit / num_total, 4) if num_total else None,
        "length_ratio_median": round(ratios[len(ratios) // 2], 3) if ratios else None,
        "length_ratio_p90": round(ratios[int(len(ratios) * 0.9)], 3) if ratios else None,
    }


def match_pairs(gt: list[dict], llm: list[dict]) -> tuple[list[tuple[dict, dict]], list[dict], list[dict]]:
    """Parovani pres normalizovany original; duplicitni originaly se paruji jednou."""
    llm_by_orig: dict[str, list[dict]] = {}
    for b in llm:
        llm_by_orig.setdefault(b["original"], []).append(b)
    used = set()
    pairs = []
    unmatched_gt = []
    for g in gt:
        cands = llm_by_orig.get(g["original"], [])
        cand = next((c for c in cands if id(c) not in used), None)
        if cand is None:
            unmatched_gt.append(g)
        else:
            used.add(id(cand))
            pairs.append((g, cand))
    unmatched_llm = [b for b in llm if id(b) not in used]
    return pairs, unmatched_gt, unmatched_llm


def write_sample_html(pairs, out: Path, sample_n: int, seed: int):
    rng = random.Random(seed)
    # stratifikace: kind mix - vezmi proporcné zastoupeni, ale aspon 60% normal
    pool = list(pairs)
    rng.shuffle(pool)
    sample = pool[:sample_n]
    rows = []
    orders = []
    for i, (g, l) in enumerate(sample):
        order = rng.random() < 0.5  # True = GT vlevo, False = LLM vlevo
        orders.append(order)
        first, second = (g, l) if order else (l, g)
        rows.append(f"""
<tr>
  <td class="idx">{i+1}</td>
  <td class="orig">{html_mod.escape(g['original'][:300])}<div class="meta">{html_mod.escape(g['kind'])} · {html_mod.escape(g['page'])}</div></td>
  <td class="arm">{html_mod.escape(first['translated'][:400])}</td>
  <td class="arm">{html_mod.escape(second['translated'][:400])}</td>
  <td class="verdict">☐ vlevo lepsi<br>☐ shoda<br>☐ vpravo lepsi<br><span class="meta">chyba: ______</span></td>
</tr>""")
    page = f"""<!doctype html><meta charset="utf-8"><title>A/B blinded sample</title>
<style>
body{{font-family:sans-serif;max-width:1400px;margin:1em auto}}
table{{border-collapse:collapse;width:100%}}
td{{border:1px solid #ccc;padding:.5em;vertical-align:top}}
td.orig{{width:30%;background:#f6f6f6}}
td.arm{{width:27%}}
td.verdict{{width:12%;white-space:nowrap}}
.meta{{color:#888;font-size:.8em;margin-top:.4em}}
tr:nth-child(even){{background:#fafafa}}
</style>
<h1>A/B blinded pairwise sample ({len(sample)} bubbles, seed {seed})</h1>
<p>Levy sloupec = original, dva prave = arm vystupy v NAHODNEM poradi per radek.
Hodnotte vlevo/shoda/vpravo + taxonomii chyby. Klic deblindovani je v key.json
vysledekne az PO hodnoceni.</p>
<table>
<tr><th>#</th><th>original</th><th>variant 1</th><th>variant 2</th><th>verdikt</th></tr>
{''.join(rows)}
</table>"""
    (out / "sample.html").write_text(page, encoding="utf-8")
    # deblindovaci klic zvlast - hodnotitel ho otevre az po hodnoceni
    # Deblindovaci klic v separatnim souboru - hodnotitel ho otevre AZ po dokonceni
    # hodnoceni (honor system, ale prakticke: klic neni videt v sample.html).
    keys = [{"row": i + 1, "left": "GT" if orders[i] else "LLM", "right": "LLM" if orders[i] else "GT"}
            for i in range(len(sample))]
    (out / "key.json").write_text(json.dumps({
        "seed": seed,
        "warning": "NEOTEVIRAT pred dokoncenim hodnoceni - blinding klic",
        "rows": keys,
    }, ensure_ascii=False, indent=2), encoding="utf-8")


def main():
    args = sys.argv[1:]
    if len(args) < 2:
        print(__doc__)
        sys.exit(1)
    gt_root, llm_root = Path(args[0]), Path(args[1])
    out = Path(args[args.index("--out") + 1]) if "--out" in args else Path("ab_report")
    sample_n = int(args[args.index("--sample-per-lang") + 1]) if "--sample-per-lang" in args else 40
    seed = int(args[args.index("--seed") + 1]) if "--seed" in args else 42
    out.mkdir(parents=True, exist_ok=True)

    gt = load_captures(gt_root)
    llm = load_captures(llm_root)
    pairs, ugt, ullm = match_pairs(gt, llm)

    report = {
        "arm_gt": arm_metrics([g for g, _ in pairs]),
        "arm_llm": arm_metrics([l for _, l in pairs]),
        "matched_pairs": len(pairs),
        "unmatched_gt": len(ugt),
        "unmatched_llm": len(ullm),
        "note": "metriky pocitane jen z matched paru - unmatched bubliny jsou OCR jitter, ne MT signal",
    }
    (out / "metrics.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")

    print("== matched pairs:", len(pairs), "| unmatched gt:", len(ugt), "| unmatched llm:", len(ullm))
    for arm in ("arm_gt", "arm_llm"):
        m = report[arm]
        print(f"== {arm}: untranslated={m.get('untranslated_rate')} degenerate={m.get('degenerate_rate')} "
              f"numeric={m.get('numeric_fidelity')} len_med={m.get('length_ratio_median')} len_p90={m.get('length_ratio_p90')}")

    write_sample_html(pairs, out, sample_n, seed)
    print("== sample.html + metrics.json v", out)


if __name__ == "__main__":
    main()
