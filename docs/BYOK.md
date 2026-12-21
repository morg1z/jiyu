# BYOK — vlastní AI klíč pro překlad

Appka překládá primárně přes sdílené bezplatné lanes (proxy → keyless GT → on-device),
které nemají žádné nastavení a fungují hned. Jejich kvóty jsou ale **sdílené napříč
všemi uživateli** a free upstreamy je čas od času stáhnou nebo zpřísní. BYOK
(„bring your own key") je dobrovolná záloha: vlastní OpenAI-kompatibilní endpoint,
který appka zkusí předtím, než přejde na offline překlad — a u vision čtení bublin
dokonce jako nástroj první volby.

## Kde v překladovém řetězci BYOK sedí

```
gemini → openrouter_ultra → groq → openrouter → BYOK → gemini_nocheck
→ ovh_direct → ovh (proxy) → keyless Google Translate → ML Kit (offline)
```

- BYOK se použije **jen když je zapnutý a nakonfigurovaný** — jinak se tiše přeskočí
  a nic se nemění.
- Když BYOK odpoví, řetězec končí — vlastní model tak nahradí i keyless GT.
- Když BYOK selže/timeoutuje, pokračuje se dál standardními lanes — nic se nepokazí.
- **Bonus: vision OCR.** Když je BYOK endpoint multimodální (umí obrázky), použije se
  i pro dočtení bublin, kde on-device OCR halucinuje (malé CJK glyfy, drama sazba) —
  detekce probíhá automaticky, stačí zvolit vision model.

## Nastavení

Nastavení → Čtečka → sekce **Vlastní AI klíč (BYOK)**:

1. **Base URL** — např. `https://api.openai.com/v1` (bez `/chat/completions` na konci;
   appka si cestu doplní sama).
2. **Model** — přesný název modelu, jak ho endpoint čeká (např. `gpt-4o-mini`).
3. **API klíč** — uloží se do `EncryptedSharedPreferences` (hardware-backed keystore),
   nikdy neopouští zařízení jinak než jako `Authorization` hlavička vlastního endpointu.
4. Přepínač **Použít vlastní endpoint** — zapnutí/vypnutí bez mazání konfigurace.

## Které endpointy fungují

Cokoli kompatibilního s **OpenAI chat-completions API** (`POST /v1/chat/completions`,
JSON s `messages`, odpověď `choices[0].message.content`). Ověřené varianty:

| Endpoint | Base URL | Free? |
|---|---|---|
| Google AI Studio (Gemini) | `https://generativelanguage.googleapis.com/v1beta/openai` | ano — vlastní projekt = vlastní kvóty, nezávislé na sdílené proxy |
| Groq | `https://api.groq.com/openai/v1` | ano — free tier přežívá (100 RPD/model, 12/2026) |
| OpenRouter | `https://openrouter.ai/api/v1` | ano — `:free` modely 50 RPD/účet, placené modely dle kreditu |
| NVIDIA NIM | `https://integrate.api.nvidia.com/v1` | ano — rate-limitovaný trial bez časového stropu |
| Self-hosted (LM Studio, llama.cpp, Ollama) | `https://<host>/v1` | zdarma — vlastní hardware; **pozor: appka má zakázaný cleartext HTTP** (`network_security_config`), self-hosted endpoint musí běžet přes HTTPS (reverse proxy s certifikátem, Tailscale serve, cloudflared…) — jinak ho klient odmítne už na transportu |

Podrobné porovnání free tierů včetně limitů a háčků: `docs/LLM_FREE_OPTIONS.md`
(limity se mění řádově měsíčně — před závazkem re-verifikovat u providera).

## Známé meze

- **Prompt je generický.** Sdílené proxy lanes používají prompt doladěný na konkrétní
  modely; BYOK prompt je psaný robustně pro neznámé modely (číslovaný seznam dovnitř/ven).
  Slabší/levnější modely občas rozbijí číslování — appka pak přejde na per-item fallback
  (překlad po jedné větě), což je pomalejší, ale pořád funkční.
- **Glosář a kontext díla fungují i v BYOK** — glossary páry se do promptu vloží stejně
  jako u ostatních lanes.
- Vision čtení bublin vyžaduje multimodální model; textové modely se na OCR nepoužijí
  a vůbec to nevadí (on-device OCR zůstává primární cesta vždy).
- Self-hosted endpoint: HTTPS povinné (viz výše), telefon musí endpoint dosáhnout po síti.

## Kdy BYOK dává smysl

- Čteš víc, než unesou sdílené free kvóty (typicky batch překlady celých kapitol).
- Chceš garantovanou kvalitu (vlastní placený model) bez ohledu na stav free upstreamů.
- Experimentuješ s vlastními/self-hosted modely — např. jazykové páry, které free lanes
  neobsluhují dobře.
